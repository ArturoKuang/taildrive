//! Resumable upload sessions. Every `init_upload` opens its own, because nothing tells two devices
//! apart: if they shared one, a device that gives up would end the other's upload. A session
//! reserves quota and its parts take disk, so one whose client disappeared must be able to end
//! without that client.

use std::{
    sync::{Arc, PoisonError, atomic::Ordering},
    time::Duration,
};

use rusqlite::{Connection, params};
use taildrive_core::{models::InitUploadResponse, path::DrivePath};
use time::OffsetDateTime;
use tokio::sync::RwLock;

use super::{Drive, Reserved, quota_exceeded};
use crate::{
    db::{self, Upload},
    error::{ApiError, ApiResult},
    precondition::Precondition,
};

const MIN_PART_SIZE: u64 = 1024 * 1024;
const PART_SIZE: u64 = 8 * 1024 * 1024;
const MAX_PART_SIZE: u64 = 16 * 1024 * 1024;
/// Another upload to the same path may end a session that has been idle this long.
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
    allow_several_per_path(conn)
}

/// Older databases have one session per path, and SQLite can only drop that rule by copying the
/// table. An older server works with the copy as well.
fn allow_several_per_path(conn: &Connection) -> rusqlite::Result<()> {
    let one_per_path: bool = conn.query_row(
        "SELECT EXISTS(SELECT 1 FROM pragma_index_list('uploads') WHERE origin = 'u')",
        [],
        |row| row.get(0),
    )?;
    if !one_per_path {
        return Ok(());
    }
    // With foreign keys on, dropping the old table would delete the parts of every session.
    // This setting cannot change inside a transaction.
    conn.pragma_update(None, "foreign_keys", false)?;
    let copied = (|| {
        let tx = conn.unchecked_transaction()?;
        tx.execute_batch(
            "CREATE TABLE uploads_copy (
                id TEXT PRIMARY KEY,
                path TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                mime TEXT NOT NULL,
                part_size INTEGER NOT NULL,
                last_active INTEGER NOT NULL DEFAULT 0
            );
            INSERT INTO uploads_copy
                SELECT id, path, size_bytes, mime, part_size, last_active FROM uploads;
            DROP TABLE uploads;
            ALTER TABLE uploads_copy RENAME TO uploads;",
        )?;
        tx.commit()
    })();
    conn.pragma_update(None, "foreign_keys", true)?;
    copied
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
                let mut created = drive.create_session(&path, size, &mime, part_size).await;
                if let Err(error) = &created
                    && drive.made_room(error).await
                {
                    created = drive.create_session(&path, size, &mime, part_size).await;
                }
                // Blobs of a replaced or expired session.
                drive.mark_and_collect_garbage().await;
                created
            })
            .await
            .map_err(ApiError::internal)?
    }

    async fn create_session(
        self: &Arc<Self>,
        path: &DrivePath,
        size: u64,
        mime: &str,
        part_size: u64,
    ) -> ApiResult<InitUploadResponse> {
        let (path, mime) = (path.clone(), mime.to_owned());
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
                drive.end_abandoned_at(&tx, &path, size, &mime)?;
                let used = db::used_bytes(&tx)?;
                let promised = db::pending_bytes(&tx)?.saturating_add(reserved.quota);
                let growth = size.saturating_sub(current.map_or(0, |entry| entry.item.size_bytes));
                let upload = Upload {
                    id: db::id("u"),
                    path,
                    size,
                    mime,
                    part_size,
                };
                db::insert_upload(&tx, &upload)?;
                touch(&tx, &upload.id)?;
                // Sessions of one path share their claim, so ask again instead of adding.
                if used
                    .checked_add(db::pending_bytes(&tx)?)
                    .and_then(|n| n.checked_add(reserved.quota))
                    .is_none_or(|total| total > limit)
                {
                    return Err(quota_exceeded(limit, used, promised, growth));
                }
                tx.commit()?;
                Ok(InitUploadResponse {
                    upload_id: upload.id,
                    part_size: upload.part_size,
                })
            })
            .await
    }

    /// Ends the sessions at `path` that a new upload of `size` bytes should not wait for.
    fn end_abandoned_at(
        &self,
        tx: &Connection,
        path: &DrivePath,
        size: u64,
        mime: &str,
    ) -> ApiResult<()> {
        let sessions: Vec<(String, bool, bool)> = tx
            .prepare_cached(
                "SELECT id, size_bytes = ?2 AND mime = ?3,
                        EXISTS(SELECT 1 FROM upload_parts WHERE upload_id = uploads.id)
                 FROM uploads WHERE path = ?1",
            )?
            .query_map(params![path.as_str(), size, mime], |row| {
                Ok((row.get(0)?, row.get(1)?, row.get(2)?))
            })?
            .collect::<Result<_, _>>()?;
        for (id, same_kind, has_parts) in sessions {
            let idle = self.is_idle(tx, &id, REPLACE_AFTER)?;
            // One without parts costs nothing, and on a slow connection its device may still be
            // waiting to send the first.
            if idle && (has_parts || !same_kind) {
                db::remove_upload(tx, &id)?;
            } else if !same_kind {
                return Err(ApiError::conflict(
                    "another resumable upload exists for this path",
                ));
            }
        }
        Ok(())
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

    /// Also run without incoming Drive writes. The server drops this future on shutdown.
    pub(crate) async fn expire_periodically(self: &Arc<Self>) {
        loop {
            tokio::time::sleep(Duration::from_secs(60 * 60)).await;
            if let Err(error) = self.reclaim_expired().await {
                tracing::warn!(?error, "could not expire idle uploads");
            }
        }
    }

    async fn reclaim_expired(self: &Arc<Self>) -> ApiResult<()> {
        let slots = self.reservations.clone().write_owned().await;
        let drive = self.clone();
        self.db
            .run(move |conn| {
                // Blocking SQLite work can outlive the timer. Hold the reservation lock
                // through the transaction, then release it before deleting any parts.
                let _slots = slots;
                drive.expire_idle(conn)
            })
            .await?;
        self.mark_and_collect_garbage().await;
        Ok(())
    }

    /// Frees the space of ended uploads if the disk was too full for a write, which should then be
    /// tried once more. Expiry only queues the parts, so they still count until they are deleted.
    pub(super) async fn made_room(self: &Arc<Self>, error: &ApiError) -> bool {
        if !error.is_disk_full() {
            return false;
        }
        let drive = self.clone();
        self.tasks
            .spawn(async move { drive.reclaim_expired().await.is_ok() })
            .await
            .unwrap_or(false)
    }

    /// One lock per session, because a request that needs the space of an expired one must not
    /// happen to hold its lock.
    pub(super) fn upload_lock(&self, id: &str) -> Arc<RwLock<()>> {
        let mut locks = self
            .upload_locks
            .lock()
            .unwrap_or_else(PoisonError::into_inner);
        locks.retain(|_, lock| Arc::strong_count(lock) > 1);
        locks.entry(id.to_owned()).or_default().clone()
    }

    /// Never waits for the session's lock: a part can take longer to publish than its client waits
    /// for this answer. A part or completion that is still running finds the session gone when it
    /// commits, and rolls back. The task finishes even if the client disconnects.
    pub(crate) async fn abort(self: &Arc<Self>, id: String) -> ApiResult<()> {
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
                drive.mark_and_collect_garbage().await;
                Ok(())
            })
            .await
            .map_err(ApiError::internal)?
    }
}
