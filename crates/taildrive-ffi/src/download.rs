use std::{
    collections::BTreeMap,
    io,
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
        mpsc as std_mpsc,
    },
};

use bytes::{Bytes, BytesMut};
use futures_util::StreamExt;
use taildrive_core::{
    client::{ClientError, RETRY_BACKOFF, Response, TailDriveClient},
    hash::Sha256Hasher,
};
use tokio::{
    fs::File,
    io::{AsyncWriteExt, BufWriter},
    sync::{OwnedSemaphorePermit, Semaphore},
};

use crate::{
    FfiError,
    control::StopSignal,
    transfer::{TransferObserver, report},
};

const DOWNLOAD_WRITE_BUF: usize = 1024 * 1024;
/// Speculative first-stripe size: files <= 2 MiB finish in 1 RTT with ZERO HEAD request,
/// while files > 2 MiB launch parallel workers immediately from the 206 response headers.
const FIRST_STRIPE_BYTES: u64 = 2 * 1024 * 1024;
/// Maximum in-RAM out-of-order bytes held by the ordered streaming hasher before spilling
/// late-ordered stripes to disk read-back (strictly bounds peak RAM on straggler paths).
const MAX_HASHER_BUFFER_BYTES: usize = 32 * 1024 * 1024;

pub(crate) async fn download(
    client: &TailDriveClient,
    remote: &str,
    dest: &Path,
    observer: Option<Arc<dyn TransferObserver>>,
    permits: &Arc<Semaphore>,
) -> Result<(), FfiError> {
    report(observer.as_deref(), 0, 0)?;

    #[cfg(unix)]
    {
        let state = Arc::new(DownloadState::new(observer.clone()));
        let ranged = download_ranged(client, remote, dest, permits, &state);
        if state.watch(ranged).await? {
            return Ok(());
        }
    }

    let state = DownloadState::new(observer);
    let whole = async {
        let _permit = state.stop.acquire(permits).await?;
        let response = client.download(remote, None).await?;
        let total = response.content_length().unwrap_or(0);
        stream_response_to_file(response, total, dest, &state).await
    };
    let done = state.watch(state.stop.guard(whole)).await?;
    done.ok_or(FfiError::Cancelled)
}

/// Returns false when the file has to be fetched with a plain GET instead.
#[cfg(unix)]
async fn download_ranged(
    client: &TailDriveClient,
    remote: &str,
    dest: &Path,
    permits: &Arc<Semaphore>,
    state: &Arc<DownloadState>,
) -> Result<bool, FfiError> {
    // Speculative first-stripe GET eliminates the serial HEAD RTT for ALL file sizes:
    // - <= 2 MiB: completes in 1 HTTP request / 1 RTT total!
    // - > 2 MiB: discovers size/ETag/SHA-256 from 206 headers while stripe 0 is already
    //   streaming, and immediately fans out parallel workers for stripes 1..N!
    let Some(first_permit) = state.stop.acquire(permits).await? else {
        return Ok(false);
    };
    let first_range = format!("bytes=0-{}", FIRST_STRIPE_BYTES - 1);
    let first = state
        .stop
        .guard(async { Ok(client.download(remote, Some(&first_range)).await) });
    let resp = match first.await? {
        Some(Ok(resp)) => resp,
        // 0-byte empty file: a plain GET handles it.
        Some(Err(ClientError::Api { status, .. } | ClientError::UnexpectedStatus(status)))
            if status.as_u16() == 416 =>
        {
            return Ok(false);
        }
        Some(Err(err)) => return Err(err.into()),
        None => return Ok(false),
    };
    let total = match resp.status().as_u16() {
        200 => resp.content_length().unwrap_or(0),
        206 => match parse_content_range(&resp) {
            Some((0, end_incl, total)) if end_incl.saturating_add(1) >= total => total,
            Some((0, end_incl, total)) => {
                let (Some(etag), Some(sha256)) = (
                    header_non_empty(&resp, "etag"),
                    header_non_empty(&resp, "x-content-sha256"),
                ) else {
                    return Ok(false);
                };
                let meta = ParallelMeta {
                    size: total,
                    first_end: end_incl.saturating_add(1),
                    etag,
                    sha256,
                };
                let first_stripe = (resp, first_permit);
                return match download_parallel_striped(
                    client,
                    remote,
                    dest,
                    first_stripe,
                    &meta,
                    permits,
                    state,
                )
                .await
                {
                    Ok(()) => Ok(true),
                    // Changed mid-download (`If-Range` triggered): use the atomic single stream.
                    Err(ParallelOutcome::Mutated) => Ok(false),
                    Err(ParallelOutcome::Error(err)) => Err(err),
                };
            }
            _ => return Ok(false),
        },
        _ => return Ok(false),
    };
    let streamed = stream_response_to_file(resp, total, dest, state);
    Ok(state.stop.guard(streamed).await?.is_some())
}

async fn stream_response_to_file(
    response: Response,
    total: u64,
    dest: &Path,
    state: &DownloadState,
) -> Result<(), FfiError> {
    state.total.store(total, Ordering::Relaxed);
    let expected_hash =
        header_non_empty(&response, "x-content-sha256").ok_or_else(|| FfiError::Integrity {
            message: "download has no SHA-256 checksum".into(),
        })?;
    let dir = dest
        .parent()
        .filter(|path| !path.as_os_str().is_empty())
        .unwrap_or(Path::new("."));
    let (file, temp_path) = tempfile::NamedTempFile::new_in(dir)?.into_parts();
    let mut writer = BufWriter::with_capacity(DOWNLOAD_WRITE_BUF, File::from_std(file));
    let mut stream = response.bytes_stream();
    let mut sha256 = Sha256Hasher::new();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(ClientError::from)?;
        writer.write_all(&chunk).await?;
        sha256.update(&chunk);
        state.advance(chunk.len() as u64)?;
    }
    if sha256.finish() != expected_hash {
        return Err(FfiError::Integrity {
            message: "download SHA-256 does not match the server checksum".into(),
        });
    }
    writer.flush().await?;
    state.advance(0)?;
    temp_path.persist(dest).map_err(|error| error.error)?;
    Ok(())
}

fn header_non_empty(resp: &Response, name: &str) -> Option<String> {
    resp.headers()
        .get(name)
        .and_then(|v| v.to_str().ok())
        .filter(|v| !v.is_empty())
        .map(str::to_owned)
}

#[cfg(unix)]
fn parse_content_range(resp: &Response) -> Option<(u64, u64, u64)> {
    let raw = resp.headers().get("content-range")?.to_str().ok()?.trim();
    let rest = raw.strip_prefix("bytes ")?;
    let (bounds, total_str) = rest.split_once('/')?;
    let (start_str, end_str) = bounds.split_once('-')?;
    let start: u64 = start_str.parse().ok()?;
    let end: u64 = end_str.parse().ok()?;
    let total: u64 = total_str.parse().ok()?;
    (start <= end && end < total).then_some((start, end, total))
}

#[cfg(unix)]
struct ParallelMeta {
    size: u64,
    first_end: u64,
    etag: String,
    sha256: String,
}

#[cfg(unix)]
enum ParallelOutcome {
    Mutated,
    Error(FfiError),
}

/// Adaptive stripe size and worker count tuned for wire saturation and low HTTP overhead.
#[cfg(unix)]
fn stripe_plan(total: u64, first_end: u64) -> (Vec<(u64, u64)>, usize) {
    let (stripe_bytes, max_workers) = if total <= 32 * 1024 * 1024 {
        (2 * 1024 * 1024_u64, 8_usize)
    } else if total <= 128 * 1024 * 1024 {
        (4 * 1024 * 1024_u64, 8_usize)
    } else {
        (8 * 1024 * 1024_u64, 8_usize)
    };
    let mut stripes = Vec::new();
    stripes.push((0, first_end));
    let mut off = first_end;
    while off < total {
        let end = off.saturating_add(stripe_bytes).min(total);
        stripes.push((off, end));
        off = end;
    }
    let workers = max_workers.min(stripes.len()).max(1);
    (stripes, workers)
}

#[cfg(unix)]
enum HashSlice {
    Mem(Bytes),
    OnDisk { offset: u64, len: usize },
}

struct DownloadState {
    total: AtomicU64,
    received: AtomicU64,
    #[cfg(unix)]
    mutated: AtomicBool,
    stop: StopSignal,
    observer: Option<Arc<dyn TransferObserver>>,
}

impl DownloadState {
    fn new(observer: Option<Arc<dyn TransferObserver>>) -> Self {
        Self {
            total: AtomicU64::new(0),
            received: AtomicU64::new(0),
            #[cfg(unix)]
            mutated: AtomicBool::new(false),
            stop: StopSignal::default(),
            observer,
        }
    }

    /// Counts received bytes and asks the observer whether to go on.
    fn advance(&self, bytes: u64) -> Result<(), FfiError> {
        self.received.fetch_add(bytes, Ordering::Relaxed);
        let (received, total) = self.progress();
        report(self.observer.as_deref(), received, total).inspect_err(|_| self.stop.cancel())
    }

    /// Received and total bytes. The total is zero until the server has sent it.
    fn progress(&self) -> (u64, u64) {
        let received = self.received.load(Ordering::Relaxed);
        match self.total.load(Ordering::Relaxed) {
            0 => (received, 0),
            total => (received.min(total), total),
        }
    }

    async fn watch<T>(&self, work: impl Future<Output = T>) -> T {
        let observer = self.observer.as_deref();
        self.stop.watch(observer, || self.progress(), work).await
    }

    #[cfg(unix)]
    fn mark_mutated(&self) {
        self.mutated.store(true, Ordering::Release);
        self.stop.abort();
    }
}

/// Downloads stripe 0 from the already-open speculative 206 response while concurrently
/// work-stealing stripes `1..N` across independent HTTP/1.1 connections and verifying SHA-256
/// in-flight in stripe order (zero post-download disk re-read on the normal path).
#[cfg(unix)]
async fn download_parallel_striped(
    client: &TailDriveClient,
    remote: &str,
    dest: &Path,
    first_stripe: (Response, OwnedSemaphorePermit),
    meta: &ParallelMeta,
    permits: &Arc<Semaphore>,
    state: &Arc<DownloadState>,
) -> Result<(), ParallelOutcome> {
    state.total.store(meta.size, Ordering::Relaxed);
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

    let (stripes, worker_count) = stripe_plan(meta.size, meta.first_end);
    let total_stripes = stripes.len();
    let stripes = Arc::new(stripes);
    // Stripe 0 is already open in `first_stripe`; remaining workers steal starting at index 1.
    let next_idx = Arc::new(AtomicUsize::new(1));

    // Dedicated pipelined writer -> ordered streaming hasher:
    // HTTP workers never wait on disk `pwrite` before fetching the next stripe; a single
    // blocking writer writes stripes via `write_at` and hands the L3-hot `Bytes` directly to
    // the ordered SHA-256 hasher (spilling to disk read-back only if out-of-order RAM > 32 MiB).
    let (write_tx, mut write_rx) =
        tokio::sync::mpsc::channel::<(usize, u64, Bytes)>(worker_count.clamp(2, 4));
    let (hash_tx, hash_rx) = std_mpsc::channel::<(usize, u64, Bytes)>();

    let writer_file = shared_file.clone();
    let writer_handle = tokio::task::spawn_blocking(move || -> io::Result<()> {
        use std::os::unix::fs::FileExt;

        while let Some((idx, start, bytes)) = write_rx.blocking_recv() {
            let mut written = 0usize;
            while written < bytes.len() {
                let n = writer_file.write_at(&bytes[written..], start + written as u64)?;
                if n == 0 {
                    return Err(io::Error::new(
                        io::ErrorKind::WriteZero,
                        "failed to write download stripe",
                    ));
                }
                written += n;
            }
            // Send after `write_at` completes so any spill-to-disk fallback always sees valid bytes.
            let _ = hash_tx.send((idx, start, bytes));
        }
        Ok(())
    });

    let hash_file = shared_file.clone();
    let hasher_handle = tokio::task::spawn_blocking(move || -> io::Result<(usize, String)> {
        let mut hasher = Sha256Hasher::new();
        let mut expected_idx = 0usize;
        let mut pending: BTreeMap<usize, HashSlice> = BTreeMap::new();
        let mut buffered_bytes = 0usize;
        let mut spill_buf = Vec::new();

        while let Ok((idx, offset, bytes)) = hash_rx.recv() {
            if idx == expected_idx {
                hasher.update(&bytes);
                expected_idx += 1;
                while let Some(entry) = pending.remove(&expected_idx) {
                    match entry {
                        HashSlice::Mem(b) => {
                            buffered_bytes = buffered_bytes.saturating_sub(b.len());
                            hasher.update(&b);
                        }
                        HashSlice::OnDisk { offset, len } => {
                            if spill_buf.len() < len {
                                spill_buf.resize(len, 0);
                            }
                            read_exact_at(&hash_file, &mut spill_buf[..len], offset)?;
                            hasher.update(&spill_buf[..len]);
                        }
                    }
                    expected_idx += 1;
                }
            } else if buffered_bytes + bytes.len() <= MAX_HASHER_BUFFER_BYTES {
                buffered_bytes += bytes.len();
                pending.insert(idx, HashSlice::Mem(bytes));
            } else {
                pending.insert(
                    idx,
                    HashSlice::OnDisk {
                        offset,
                        len: bytes.len(),
                    },
                );
            }
        }
        Ok((expected_idx, hasher.finish()))
    });

    let mut handles = Vec::with_capacity(worker_count);
    let mut initial = Some(first_stripe);

    for worker_id in 0..worker_count {
        let first = if worker_id == 0 { initial.take() } else { None };
        let client = client.clone();
        let remote = remote.to_owned();
        let etag = meta.etag.clone();
        let stripes = stripes.clone();
        let next_idx = next_idx.clone();
        let state = state.clone();
        let write_tx = write_tx.clone();
        let permits = permits.clone();

        handles.push(tokio::spawn(async move {
            if let Some((resp, first_permit)) = first {
                let (start, end) = stripes[0];
                let fetch = fetch_and_drain_stripe(&client, &remote, &etag, start, end, Some(resp), &state);
                let res = state.stop.guard(fetch).await;
                drop(first_permit);
                let Some(bytes) = res.inspect_err(|_| state.stop.abort())?.flatten() else { return Ok(()); };
                if write_tx.send((0, start, bytes)).await.is_err() {
                    state.stop.abort();
                    return Err(FfiError::Io { message: "download disk writer closed".into() });
                }
            }

            loop {
                if state.stop.should_stop()? || next_idx.load(Ordering::Relaxed) >= stripes.len() {
                    return Ok(());
                }
                let Some(stripe_permit) = state.stop.acquire(&permits).await? else { return Ok(()); };
                let idx = next_idx.fetch_add(1, Ordering::Relaxed);
                if idx >= stripes.len() { return Ok(()); }
                let (start, end) = stripes[idx];
                let fetch = fetch_and_drain_stripe(&client, &remote, &etag, start, end, None, &state);
                let res = state.stop.guard(fetch).await;
                drop(stripe_permit);
                let Some(bytes) = res.inspect_err(|_| state.stop.abort())?.flatten() else { return Ok(()); };
                if write_tx.send((idx, start, bytes)).await.is_err() {
                    state.stop.abort();
                    return Err(FfiError::Io { message: "download disk writer closed".into() });
                }
            }
        }));
    }

    drop(write_tx);

    let mut first_err: Option<FfiError> = None;
    for handle in handles {
        match handle.await {
            Ok(Ok(())) => {}
            Ok(Err(err)) => {
                if first_err.is_none() {
                    first_err = Some(err);
                }
            }
            Err(join_err) => {
                if first_err.is_none() {
                    first_err = Some(FfiError::Io {
                        message: join_err.to_string(),
                    });
                }
            }
        }
    }

    let write_res = writer_handle.await.map_err(|e| {
        ParallelOutcome::Error(FfiError::Io {
            message: e.to_string(),
        })
    })?;
    if let Some(err) = first_err {
        let _ = hasher_handle.await;
        return Err(ParallelOutcome::Error(err));
    }
    write_res.map_err(|e| ParallelOutcome::Error(e.into()))?;
    if state.mutated.load(Ordering::Acquire) {
        let _ = hasher_handle.await;
        return Err(ParallelOutcome::Mutated);
    }

    let (hashed_stripes, actual_hash) = hasher_handle
        .await
        .map_err(|e| {
            ParallelOutcome::Error(FfiError::Io {
                message: e.to_string(),
            })
        })?
        .map_err(|e| ParallelOutcome::Error(e.into()))?;

    if hashed_stripes != total_stripes || actual_hash != meta.sha256 {
        return Err(ParallelOutcome::Error(FfiError::Integrity {
            message: "download SHA-256 does not match the server checksum".into(),
        }));
    }
    drop(shared_file);
    report(state.observer.as_deref(), meta.size, meta.size).map_err(ParallelOutcome::Error)?;
    temp_path
        .persist(dest)
        .map_err(|error| ParallelOutcome::Error(error.error.into()))?;
    Ok(())
}

#[cfg(unix)]
async fn fetch_and_drain_stripe(
    client: &TailDriveClient,
    remote: &str,
    etag: &str,
    start: u64,
    end: u64,
    mut initial: Option<Response>,
    state: &DownloadState,
) -> Result<Option<Bytes>, FfiError> {
    let range_hdr = format!("bytes={start}-{}", end - 1);
    let expected_len = (end - start) as usize;
    let mut attempt = 0usize;
    loop {
        let resp = match initial.take() {
            Some(resp) => Ok(resp),
            None => client.download_if_range(remote, &range_hdr, etag).await.map_err(FfiError::from),
        };
        let outcome = match resp {
            Ok(resp) if resp.status().as_u16() != 206 => {
                state.mark_mutated();
                return Ok(None);
            }
            Ok(resp) => drain_stripe(resp, expected_len, state).await,
            Err(err) => Err(err),
        };
        match outcome {
            Ok(bytes) => return Ok(Some(bytes)),
            Err(err)
                if matches!(err, FfiError::Transport { retryable: true, .. } | FfiError::Http { retryable: true, .. })
                    && attempt < RETRY_BACKOFF.len() =>
            {
                let delay = RETRY_BACKOFF[attempt];
                attempt += 1;
                tokio::time::sleep(delay).await;
            }
            Err(err) => return Err(err),
        }
    }
}

#[cfg(unix)]
async fn drain_stripe(
    resp: Response,
    expected_len: usize,
    state: &DownloadState,
) -> Result<Bytes, FfiError> {
    let mut buf = BytesMut::with_capacity(expected_len);
    let mut stream = resp.bytes_stream();
    let mut attempt_received = 0u64;
    while let Some(chunk) = stream.next().await {
        let chunk = match chunk {
            Ok(chunk) => chunk,
            Err(err) => {
                if attempt_received > 0 {
                    let _ = state.received.try_update(Ordering::Relaxed, Ordering::Relaxed, |cur| {
                        Some(cur.saturating_sub(attempt_received))
                    });
                }
                return Err(ClientError::from(err).into());
            }
        };
        let len = chunk.len() as u64;
        buf.extend_from_slice(&chunk);
        attempt_received += len;
        state.advance(len)?;
    }
    if buf.len() != expected_len {
        return Err(FfiError::Integrity { message: "partial download stripe length mismatch".into() });
    }
    Ok(buf.freeze())
}

#[cfg(unix)]
fn read_exact_at(file: &std::fs::File, buf: &mut [u8], mut offset: u64) -> io::Result<()> {
    use std::os::unix::fs::FileExt;

    let mut filled = 0usize;
    while filled < buf.len() {
        let n = file.read_at(&mut buf[filled..], offset)?;
        if n == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "unexpected EOF while hashing spilled download stripe",
            ));
        }
        filled += n;
        offset += n as u64;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    #[cfg(unix)]
    use std::sync::atomic::AtomicUsize;

    #[cfg(unix)]
    use taildrive_core::hash::sha256_hex;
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
                        let end: usize = e.parse::<usize>().unwrap().min(payload.len() - 1);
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

        let permits = Arc::new(Semaphore::new(8));
        download(&client, "movie.mp4", &dest, Some(obs.clone()), &permits)
            .await
            .unwrap();
        assert!(hits.load(Ordering::SeqCst) >= 3);
        assert_eq!(obs.last_bytes.load(Ordering::SeqCst), size as u64);
        assert_eq!(std::fs::read(&dest).unwrap(), payload);

        // Small file <= 2 MiB completes in 1 single speculative Range GET (zero HEAD RTT).
        let small = vec![0x42_u8; 256 * 1024];
        let (small_base, small_hits) = spawn_range_server(Arc::new(small.clone()), None).await;
        let small_client = TailDriveClient::new(&small_base, None).unwrap();
        let small_dest = dir.path().join("small.bin");
        download(&small_client, "small.bin", &small_dest, None, &permits)
            .await
            .unwrap();
        assert_eq!(small_hits.load(Ordering::SeqCst), 1);
        assert_eq!(std::fs::read(&small_dest).unwrap(), small);

        // Mid-download mutation (If-Range returns 200) cleanly falls back to atomic single-stream.
        let v2 = b"new-short-version-after-overwrite".to_vec();
        let (base2, _) =
            spawn_range_server(Arc::new(payload.clone()), Some(Arc::new(v2.clone()))).await;
        let client2 = TailDriveClient::new(&base2, None).unwrap();
        let dest2 = dir.path().join("mutated.mp4");
        download(&client2, "mutated.mp4", &dest2, None, &permits)
            .await
            .unwrap();
        assert_eq!(std::fs::read(&dest2).unwrap(), v2);

        // Observer cancellation terminates parallel download cleanly.
        let cancel_obs = Arc::new(CountObserver {
            last_bytes: AtomicU64::new(0),
            cancel_after: Some(64 * 1024),
        });
        let dest3 = dir.path().join("cancelled.mp4");
        let err = download(&client, "movie.mp4", &dest3, Some(cancel_obs), &permits)
            .await
            .unwrap_err();
        assert!(matches!(err, FfiError::Cancelled));
        assert!(!dest3.exists());
        assert_eq!(permits.available_permits(), 8);
    }

    #[cfg(unix)]
    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn parallel_striped_download_recovers_from_mid_body_truncation() {
        let size = 5 * 1024 * 1024 + 97;
        let payload: Arc<Vec<u8>> = Arc::new((0..size).map(|i| ((i * 19) % 251) as u8).collect());
        let sha = sha256_hex(payload.as_slice());
        let etag = format!("\"{sha}\"");
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let truncated_once = Arc::new(AtomicBool::new(false));
        let server_payload = payload.clone();
        let flag = truncated_once.clone();

        tokio::spawn(async move {
            while let Ok((mut sock, _)) = listener.accept().await {
                let payload = server_payload.clone();
                let sha = sha.clone();
                let etag = etag.clone();
                let flag = flag.clone();
                tokio::spawn(async move {
                    let mut buf = [0u8; 4096];
                    let Ok(n) = sock.read(&mut buf).await else { return };
                    if n == 0 { return }
                    let req = String::from_utf8_lossy(&buf[..n]);
                    let range = req
                        .lines()
                        .find(|l| l.to_ascii_lowercase().starts_with("range:"))
                        .and_then(|l| l.split_once(':'))
                        .map(|(_, v)| v.trim().to_owned())
                        .unwrap();
                    let (s, e) = range.strip_prefix("bytes=").unwrap().split_once('-').unwrap();
                    let start: usize = s.parse().unwrap();
                    let end: usize = e.parse::<usize>().unwrap().min(payload.len() - 1);
                    let slice = &payload[start..=end];
                    let resp = format!(
                        "HTTP/1.1 206 Partial Content\r\nContent-Length: {}\r\nContent-Range: bytes {start}-{end}/{}\r\nETag: {etag}\r\nX-Content-SHA256: {sha}\r\nConnection: close\r\n\r\n",
                        slice.len(),
                        payload.len()
                    );
                    let _ = sock.write_all(resp.as_bytes()).await;
                    // Truncate stripe 1 once mid-body to simulate a background socket reset.
                    if start > 0 && !flag.swap(true, Ordering::SeqCst) {
                        let _ = sock.write_all(&slice[..4096]).await;
                        return;
                    }
                    let _ = sock.write_all(slice).await;
                });
            }
        });

        let client = TailDriveClient::new(&format!("http://{addr}"), None).unwrap();
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("recovered.bin");
        let permits = Arc::new(Semaphore::new(8));
        download(&client, "recovered.bin", &dest, None, &permits)
            .await
            .unwrap();
        assert!(truncated_once.load(Ordering::SeqCst));
        assert_eq!(std::fs::read(&dest).unwrap(), *payload);
    }
}
