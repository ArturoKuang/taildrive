use std::{
    io,
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
};

use bytes::Bytes;
use futures_util::stream;
use taildrive_core::{
    client::{TailDriveClient, UploadBody, WriteCondition, retry},
    hash::{Sha256Hasher, sha256_hex},
    models::{InitUploadRequest, InitUploadResponse, UploadResponse},
};
use tokio::sync::{Mutex, OwnedSemaphorePermit, Semaphore, mpsc};

use crate::{
    FfiError, UploadResult,
    commit::Uploaded,
    control::StopSignal,
    leftovers::{Leftovers, Session},
    source::UploadSource,
};

/// Files at or below 4 MiB upload in a single `PUT /v1/files` (1 RTT, zero session overhead).
const SINGLE_UPLOAD_LIMIT: u64 = 4 * 1024 * 1024;
/// Maximum server-assigned part size accepted from `/v1/uploads`.
const MAX_ACCEPTED_PART_SIZE: u64 = 32 * 1024 * 1024;
/// Streaming chunk size when reporting upload progress (256 KiB amortizes poll/syscall overhead).
const PROGRESS_CHUNK: usize = 256 * 1024;
/// Concurrent TCP upload workers for multipart uploads (saturates Wi-Fi, Tailscale, LAN, and NVMe).
const UPLOAD_CONCURRENCY: usize = 8;

/// Return false to cancel. Also called with unchanged values while no bytes move, so that a
/// stalled transfer can be cancelled. During upload, bytes represent body data sent;
/// completion still depends on the server verifying and committing the file.
///
/// An upload that is cancelled when the server may already be saving the file takes up to a few
/// seconds to find out. If the file was saved, the upload succeeds, and the result must be
/// recorded like any other. `Cancelled` means that it was not saved, with one exception: the
/// server could not be asked in that time. So after a cancelled upload, read the remote file
/// again before the next sync decision. If its SHA-256 is that of the content being uploaded,
/// this upload saved it, and it is not a change made elsewhere.
///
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
    stop: Arc<StopSignal>,
}

impl UploadTracker {
    fn new(observer: Option<Arc<dyn TransferObserver>>, total: u64) -> Self {
        Self {
            observer,
            total,
            sent: Arc::new(AtomicU64::new(0)),
            stop: Arc::new(StopSignal::default()),
        }
    }

    fn report_exact(&self, bytes: u64) -> Result<(), FfiError> {
        if self.stop.is_cancelled() {
            return Err(FfiError::Cancelled);
        }
        if let Err(err) = report(self.observer.as_deref(), bytes.min(self.total), self.total) {
            self.stop.cancel();
            return Err(err);
        }
        Ok(())
    }

    /// `commits` tells that the server saves the file once it has this body.
    fn build_body(
        &self,
        bytes: Bytes,
        digest: String,
        commits: bool,
    ) -> (UploadBody, Arc<AtomicU64>) {
        let attempt_sent = Arc::new(AtomicU64::new(0));
        let observer = self.observer.clone();
        let size = bytes.len() as u64;
        let sent_global = self.sent.clone();
        let attempt_counter = attempt_sent.clone();
        let stop = self.stop.clone();
        let total = self.total;
        let chunks = stream::unfold(bytes, move |mut remaining| {
            let next = if remaining.is_empty() {
                None
            } else if stop.is_cancelled() {
                Some((
                    Err(io::Error::from(io::ErrorKind::Interrupted)),
                    Bytes::new(),
                ))
            } else {
                let chunk = remaining.split_to(remaining.len().min(PROGRESS_CHUNK));
                let len = chunk.len() as u64;
                attempt_counter.fetch_add(len, Ordering::Relaxed);
                let done = sent_global.fetch_add(len, Ordering::Relaxed) + len;
                let mut go_on = report(observer.as_deref(), done.min(total), total)
                    .inspect_err(|_| stop.cancel());
                if commits && remaining.is_empty() {
                    go_on = go_on.and_then(|()| stop.begin_commit());
                }
                if go_on.is_ok() {
                    Some((Ok(chunk), remaining))
                } else {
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
}

pub(crate) async fn upload(
    client: &TailDriveClient,
    remote: &str,
    local: &Path,
    condition: WriteCondition<'_>,
    observer: Option<Arc<dyn TransferObserver>>,
    permits: &Arc<Semaphore>,
    leftovers: &Arc<Leftovers>,
) -> Result<UploadResult, FfiError> {
    let path_buf = local.to_path_buf();
    let source = tokio::task::spawn_blocking(move || UploadSource::open(&path_buf))
        .await
        .map_err(|e| FfiError::Io {
            message: e.to_string(),
        })??;
    let size = source.len();

    let tracker = Arc::new(UploadTracker::new(observer, size));
    let mime = mime_guess::from_path(remote).first_raw();
    tracker.report_exact(0)?;

    let sent = || (tracker.sent.load(Ordering::Relaxed).min(size), size);
    let sending = async {
        let clearing = async { Ok(leftovers.clear(client, remote).await?) };
        tracker.stop.guard(clearing).await?;
        if size <= SINGLE_UPLOAD_LIMIT {
            send_whole(client, remote, source, condition, mime, &tracker, permits).await
        } else {
            let session = InitUploadRequest {
                path: remote.to_owned(),
                size_bytes: size,
                mime: mime.map(str::to_owned),
                part_size: Some(preferred_part_size(size)),
            };
            send_parts(client, &session, source, condition, &tracker, permits, leftovers).await
        }
    };
    let response = tracker
        .stop
        .watch(tracker.observer.as_deref(), sent, sending)
        .await?;
    let _ = tracker.report_exact(size);
    Ok(UploadResult {
        item: response.item,
        quota: response.quota,
    })
}

/// Uploads a small file in one request.
async fn send_whole(
    client: &TailDriveClient,
    remote: &str,
    mut source: UploadSource,
    condition: WriteCondition<'_>,
    mime: Option<&str>,
    tracker: &UploadTracker,
    permits: &Arc<Semaphore>,
) -> Result<UploadResponse, FfiError> {
    let _permit = tracker.stop.acquire(permits).await?;
    let size = tracker.total;
    let stop = tracker.stop.clone();
    let (bytes, digest) = tokio::task::spawn_blocking(move || -> Result<(Bytes, String), FfiError> {
        let bytes = source.read(size as usize)?;
        let digest = sha256_hex(&bytes);
        source.confirm(&digest, &stop)?;
        Ok((bytes, digest))
    })
    .await
    .map_err(|e| FfiError::Io {
        message: e.to_string(),
    })??;
    tracker.report_exact(0)?;
    if bytes.is_empty() {
        tracker.stop.begin_commit()?;
    }
    let (body, _) = tracker.build_body(bytes, digest.clone(), true);
    let put = client.put_file(remote, body, mime, condition);
    let uploaded = Uploaded {
        client,
        remote,
        sha256: &digest,
    };
    uploaded.settle(&tracker.stop, put).await
}

/// Uploads a file in parts and then has the server save it.
async fn send_parts(
    client: &TailDriveClient,
    request: &InitUploadRequest,
    source: UploadSource,
    condition: WriteCondition<'_>,
    tracker: &Arc<UploadTracker>,
    permits: &Arc<Semaphore>,
    leftovers: &Arc<Leftovers>,
) -> Result<UploadResponse, FfiError> {
    let session = client.init_upload(request).await?;
    let mut sha256 = String::new();
    let sending = async {
        sha256 = upload_parts_parallel(client, &session, source, tracker, permits).await?;
        tracker.report_exact(tracker.total)?;
        tracker.stop.begin_commit()?;
        let complete = client.complete_upload(&session.upload_id, &sha256, condition);
        let committed = tracker.stop.guard(async { Ok(complete.await?) }).await?;
        committed.ok_or(FfiError::Cancelled)
    };
    let result = sending.await;
    if result.is_ok() {
        return result;
    }
    // The server cannot save the file once it has dropped the session, and it removes the session
    // when it saves the file, so its answer settles whether this attempt still can. Then the
    // stored content tells whether this attempt, or an earlier one that this one repeats, was
    // saved. Anything else at the path is another version and stays a conflict.
    let remote = request.path.as_str();
    let left = leftovers.discard(client, remote, &session.upload_id).await;
    if left != Session::Unknown && tracker.stop.may_have_committed() {
        let uploaded = Uploaded {
            client,
            remote,
            sha256: &sha256,
        };
        if let Some(response) = uploaded.look_up().await {
            return Ok(response);
        }
    }
    result
}

/// Pipelined parallel multipart uploader:
/// - A permit-gated sequential reader reads the file ONCE, strictly bounding aggregate in-flight
///   buffers across all concurrent file uploads via `permits`, while feeding a background full-file
///   SHA-256 hasher.
/// - Up to `UPLOAD_CONCURRENCY` (8) concurrent workers compute per-part SHA-256 in parallel and
///   upload parts over independent HTTP/1.1 TCP connections with automatic per-part retry.
///
/// Returns the SHA-256 of the whole file.
async fn upload_parts_parallel(
    client: &TailDriveClient,
    session: &InitUploadResponse,
    mut source: UploadSource,
    tracker: &Arc<UploadTracker>,
    permits: &Arc<Semaphore>,
) -> Result<String, FfiError> {
    if !(1..=MAX_ACCEPTED_PART_SIZE).contains(&session.part_size) {
        return Err(FfiError::Integrity {
            message: "server returned an unsupported upload part size".into(),
        });
    }

    let total = tracker.total;
    let part_size = session.part_size;
    let part_count = total.div_ceil(part_size);
    let worker_count = UPLOAD_CONCURRENCY.min(part_count as usize).max(1);

    // Tight bounded channel ensures readers never hoard permits/buffers ahead of active workers.
    let (tx, rx) = mpsc::channel::<(u64, Bytes, OwnedSemaphorePermit)>(2);
    let (permit_tx, mut permit_rx) = mpsc::channel::<(u64, OwnedSemaphorePermit)>(1);
    let shared_rx = Arc::new(Mutex::new(rx));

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

    // Async permit feeder acquires one global upload permit per part before the reader allocates
    // its buffer, capping memory across simultaneous multi-file uploads without starving any file.
    let feeder_permits = permits.clone();
    let feeder_stop = tracker.stop.clone();
    let feeder_handle = tokio::spawn(async move {
        for part_num in 1..=part_count {
            let Some(permit) = feeder_stop.acquire(&feeder_permits).await? else {
                return Ok(());
            };
            if permit_tx.send((part_num, permit)).await.is_err() {
                return Ok(());
            }
        }
        Ok::<(), FfiError>(())
    });

    // Sequential disk reader producer (single sequential SSD pass).
    let reader_stop = tracker.stop.clone();
    let reader_handle = tokio::task::spawn_blocking(move || -> Result<UploadSource, FfiError> {
        let mut offset = 0_u64;
        while let Some((part_num, permit)) = permit_rx.blocking_recv() {
            if reader_stop.should_stop()? {
                return Ok(source);
            }
            let len = (total - offset).min(part_size) as usize;
            let bytes = source.read(len).inspect_err(|_| reader_stop.abort())?;
            offset += len as u64;
            if tx.blocking_send((part_num, bytes.clone(), permit)).is_err() {
                return Ok(source);
            }
            if hash_tx.send(bytes).is_err() {
                return Ok(source);
            }
        }
        Ok(source)
    });

    let mut worker_handles = Vec::with_capacity(worker_count);
    for _ in 0..worker_count {
        let client = client.clone();
        let upload_id = session.upload_id.clone();
        let rx = shared_rx.clone();
        let tracker = tracker.clone();

        worker_handles.push(tokio::spawn(async move {
            loop {
                if tracker.stop.should_stop()? {
                    return Ok(());
                }
                let next_part = {
                    let mut guard = rx.lock().await;
                    guard.recv().await
                };
                let Some((part_num, bytes, _permit)) = next_part else {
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

                let sending = retry(|| {
                    let client = client.clone();
                    let upload_id = upload_id.clone();
                    let bytes = bytes.clone();
                    let digest = part_digest.clone();
                    let tracker = tracker.clone();
                    async move {
                        let (body, attempt_sent) = tracker.build_body(bytes, digest, false);
                        let res = client.put_part(&upload_id, part_num, body).await;
                        if res.is_err() {
                            tracker.rollback_attempt(&attempt_sent);
                        }
                        res
                    }
                });
                let upload_res = tracker.stop.guard(async { Ok(sending.await?) }).await;
                upload_res.inspect_err(|_| tracker.stop.abort())?;
            }
        }));
    }

    let mut first_err: Option<FfiError> = None;
    for handle in worker_handles {
        match handle.await {
            Ok(Ok(())) => {}
            Ok(Err(err)) => {
                tracker.stop.abort();
                if first_err.is_none() {
                    first_err = Some(err);
                }
            }
            Err(join_err) => {
                tracker.stop.abort();
                if first_err.is_none() {
                    first_err = Some(FfiError::Io {
                        message: join_err.to_string(),
                    });
                }
            }
        }
    }
    // Drop receiver before joining feeder/reader so neither can block on a full channel.
    drop(shared_rx);

    match feeder_handle.await {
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
    let mut source = match reader_handle.await {
        Ok(Ok(source)) => source,
        Ok(Err(err)) => return Err(first_err.unwrap_or(err)),
        Err(join_err) => {
            return Err(first_err.unwrap_or(FfiError::Io {
                message: join_err.to_string(),
            }));
        }
    };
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
    let stop = tracker.stop.clone();
    tokio::task::spawn_blocking(move || {
        source.confirm(&full_sha256, &stop)?;
        Ok(full_sha256)
    })
    .await
    .map_err(|e| FfiError::Io {
        message: e.to_string(),
    })?
}
