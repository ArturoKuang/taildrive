use std::{
    io::{self, Read},
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
};

use bytes::Bytes;
use futures_util::stream;
use taildrive_core::{
    client::{ClientError, TailDriveClient, UploadBody, retry},
    hash::{Sha256Hasher, sha256_hex},
    models::{InitUploadRequest, InitUploadResponse, UploadResponse},
};
use tokio::sync::{Mutex, mpsc};

use crate::{FfiError, UploadResult};

/// Files at or below 4 MiB upload in a single `PUT /v1/files` (1 RTT, zero session overhead).
const SINGLE_UPLOAD_LIMIT: u64 = 4 * 1024 * 1024;
/// Maximum server-assigned part size accepted from `/v1/uploads`.
const MAX_ACCEPTED_PART_SIZE: u64 = 32 * 1024 * 1024;
/// Streaming chunk size when reporting upload progress (256 KiB amortizes poll/syscall overhead).
const PROGRESS_CHUNK: usize = 256 * 1024;
/// Concurrent TCP upload workers for multipart uploads (saturates Wi-Fi, Tailscale, LAN, and NVMe).
const UPLOAD_CONCURRENCY: usize = 8;

/// Return false to cancel. During upload, bytes represent body data sent;
/// completion still depends on the server verifying and committing the file.
/// Dispatch UI updates to the platform's UI thread. Do not invoke blocking
/// TailDrive client operations from this callback.
#[uniffi::export(callback_interface)]
pub trait TransferObserver: Send + Sync {
    fn progress(&self, bytes: u64, total: u64) -> bool;
}

pub(crate) fn report(
    observer: Option<&dyn TransferObserver>,
    bytes: u64,
    total: u64,
) -> Result<(), FfiError> {
    if observer.is_some_and(|observer| !observer.progress(bytes, total)) {
        return Err(FfiError::Cancelled);
    }
    Ok(())
}

/// Choose an optimal part size from first principles so files >= 4 MiB expose enough parallel
/// parts to saturate multiple TCP flows while keeping metadata/SQLite overhead low on huge files.
fn preferred_part_size(size: u64) -> u64 {
    if size <= 32 * 1024 * 1024 {
        4 * 1024 * 1024
    } else if size <= 128 * 1024 * 1024 {
        8 * 1024 * 1024
    } else {
        16 * 1024 * 1024
    }
}

struct UploadTracker {
    observer: Option<Arc<dyn TransferObserver>>,
    total: u64,
    sent: Arc<AtomicU64>,
    cancelled: Arc<AtomicBool>,
}

impl UploadTracker {
    fn new(observer: Option<Arc<dyn TransferObserver>>, total: u64) -> Self {
        Self {
            observer,
            total,
            sent: Arc::new(AtomicU64::new(0)),
            cancelled: Arc::new(AtomicBool::new(false)),
        }
    }

    fn report_exact(&self, bytes: u64) -> Result<(), FfiError> {
        if self.cancelled.load(Ordering::Relaxed) {
            return Err(FfiError::Cancelled);
        }
        if let Err(err) = report(self.observer.as_deref(), bytes.min(self.total), self.total) {
            self.cancelled.store(true, Ordering::Relaxed);
            return Err(err);
        }
        Ok(())
    }

    fn build_body(&self, bytes: Bytes, digest: String) -> (UploadBody, Arc<AtomicU64>) {
        let attempt_sent = Arc::new(AtomicU64::new(0));
        let Some(observer) = self.observer.clone() else {
            return (
                UploadBody {
                    content_length: bytes.len() as u64,
                    sha256: digest,
                    body: bytes.into(),
                },
                attempt_sent,
            );
        };
        if bytes.is_empty() {
            return (
                UploadBody {
                    content_length: 0,
                    sha256: digest,
                    body: Bytes::new().into(),
                },
                attempt_sent,
            );
        }
        let size = bytes.len() as u64;
        let sent_global = self.sent.clone();
        let attempt_counter = attempt_sent.clone();
        let cancelled = self.cancelled.clone();
        let total = self.total;
        let chunks = stream::unfold(bytes, move |mut remaining| {
            let next = if remaining.is_empty() {
                None
            } else if cancelled.load(Ordering::Relaxed) {
                Some((
                    Err(io::Error::from(io::ErrorKind::Interrupted)),
                    Bytes::new(),
                ))
            } else {
                let chunk = remaining.split_to(remaining.len().min(PROGRESS_CHUNK));
                let len = chunk.len() as u64;
                attempt_counter.fetch_add(len, Ordering::Relaxed);
                let done = sent_global.fetch_add(len, Ordering::Relaxed) + len;
                if observer.progress(done.min(total), total) {
                    Some((Ok(chunk), remaining))
                } else {
                    cancelled.store(true, Ordering::Relaxed);
                    Some((
                        Err(io::Error::from(io::ErrorKind::Interrupted)),
                        Bytes::new(),
                    ))
                }
            };
            std::future::ready(next)
        });
        (UploadBody::streaming(size, digest, chunks), attempt_sent)
    }

    fn rollback_attempt(&self, attempt_sent: &AtomicU64) {
        let prev = attempt_sent.swap(0, Ordering::Relaxed);
        if prev > 0 {
            let _ = self
                .sent
                .try_update(Ordering::Relaxed, Ordering::Relaxed, |cur| {
                    Some(cur.saturating_sub(prev))
                });
        }
    }

    fn map_result<T>(&self, response: Result<T, ClientError>) -> Result<T, FfiError> {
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
    let path_buf = local.to_path_buf();
    let (std_file, size) = tokio::task::spawn_blocking(move || -> Result<(std::fs::File, u64), FfiError> {
        let file = std::fs::File::open(&path_buf)?;
        let meta = file.metadata()?;
        if !meta.is_file() {
            return Err(FfiError::Io {
                message: "upload source must be a regular file".into(),
            });
        }
        Ok((file, meta.len()))
    })
    .await
    .map_err(|e| FfiError::Io {
        message: e.to_string(),
    })??;

    let tracker = Arc::new(UploadTracker::new(observer, size));
    let mime = mime_guess::from_path(remote).first_raw();
    tracker.report_exact(0)?;

    let response = if size <= SINGLE_UPLOAD_LIMIT {
        let (bytes, digest) =
            tokio::task::spawn_blocking(move || -> io::Result<(Bytes, String)> {
                let mut file = std_file;
                let mut buf = vec![0_u8; size as usize];
                file.read_exact(&mut buf)?;
                let digest = sha256_hex(&buf);
                Ok((Bytes::from(buf), digest))
            })
            .await
            .map_err(|e| FfiError::Io {
                message: e.to_string(),
            })??;
        tracker.report_exact(0)?;
        let (body, _) = tracker.build_body(bytes, digest);
        tracker.map_result(client.put_file(remote, body, mime, if_match).await)?
    } else {
        let session = client
            .init_upload(&InitUploadRequest {
                path: remote.to_owned(),
                size_bytes: size,
                mime: mime.map(str::to_owned),
                part_size: Some(preferred_part_size(size)),
            })
            .await?;
        let result = upload_parts_parallel(client, &session, std_file, if_match, &tracker).await;
        if result.is_err() {
            let _ = client.abort_upload(&session.upload_id).await;
        }
        result?
    };
    let _ = tracker.report_exact(size);
    Ok(UploadResult {
        item: response.item,
        quota: response.quota,
    })
}

/// Pipelined parallel multipart uploader:
/// - 1 sequential blocking reader reads the file ONCE, computing the full-file SHA-256 on the fly
///   while feeding a bounded channel of `part_size` buffers.
/// - Up to `UPLOAD_CONCURRENCY` (6) concurrent workers compute per-part SHA-256 in parallel and
///   upload parts over independent HTTP/1.1 TCP connections with automatic per-part retry.
async fn upload_parts_parallel(
    client: &TailDriveClient,
    session: &InitUploadResponse,
    std_file: std::fs::File,
    if_match: Option<&str>,
    tracker: &Arc<UploadTracker>,
) -> Result<UploadResponse, FfiError> {
    if !(1..=MAX_ACCEPTED_PART_SIZE).contains(&session.part_size) {
        return Err(FfiError::Integrity {
            message: "server returned an unsupported upload part size".into(),
        });
    }

    let total = tracker.total;
    let part_size = session.part_size;
    let part_count = total.div_ceil(part_size);
    let worker_count = UPLOAD_CONCURRENCY.min(part_count as usize).max(1);

    // Bounded channel strictly caps in-flight memory to `worker_count * part_size`.
    let (tx, rx) = mpsc::channel::<(u64, Bytes)>(worker_count);
    let shared_rx = Arc::new(Mutex::new(rx));
    let aborted = Arc::new(AtomicBool::new(false));

    // Decouple sequential disk reading from full-file SHA-256 hashing so all upload workers
    // receive parts at NVMe speed (~5 GB/s) while the full-file hash overlaps on its own thread.
    let (hash_tx, hash_rx) = std::sync::mpsc::sync_channel::<Bytes>(worker_count);
    let full_hash_handle = tokio::task::spawn_blocking(move || -> String {
        let mut full_hash = Sha256Hasher::new();
        while let Ok(buf) = hash_rx.recv() {
            full_hash.update(&buf);
        }
        full_hash.finish()
    });

    // Sequential disk reader producer (single sequential SSD pass).
    let reader_cancelled = tracker.cancelled.clone();
    let reader_aborted = aborted.clone();
    let reader_handle = tokio::task::spawn_blocking(move || -> Result<(), FfiError> {
        let mut file = std_file;
        let mut offset = 0_u64;
        for part_num in 1..=part_count {
            if reader_cancelled.load(Ordering::Relaxed) {
                return Err(FfiError::Cancelled);
            }
            if reader_aborted.load(Ordering::Relaxed) {
                return Ok(());
            }
            let len = (total - offset).min(part_size) as usize;
            let mut buf = vec![0_u8; len];
            file.read_exact(&mut buf)?;
            offset += len as u64;
            let bytes = Bytes::from(buf);
            if tx.blocking_send((part_num, bytes.clone())).is_err() {
                return Ok(());
            }
            if hash_tx.send(bytes).is_err() {
                return Ok(());
            }
        }
        Ok(())
    });

    let mut worker_handles = Vec::with_capacity(worker_count);
    for _ in 0..worker_count {
        let client = client.clone();
        let upload_id = session.upload_id.clone();
        let rx = shared_rx.clone();
        let tracker = tracker.clone();
        let aborted = aborted.clone();

        worker_handles.push(tokio::spawn(async move {
            loop {
                if tracker.cancelled.load(Ordering::Relaxed) {
                    return Err(FfiError::Cancelled);
                }
                if aborted.load(Ordering::Relaxed) {
                    return Ok(());
                }
                let next_part = {
                    let mut guard = rx.lock().await;
                    guard.recv().await
                };
                let Some((part_num, bytes)) = next_part else {
                    return Ok(());
                };
                // Compute per-part SHA-256 on the blocking pool in parallel across cores.
                let hash_bytes = bytes.clone();
                let part_digest =
                    tokio::task::spawn_blocking(move || sha256_hex(&hash_bytes))
                        .await
                        .map_err(|e| FfiError::Io {
                            message: e.to_string(),
                        })?;

                let upload_res = retry(|| {
                    let client = client.clone();
                    let upload_id = upload_id.clone();
                    let bytes = bytes.clone();
                    let digest = part_digest.clone();
                    let tracker = tracker.clone();
                    async move {
                        if tracker.cancelled.load(Ordering::Relaxed) {
                            return Err(ClientError::InvalidBaseUrl);
                        }
                        let (body, attempt_sent) = tracker.build_body(bytes, digest);
                        let res = client.put_part(&upload_id, part_num, body).await;
                        if res.is_err() {
                            tracker.rollback_attempt(&attempt_sent);
                        }
                        res
                    }
                })
                .await;

                if let Err(err) = tracker.map_result(upload_res) {
                    aborted.store(true, Ordering::Relaxed);
                    return Err(err);
                }
            }
        }));
    }

    let mut first_err: Option<FfiError> = None;
    for handle in worker_handles {
        match handle.await {
            Ok(Ok(())) => {}
            Ok(Err(err)) => {
                aborted.store(true, Ordering::Relaxed);
                if first_err.is_none() {
                    first_err = Some(err);
                }
            }
            Err(join_err) => {
                aborted.store(true, Ordering::Relaxed);
                if first_err.is_none() {
                    first_err = Some(FfiError::Io {
                        message: join_err.to_string(),
                    });
                }
            }
        }
    }
    // Drop receiver before joining reader so reader cannot block on a full channel.
    drop(shared_rx);

    match reader_handle.await {
        Ok(Ok(())) => {}
        Ok(Err(err)) => return Err(first_err.unwrap_or(err)),
        Err(join_err) => {
            return Err(first_err.unwrap_or(FfiError::Io {
                message: join_err.to_string(),
            }));
        }
    }
    let full_sha256 = match full_hash_handle.await {
        Ok(hash) => hash,
        Err(join_err) => {
            return Err(first_err.unwrap_or(FfiError::Io {
                message: join_err.to_string(),
            }));
        }
    };
    if let Some(err) = first_err {
        return Err(err);
    }

    tracker.report_exact(total)?;
    Ok(client
        .complete_upload(&session.upload_id, &full_sha256, if_match)
        .await?)
}
