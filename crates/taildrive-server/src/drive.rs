mod reads;
mod rollback;

use rollback::BlobRollback;
use std::{
    collections::HashMap,
    path::PathBuf,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

use axum::http::{HeaderMap, StatusCode};
use futures_util::{StreamExt, stream};
use rusqlite::Connection;
use serde_json::json;
use taildrive_core::{
    models::{DeleteResponse, QuotaInfo, QuotaStatus, UploadResponse},
    path::DrivePath,
};
use tokio::sync::{Mutex, RwLock};
use tokio_util::task::TaskTracker;

use crate::{
    capacity::{Reservation, Reservations, Reserved, reserve},
    config::Config,
    db::{self, Db, Entry, StartupResult, WriteFile},
    error::{ApiError, ApiResult},
    precondition::Precondition,
    storage::{ByteStream, Spool, StagedFile, StorageBackend, StorageError, free_on_disk},
    stream_cache::MetaCache,
    stream_engine::{OpenOutcome, StreamEngine},
};

pub(crate) mod sessions;

const GC_CONCURRENCY: usize = 8;

pub(crate) struct Drive {
    pub(crate) db: Db,
    pub(crate) storage: Arc<dyn StorageBackend>,
    stream: StreamEngine,
    meta_cache: MetaCache,
    spool: Spool,
    spool_dir: PathBuf,
    quota_limit: u64,
    floor: u64,
    pub(crate) reservations: Reservations,
    upload_locks: std::sync::Mutex<HashMap<String, Arc<RwLock<()>>>>,
    reads: reads::Reads,
    garbage_lock: Mutex<()>,
    has_garbage: AtomicBool,
    tasks: TaskTracker,
}

#[derive(Clone, Copy)]
struct Disk {
    reported: Option<u64>,
    spool_free: u64,
}

impl Drive {
    pub(crate) async fn new(
        config: &Config,
        storage: Arc<dyn StorageBackend>,
    ) -> StartupResult<Arc<Self>> {
        let spool_dir = config.data_dir.join("tmp");
        let tasks = TaskTracker::new();
        let lock_wait = config.shutdown_grace * 2;
        let spool = Spool::open(config.data_dir.clone(), tasks.clone(), lock_wait).await?;
        let db = Db::open(config.data_dir.join("taildrive.db")).await?;
        let stream = StreamEngine::new(storage.clone(), config.stream_cache_bytes);
        let drive = Arc::new(Self {
            db,
            storage,
            stream,
            meta_cache: MetaCache::new(),
            spool,
            spool_dir,
            quota_limit: config.quota_bytes,
            floor: config.free_floor_bytes,
            reservations: Reservations::default(),
            upload_locks: Default::default(),
            reads: reads::Reads::default(),
            garbage_lock: Mutex::new(()),
            has_garbage: AtomicBool::new(true),
            tasks,
        });
        // Contacting S3 for interrupted writes must not delay startup.
        if drive.storage.driver_name() != "s3" {
            drive.collect_garbage().await;
        }
        Ok(drive)
    }

    pub(crate) async fn maintain(self: &Arc<Self>) {
        tokio::join!(
            self.expire_periodically(),
            self.collect_garbage(),
            self.storage.recover_uploads(),
        );
    }

    pub(crate) async fn drain(&self) {
        self.stream.drain().await;
        self.tasks.close();
        self.tasks.wait().await;
    }

    pub(crate) async fn quota(&self) -> ApiResult<QuotaInfo> {
        let (used, free) = tokio::try_join!(self.db.run(|conn| db::used_bytes(conn)), self.disk())?;
        Ok(self.quota_info(used, free))
    }

    fn quota_info(&self, used: u64, disk: Disk) -> QuotaInfo {
        let ratio = u128::from(used) * 100;
        let limit = u128::from(self.quota_limit);
        let status = if ratio >= limit * 95 || disk.spool_free < self.floor {
            QuotaStatus::Full
        } else if ratio >= limit * 80 {
            QuotaStatus::Warn
        } else {
            QuotaStatus::Ok
        };
        QuotaInfo {
            used_bytes: used,
            limit_bytes: self.quota_limit,
            remaining_bytes: self.quota_limit.saturating_sub(used),
            disk_free_bytes: disk.reported,
            disk_floor_bytes: self.floor,
            status,
        }
    }

    async fn disk(&self) -> ApiResult<Disk> {
        let reported = self.storage.disk_free_bytes().await?;
        let spool_free = match reported {
            Some(free) => free,
            None => free_on_disk(self.spool_dir.clone()).await?,
        };
        Ok(Disk {
            reported,
            spool_free,
        })
    }

    fn check_disk(&self, free: u64, reserved: u64, requested: u64) -> ApiResult<()> {
        if self
            .floor
            .checked_add(reserved)
            .and_then(|n| n.checked_add(requested))
            .is_none_or(|needed| needed > free)
        {
            return Err(ApiError::new(StatusCode::INSUFFICIENT_STORAGE, "ERR_DISK_FLOOR",
                "upload would push the disk below its free-space floor").details(json!({
                    "requested_bytes": requested, "disk_free_bytes": free, "disk_floor_bytes": self.floor,
                })));
        }
        Ok(())
    }

    fn check_quota(&self, used: u64, promised: u64, growth: u64) -> ApiResult<()> {
        if used
            .checked_add(promised)
            .and_then(|n| n.checked_add(growth))
            .is_none_or(|total| total > self.quota_limit)
        {
            return Err(quota_exceeded(self.quota_limit, used, promised, growth));
        }
        Ok(())
    }

    async fn reserve_file(
        self: &Arc<Self>,
        file: &WriteFile,
        upload_id: Option<&str>,
    ) -> ApiResult<Arc<Reservation>> {
        match self.try_reserve_file(file, upload_id).await {
            Err(error) if self.made_room(&error).await => self.try_reserve_file(file, upload_id).await,
            result => result,
        }
    }

    async fn try_reserve_file(
        self: &Arc<Self>,
        file: &WriteFile,
        upload_id: Option<&str>,
    ) -> ApiResult<Arc<Reservation>> {
        let mut slots = self.reservations.write().await;
        let reserved = Reserved::collect(&mut slots, None);
        let path = file.path.clone();
        let condition = file.condition.clone();
        let upload_id = upload_id.map(str::to_owned);
        let drive = self.clone();
        let (used, pending, previous, promised) = self
            .db
            .run(move |conn| {
                drive.expire_idle(conn)?;
                let id = upload_id.as_deref();
                let current = db::check_target(conn, &path, &condition)
                    .map_err(|error| db::release_quota_on_conflict(conn, id, error))?;
                Ok((
                    db::used_bytes(conn)?,
                    db::pending_bytes(conn)?,
                    current.map_or(0, |entry| entry.item.size_bytes),
                    id.map(|id| db::upload_reserved(conn, id)).transpose()?.unwrap_or(false),
                ))
            })
            .await?;
        let growth = file.size.saturating_sub(previous);
        if file.size > i64::MAX as u64 {
            return Err(quota_exceeded(
                self.quota_limit,
                used,
                reserved.quota,
                growth,
            ));
        }
        // The session's own claim is part of `pending`, and so is that of others at its path.
        let others = if promised { pending.saturating_sub(growth) } else { pending };
        self.check_quota(used, others.saturating_add(reserved.quota), growth)?;
        self.check_disk(self.disk().await?.spool_free, reserved.disk, file.size)?;
        // A conflicted session must reserve its growth again on every retry.
        Ok(reserve(
            &mut slots,
            if promised { 0 } else { growth },
            file.size,
        ))
    }

    async fn reserve_part(self: &Arc<Self>, size: u64) -> ApiResult<Arc<Reservation>> {
        match self.try_reserve_part(size).await {
            Err(error) if self.made_room(&error).await => self.try_reserve_part(size).await,
            result => result,
        }
    }

    async fn try_reserve_part(&self, size: u64) -> ApiResult<Arc<Reservation>> {
        let mut slots = self.reservations.write().await;
        let reserved = Reserved::collect(&mut slots, None);
        self.check_disk(self.disk().await?.spool_free, reserved.disk, size)?;
        Ok(reserve(&mut slots, 0, size))
    }

    pub(crate) async fn put(
        self: &Arc<Self>,
        file: WriteFile,
        body: ByteStream,
    ) -> ApiResult<(UploadResponse, bool)> {
        let reservation = self.reserve_file(&file, None).await?;
        let staged = self
            .spool
            .stage(body, file.size, &file.sha256, &reservation.disk_remaining)
            .await?;
        self.commit_file(file, staged, reservation, None).await
    }

    pub(crate) async fn put_part(
        self: &Arc<Self>,
        id: String,
        number: u64,
        length: Option<u64>,
        hash: String,
        body: ByteStream,
    ) -> ApiResult<()> {
        let session = self.upload_lock(&id).read_owned().await;
        let upload = self
            .db
            .run(move |conn| db::require_upload(conn, &id))
            .await?;
        let size = upload.size_of_part(number)?;
        if let Some(length) = length
            && length != size
        {
            return Err(ApiError::new(
                StatusCode::UNPROCESSABLE_ENTITY,
                "ERR_CHECKSUM_MISMATCH",
                "Content-Length does not match the expected part length",
            )
            .details(json!({ "expected_size": size, "actual_size": length })));
        }
        let reservation = self.reserve_part(size).await?;
        let staged = self
            .spool
            // Observe delayed write errors on the writing descriptor before acknowledging a part.
            .stage(body, size, &hash, &reservation.disk_remaining)
            .await?;
        self.publish(staged, reservation, &hash, None, None, move |conn, key, _| {
            let _session = session;
            Ok(((), db::record_part(conn, &upload.id, number, key, size)?))
        })
        .await?;
        Ok(())
    }

    pub(crate) async fn complete(
        self: &Arc<Self>,
        id: String,
        sha256: String,
        condition: Precondition,
    ) -> ApiResult<(UploadResponse, bool)> {
        let session = self.upload_lock(&id).write_owned().await;
        let (upload, parts) = self
            .db
            .run(move |conn| {
                let upload = db::require_upload(conn, &id)?;
                let parts = db::parts(conn, &upload)?;
                Ok((upload, parts))
            })
            .await?;
        let file = WriteFile {
            path: upload.path,
            size: upload.size,
            sha256,
            mime: upload.mime,
            condition,
        };
        let reservation = self.reserve_file(&file, Some(&upload.id)).await?;
        let part_specs = parts.into_iter().map(|p| (p.key, p.size)).collect();
        let staged = self
            .spool
            .assemble_parts(&self.storage, part_specs, file.size, &file.sha256, &reservation.disk_remaining)
            .await?;
        self.commit_file(file, staged, reservation, Some((upload.id, session)))
            .await
    }

    async fn commit_file(
        self: &Arc<Self>,
        file: WriteFile,
        staged: StagedFile,
        reservation: Arc<Reservation>,
        upload: Option<(String, tokio::sync::OwnedRwLockWriteGuard<()>)>,
    ) -> ApiResult<(UploadResponse, bool)> {
        let hash = file.sha256.clone();
        let invalidate = Some(file.path.to_string());
        let upload_id = upload.as_ref().map(|(id, _)| id.clone());
        let limit = self.quota_limit;
        let ((item, created, used), disk) = self
            .publish(staged, reservation, &hash, invalidate, upload_id, move |conn, key, reserved| {
                let current = db::check_target(conn, &file.path, &file.condition)?;
                let old_size = current.as_ref().map_or(0, |entry| entry.item.size_bytes);
                let used = db::used_bytes(conn)?;
                let projected = (used - old_size).saturating_add(file.size);
                if projected > limit || projected > i64::MAX as u64 {
                    return Err(quota_exceeded(
                        limit,
                        used,
                        reserved,
                        file.size.saturating_sub(old_size),
                    ));
                }
                if let Some((id, _guard)) = &upload {
                    db::finish_upload(conn, id)?;
                }
                let created = current.is_none();
                let item = db::write_file(conn, &file, key, current)?;
                let promised = db::pending_bytes(conn)?.saturating_add(reserved);
                if projected
                    .checked_add(promised)
                    .is_none_or(|total| total > limit)
                {
                    return Err(quota_exceeded(limit, projected, promised, 0));
                }
                Ok(((item, created, projected), !created || upload.is_some()))
            })
            .await?;
        Ok((
            UploadResponse {
                item,
                quota: self.quota_info(used, disk),
            },
            created,
        ))
    }

    /// Runs to the end even if the client disconnects. `commit` also returns whether it retired
    /// blobs, which are then removed here.
    async fn publish<T, F>(
        self: &Arc<Self>,
        mut staged: StagedFile,
        reservation: Arc<Reservation>,
        hash: &str,
        invalidate_path: Option<String>,
        upload_id: Option<String>,
        commit: F,
    ) -> ApiResult<(T, Disk)>
    where
        T: Send + 'static,
        F: FnOnce(&Connection, &str, u64) -> ApiResult<(T, bool)> + Send + 'static,
    {
        let drive = self.clone();
        let key = format!("{}/{}", &hash[..2], db::id("b"));
        self.tasks
            .spawn(async move {
                let mut guard = BlobRollback::arm(drive.clone(), &key).await?;
                let result = async {
                    drive.storage.publish(&key, staged.path()).await?;
                    staged.remove().await;
                    let mut slots = drive.reservations.write().await;
                    let reserved = Reserved::collect(&mut slots, Some(&reservation));
                    let disk = drive.disk().await?;
                    drive.check_disk(disk.spool_free, reserved.disk, 0)?;
                    let (committed, retired) = drive
                        .db
                        .run(move |conn| {
                            let tx = conn.transaction()?;
                            let value = match commit(&tx, &key, reserved.quota) {
                                Ok(value) => value,
                                Err(error) => {
                                    // Keep the publication intent armed. Persist the quota
                                    // release outside the failed write, under the same lock.
                                    tx.rollback()?;
                                    return Err(db::release_quota_on_conflict(conn, upload_id.as_deref(), error));
                                }
                            };
                            BlobRollback::forget(&tx, &key)?;
                            tx.commit()?;
                            Ok(value)
                        })
                        .await?;
                    if let Some(path) = &invalidate_path {
                        drive.meta_cache.invalidate_path(path);
                    }
                    guard.disarm();
                    drop(reservation);
                    if retired {
                        drive.has_garbage.store(true, Ordering::Release);
                    }
                    Ok((committed, disk))
                }
                .await;
                staged.remove().await;
                if let Some(cleanup) = guard.rollback() {
                    let _ = cleanup.await;
                }
                drive.collect_garbage().await;
                result
            })
            .await
            .map_err(ApiError::internal)?
    }

    pub(crate) async fn delete(
        self: &Arc<Self>,
        path: DrivePath,
        recursive: bool,
        sync_mode_aware: bool,
        condition: Precondition,
    ) -> ApiResult<DeleteResponse> {
        let drive = self.clone();
        self.tasks
            .spawn(async move {
                let disk;
                let freed_bytes;
                let used;
                let path_string = path.to_string();
                {
                    let _mutex = drive.reservations.write().await;
                    disk = drive.disk().await?;
                    (freed_bytes, used) = drive
                        .db
                        .run(move |conn| {
                            let tx = conn.transaction()?;
                            crate::sync_mode::check_delete(&tx, &path, recursive, sync_mode_aware)?;
                            let freed = db::delete_tree(&tx, &path, recursive, &condition)?;
                            let used = db::used_bytes(&tx)?;
                            tx.commit()?;
                            Ok((freed, used))
                        })
                        .await?;
                    drive.meta_cache.invalidate_tree(&path_string);
                }
                drive.mark_and_collect_garbage().await;
                let disk = drive.disk().await.unwrap_or(disk);
                Ok(DeleteResponse {
                    deleted: true,
                    path: path_string,
                    freed_bytes,
                    quota: drive.quota_info(used, disk),
                })
            })
            .await
            .map_err(ApiError::internal)?
    }

    pub(crate) async fn head_file(&self, path: DrivePath) -> ApiResult<Entry> {
        let _guard = self.reservations.read().await;
        self.lookup_file(path).await
    }

    pub(crate) async fn head_share(&self, token: String) -> ApiResult<Entry> {
        let _guard = self.reservations.read().await;
        self.db.run(move |conn| db::shared_file(conn, &token)).await
    }

    pub(crate) async fn open_file(self: &Arc<Self>, path: DrivePath, headers: &HeaderMap) -> ApiResult<OpenOutcome> {
        let _guard = self.reservations.read().await;
        let entry = self.lookup_file(path).await?;
        self.open_pinned(entry, headers).await
    }

    pub(crate) async fn open_share(self: &Arc<Self>, token: String, headers: &HeaderMap) -> ApiResult<OpenOutcome> {
        let _guard = self.reservations.read().await;
        let entry = self.db.run(move |conn| db::shared_file(conn, &token)).await?;
        self.open_pinned(entry, headers).await
    }

    async fn lookup_file(&self, path: DrivePath) -> ApiResult<Entry> {
        if let Some(cached) = self.meta_cache.get(path.as_str()) {
            return Ok(cached);
        }
        let cache_key = path.to_string();
        let entry = self.db.run(move |conn| db::file_for_download(conn, &path)).await?;
        self.meta_cache.insert(cache_key, entry.clone());
        Ok(entry)
    }

    async fn mark_and_collect_garbage(&self) {
        self.has_garbage.store(true, Ordering::Release);
        self.collect_garbage().await;
    }

    async fn collect_garbage(&self) {
        if !self.has_garbage.swap(false, Ordering::AcqRel) {
            return;
        }
        let _lock = self.garbage_lock.lock().await;
        let Ok(keys) = self.db.run(|conn| db::garbage(conn)).await else {
            self.has_garbage.store(true, Ordering::Release);
            return;
        };
        if keys.is_empty() {
            return;
        }
        let ready = keys.into_iter().filter(|key| !self.reads.defer_if_reading(key));
        let results: Vec<Option<String>> = stream::iter(ready)
            .map(|key| async move {
                self.stream.invalidate(&key);
                match self.storage.delete(&key).await {
                    Ok(()) | Err(StorageError::NotFound) => Some(key),
                    Err(error) => { tracing::warn!(%key, %error, "could not remove retired blob"); None }
                }
            })
            .buffer_unordered(GC_CONCURRENCY)
            .collect()
            .await;
        if results.iter().any(Option::is_none) {
            self.has_garbage.store(true, Ordering::Release);
        }
        let removed: Vec<String> = results.into_iter().flatten().collect();
        if !removed.is_empty() {
            let _ = self.db.run(move |conn| db::forget_garbage(conn, removed)).await;
        }
    }
}

fn quota_exceeded(limit: u64, used: u64, promised: u64, requested: u64) -> ApiError {
    ApiError::new(
        StatusCode::INSUFFICIENT_STORAGE,
        "ERR_QUOTA_EXCEEDED",
        "storage quota exceeded",
    )
    .details(json!({
        "requested_bytes": requested, "used_bytes": used, "limit_bytes": limit,
        "remaining_bytes": limit.saturating_sub(used).saturating_sub(promised),
    }))
}
