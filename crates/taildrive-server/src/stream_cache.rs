//! Scan-resistant 2-tier Segmented LRU (SLRU) block cache, singleflight progressive
//! block loader, bounded stream-access history, and bounded download metadata cache.

use std::{
    collections::{BTreeMap, HashMap},
    io,
    path::Path,
    sync::{Arc, Mutex},
};

use bytes::{Bytes, BytesMut};
use tokio::sync::Notify;

use crate::{db::Entry, storage::StorageError};

pub(crate) const BLOCK_SIZE: u64 = 1024 * 1024;
pub(crate) const DEFAULT_STREAM_CACHE_BYTES: usize = 64 * 1024 * 1024;
pub(crate) const INITIAL_AHEAD_BLOCKS: u64 = 2;
pub(crate) const MAX_AHEAD_BLOCKS: u64 = 8;
const MAX_TRACKED_STREAMS: usize = 256;
const MAX_META_ENTRIES: usize = 2048;

#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub(crate) struct BlockKey {
    pub(crate) key: Arc<str>,
    pub(crate) block: u64,
}

struct CacheEntry {
    bytes: Bytes,
    seq: u64,
}

pub(crate) struct Tier {
    entries: HashMap<BlockKey, CacheEntry>,
    order: BTreeMap<(u64, BlockKey), ()>,
    bytes: usize,
    limit: usize,
}

impl Tier {
    fn new(limit: usize) -> Self {
        Self {
            entries: HashMap::new(),
            order: BTreeMap::new(),
            bytes: 0,
            limit,
        }
    }

    pub(crate) fn contains(&self, key: &BlockKey) -> bool {
        self.entries.contains_key(key)
    }

    #[cfg(test)]
    pub(crate) fn bytes(&self) -> usize {
        self.bytes
    }

    fn get(&mut self, key: &BlockKey, seq: u64) -> Option<Bytes> {
        let entry = self.entries.get_mut(key)?;
        self.order.remove(&(entry.seq, key.clone()));
        entry.seq = seq;
        self.order.insert((seq, key.clone()), ());
        Some(entry.bytes.clone())
    }

    fn remove(&mut self, key: &BlockKey) -> Option<Bytes> {
        let entry = self.entries.remove(key)?;
        self.order.remove(&(entry.seq, key.clone()));
        self.bytes = self.bytes.saturating_sub(entry.bytes.len());
        Some(entry.bytes)
    }

    fn insert(&mut self, key: BlockKey, data: Bytes, seq: u64) -> Vec<(BlockKey, Bytes)> {
        if self.limit == 0 || data.len() > self.limit {
            return Vec::new();
        }
        let _ = self.remove(&key);
        self.bytes = self.bytes.saturating_add(data.len());
        self.entries
            .insert(key.clone(), CacheEntry { bytes: data, seq });
        self.order.insert((seq, key), ());
        let mut evicted = Vec::new();
        while self.bytes > self.limit {
            let Some((_, oldest_key)) = self.order.keys().next().cloned() else {
                break;
            };
            if let Some(bytes) = self.remove(&oldest_key) {
                evicted.push((oldest_key, bytes));
            }
        }
        evicted
    }

    fn invalidate_blob(&mut self, blob_key: &str) {
        let doomed: Vec<BlockKey> = self
            .entries
            .keys()
            .filter(|k| k.key.as_ref() == blob_key)
            .cloned()
            .collect();
        for key in doomed {
            let _ = self.remove(&key);
        }
    }
}

struct StreamHistory {
    last_block: u64,
    ahead: u64,
    seq: u64,
}

pub(crate) struct SlruState<T> {
    seq: u64,
    pub(crate) hot: Tier,
    pub(crate) window: Tier,
    pub(crate) inflight: HashMap<BlockKey, T>,
    history: HashMap<Arc<str>, StreamHistory>,
}

impl<T> SlruState<T> {
    pub(crate) fn new(max_bytes: usize) -> Self {
        let hot_limit = max_bytes / 2;
        let window_limit = max_bytes.saturating_sub(hot_limit);
        Self {
            seq: 0,
            hot: Tier::new(hot_limit),
            window: Tier::new(window_limit),
            inflight: HashMap::new(),
            history: HashMap::new(),
        }
    }

    fn next_seq(&mut self) -> u64 {
        self.seq = self.seq.wrapping_add(1);
        self.seq
    }

    pub(crate) fn get_cached(&mut self, key: &BlockKey) -> Option<Bytes> {
        let seq = self.next_seq();
        if let Some(bytes) = self.hot.get(key, seq) {
            return Some(bytes);
        }
        if let Some(bytes) = self.window.remove(key) {
            self.insert_hot(key.clone(), bytes.clone());
            return Some(bytes);
        }
        None
    }

    pub(crate) fn insert_hot(&mut self, key: BlockKey, bytes: Bytes) {
        let _ = self.window.remove(&key);
        let seq = self.next_seq();
        for (old_key, old_bytes) in self.hot.insert(key, bytes, seq) {
            let wseq = self.next_seq();
            let _ = self.window.insert(old_key, old_bytes, wseq);
        }
    }

    pub(crate) fn insert_window(&mut self, key: BlockKey, bytes: Bytes) {
        if self.hot.contains(&key) {
            return;
        }
        let seq = self.next_seq();
        let _ = self.window.insert(key, bytes, seq);
    }

    pub(crate) fn invalidate(&mut self, blob_key: &str) {
        self.hot.invalidate_blob(blob_key);
        self.window.invalidate_blob(blob_key);
        self.history.remove(blob_key);
        self.inflight.retain(|k, _| k.key.as_ref() != blob_key);
    }

    pub(crate) fn record_access(&mut self, blob_key: &Arc<str>, block: u64) -> u64 {
        let seq = self.next_seq();
        if let Some(hist) = self.history.get_mut(blob_key) {
            if block == hist.last_block.saturating_add(1) {
                hist.ahead = hist.ahead.saturating_mul(2).min(MAX_AHEAD_BLOCKS);
            } else if block != hist.last_block {
                hist.ahead = INITIAL_AHEAD_BLOCKS;
            }
            hist.last_block = block;
            hist.seq = seq;
            return hist.ahead;
        }
        if self.history.len() >= MAX_TRACKED_STREAMS
            && let Some(oldest) = self
                .history
                .iter()
                .min_by_key(|(_, h)| h.seq)
                .map(|(k, _)| k.clone())
        {
            self.history.remove(&oldest);
        }
        self.history.insert(
            blob_key.clone(),
            StreamHistory {
                last_block: block,
                ahead: INITIAL_AHEAD_BLOCKS,
                seq,
            },
        );
        INITIAL_AHEAD_BLOCKS
    }
}

pub(crate) enum BlockError {
    /// The request that started the read went away before any byte arrived.
    Abandoned,
    NotFound,
    BodyInterrupted,
    Io(io::ErrorKind, String),
}

impl BlockError {
    pub(crate) fn from_storage(err: &StorageError) -> Self {
        match err {
            StorageError::NotFound => Self::NotFound,
            StorageError::BodyInterrupted => Self::BodyInterrupted,
            StorageError::Io(e) => Self::Io(e.kind(), e.to_string()),
            other => Self::Io(io::ErrorKind::Other, other.to_string()),
        }
    }

    pub(crate) fn to_storage(&self) -> StorageError {
        match self {
            Self::Abandoned => StorageError::Io(io::ErrorKind::Interrupted.into()),
            Self::NotFound => StorageError::NotFound,
            Self::BodyInterrupted => StorageError::BodyInterrupted,
            Self::Io(kind, msg) => StorageError::Io(io::Error::new(*kind, msg.clone())),
        }
    }
}

enum BlockProgress {
    Loading { chunks: Vec<Bytes>, loaded: usize },
    Ready(Bytes),
    Failed(BlockError),
}

pub(crate) struct InflightBlock {
    state: Mutex<BlockProgress>,
    notify: Notify,
}

impl InflightBlock {
    pub(crate) fn new() -> Self {
        Self {
            state: Mutex::new(BlockProgress::Loading {
                chunks: Vec::new(),
                loaded: 0,
            }),
            notify: Notify::new(),
        }
    }

    pub(crate) fn push_chunk(&self, chunk: Bytes) {
        if chunk.is_empty() {
            return;
        }
        if let Ok(mut guard) = self.state.lock()
            && let BlockProgress::Loading { chunks, loaded } = &mut *guard
        {
            *loaded = loaded.saturating_add(chunk.len());
            chunks.push(chunk);
        }
        self.notify.notify_waiters();
    }

    pub(crate) fn finish(&self) -> Option<Bytes> {
        let assembled = {
            let mut guard = self.state.lock().ok()?;
            match &mut *guard {
                BlockProgress::Loading { chunks, loaded } => {
                    let bytes = if chunks.len() == 1 {
                        chunks.pop().unwrap_or_default()
                    } else {
                        let mut out = BytesMut::with_capacity(*loaded);
                        for part in chunks.drain(..) {
                            out.extend_from_slice(&part);
                        }
                        out.freeze()
                    };
                    *guard = BlockProgress::Ready(bytes.clone());
                    Some(bytes)
                }
                BlockProgress::Ready(b) => Some(b.clone()),
                BlockProgress::Failed(_) => None,
            }
        };
        self.notify.notify_waiters();
        assembled
    }

    pub(crate) fn fail(&self, err: BlockError) {
        if let Ok(mut guard) = self.state.lock()
            && matches!(*guard, BlockProgress::Loading { .. })
        {
            *guard = BlockProgress::Failed(err);
        }
        self.notify.notify_waiters();
    }

    pub(crate) fn abandoned(&self) -> bool {
        self.state
            .lock()
            .is_ok_and(|state| matches!(*state, BlockProgress::Failed(BlockError::Abandoned)))
    }

    pub(crate) async fn wait_ready(&self) -> Result<(), StorageError> {
        loop {
            let notified = self.notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            let ready = {
                let guard = self.state.lock().map_err(|_| {
                    StorageError::Io(io::Error::other("stream block lock poisoned"))
                })?;
                match &*guard {
                    BlockProgress::Ready(_) => Ok(true),
                    BlockProgress::Loading { loaded, .. } if *loaded > 0 => Ok(true),
                    BlockProgress::Failed(err) => Err(err.to_storage()),
                    BlockProgress::Loading { .. } => Ok(false),
                }
            }?;
            if ready {
                return Ok(());
            }
            notified.await;
        }
    }

    pub(crate) async fn next_slice(
        &self,
        pos: &mut usize,
        end: usize,
        max_len: usize,
    ) -> Result<Option<Bytes>, StorageError> {
        if *pos >= end {
            return Ok(None);
        }
        loop {
            let notified = self.notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            let action = {
                let guard = self.state.lock().map_err(|_| {
                    StorageError::Io(io::Error::other("stream block lock poisoned"))
                })?;
                match &*guard {
                    BlockProgress::Ready(bytes) => {
                        let avail = end.min(bytes.len());
                        if *pos >= avail {
                            Ok(Some(None))
                        } else {
                            let to = (*pos).saturating_add(max_len).min(avail);
                            let slice = bytes.slice(*pos..to);
                            *pos = to;
                            Ok(Some(Some(slice)))
                        }
                    }
                    BlockProgress::Failed(err) => Err(err.to_storage()),
                    BlockProgress::Loading { chunks, loaded } => {
                        if *loaded > *pos {
                            let cap = end.min(*loaded).min((*pos).saturating_add(max_len));
                            let slice = slice_from_chunks(chunks, *pos, cap);
                            *pos = (*pos).saturating_add(slice.len());
                            Ok(Some(Some(slice)))
                        } else {
                            Ok(None)
                        }
                    }
                }
            }?;
            if let Some(result) = action {
                return Ok(result);
            }
            notified.await;
        }
    }
}

fn slice_from_chunks(chunks: &[Bytes], start: usize, end: usize) -> Bytes {
    let mut offset = 0usize;
    for chunk in chunks {
        let next = offset.saturating_add(chunk.len());
        if start < next {
            let local_start = start - offset;
            let local_end = (end - offset).min(chunk.len());
            return chunk.slice(local_start..local_end);
        }
        offset = next;
    }
    Bytes::new()
}

pub(crate) fn is_seekable_container(name: &str, mime: Option<&str>) -> bool {
    let mime_lower = mime.unwrap_or("").to_ascii_lowercase();
    if mime_lower.starts_with("video/")
        || matches!(
            mime_lower.as_str(),
            "audio/mp4" | "audio/x-m4a" | "application/pdf" | "application/zip"
        )
    {
        return true;
    }
    let ext = Path::new(name)
        .extension()
        .and_then(|e| e.to_str())
        .map(str::to_ascii_lowercase)
        .unwrap_or_default();
    matches!(
        ext.as_str(),
        "mp4"
            | "mov"
            | "m4v"
            | "m4a"
            | "m4b"
            | "mkv"
            | "webm"
            | "avi"
            | "3gp"
            | "mts"
            | "pdf"
            | "zip"
            | "epub"
    )
}

/// Bounded LRU metadata cache (`DrivePath -> Entry`) for sub-microsecond HTTP Range / HEAD
/// resolution. Invalidated synchronously under `Drive::reservations.write()` on every mutation.
pub(crate) struct MetaCache {
    inner: Mutex<MetaCacheInner>,
}

struct MetaCacheInner {
    seq: u64,
    entries: HashMap<String, (Entry, u64)>,
    order: BTreeMap<(u64, String), ()>,
}

impl MetaCache {
    pub(crate) fn new() -> Self {
        Self {
            inner: Mutex::new(MetaCacheInner {
                seq: 0,
                entries: HashMap::new(),
                order: BTreeMap::new(),
            }),
        }
    }

    pub(crate) fn get(&self, path: &str) -> Option<Entry> {
        let mut guard = self.inner.lock().ok()?;
        let (entry, old_seq) = guard.entries.get(path).cloned()?;
        guard.order.remove(&(old_seq, path.to_owned()));
        guard.seq = guard.seq.wrapping_add(1);
        let next = guard.seq;
        if let Some(slot) = guard.entries.get_mut(path) {
            slot.1 = next;
        }
        guard.order.insert((next, path.to_owned()), ());
        Some(entry)
    }

    pub(crate) fn insert(&self, path: String, entry: Entry) {
        let Ok(mut guard) = self.inner.lock() else {
            return;
        };
        if let Some((_, old_seq)) = guard.entries.remove(&path) {
            guard.order.remove(&(old_seq, path.clone()));
        }
        guard.seq = guard.seq.wrapping_add(1);
        let seq = guard.seq;
        guard.entries.insert(path.clone(), (entry, seq));
        guard.order.insert((seq, path), ());
        while guard.entries.len() > MAX_META_ENTRIES {
            let Some((_, oldest)) = guard.order.keys().next().cloned() else {
                break;
            };
            if let Some((_, s)) = guard.entries.remove(&oldest) {
                guard.order.remove(&(s, oldest));
            }
        }
    }

    pub(crate) fn invalidate_path(&self, path: &str) {
        let Ok(mut guard) = self.inner.lock() else {
            return;
        };
        if let Some((_, seq)) = guard.entries.remove(path) {
            guard.order.remove(&(seq, path.to_owned()));
        }
    }

    pub(crate) fn invalidate_tree(&self, prefix: &str) {
        let Ok(mut guard) = self.inner.lock() else {
            return;
        };
        let slash = format!("{prefix}/");
        let doomed: Vec<String> = guard
            .entries
            .keys()
            .filter(|k| k.as_str() == prefix || k.starts_with(&slash))
            .cloned()
            .collect();
        for key in doomed {
            if let Some((_, seq)) = guard.entries.remove(&key) {
                guard.order.remove(&(seq, key));
            }
        }
    }
}
