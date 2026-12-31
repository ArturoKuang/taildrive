//! Resumable upload sessions. A session holds its path and reserves quota, so one whose client
//! disappeared must be able to end without that client.

use std::{
    hash::{DefaultHasher, Hash, Hasher},
    sync::{Arc, atomic::Ordering},
    time::Duration,
};

use rusqlite::{Connection, params};
use taildrive_core::{models::InitUploadResponse, path::DrivePath};
use time::OffsetDateTime;
use tokio::sync::RwLock;

use super::{Drive, Reserved, UPLOAD_LOCKS, quota_exceeded};
use crate::{
    db::{self, Upload},
    error::{ApiError, ApiResult},
    precondition::Precondition,
};

const MIN_PART_SIZE: u64 = 1024 * 1024;
const PART_SIZE: u64 = 8 * 1024 * 1024;
const MAX_PART_SIZE: u64 = 16 * 1024 * 1024;
/// Another upload to the same path may replace a session that has been idle this long.
const REPLACE_AFTER: Duration = Duration::from_secs(60);
/// After this long the session is abandoned and its quota is released.
const EXPIRE_AFTER: Duration = Duration::from_secs(24 * 60 * 60);

pub(crate) fn ensure_schema(conn: &Connection) -> rusqlite::Result<()> {
    if conn.prepare("SELECT last_active FROM uploads").is_err() {
        conn.execute_batch(
            "ALTER TABLE uploads ADD COLUMN last_active INTEGER NOT NULL DEFAULT 0;",
        )?;
    }
    // Sessions written by an older server start counting now.
    conn.execute(
        "UPDATE uploads SET last_active = ?1 WHERE last_active = 0",
        [idle_since(Duration::ZERO)],
    )?;
    Ok(())
}

pub(crate) fn touch(conn: &Connection, id: &str) -> rusqlite::Result<()> {
    conn.prepare_cached("UPDATE uploads SET last_active = ?1 WHERE id = ?2")?
        .execute(params![idle_since(Duration::ZERO), id])?;
    Ok(())
}

/// Unix milliseconds, `age` ago.
fn idle_since(age: Duration) -> i64 {
    ((OffsetDateTime::now_utc() - age).unix_timestamp_nanos() / 1_000_000) as i64
}

impl Drive {
    pub(crate) async fn init_upload(
        self: &Arc<Self>,
        path: DrivePath,
        size: u64,
        mime: String,
        requested_part_size: Option<u64>,
    ) -> ApiResult<InitUploadResponse> {
        let part_size = requested_part_size
            .map(|p| p.clamp(MIN_PART_SIZE, MAX_PART_SIZE))
            .unwrap_or(PART_SIZE);
        let drive = self.clone();
        self.tasks
            .spawn(async move {
                let created = drive.create_session(path, size, mime, part_size).await;
                // Blobs of a replaced or expired session.
                drive.collect_garbage().await;
                created
            })
            .await
            .map_err(ApiError::internal)?
    }

    async fn create_session(
        self: &Arc<Self>,
        path: DrivePath,
        size: u64,
        mime: String,
        part_size: u64,
    ) -> ApiResult<InitUploadResponse> {
        let mut slots = self.reservations.write().await;
        let reserved = Reserved::collect(&mut slots, None);
        self.check_disk(self.disk().await?.spool_free, reserved.disk, 0)?;
        let limit = self.quota_limit;
        let drive = self.clone();
        self.db
            .run(move |conn| {
                drive.expire_idle(conn)?;
                let tx = conn.transaction()?;
                let current = db::check_target(&tx, &path, &Precondition::default())?;
                if let Some(existing) = db::find_upload_at(&tx, &path)? {
                    if existing.size == size && existing.mime == mime {
                        touch(&tx, &existing.id)?;
                        tx.commit()?;
                        return Ok(InitUploadResponse {
                            upload_id: existing.id,
                            part_size: existing.part_size,
                        });
                    }
                    if !drive.is_idle(&tx, &existing.id, REPLACE_AFTER)? {
                        return Err(ApiError::conflict(
                            "another resumable upload exists for this path",
                        ));
                    }
                    db::remove_upload(&tx, &existing.id)?;
                    drive.has_garbage.store(true, Ordering::Release);
                }
                let used = db::used_bytes(&tx)?;
                let promised = db::pending_bytes(&tx, None)?.saturating_add(reserved.quota);
                let growth = size.saturating_sub(current.map_or(0, |entry| entry.item.size_bytes));
                if used
                    .checked_add(promised)
                    .and_then(|n| n.checked_add(growth))
                    .is_none_or(|total| total > limit)
                {
                    return Err(quota_exceeded(limit, used, promised, growth));
                }
                let upload = Upload {
                    id: db::id("u"),
                    path,
                    size,
                    mime,
                    part_size,
                };
                db::insert_upload(&tx, &upload)?;
                touch(&tx, &upload.id)?;
                tx.commit()?;
                Ok(InitUploadResponse {
                    upload_id: upload.id,
                    part_size: upload.part_size,
                })
            })
            .await
    }

    /// No part or completion has arrived for `limit`, and none is on its way. Later requests for
    /// the session wait for the caller's transaction, so they see whatever it decides.
    fn is_idle(&self, conn: &Connection, id: &str, limit: Duration) -> ApiResult<bool> {
        let last_active: i64 = conn.query_row(
            "SELECT last_active FROM uploads WHERE id = ?1",
            [id],
            |row| row.get(0),
        )?;
        Ok(last_active <= idle_since(limit) && self.upload_lock(id).try_write().is_ok())
    }

    /// Ends sessions nobody returned to. Callers hold `reservations`, like `abort`.
    pub(super) fn expire_idle(&self, conn: &mut Connection) -> ApiResult<()> {
        let old: Vec<String> = conn
            .prepare_cached("SELECT id FROM uploads WHERE last_active <= ?1")?
            .query_map([idle_since(EXPIRE_AFTER)], |row| row.get(0))?
            .collect::<Result<_, _>>()?;
        if old.is_empty() {
            return Ok(());
        }
        let tx = conn.transaction()?;
        for id in &old {
            if self.is_idle(&tx, id, EXPIRE_AFTER)? {
                db::remove_upload(&tx, id)?;
            }
        }
        tx.commit()?;
        self.has_garbage.store(true, Ordering::Release);
        Ok(())
    }

    pub(super) fn upload_lock(&self, id: &str) -> Arc<RwLock<()>> {
        let mut hasher = DefaultHasher::new();
        id.hash(&mut hasher);
        self.upload_locks[hasher.finish() as usize % UPLOAD_LOCKS].clone()
    }

    pub(crate) async fn abort(self: &Arc<Self>, id: String) -> ApiResult<()> {
        let session = self.upload_lock(&id).write_owned().await;
        let drive = self.clone();
        self.tasks
            .spawn(async move {
                {
                    let _mutex = drive.reservations.write().await;
                    drive
                        .db
                        .run(move |conn| {
                            let tx = conn.transaction()?;
                            db::remove_upload(&tx, &id)?;
                            tx.commit()?;
                            Ok(())
                        })
                        .await?;
                }
                drop(session);
                drive.mark_and_collect_garbage().await;
                Ok(())
            })
            .await
            .map_err(ApiError::internal)?
    }
}
