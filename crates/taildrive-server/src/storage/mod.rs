mod local;
mod s3;

use std::{
    fs::TryLockError,
    io::{self, IoSlice, Read, Write},
    ops::Range,
    path::{Path, PathBuf},
    pin::Pin,
    sync::atomic::{AtomicU64, Ordering},
    time::{Duration, Instant},
};

use async_trait::async_trait;
use bytes::Bytes;
use futures_util::{Stream, StreamExt};
use taildrive_core::hash::Sha256Hasher;
use tempfile::TempPath;
use tokio::sync::mpsc;
use tokio_util::task::TaskTracker;

pub use local::LocalFsStorage;
pub(crate) use local::free_on_disk;
pub use s3::{S3Config, S3Storage};

/// Maximum bytes coalesced into a single `writev(2)` batch in the staging writer.
const STAGE_COALESCE_MAX_BYTES: usize = 1024 * 1024;
/// Maximum `IoSlice` segments per `writev(2)` call (POSIX guarantees `IOV_MAX >= 16`).
const STAGE_COALESCE_MAX_SLICES: usize = 16;
/// Channel depth between async network+hash loop and dedicated blocking staging writer.
const STAGE_CHANNEL_DEPTH: usize = 32;
/// Buffer size for local-FS multipart assembly (2 MiB minimizes syscalls while staying L2/L3 friendly).
const ASSEMBLE_BUF_BYTES: usize = 2 * 1024 * 1024;
/// Threshold above which local-FS assembly pipelines read+hash and disk write across two threads.
const ASSEMBLE_PIPELINE_THRESHOLD: u64 = 8 * 1024 * 1024;

pub type ByteStream = Pin<Box<dyn Stream<Item = Result<Bytes, StorageError>> + Send>>;

#[derive(Debug, thiserror::Error)]
pub enum StorageError {
    #[error("blob is missing")]
    NotFound,
    #[error("upload body interrupted")]
    BodyInterrupted,
    #[error("blob does not match X-Content-SHA256 / expected size")]
    Mismatch {
        expected_size: u64,
        actual_size: u64,
        expected_sha256: String,
        actual_sha256: String,
    },
    #[error(transparent)]
    Io(io::Error),
    #[error(transparent)]
    Remote(opendal::Error),
    #[error(transparent)]
    Task(#[from] tokio::task::JoinError),
}

impl From<io::Error> for StorageError {
    fn from(error: io::Error) -> Self {
        match error.kind() {
            io::ErrorKind::NotFound => Self::NotFound,
            _ => Self::Io(error),
        }
    }
}

impl From<opendal::Error> for StorageError {
    fn from(error: opendal::Error) -> Self {
        match error.kind() {
            opendal::ErrorKind::NotFound => Self::NotFound,
            _ => Self::Remote(error),
        }
    }
}

#[async_trait]
pub trait StorageBackend: Send + Sync + 'static {
    fn driver_name(&self) -> &'static str;
    /// Publish a verified staging file under a new server-generated key.
    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError>;
    /// Open or verify the blob before returning a stream. The range is half-open.
    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError>;
    /// Idempotently remove a blob.
    async fn delete(&self, key: &str) -> Result<(), StorageError>;
    /// Bytes available to this process, if reported by the backing store.
    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError>;
    /// Direct local filesystem path for an immutable blob, if backed by local disk.
    /// Enables zero-async-overhead multipart assembly in `complete()`.
    fn local_blob_path(&self, _key: &str) -> Option<PathBuf> {
        None
    }
}

pub(crate) struct Spool {
    _lock: std::fs::File,
    dir: PathBuf,
    tasks: TaskTracker,
}

pub(crate) struct StagedFile {
    path: Option<TempPath>,
    tasks: TaskTracker,
}

impl Spool {
    /// A previous server may still be finishing its responses, so this waits up to `lock_wait` for
    /// it to exit.
    pub(crate) async fn open(
        data_dir: PathBuf,
        tasks: TaskTracker,
        lock_wait: Duration,
    ) -> io::Result<Self> {
        tokio::task::spawn_blocking(move || {
            let dir = data_dir.join("tmp");
            std::fs::create_dir_all(&dir)?;
            // An overlapping startup must never remove another server's active writes.
            let lock = std::fs::File::options()
                .read(true)
                .write(true)
                .create(true)
                .truncate(false)
                .open(data_dir.join("spool.lock"))?;
            let deadline = Instant::now() + lock_wait;
            while let Err(error) = lock.try_lock() {
                match error {
                    TryLockError::WouldBlock if Instant::now() < deadline => {
                        std::thread::sleep(Duration::from_millis(50));
                    }
                    TryLockError::WouldBlock => {
                        return Err(io::Error::new(
                            io::ErrorKind::WouldBlock,
                            "another TailDrive server is using this data directory",
                        ));
                    }
                    TryLockError::Error(error) => return Err(error),
                }
            }
            for entry in std::fs::read_dir(&dir)? {
                let entry = entry?;
                // NamedTempFile's default names. Committed parts live in blob
                // storage and Reader has a separate resumable upload directory.
                let name = entry.file_name();
                let name = name.to_str().unwrap_or_default();
                if let Some(suffix) = name.strip_prefix(".tmp")
                    && suffix.len() == 6
                    && suffix.bytes().all(|b| b.is_ascii_alphanumeric())
                    && entry.file_type()?.is_file()
                    && let Err(error) = std::fs::remove_file(entry.path())
                {
                    // It only costs disk space. Refusing to start would cost the whole drive.
                    tracing::warn!(name, %error, "could not remove an abandoned upload");
                }
            }
            Ok(Self { dir, tasks, _lock: lock })
        })
        .await?
    }

    pub(crate) async fn stage(
        &self,
        mut stream: ByteStream,
        size: u64,
        sha256: &str,
        disk_remaining: &AtomicU64,
        durable: bool,
    ) -> Result<StagedFile, StorageError> {
        let dir = self.dir.clone();
        let tasks = self.tasks.clone();
        let (file, mut staged) = self
            .tasks
            .spawn_blocking(move || {
                let (file, path) = tempfile::NamedTempFile::new_in(dir)?.into_parts();
                Ok::<_, io::Error>((
                    file,
                    StagedFile {
                        path: Some(path),
                        tasks,
                    },
                ))
            })
            .await??;
        let result = write_verified(file, &mut stream, size, sha256, disk_remaining, durable).await;
        if let Err(error) = result {
            staged.remove().await;
            return Err(error);
        }
        Ok(staged)
    }

    /// Assemble uploaded parts into a single verified staging file.
    /// Uses direct pipelined local-FS copy+hash when backed by local disk, and 8-way
    /// parallel ordered prefetch when backed by remote/S3 object storage.
    pub(crate) async fn assemble_parts(
        &self,
        storage: &std::sync::Arc<dyn StorageBackend>,
        parts: Vec<(String, u64)>,
        expected_size: u64,
        expected_sha256: &str,
        disk_remaining: &std::sync::Arc<AtomicU64>,
    ) -> Result<StagedFile, StorageError> {
        let local_parts: Option<Vec<(PathBuf, u64)>> = parts
            .iter()
            .map(|(key, size)| Some((storage.local_blob_path(key)?, *size)))
            .collect();
        if let Some(local_parts) = local_parts {
            return self
                .assemble_local_files(local_parts, expected_size, expected_sha256, disk_remaining)
                .await;
        }
        use futures_util::{TryStreamExt, stream};
        let storage = storage.clone();
        let body = stream::iter(parts)
            .map(move |(key, size)| {
                let storage = storage.clone();
                async move { storage.open(&key, 0..size).await }
            })
            .buffered(8)
            .try_flatten();
        self.stage(Box::pin(body), expected_size, expected_sha256, disk_remaining, true)
            .await
    }

    /// Fast direct-to-disk assembly for LocalFs multipart completion: streams local part files
    /// into a staged temp file with 2 MiB buffers and overlapped SHA-256 + disk writes.
    async fn assemble_local_files(
        &self,
        parts: Vec<(PathBuf, u64)>,
        expected_size: u64,
        expected_sha256: &str,
        disk_remaining: &std::sync::Arc<AtomicU64>,
    ) -> Result<StagedFile, StorageError> {
        let dir = self.dir.clone();
        let tasks = self.tasks.clone();
        let expected_sha = expected_sha256.to_owned();
        let remaining = disk_remaining.clone();
        let (staged, result) = self
            .tasks
            .spawn_blocking(move || {
                let (file, path) = match tempfile::NamedTempFile::new_in(dir) {
                    Ok(tmp) => tmp.into_parts(),
                    Err(err) => return (None, Err(StorageError::from(err))),
                };
                let staged = StagedFile {
                    path: Some(path),
                    tasks,
                };
                let res = assemble_local_blocking(
                    file,
                    &parts,
                    expected_size,
                    &expected_sha,
                    &remaining,
                );
                (Some(staged), res)
            })
            .await?;
        match (staged, result) {
            (Some(staged), Ok(())) => Ok(staged),
            (Some(mut staged), Err(err)) => {
                staged.remove().await;
                Err(err)
            }
            (None, Err(err)) => Err(err),
            (None, Ok(())) => Err(StorageError::Io(io::Error::other("missing staged file"))),
        }
    }
}

impl StagedFile {
    pub(crate) fn path(&self) -> &Path {
        self.path.as_ref().expect("active staging file").as_ref()
    }

    pub(crate) async fn remove(&mut self) {
        if let Some(task) = self.queue_removal() {
            let _ = task.await;
        }
    }

    fn queue_removal(&mut self) -> Option<tokio::task::JoinHandle<()>> {
        self.path.take().map(|path| {
            self.tasks.spawn_blocking(move || {
                if let Err(error) = path.close()
                    && error.kind() != io::ErrorKind::NotFound
                {
                    tracing::warn!(%error, "could not remove staging file");
                }
            })
        })
    }
}

impl Drop for StagedFile {
    fn drop(&mut self) {
        self.queue_removal();
    }
}

enum WriteCmd {
    Chunk(Bytes),
    Finish { sync: bool },
}

async fn write_verified(
    file: std::fs::File,
    stream: &mut ByteStream,
    expected_size: u64,
    expected_sha256: &str,
    disk_remaining: &AtomicU64,
    durable: bool,
) -> Result<(), StorageError> {
    // Pipeline network reads + hardware SHA-256 on the async side with a single dedicated
    // blocking writer that coalesces queued chunks into large `writev(2)` syscalls.
    let (tx, mut rx) = mpsc::channel::<WriteCmd>(STAGE_CHANNEL_DEPTH);
    let (ack_tx, mut ack_rx) = mpsc::unbounded_channel::<u64>();
    let writer = tokio::task::spawn_blocking(move || -> io::Result<()> {
        let mut file = file;
        let mut batch: Vec<Bytes> = Vec::with_capacity(STAGE_COALESCE_MAX_SLICES);
        while let Some(cmd) = rx.blocking_recv() {
            match cmd {
                WriteCmd::Chunk(first) => {
                    let mut batch_bytes = first.len();
                    batch.push(first);
                    let mut finish_sync = None;
                    while batch.len() < STAGE_COALESCE_MAX_SLICES
                        && batch_bytes < STAGE_COALESCE_MAX_BYTES
                    {
                        match rx.try_recv() {
                            Ok(WriteCmd::Chunk(more)) => {
                                batch_bytes += more.len();
                                batch.push(more);
                            }
                            Ok(WriteCmd::Finish { sync }) => {
                                finish_sync = Some(sync);
                                break;
                            }
                            Err(_) => break,
                        }
                    }
                    write_all_vectored(&mut file, &batch)?;
                    batch.clear();
                    let _ = ack_tx.send(batch_bytes as u64);
                    if let Some(sync) = finish_sync {
                        if sync {
                            file.sync_data()?;
                        }
                        return Ok(());
                    }
                }
                WriteCmd::Finish { sync } => {
                    if sync {
                        file.sync_data()?;
                    }
                    return Ok(());
                }
            }
        }
        Ok(())
    });

    let mut size = 0_u64;
    let mut written = 0_u64;
    let mut hash = Sha256Hasher::new();
    let mut stream_err = None;
    let mut writer_closed = false;

    while let Some(chunk) = stream.next().await {
        while let Ok(delta) = ack_rx.try_recv() {
            written = written.saturating_add(delta);
            disk_remaining.store(expected_size.saturating_sub(written), Ordering::Relaxed);
        }
        let chunk = match chunk {
            Ok(chunk) => chunk,
            Err(err) => {
                stream_err = Some(err);
                break;
            }
        };
        if chunk.is_empty() {
            continue;
        }
        size = size.saturating_add(chunk.len() as u64);
        hash.update(&chunk);
        if size > expected_size {
            break;
        }
        if tx.send(WriteCmd::Chunk(chunk)).await.is_err() {
            writer_closed = true;
            break;
        }
    }

    if let Some(err) = stream_err {
        drop(tx);
        let _ = writer.await;
        return Err(err);
    }

    let actual_sha256 = hash.finish();
    if writer_closed {
        drop(tx);
        writer.await??;
        return Err(StorageError::Io(io::Error::other("staging writer closed")));
    }
    if size != expected_size || actual_sha256 != expected_sha256 {
        drop(tx);
        let _ = writer.await;
        return Err(StorageError::Mismatch {
            expected_size,
            actual_size: size,
            expected_sha256: expected_sha256.to_owned(),
            actual_sha256,
        });
    }

    let _ = tx.send(WriteCmd::Finish { sync: durable }).await;
    drop(tx);
    writer.await??;
    while let Ok(delta) = ack_rx.try_recv() {
        written = written.saturating_add(delta);
    }
    disk_remaining.store(expected_size.saturating_sub(written), Ordering::Relaxed);
    Ok(())
}

fn write_all_vectored(file: &mut std::fs::File, chunks: &[Bytes]) -> io::Result<()> {
    if chunks.len() == 1 {
        return file.write_all(&chunks[0]);
    }
    let mut idx = 0;
    let mut off = 0;
    let mut slices: [IoSlice<'_>; STAGE_COALESCE_MAX_SLICES] =
        [IoSlice::new(&[]); STAGE_COALESCE_MAX_SLICES];
    while idx < chunks.len() {
        let mut count = 0;
        for (slot, chunk) in slices.iter_mut().zip(&chunks[idx..]) {
            let start = if count == 0 { off } else { 0 };
            *slot = IoSlice::new(&chunk[start..]);
            count += 1;
        }
        let n = file.write_vectored(&slices[..count])?;
        if n == 0 {
            return Err(io::Error::new(
                io::ErrorKind::WriteZero,
                "staging vectored write returned 0 bytes",
            ));
        }
        let mut advance = n;
        while advance > 0 && idx < chunks.len() {
            let rem = chunks[idx].len() - off;
            if advance < rem {
                off += advance;
                advance = 0;
            } else {
                advance -= rem;
                idx += 1;
                off = 0;
            }
        }
    }
    Ok(())
}

fn assemble_local_blocking(
    mut out: std::fs::File,
    parts: &[(PathBuf, u64)],
    expected_size: u64,
    expected_sha256: &str,
    disk_remaining: &AtomicU64,
) -> Result<(), StorageError> {
    if expected_size >= ASSEMBLE_PIPELINE_THRESHOLD {
        return assemble_local_pipelined(out, parts, expected_size, expected_sha256, disk_remaining);
    }
    let mut buf = vec![0_u8; ASSEMBLE_BUF_BYTES.min((expected_size as usize).max(64 * 1024))];
    let mut hash = Sha256Hasher::new();
    let mut total = 0_u64;
    for (path, part_len) in parts {
        let mut file = std::fs::File::open(path)?;
        let mut read_part = 0_u64;
        while read_part < *part_len {
            let want = ((*part_len - read_part) as usize).min(buf.len());
            let n = file.read(&mut buf[..want])?;
            if n == 0 {
                return Err(StorageError::NotFound);
            }
            read_part += n as u64;
            total = total.saturating_add(n as u64);
            hash.update(&buf[..n]);
            if total > expected_size {
                break;
            }
            out.write_all(&buf[..n])?;
            disk_remaining.store(expected_size.saturating_sub(total), Ordering::Relaxed);
        }
    }
    let actual_sha256 = hash.finish();
    if total != expected_size || actual_sha256 != expected_sha256 {
        return Err(StorageError::Mismatch {
            expected_size,
            actual_size: total,
            expected_sha256: expected_sha256.to_owned(),
            actual_sha256,
        });
    }
    out.sync_data()?;
    Ok(())
}

/// Overlaps sequential page-cache reads + hardware SHA-256 with large 2 MiB APFS/NVMe writes
/// using a 4-buffer bounded pool (zero per-chunk heap allocation).
fn assemble_local_pipelined(
    mut out: std::fs::File,
    parts: &[(PathBuf, u64)],
    expected_size: u64,
    expected_sha256: &str,
    disk_remaining: &AtomicU64,
) -> Result<(), StorageError> {
    let (data_tx, data_rx) = std::sync::mpsc::sync_channel::<(Vec<u8>, usize)>(4);
    let (free_tx, free_rx) = std::sync::mpsc::sync_channel::<Vec<u8>>(4);
    for _ in 0..4 {
        let _ = free_tx.send(vec![0_u8; ASSEMBLE_BUF_BYTES]);
    }
    std::thread::scope(|scope| {
        let writer = scope.spawn(move || -> io::Result<std::fs::File> {
            let mut written = 0_u64;
            while let Ok((buf, len)) = data_rx.recv() {
                out.write_all(&buf[..len])?;
                written = written.saturating_add(len as u64);
                disk_remaining.store(expected_size.saturating_sub(written), Ordering::Relaxed);
                let _ = free_tx.send(buf);
            }
            Ok(out)
        });

        let mut hash = Sha256Hasher::new();
        let mut total = 0_u64;
        let read_res: Result<(), StorageError> = (|| {
            for (path, part_len) in parts {
                let mut file = std::fs::File::open(path)?;
                let mut read_part = 0_u64;
                while read_part < *part_len {
                    let mut buf = free_rx
                        .recv()
                        .map_err(|_| StorageError::Io(io::Error::other("assembly writer exited")))?;
                    let want = ((*part_len - read_part) as usize).min(buf.len());
                    let n = file.read(&mut buf[..want])?;
                    if n == 0 {
                        return Err(StorageError::NotFound);
                    }
                    read_part += n as u64;
                    total = total.saturating_add(n as u64);
                    hash.update(&buf[..n]);
                    if total > expected_size {
                        return Ok(());
                    }
                    if data_tx.send((buf, n)).is_err() {
                        return Err(StorageError::Io(io::Error::other("assembly writer closed")));
                    }
                }
            }
            Ok(())
        })();

        drop(data_tx);
        let write_res = writer
            .join()
            .map_err(|_| StorageError::Io(io::Error::other("assembly writer panicked")))?;
        read_res?;
        let out = write_res?;

        let actual_sha256 = hash.finish();
        if total != expected_size || actual_sha256 != expected_sha256 {
            return Err(StorageError::Mismatch {
                expected_size,
                actual_size: total,
                expected_sha256: expected_sha256.to_owned(),
                actual_sha256,
            });
        }
        out.sync_data()?;
        Ok(())
    })
}
