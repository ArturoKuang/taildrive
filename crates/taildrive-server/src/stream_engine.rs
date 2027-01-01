//! Adaptive Pipelined Block-Cached Streaming Engine (APBS).
//!
//! Coordinates 1 MiB SLRU block caching, progressive TTFB delivery (64 KiB immediate first slice
//! followed by zero-copy 1 MiB blocks), speculative container tail (`moov`/index) warming, and
//! adaptive AIMD parallel block prefetching.

use std::{
    io,
    ops::Range,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

use axum::http::HeaderMap;
use bytes::Bytes;
use futures_util::{StreamExt, TryStreamExt, stream};
use tokio::sync::Semaphore;
use tokio_util::task::TaskTracker;

use crate::{
    content,
    db::Entry,
    error::{ApiError, ApiResult},
    storage::{ByteStream, StorageBackend, StorageError},
    stream_cache::{
        BLOCK_SIZE, BlockError, BlockKey, INITIAL_AHEAD_BLOCKS, InflightBlock, MAX_AHEAD_BLOCKS,
        SlruState, is_seekable_container,
    },
};

const MAX_PREFETCH_CONCURRENCY: usize = 16;
const FIRST_SLICE_BYTES: usize = 64 * 1024;
/// Large non-container reads (>= 2 MiB) bypass 1 MiB SLRU block splitting when uncached so
/// bulk file downloads run at direct `pread`/S3 wire speed without thrashing media blocks.
const BULK_BYPASS_MIN_BYTES: u64 = 2 * 1024 * 1024;

type SharedCache = Arc<Mutex<SlruState<Arc<InflightBlock>>>>;

pub(crate) enum OpenOutcome {
    NotModified(Entry),
    Stream(Entry, Option<Range<u64>>, ByteStream),
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct StreamHint {
    pub(crate) warm_tail: bool,
}

impl StreamHint {
    pub(crate) fn for_file(name: &str, mime: Option<&str>) -> Self {
        Self {
            warm_tail: is_seekable_container(name, mime),
        }
    }
}

#[derive(Clone)]
pub(crate) struct StreamEngine {
    storage: Arc<dyn StorageBackend>,
    state: SharedCache,
    prefetch_sem: Arc<Semaphore>,
    tasks: TaskTracker,
    shutdown: Arc<AtomicBool>,
    max_cache_bytes: usize,
    enabled: bool,
}

enum BlockSource {
    Cached(Bytes),
    Inflight(Arc<InflightBlock>),
}

// Until the first chunk arrives the request itself owns the load. A disconnect
// can drop either await without returning an error to the request handler.
struct OpeningBlock<'a> {
    state: &'a SharedCache,
    key: &'a BlockKey,
    block: &'a Arc<InflightBlock>,
    pending: bool,
}

impl Drop for OpeningBlock<'_> {
    fn drop(&mut self) {
        if !self.pending {
            return;
        }
        // Invalidation may already have replaced this block with a new load.
        if let Ok(mut guard) = self.state.lock()
            && guard
                .inflight
                .get(self.key)
                .is_some_and(|b| Arc::ptr_eq(b, self.block))
        {
            guard.inflight.remove(self.key);
        }
        self.block.fail(BlockError::Abandoned);
    }
}

impl StreamEngine {
    pub(crate) fn new(storage: Arc<dyn StorageBackend>, max_cache_bytes: usize) -> Self {
        Self {
            storage,
            state: Arc::new(Mutex::new(SlruState::new(max_cache_bytes))),
            prefetch_sem: Arc::new(Semaphore::new(MAX_PREFETCH_CONCURRENCY)),
            tasks: TaskTracker::new(),
            shutdown: Arc::new(AtomicBool::new(false)),
            max_cache_bytes,
            enabled: max_cache_bytes >= BLOCK_SIZE as usize,
        }
    }

    pub(crate) fn invalidate(&self, blob_key: &str) {
        if let Ok(mut guard) = self.state.lock() {
            guard.invalidate(blob_key);
        }
    }

    pub(crate) async fn drain(&self) {
        self.shutdown.store(true, Ordering::Release);
        self.tasks.close();
        self.tasks.wait().await;
    }

    pub(crate) async fn open_entry(
        &self,
        entry: Entry,
        headers: &HeaderMap,
    ) -> ApiResult<OpenOutcome> {
        if content::matches_if_none_match(headers, entry.item.etag.as_deref()) {
            return Ok(OpenOutcome::NotModified(entry));
        }
        let size = entry.item.size_bytes;
        let range = if content::honor_range(headers, entry.item.etag.as_deref()) {
            content::byte_range(headers, size)?
        } else {
            None
        };
        let key = entry
            .key
            .as_deref()
            .ok_or_else(|| ApiError::internal("file has no object key"))?;
        let hint = StreamHint::for_file(&entry.item.name, entry.item.mime.as_deref());
        let body = self
            .open_stream(key, size, range.clone().unwrap_or(0..size), hint)
            .await?;
        Ok(OpenOutcome::Stream(entry, range, body))
    }

    pub(crate) async fn open_stream(
        &self,
        key: &str,
        file_size: u64,
        range: Range<u64>,
        hint: StreamHint,
    ) -> Result<ByteStream, StorageError> {
        if !self.enabled || range.is_empty() || file_size == 0 {
            return self.storage.open(key, range).await;
        }
        let range_len = range.end.saturating_sub(range.start);
        let first_block = range.start / BLOCK_SIZE;
        let bulk_non_media = !hint.warm_tail && range_len >= BULK_BYPASS_MIN_BYTES;
        let huge_bulk_stripe = file_size > self.max_cache_bytes as u64
            && range_len >= 4 * 1024 * 1024
            && first_block > 0;
        if bulk_non_media || huge_bulk_stripe {
            let bkey = BlockKey {
                key: Arc::from(key),
                block: first_block,
            };
            let in_cache = self
                .state
                .lock()
                .map(|g| {
                    g.hot.contains(&bkey)
                        || g.window.contains(&bkey)
                        || g.inflight.contains_key(&bkey)
                })
                .unwrap_or(false);
            if !in_cache {
                return self.storage.open(key, range).await;
            }
        }
        let key_arc: Arc<str> = Arc::from(key);
        let last_req_block = (range.end - 1) / BLOCK_SIZE;
        let total_blocks = file_size.div_ceil(BLOCK_SIZE);

        let first_source = self
            .acquire_block(&key_arc, first_block, file_size)
            .await?;

        let ahead = self.record_access(&key_arc, first_block);
        self.schedule_initial_prefetches(
            &key_arc,
            file_size,
            first_block,
            last_req_block,
            ahead,
            hint,
        );

        let base = first_block * BLOCK_SIZE;
        let local_start = (range.start - base) as usize;
        let local_end = (range.end.min(block_end(first_block, file_size)) - base) as usize;

        if first_block == last_req_block
            && let BlockSource::Cached(bytes) = first_source
        {
            if local_end > bytes.len() {
                return Err(StorageError::NotFound);
            }
            return Ok(Box::pin(stream::once(std::future::ready(Ok(
                bytes.slice(local_start..local_end)
            )))));
        }

        let cursor = StreamCursor {
            engine: self.clone(),
            key: key_arc,
            file_size,
            total_blocks,
            range_end: range.end,
            current_block: first_block,
            last_req_block,
            first_emitted: false,
            active: Some(ActiveBlock {
                source: first_source,
                pos: local_start,
                end: local_end,
            }),
        };
        Ok(Box::pin(stream::try_unfold(cursor, poll_cursor)))
    }

    fn record_access(&self, key: &Arc<str>, block: u64) -> u64 {
        self.state
            .lock()
            .map(|mut guard| guard.record_access(key, block))
            .unwrap_or(INITIAL_AHEAD_BLOCKS)
    }

    fn schedule_initial_prefetches(
        &self,
        key: &Arc<str>,
        file_size: u64,
        first_block: u64,
        last_req_block: u64,
        ahead: u64,
        hint: StreamHint,
    ) {
        if self.shutdown.load(Ordering::Acquire) {
            return;
        }
        let total_blocks = file_size.div_ceil(BLOCK_SIZE);
        if first_block == 0 && total_blocks > 1 && hint.warm_tail {
            self.spawn_prefetch(key.clone(), total_blocks - 1, file_size, true);
        }
        let lookahead_end = first_block
            .saturating_add(ahead)
            .max(
                last_req_block
                    .saturating_add(INITIAL_AHEAD_BLOCKS)
                    .min(first_block.saturating_add(MAX_AHEAD_BLOCKS)),
            )
            .min(total_blocks.saturating_sub(1));
        for blk in first_block.saturating_add(1)..=lookahead_end {
            self.spawn_prefetch(key.clone(), blk, file_size, blk + 1 == total_blocks);
        }
    }

    fn schedule_ahead(
        &self,
        key: &Arc<str>,
        file_size: u64,
        current_block: u64,
        total_blocks: u64,
        ahead: u64,
    ) {
        if self.shutdown.load(Ordering::Acquire) {
            return;
        }
        let end = current_block
            .saturating_add(ahead)
            .min(total_blocks.saturating_sub(1));
        for blk in current_block.saturating_add(1)..=end {
            self.spawn_prefetch(key.clone(), blk, file_size, blk + 1 == total_blocks);
        }
    }

    fn spawn_prefetch(&self, key: Arc<str>, block: u64, file_size: u64, hot: bool) {
        if self.shutdown.load(Ordering::Acquire) {
            return;
        }
        let bkey = BlockKey {
            key: key.clone(),
            block,
        };
        let (inflight, permit) = {
            let Ok(mut guard) = self.state.lock() else {
                return;
            };
            if guard.hot.contains(&bkey)
                || guard.window.contains(&bkey)
                || guard.inflight.contains_key(&bkey)
            {
                return;
            }
            let Ok(permit) = self.prefetch_sem.clone().try_acquire_owned() else {
                return;
            };
            let inflight = Arc::new(InflightBlock::new());
            guard.inflight.insert(bkey.clone(), inflight.clone());
            (inflight, permit)
        };
        let storage = self.storage.clone();
        let state = self.state.clone();
        let range = block_range(block, file_size);
        let is_hot = hot || block == 0;
        self.tasks.spawn(async move {
            let _permit = permit;
            match storage.open(&key, range).await {
                Ok(stream) => drain_into_inflight(stream, &inflight, &state, &bkey, is_hot).await,
                Err(err) => {
                    remove_inflight(&state, &bkey);
                    inflight.fail(BlockError::from_storage(&err));
                }
            }
        });
    }

    async fn acquire_block(
        &self,
        key: &Arc<str>,
        block: u64,
        file_size: u64,
    ) -> Result<BlockSource, StorageError> {
        let bkey = BlockKey {
            key: key.clone(),
            block,
        };
        let inflight = loop {
            let joined = {
                let mut guard = self.state.lock().map_err(|_| {
                    StorageError::Io(io::Error::other("stream cache lock poisoned"))
                })?;
                if let Some(bytes) = guard.get_cached(&bkey) {
                    return Ok(BlockSource::Cached(bytes));
                }
                let Some(existing) = guard.inflight.get(&bkey) else {
                    let fresh = Arc::new(InflightBlock::new());
                    guard.inflight.insert(bkey.clone(), fresh.clone());
                    break fresh;
                };
                existing.clone()
            };
            match joined.wait_ready().await {
                Ok(()) => return Ok(BlockSource::Inflight(joined)),
                // Its owner disconnected. That is not this reader's failure, so read it again.
                Err(_) if joined.abandoned() => {}
                Err(err) => return Err(err),
            }
        };

        let range = block_range(block, file_size);
        let total_blocks = file_size.div_ceil(BLOCK_SIZE);
        let is_hot = block == 0 || block + 1 == total_blocks;

        let mut opening = OpeningBlock {
            state: &self.state,
            key: &bkey,
            block: &inflight,
            pending: true,
        };
        let first = async {
            let mut stream = self.storage.open(key, range).await?;
            let chunk = stream.try_next().await?.ok_or(StorageError::NotFound)?;
            Ok((stream, chunk))
        }
        .await;
        opening.pending = false;
        drop(opening);
        let (raw_stream, first_chunk) = first.inspect_err(|err| {
            remove_inflight(&self.state, &bkey);
            inflight.fail(BlockError::from_storage(err));
        })?;
        let expected = (block_end(block, file_size) - block * BLOCK_SIZE) as usize;
        if first_chunk.len() >= expected {
            let block_bytes = first_chunk.slice(..expected);
            inflight.push_chunk(block_bytes.clone());
            let _ = inflight.finish();
            finish_cache_insert(&self.state, &bkey, block_bytes.clone(), is_hot);
            return Ok(BlockSource::Cached(block_bytes));
        }
        inflight.push_chunk(first_chunk);

        let state = self.state.clone();
        let filler_inflight = inflight.clone();
        let filler_key = bkey.clone();
        self.tasks.spawn(async move {
            drain_into_inflight(raw_stream, &filler_inflight, &state, &filler_key, is_hot).await;
        });
        Ok(BlockSource::Inflight(inflight))
    }
}

struct ActiveBlock {
    source: BlockSource,
    pos: usize,
    end: usize,
}

struct StreamCursor {
    engine: StreamEngine,
    key: Arc<str>,
    file_size: u64,
    total_blocks: u64,
    range_end: u64,
    current_block: u64,
    last_req_block: u64,
    first_emitted: bool,
    active: Option<ActiveBlock>,
}

async fn poll_cursor(
    mut cursor: StreamCursor,
) -> Result<Option<(Bytes, StreamCursor)>, StorageError> {
    loop {
        if let Some(active) = cursor.active.as_mut() {
            let max_len = if cursor.first_emitted {
                usize::MAX
            } else {
                FIRST_SLICE_BYTES
            };
            match &active.source {
                BlockSource::Cached(bytes) => {
                    let avail = active.end.min(bytes.len());
                    if active.pos < avail {
                        let to = active.pos.saturating_add(max_len).min(avail);
                        let slice = bytes.slice(active.pos..to);
                        active.pos = to;
                        cursor.first_emitted = true;
                        return Ok(Some((slice, cursor)));
                    }
                }
                BlockSource::Inflight(inflight) => {
                    if let Some(slice) = inflight
                        .next_slice(&mut active.pos, active.end, max_len)
                        .await?
                    {
                        cursor.first_emitted = true;
                        return Ok(Some((slice, cursor)));
                    }
                }
            }
            cursor.active = None;
        }

        let next_block = cursor.current_block.saturating_add(1);
        if next_block > cursor.last_req_block {
            return Ok(None);
        }
        cursor.current_block = next_block;

        let ahead = cursor.engine.record_access(&cursor.key, next_block);
        cursor.engine.schedule_ahead(
            &cursor.key,
            cursor.file_size,
            next_block,
            cursor.total_blocks,
            ahead,
        );

        let source = cursor
            .engine
            .acquire_block(&cursor.key, next_block, cursor.file_size)
            .await?;
        let base = next_block * BLOCK_SIZE;
        let end = (cursor
            .range_end
            .min(block_end(next_block, cursor.file_size))
            - base) as usize;
        cursor.active = Some(ActiveBlock {
            source,
            pos: 0,
            end,
        });
    }
}

async fn drain_into_inflight(
    mut stream: ByteStream,
    inflight: &Arc<InflightBlock>,
    state: &SharedCache,
    bkey: &BlockKey,
    is_hot: bool,
) {
    while let Some(next) = stream.next().await {
        match next {
            Ok(chunk) => inflight.push_chunk(chunk),
            Err(err) => {
                remove_inflight(state, bkey);
                inflight.fail(BlockError::from_storage(&err));
                return;
            }
        }
    }
    if let Some(bytes) = inflight.finish() {
        finish_cache_insert(state, bkey, bytes, is_hot);
    } else {
        remove_inflight(state, bkey);
    }
}

fn finish_cache_insert(state: &SharedCache, bkey: &BlockKey, bytes: Bytes, is_hot: bool) {
    if let Ok(mut guard) = state.lock()
        && guard.inflight.remove(bkey).is_some()
    {
        if is_hot {
            guard.insert_hot(bkey.clone(), bytes);
        } else {
            guard.insert_window(bkey.clone(), bytes);
        }
    }
}

fn remove_inflight(state: &SharedCache, bkey: &BlockKey) {
    if let Ok(mut guard) = state.lock() {
        guard.inflight.remove(bkey);
    }
}

fn block_end(block: u64, file_size: u64) -> u64 {
    block
        .saturating_add(1)
        .saturating_mul(BLOCK_SIZE)
        .min(file_size)
}

fn block_range(block: u64, file_size: u64) -> Range<u64> {
    let start = block.saturating_mul(BLOCK_SIZE);
    start..block_end(block, file_size)
}

#[cfg(test)]
mod tests {
    use std::{collections::HashMap, path::Path, sync::atomic::AtomicUsize};

    use async_trait::async_trait;
    use futures_util::TryStreamExt;

    use super::*;

    struct MemBackend {
        blobs: Mutex<HashMap<String, Bytes>>,
        opens: AtomicUsize,
        chunk_size: usize,
    }

    impl MemBackend {
        fn new(chunk_size: usize) -> Arc<Self> {
            Arc::new(Self {
                blobs: Mutex::new(HashMap::new()),
                opens: AtomicUsize::new(0),
                chunk_size,
            })
        }

        fn insert(&self, key: &str, data: Bytes) {
            self.blobs.lock().unwrap().insert(key.to_owned(), data);
        }
    }

    #[async_trait]
    impl StorageBackend for MemBackend {
        fn driver_name(&self) -> &'static str {
            "mem"
        }

        async fn publish(&self, _: &str, _: &Path) -> Result<(), StorageError> {
            Ok(())
        }

        async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
            self.opens.fetch_add(1, Ordering::SeqCst);
            tokio::task::yield_now().await;
            let data = self
                .blobs
                .lock()
                .unwrap()
                .get(key)
                .cloned()
                .ok_or(StorageError::NotFound)?;
            if range.end > data.len() as u64 {
                return Err(StorageError::NotFound);
            }
            let slice = data.slice(range.start as usize..range.end as usize);
            let chunk_size = self.chunk_size.max(1);
            let mut parts = Vec::new();
            let mut off = 0;
            while off < slice.len() {
                let end = (off + chunk_size).min(slice.len());
                parts.push(Ok(slice.slice(off..end)));
                off = end;
            }
            Ok(Box::pin(stream::iter(parts)))
        }

        async fn delete(&self, key: &str) -> Result<(), StorageError> {
            self.blobs.lock().unwrap().remove(key);
            Ok(())
        }

        async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
            Ok(None)
        }
    }

    #[tokio::test]
    async fn interrupted_first_read_releases_waiters_and_allows_offline_retry() {
        let backend = MemBackend::new(1024);
        backend.insert("note", Bytes::from_static(b"test"));
        let engine = StreamEngine::new(backend.clone(), 4 * BLOCK_SIZE as usize);
        let hint = StreamHint::for_file("note.md", None);
        let read = || engine.open_stream("note", 4, 0..4, hint);
        let mut owner = Box::pin(read());
        let mut waiter = Box::pin(read());
        assert!(futures_util::poll!(&mut owner).is_pending());
        assert!(futures_util::poll!(&mut waiter).is_pending());
        assert_eq!(backend.opens.load(Ordering::SeqCst), 1);
        drop(owner);

        // The waiter takes over the read instead of failing with its owner.
        let data = waiter.await.unwrap().try_collect::<Vec<_>>().await.unwrap();
        assert_eq!(data.concat(), b"test");
        assert_eq!(backend.opens.load(Ordering::SeqCst), 2);
        let data = read().await.unwrap().try_collect::<Vec<_>>().await.unwrap();
        assert_eq!(data.concat(), b"test");
        assert_eq!(backend.opens.load(Ordering::SeqCst), 2);
        engine.drain().await;
    }

    #[tokio::test]
    async fn slru_caches_head_warms_tail_and_respects_byte_cap() {
        let backend = MemBackend::new(64 * 1024);
        let size = 4 * BLOCK_SIZE + 512;
        let payload: Vec<u8> = (0..size as usize).map(|i| (i % 251) as u8).collect();
        backend.insert("k1", Bytes::from(payload.clone()));

        let engine = StreamEngine::new(backend.clone(), 4 * BLOCK_SIZE as usize);
        let hint = StreamHint::for_file("clip.mp4", Some("video/mp4"));

        let s = engine.open_stream("k1", size, 0..2, hint).await.unwrap();
        let flat: Vec<u8> = s
            .try_collect::<Vec<_>>()
            .await
            .unwrap()
            .into_iter()
            .flat_map(|b| b.to_vec())
            .collect();
        assert_eq!(flat, &payload[0..2]);

        tokio::time::sleep(std::time::Duration::from_millis(30)).await;
        let opens_after_warm = backend.opens.load(Ordering::SeqCst);

        let head: Vec<u8> = engine
            .open_stream("k1", size, 0..65536, hint)
            .await
            .unwrap()
            .try_collect::<Vec<_>>()
            .await
            .unwrap()
            .into_iter()
            .flat_map(|b| b.to_vec())
            .collect();
        assert_eq!(head, &payload[0..65536]);

        let tail_start = size - 256;
        let tail: Vec<u8> = engine
            .open_stream("k1", size, tail_start..size, hint)
            .await
            .unwrap()
            .try_collect::<Vec<_>>()
            .await
            .unwrap()
            .into_iter()
            .flat_map(|b| b.to_vec())
            .collect();
        assert_eq!(tail, &payload[tail_start as usize..]);

        assert_eq!(backend.opens.load(Ordering::SeqCst), opens_after_warm);

        {
            let guard = engine.state.lock().unwrap();
            assert!(guard.hot.bytes() + guard.window.bytes() <= 4 * BLOCK_SIZE as usize);
        }

        engine.invalidate("k1");
        {
            let guard = engine.state.lock().unwrap();
            assert_eq!(guard.hot.bytes(), 0);
            assert_eq!(guard.window.bytes(), 0);
        }

        engine.drain().await;
    }

    #[tokio::test]
    async fn singleflight_coalesces_concurrent_cold_reads() {
        let backend = MemBackend::new(16 * 1024);
        let payload = vec![0x5Au8; 512 * 1024];
        let len = payload.len() as u64;
        backend.insert("k2", Bytes::from(payload.clone()));

        let engine = StreamEngine::new(backend.clone(), 4 * BLOCK_SIZE as usize);
        let hint = StreamHint::for_file("song.mp3", Some("audio/mpeg"));

        let futs = (0..8).map(|_| {
            let engine = engine.clone();
            async move {
                let bytes: Vec<u8> = engine
                    .open_stream("k2", len, 0..len, hint)
                    .await
                    .unwrap()
                    .try_collect::<Vec<_>>()
                    .await
                    .unwrap()
                    .into_iter()
                    .flat_map(|b| b.to_vec())
                    .collect();
                bytes
            }
        });
        let results = futures_util::future::join_all(futs).await;
        for bytes in results {
            assert_eq!(bytes, payload);
        }
        assert_eq!(backend.opens.load(Ordering::SeqCst), 1);
        engine.drain().await;
    }
}
