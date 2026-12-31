//! A durable intent covers process death between storage publication and SQLite
//! commit. Normal errors use the drop guard for immediate cleanup.
use std::sync::{Arc, atomic::Ordering};

use super::{ApiResult, Drive, StorageError, db};

pub(super) struct BlobRollback {
    drive: Arc<Drive>,
    key: Option<String>,
}

impl BlobRollback {
    pub(super) async fn arm(drive: Arc<Drive>, key: &str) -> ApiResult<Self> {
        let key = key.to_owned();
        let key = drive
            .db
            .run(move |conn| {
                conn.execute("INSERT INTO publishing VALUES (?1)", [&key])?;
                Ok(key)
            })
            .await?;
        Ok(Self {
            drive,
            key: Some(key),
        })
    }

    pub(super) fn forget(conn: &rusqlite::Connection, key: &str) -> ApiResult<()> {
        conn.execute("DELETE FROM publishing WHERE object_key = ?1", [key])?;
        Ok(())
    }

    pub(super) fn disarm(&mut self) {
        self.key = None;
    }

    pub(super) fn rollback(&mut self) -> Option<tokio::task::JoinHandle<()>> {
        let key = self.key.take()?;
        let drive = self.drive.clone();
        Some(self.drive.tasks.spawn(async move {
            drive.stream.invalidate(&key);
            let retry = match drive.storage.delete(&key).await {
                Ok(()) | Err(StorageError::NotFound) => false,
                Err(error) => {
                    tracing::warn!(%key, %error, "blob rollback will retry on the next cleanup");
                    true
                }
            };
            let result = drive
                .db
                .run(move |conn| {
                    let tx = conn.transaction()?;
                    if retry {
                        db::enqueue_garbage(&tx, &key)?;
                    }
                    Self::forget(&tx, &key)?;
                    tx.commit()?;
                    Ok(())
                })
                .await;
            if result.is_err() {
                tracing::warn!("retaining blob publication intent for startup cleanup");
            }
            if retry {
                drive.has_garbage.store(true, Ordering::Release);
            }
        }))
    }
}

impl Drop for BlobRollback {
    fn drop(&mut self) {
        self.rollback();
    }
}
