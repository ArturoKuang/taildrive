use std::{
    io,
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
};

use bytes::Bytes;
use futures_util::{StreamExt, stream};
use taildrive_core::{
    client::{ClientError, TailDriveClient, UploadBody},
    hash::{Sha256Hasher, sha256_hex},
    models::{InitUploadRequest, InitUploadResponse, UploadResponse},
};
use tokio::{
    fs::File,
    io::{AsyncReadExt, AsyncWriteExt, BufWriter},
};

use crate::{FfiError, UploadResult};

const SINGLE_UPLOAD_LIMIT: u64 = 8 * 1024 * 1024;
const PROGRESS_CHUNK: usize = 64 * 1024;
const DOWNLOAD_WRITE_BUF: usize = 512 * 1024;
/// Files at or above 4 MiB use 4-way work-stealing parallel HTTP Range striping (`If-Range` guarded).
const PARALLEL_DOWNLOAD_MIN_BYTES: u64 = 4 * 1024 * 1024;
const PARALLEL_STRIPE_BYTES: u64 = 2 * 1024 * 1024;
const PARALLEL_WORKERS: usize = 4;

/// Return false to cancel. During upload, bytes represent body data sent;
/// completion still depends on the server verifying and committing the file.
/// Dispatch UI updates to the platform's UI thread. Do not invoke blocking
/// TailDrive client operations from this callback.
#[uniffi::export(callback_interface)]
pub trait TransferObserver: Send + Sync {
    fn progress(&self, bytes: u64, total: u64) -> bool;
}

fn report(observer: Option<&dyn TransferObserver>, bytes: u64, total: u64) -> Result<(), FfiError> {
    if observer.is_some_and(|observer| !observer.progress(bytes, total)) {
        return Err(FfiError::Cancelled);
    }
    Ok(())
}

struct UploadProgress {
    observer: Option<Arc<dyn TransferObserver>>,
    total: u64,
    cancelled: Arc<AtomicBool>,
}

impl UploadProgress {
    fn report(&self, sent: u64) -> Result<(), FfiError> {
        report(self.observer.as_deref(), sent, self.total)
    }

    fn body(&self, bytes: Vec<u8>, offset: u64) -> UploadBody {
        let Some(observer) = self.observer.clone() else {
            return UploadBody::from_bytes(bytes.into());
        };
        if bytes.is_empty() {
            return UploadBody::from_bytes(Bytes::new());
        }
        let cancelled = self.cancelled.clone();
        let total = self.total;
        let size = bytes.len() as u64;
        let digest = sha256_hex(&bytes);
        let chunks = stream::unfold((Bytes::from(bytes), offset), move |(mut bytes, sent)| {
            let next = if bytes.is_empty() {
                None
            } else if observer.progress(sent, total) {
                let chunk = bytes.split_to(bytes.len().min(PROGRESS_CHUNK));
                let next_offset = sent + chunk.len() as u64;
                Some((Ok(chunk), (bytes, next_offset)))
            } else {
                cancelled.store(true, Ordering::Relaxed);
                Some((
                    Err(io::Error::from(io::ErrorKind::Interrupted)),
                    (Bytes::new(), sent),
                ))
            };
            std::future::ready(next)
        });
        UploadBody::streaming(size, digest, chunks)
    }

    fn result<T>(&self, response: Result<T, ClientError>) -> Result<T, FfiError> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(FfiError::Cancelled);
        }
        Ok(response?)
    }
}

pub(crate) async fn upload(
    client: &TailDriveClient,
    remote: &str,
    local: &Path,
    if_match: Option<&str>,
    observer: Option<Arc<dyn TransferObserver>>,
) -> Result<UploadResult, FfiError> {
    let mut file = File::open(local).await?;
    let metadata = file.metadata().await?;
    if !metadata.is_file() {
        return Err(FfiError::Io {
            message: "upload source must be a regular file".into(),
        });
    }
    let size = metadata.len();
    let progress = UploadProgress {
        observer,
        total: size,
        cancelled: Arc::new(AtomicBool::new(false)),
    };
    let mime = mime_guess::from_path(remote).first_raw();
    progress.report(0)?;
    let response = if size <= SINGLE_UPLOAD_LIMIT {
        let mut bytes = vec![0; size as usize];
        file.read_exact(&mut bytes).await?;
        progress.report(0)?;
        let body = progress.body(bytes, 0);
        progress.result(client.put_file(remote, body, mime, if_match).await)?
    } else {
        let session = client
            .init_upload(&InitUploadRequest {
                path: remote.to_owned(),
                size_bytes: size,
                mime: mime.map(str::to_owned),
            })
            .await?;
        let result = upload_parts(client, &session, file, if_match, &progress).await;
        if result.is_err() {
            let _ = client.abort_upload(&session.upload_id).await;
        }
        result?
    };
    let _ = progress.report(size);
    Ok(UploadResult {
        item: response.item,
        quota: response.quota,
    })
}

async fn upload_parts(
    client: &TailDriveClient,
    session: &InitUploadResponse,
    mut file: File,
    if_match: Option<&str>,
    progress: &UploadProgress,
) -> Result<UploadResponse, FfiError> {
    if !(1..=SINGLE_UPLOAD_LIMIT).contains(&session.part_size) {
        return Err(FfiError::Integrity {
            message: "server returned an unsupported upload part size".into(),
        });
    }

    let mut sha256 = Sha256Hasher::new();
    let mut sent = 0;
    let size = progress.total;
    for part in 1..=size.div_ceil(session.part_size) {
        progress.report(sent)?;
        let mut bytes = vec![0; (size - sent).min(session.part_size) as usize];
        file.read_exact(&mut bytes).await?;
        sha256.update(&bytes);
        let count = bytes.len() as u64;
        let body = progress.body(bytes, sent);
        progress.result(client.put_part(&session.upload_id, part, body).await)?;
        sent += count;
    }
    progress.report(sent)?;
    Ok(client
        .complete_upload(&session.upload_id, &sha256.finish(), if_match)
        .await?)
}

pub(crate) async fn download(
    client: &TailDriveClient,
    remote: &str,
    dest: &Path,
    observer: Option<Arc<dyn TransferObserver>>,
) -> Result<(), FfiError> {
    report(observer.as_deref(), 0, 0)?;

    #[cfg(unix)]
    if let Some(meta) = probe_parallel_meta(client, remote).await? {
        match download_parallel_striped(client, remote, dest, &meta, observer.clone()).await {
            Ok(()) => return Ok(()),
            Err(ParallelOutcome::Mutated) => {
                // File changed mid-download (If-Range triggered); fall through to atomic single-stream.
            }
            Err(ParallelOutcome::Error(err)) => return Err(err),
        }
    }

    download_single_stream(client, remote, dest, observer.as_deref()).await
}

async fn download_single_stream(
    client: &TailDriveClient,
    remote: &str,
    dest: &Path,
    observer: Option<&dyn TransferObserver>,
) -> Result<(), FfiError> {
    let response = client.download(remote, None).await?;
    let expected_hash = response
        .headers()
        .get("x-content-sha256")
        .and_then(|header| header.to_str().ok())
        .ok_or_else(|| FfiError::Integrity {
            message: "download has no SHA-256 checksum".into(),
        })?
        .to_owned();
    let total = response.content_length().unwrap_or(0);
    let dir = dest
        .parent()
        .filter(|path| !path.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let (file, temp_path) = tempfile::NamedTempFile::new_in(dir)?.into_parts();
    let mut writer = BufWriter::with_capacity(DOWNLOAD_WRITE_BUF, File::from_std(file));
    let mut stream = response.bytes_stream();
    let mut sha256 = Sha256Hasher::new();
    let mut received = 0;
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(ClientError::from)?;
        writer.write_all(&chunk).await?;
        sha256.update(&chunk);
        received += chunk.len() as u64;
        report(observer, received, total)?;
    }
    if sha256.finish() != expected_hash {
        return Err(FfiError::Integrity {
            message: "download SHA-256 does not match the server checksum".into(),
        });
    }
    writer.flush().await?;
    writer.into_inner().sync_all().await?;
    report(observer, received, total)?;
    temp_path.persist(dest).map_err(|error| error.error)?;
    Ok(())
}

#[cfg(unix)]
struct ParallelMeta {
    size: u64,
    etag: String,
    sha256: String,
}

#[cfg(unix)]
enum ParallelOutcome {
    Mutated,
    Error(FfiError),
}

#[cfg(unix)]
async fn probe_parallel_meta(
    client: &TailDriveClient,
    remote: &str,
) -> Result<Option<ParallelMeta>, FfiError> {
    let head = match client.head_file(remote).await {
        Ok(resp) => resp,
        Err(ClientError::Api { status, .. } | ClientError::UnexpectedStatus(status))
            if status.as_u16() == 405 =>
        {
            return Ok(None);
        }
        Err(err) => return Err(err.into()),
    };
    // reqwest::Response::content_length() returns body size (0 for HEAD), so parse the header directly.
    let size = head
        .headers()
        .get("content-length")
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.parse::<u64>().ok())
        .unwrap_or(0);
    if size < PARALLEL_DOWNLOAD_MIN_BYTES {
        return Ok(None);
    }
    let accepts_ranges = head
        .headers()
        .get("accept-ranges")
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.eq_ignore_ascii_case("bytes"));
    let etag = head
        .headers()
        .get("etag")
        .and_then(|v| v.to_str().ok())
        .filter(|v| !v.is_empty())
        .map(str::to_owned);
    let sha256 = head
        .headers()
        .get("x-content-sha256")
        .and_then(|v| v.to_str().ok())
        .filter(|v| !v.is_empty())
        .map(str::to_owned);
    match (accepts_ranges, etag, sha256) {
        (true, Some(etag), Some(sha256)) => Ok(Some(ParallelMeta { size, etag, sha256 })),
        _ => Ok(None),
    }
}

#[cfg(unix)]
async fn download_parallel_striped(
    client: &TailDriveClient,
    remote: &str,
    dest: &Path,
    meta: &ParallelMeta,
    observer: Option<Arc<dyn TransferObserver>>,
) -> Result<(), ParallelOutcome> {
    use std::os::unix::fs::FileExt;

    let dir = dest
        .parent()
        .filter(|path| !path.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let (std_file, temp_path) = tempfile::NamedTempFile::new_in(dir)
        .map_err(|e| ParallelOutcome::Error(e.into()))?
        .into_parts();
    std_file
        .set_len(meta.size)
        .map_err(|e| ParallelOutcome::Error(e.into()))?;
    let shared_file = Arc::new(std_file);

    let next_offset = Arc::new(AtomicU64::new(0));
    let received = Arc::new(AtomicU64::new(0));
    let cancelled = Arc::new(AtomicBool::new(false));
    let mutated = Arc::new(AtomicBool::new(false));
    let worker_count = PARALLEL_WORKERS.min(meta.size.div_ceil(PARALLEL_STRIPE_BYTES) as usize);

    let mut handles = Vec::with_capacity(worker_count);
    for _ in 0..worker_count {
        let client = client.clone();
        let remote = remote.to_owned();
        let etag = meta.etag.clone();
        let total = meta.size;
        let file = shared_file.clone();
        let next_offset = next_offset.clone();
        let received = received.clone();
        let cancelled = cancelled.clone();
        let mutated = mutated.clone();
        let observer = observer.clone();

        handles.push(tokio::spawn(async move {
            loop {
                if cancelled.load(Ordering::Relaxed) {
                    return Err(FfiError::Cancelled);
                }
                if mutated.load(Ordering::Relaxed) {
                    return Ok(());
                }
                let start = next_offset.fetch_add(PARALLEL_STRIPE_BYTES, Ordering::Relaxed);
                if start >= total {
                    return Ok(());
                }
                let end = start.saturating_add(PARALLEL_STRIPE_BYTES).min(total);
                let expected_len = (end - start) as usize;
                let range_hdr = format!("bytes={start}-{}", end - 1);
                let resp = client.download_if_range(&remote, &range_hdr, &etag).await?;
                if resp.status().as_u16() != 206 {
                    mutated.store(true, Ordering::Relaxed);
                    return Ok(());
                }
                let mut buf = Vec::with_capacity(expected_len);
                let mut stream = resp.bytes_stream();
                while let Some(chunk) = stream.next().await {
                    let chunk = chunk.map_err(ClientError::from)?;
                    buf.extend_from_slice(&chunk);
                    let done = received.fetch_add(chunk.len() as u64, Ordering::Relaxed)
                        + chunk.len() as u64;
                    if observer
                        .as_deref()
                        .is_some_and(|obs| !obs.progress(done.min(total), total))
                    {
                        cancelled.store(true, Ordering::Relaxed);
                        return Err(FfiError::Cancelled);
                    }
                }
                if buf.len() != expected_len {
                    return Err(FfiError::Integrity {
                        message: "partial download stripe length mismatch".into(),
                    });
                }
                let write_file = file.clone();
                tokio::task::spawn_blocking(move || -> io::Result<()> {
                    let mut written = 0usize;
                    while written < buf.len() {
                        let n = write_file.write_at(&buf[written..], start + written as u64)?;
                        if n == 0 {
                            return Err(io::Error::new(
                                io::ErrorKind::WriteZero,
                                "failed to write download stripe",
                            ));
                        }
                        written += n;
                    }
                    Ok(())
                })
                .await
                .map_err(|e| FfiError::Io {
                    message: e.to_string(),
                })??;
            }
        }));
    }

    for handle in handles {
        let res = handle.await.map_err(|e| {
            ParallelOutcome::Error(FfiError::Io {
                message: e.to_string(),
            })
        })?;
        res.map_err(ParallelOutcome::Error)?;
    }
    if mutated.load(Ordering::Relaxed) {
        return Err(ParallelOutcome::Mutated);
    }

    // Verify full-file SHA-256 and fsync before atomic persist.
    let hash_file = shared_file.clone();
    let total = meta.size;
    let actual_hash = tokio::task::spawn_blocking(move || -> io::Result<String> {
        let mut hasher = Sha256Hasher::new();
        let mut buf = vec![0_u8; 1024 * 1024];
        let mut offset = 0_u64;
        while offset < total {
            let want = ((total - offset) as usize).min(buf.len());
            let n = hash_file.read_at(&mut buf[..want], offset)?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
            offset += n as u64;
        }
        hash_file.sync_all()?;
        Ok(hasher.finish())
    })
    .await
    .map_err(|e| {
        ParallelOutcome::Error(FfiError::Io {
            message: e.to_string(),
        })
    })?
    .map_err(|e| ParallelOutcome::Error(e.into()))?;

    if actual_hash != meta.sha256 {
        return Err(ParallelOutcome::Error(FfiError::Integrity {
            message: "download SHA-256 does not match the server checksum".into(),
        }));
    }
    drop(shared_file);
    report(observer.as_deref(), meta.size, meta.size).map_err(ParallelOutcome::Error)?;
    temp_path
        .persist(dest)
        .map_err(|error| ParallelOutcome::Error(error.error.into()))?;
    Ok(())
}

#[cfg(test)]
mod tests {
    #[cfg(unix)]
    use std::sync::atomic::AtomicUsize;

    #[cfg(unix)]
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        net::TcpListener,
    };

    #[cfg(unix)]
    use super::*;

    #[cfg(unix)]
    struct CountObserver {
        last_bytes: AtomicU64,
        cancel_after: Option<u64>,
    }

    #[cfg(unix)]
    impl TransferObserver for CountObserver {
        fn progress(&self, bytes: u64, _total: u64) -> bool {
            self.last_bytes.fetch_max(bytes, Ordering::SeqCst);
            self.cancel_after.is_none_or(|cap| bytes < cap)
        }
    }

    #[cfg(unix)]
    async fn spawn_range_server(
        payload: Arc<Vec<u8>>,
        fallback_payload: Option<Arc<Vec<u8>>>,
    ) -> (String, Arc<AtomicUsize>) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let range_hits = Arc::new(AtomicUsize::new(0));
        let hits = range_hits.clone();

        tokio::spawn(async move {
            let sha = sha256_hex(payload.as_slice());
            let etag = format!("\"{sha}\"");
            while let Ok((mut sock, _)) = listener.accept().await {
                let payload = payload.clone();
                let fallback = fallback_payload.clone();
                let sha = sha.clone();
                let etag = etag.clone();
                let hits = hits.clone();
                tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    let Ok(n) = sock.read(&mut buf).await else {
                        return;
                    };
                    if n == 0 {
                        return;
                    }
                    let req = String::from_utf8_lossy(&buf[..n]);
                    let first_line = req.lines().next().unwrap_or("");
                    if first_line.starts_with("HEAD ") {
                        let resp = format!(
                            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\nETag: {etag}\r\nX-Content-SHA256: {sha}\r\nConnection: close\r\n\r\n",
                            payload.len()
                        );
                        let _ = sock.write_all(resp.as_bytes()).await;
                        return;
                    }
                    let range_line = req
                        .lines()
                        .find(|l| l.to_ascii_lowercase().starts_with("range:"))
                        .and_then(|l| l.split_once(':'))
                        .map(|(_, v)| v.trim().to_owned());

                    if let Some(range) = range_line {
                        let hit = hits.fetch_add(1, Ordering::SeqCst);
                        if let Some(fb) = fallback
                            && hit >= 1
                        {
                            let fb_sha = sha256_hex(fb.as_slice());
                            let resp = format!(
                                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nETag: \"{fb_sha}\"\r\nX-Content-SHA256: {fb_sha}\r\nConnection: close\r\n\r\n",
                                fb.len()
                            );
                            let _ = sock.write_all(resp.as_bytes()).await;
                            let _ = sock.write_all(&fb).await;
                            return;
                        }
                        let bounds = range.strip_prefix("bytes=").unwrap();
                        let (s, e) = bounds.split_once('-').unwrap();
                        let start: usize = s.parse().unwrap();
                        let end: usize = e.parse().unwrap();
                        let slice = &payload[start..=end];
                        let resp = format!(
                            "HTTP/1.1 206 Partial Content\r\nContent-Length: {}\r\nContent-Range: bytes {start}-{end}/{}\r\nETag: {etag}\r\nX-Content-SHA256: {sha}\r\nConnection: close\r\n\r\n",
                            slice.len(),
                            payload.len()
                        );
                        let _ = sock.write_all(resp.as_bytes()).await;
                        let _ = sock.write_all(slice).await;
                    } else {
                        let body = fallback.unwrap_or(payload);
                        let body_sha = sha256_hex(body.as_slice());
                        let resp = format!(
                            "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nETag: \"{body_sha}\"\r\nX-Content-SHA256: {body_sha}\r\nConnection: close\r\n\r\n",
                            body.len()
                        );
                        let _ = sock.write_all(resp.as_bytes()).await;
                        let _ = sock.write_all(&body).await;
                    }
                });
            }
        });

        (format!("http://{addr}"), range_hits)
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn parallel_striped_download_verifies_hash_and_falls_back_on_mutation() {
        let size = 5 * 1024 * 1024 + 137;
        let payload: Vec<u8> = (0..size).map(|i| ((i * 31) % 251) as u8).collect();
        let (base, hits) = spawn_range_server(Arc::new(payload.clone()), None).await;
        let client = TailDriveClient::new(&base, None).unwrap();
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("movie.mp4");
        let obs = Arc::new(CountObserver {
            last_bytes: AtomicU64::new(0),
            cancel_after: None,
        });

        download(&client, "movie.mp4", &dest, Some(obs.clone()))
            .await
            .unwrap();
        assert!(hits.load(Ordering::SeqCst) >= 3);
        assert_eq!(obs.last_bytes.load(Ordering::SeqCst), size as u64);
        assert_eq!(std::fs::read(&dest).unwrap(), payload);

        // Mid-download mutation (If-Range returns 200) cleanly falls back to atomic single-stream.
        let v2 = b"new-short-version-after-overwrite".to_vec();
        let (base2, _) =
            spawn_range_server(Arc::new(payload.clone()), Some(Arc::new(v2.clone()))).await;
        let client2 = TailDriveClient::new(&base2, None).unwrap();
        let dest2 = dir.path().join("mutated.mp4");
        download(&client2, "mutated.mp4", &dest2, None)
            .await
            .unwrap();
        assert_eq!(std::fs::read(&dest2).unwrap(), v2);

        // Observer cancellation terminates parallel download cleanly.
        let cancel_obs = Arc::new(CountObserver {
            last_bytes: AtomicU64::new(0),
            cancel_after: Some(64 * 1024),
        });
        let dest3 = dir.path().join("cancelled.mp4");
        let err = download(&client, "movie.mp4", &dest3, Some(cancel_obs))
            .await
            .unwrap_err();
        assert!(matches!(err, FfiError::Cancelled));
        assert!(!dest3.exists());
    }
}
