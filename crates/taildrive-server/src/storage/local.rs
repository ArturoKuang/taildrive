use std::{
    collections::{BTreeMap, HashMap},
    io,
    ops::Range,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

use async_trait::async_trait;
use bytes::Bytes;
use futures_util::stream;
use tokio::{fs, sync::mpsc, task::spawn_blocking};

use super::{ByteStream, StorageBackend, StorageError};

/// Ranges at or below 4 MiB are read in a single `pread` syscall directly into a zero-copy `Bytes`.
/// Covers StreamEngine 1 MiB blocks AND 2-4 MiB parallel download stripes in one syscall.
const SINGLE_SHOT_MAX: usize = 4 * 1024 * 1024;
/// First chunk of a large uncached stream is small to minimize TTFB and fill TCP IW immediately.
const INITIAL_STREAM_CHUNK: usize = 64 * 1024;
/// Steady-state read size amortizes syscalls by 512x vs 4 KiB default buffers.
const MAX_STREAM_CHUNK: usize = 2 * 1024 * 1024;
/// Bounded read-ahead pipeline depth (at most 16 MiB in flight per uncached large stream).
const PIPELINE_DEPTH: usize = 8;
/// Maximum open read-only file descriptors cached for lock-free `pread` across Range requests.
const MAX_CACHED_FDS: usize = 128;

struct CachedFile {
    file: Arc<std::fs::File>,
    len: u64,
    seq: u64,
}

struct FdCache {
    seq: u64,
    entries: HashMap<String, CachedFile>,
    order: BTreeMap<(u64, String), ()>,
}

impl FdCache {
    fn new() -> Self {
        Self {
            seq: 0,
            entries: HashMap::new(),
            order: BTreeMap::new(),
        }
    }

    fn get(&mut self, key: &str) -> Option<(Arc<std::fs::File>, u64)> {
        let entry = self.entries.get_mut(key)?;
        self.order.remove(&(entry.seq, key.to_owned()));
        self.seq = self.seq.wrapping_add(1);
        entry.seq = self.seq;
        self.order.insert((entry.seq, key.to_owned()), ());
        Some((entry.file.clone(), entry.len))
    }

    fn insert(&mut self, key: String, file: Arc<std::fs::File>, len: u64) {
        if let Some(old) = self.entries.remove(&key) {
            self.order.remove(&(old.seq, key.clone()));
        }
        self.seq = self.seq.wrapping_add(1);
        let seq = self.seq;
        self.entries
            .insert(key.clone(), CachedFile { file, len, seq });
        self.order.insert((seq, key), ());
        while self.entries.len() > MAX_CACHED_FDS {
            let Some((_, oldest)) = self.order.keys().next().cloned() else {
                break;
            };
            if let Some(old) = self.entries.remove(&oldest) {
                self.order.remove(&(old.seq, oldest));
            }
        }
    }

    fn remove(&mut self, key: &str) {
        if let Some(old) = self.entries.remove(key) {
            self.order.remove(&(old.seq, key.to_owned()));
        }
    }
}

#[derive(Clone)]
pub struct LocalFsStorage {
    root: PathBuf,
    fds: Arc<Mutex<FdCache>>,
    created_buckets: Arc<[AtomicBool; 256]>,
}

impl LocalFsStorage {
    pub async fn new(root: impl Into<PathBuf>) -> io::Result<Self> {
        let root = std::path::absolute(root.into())?;
        let base = root.clone();
        spawn_blocking(move || {
            let existing = base
                .ancestors()
                .find(|p| p.is_dir())
                .ok_or_else(|| io::Error::other("no parent for storage root"))?;
            std::fs::create_dir_all(base.join("blobs"))?;
            std::fs::create_dir_all(base.join("tmp"))?;
            sync_directories(&base, existing)
        })
        .await??;
        Ok(Self {
            root,
            fds: Arc::new(Mutex::new(FdCache::new())),
            created_buckets: Arc::new(std::array::from_fn(|_| AtomicBool::new(false))),
        })
    }

    fn blob(&self, key: &str) -> PathBuf {
        self.root.join("blobs").join(key)
    }

    fn hex_bucket_index(key: &str) -> Option<usize> {
        let bytes = key.as_bytes();
        if bytes.len() >= 3 && bytes[2] == b'/' {
            u8::from_str_radix(&key[..2], 16).ok().map(usize::from)
        } else {
            None
        }
    }

    async fn open_cached(&self, key: &str) -> Result<(Arc<std::fs::File>, u64), StorageError> {
        if let Ok(mut guard) = self.fds.lock()
            && let Some(hit) = guard.get(key)
        {
            return Ok(hit);
        }
        let path = self.blob(key);
        let (file, len) = spawn_blocking(move || -> Result<(std::fs::File, u64), StorageError> {
            let file = std::fs::File::open(&path)?;
            let meta = file.metadata()?;
            if !meta.is_file() {
                return Err(StorageError::NotFound);
            }
            Ok((file, meta.len()))
        })
        .await??;
        let file = Arc::new(file);
        if let Ok(mut guard) = self.fds.lock() {
            guard.insert(key.to_owned(), file.clone(), len);
        }
        Ok((file, len))
    }
}

// A new directory also needs its name persisted in its parent. Include
// directories created concurrently by another publication whose sync may fail.
fn sync_directories(start: &Path, through: &Path) -> io::Result<()> {
    for dir in start.ancestors() {
        std::fs::File::open(dir)?.sync_all()?;
        if dir == through {
            return Ok(());
        }
    }
    Err(io::Error::other("missing storage ancestor"))
}

#[async_trait]
impl StorageBackend for LocalFsStorage {
    fn driver_name(&self) -> &'static str {
        "local-fs"
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        let dest = self.blob(key);
        let staged = staged.to_path_buf();
        let blobs = self.root.join("blobs");
        let bucket = Self::hex_bucket_index(key);
        let buckets = self.created_buckets.clone();
        spawn_blocking(move || -> io::Result<()> {
            let parent = dest
                .parent()
                .ok_or_else(|| io::Error::other("missing blob parent"))?;
            let cached = bucket.is_some_and(|i| buckets[i].load(Ordering::Acquire));
            // All callers, including resumable parts and recovered Reader uploads.
            std::fs::File::open(&staged)?.sync_all()?;
            if !cached {
                std::fs::create_dir_all(parent)?;
            }
            // Keep publication atomic. A different volume must fail before commit.
            match std::fs::rename(&staged, &dest) {
                Err(err) if cached && err.kind() == io::ErrorKind::NotFound => {
                    std::fs::create_dir_all(parent)?;
                    std::fs::rename(&staged, &dest)?;
                    sync_directories(parent, &blobs)?;
                }
                result => {
                    result?;
                    sync_directories(parent, if cached { parent } else { &blobs })?;
                }
            }
            if let Some(idx) = bucket {
                buckets[idx].store(true, Ordering::Release);
            }
            Ok(())
        })
        .await??;
        Ok(())
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        let (file, file_len) = self.open_cached(key).await?;
        if file_len < range.end {
            return Err(StorageError::NotFound);
        }
        let remaining = range.end.saturating_sub(range.start);
        if remaining == 0 {
            return Ok(Box::pin(stream::empty()));
        }

        // Single-shot zero-overhead path for <= 1 MiB (covers all StreamEngine blocks and probes).
        if remaining <= SINGLE_SHOT_MAX as u64 {
            let len = remaining as usize;
            let offset = range.start;
            let bytes = spawn_blocking(move || read_exact_at(&file, offset, len)).await??;
            return Ok(Box::pin(stream::once(std::future::ready(Ok(bytes)))));
        }

        // Adaptive pipelined read-ahead streamer for large direct reads (> 1 MiB):
        // ramps 64 KiB -> 256 KiB -> 512 KiB -> 1 MiB while overlapping disk & TCP I/O.
        let (tx, rx) = mpsc::channel::<Result<Bytes, StorageError>>(PIPELINE_DEPTH);
        let start = range.start;
        let end = range.end;
        spawn_blocking(move || {
            let mut offset = start;
            let mut chunk_size = INITIAL_STREAM_CHUNK;
            while offset < end {
                let want = ((end - offset) as usize).min(chunk_size);
                match read_exact_at(&file, offset, want) {
                    Ok(bytes) => {
                        offset = offset.saturating_add(bytes.len() as u64);
                        if tx.blocking_send(Ok(bytes)).is_err() {
                            return;
                        }
                        chunk_size = (chunk_size.saturating_mul(4)).min(MAX_STREAM_CHUNK);
                    }
                    Err(err) => {
                        let _ = tx.blocking_send(Err(err));
                        return;
                    }
                }
            }
        });

        Ok(Box::pin(stream::unfold(rx, |mut rx| async move {
            rx.recv().await.map(|item| (item, rx))
        })))
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        if let Ok(mut guard) = self.fds.lock() {
            guard.remove(key);
        }
        let path = self.blob(key);
        // Persist the unlink before SQLite forgets its garbage entry. Retry a
        // failed directory sync even if the unlink itself already succeeded.
        match fs::remove_file(&path).await {
            Ok(()) => {}
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(error.into()),
        }
        if let Some(parent) = path.parent() {
            match fs::File::open(parent).await {
                Ok(dir) => dir.sync_all().await?,
                Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                Err(error) => return Err(error.into()),
            }
        }
        Ok(())
    }

    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        free_on_disk(self.root.clone()).await.map(Some)
    }

    fn local_blob_path(&self, key: &str) -> Option<PathBuf> {
        Some(self.blob(key))
    }
}

#[cfg(unix)]
fn read_exact_at(file: &std::fs::File, mut offset: u64, len: usize) -> Result<Bytes, StorageError> {
    use std::os::unix::fs::FileExt;

    let mut buf = vec![0_u8; len];
    let mut filled = 0usize;
    while filled < len {
        let n = file.read_at(&mut buf[filled..], offset)?;
        if n == 0 {
            return Err(StorageError::NotFound);
        }
        filled += n;
        offset += n as u64;
    }
    Ok(Bytes::from(buf))
}

#[cfg(not(unix))]
fn read_exact_at(file: &std::fs::File, offset: u64, len: usize) -> Result<Bytes, StorageError> {
    use std::io::{Read, Seek};

    let mut cloned = file.try_clone()?;
    cloned.seek(io::SeekFrom::Start(offset))?;
    let mut buf = vec![0_u8; len];
    cloned.read_exact(&mut buf)?;
    Ok(Bytes::from(buf))
}

pub(crate) async fn free_on_disk(root: PathBuf) -> Result<u64, StorageError> {
    spawn_blocking(move || {
        // nix wraps libc::statvfs and releases the call from the async executor.
        let stat = nix::sys::statvfs::statvfs(&root).map_err(io::Error::from)?;
        let blocks = u64::try_from(u128::from(stat.blocks_available())).unwrap_or(u64::MAX);
        let block_size = u64::try_from(u128::from(stat.fragment_size())).unwrap_or(u64::MAX);
        Ok(blocks.saturating_mul(block_size))
    })
    .await?
}
