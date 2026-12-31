//! Durable quota claims for resumable uploads. A conflict releases quota
//! without discarding verified parts. Aborting or committing removes both.
use rusqlite::Connection;

use super::{ApiError, ApiResult};

pub(crate) fn release_quota_on_conflict(
    conn: &Connection,
    id: Option<&str>,
    error: ApiError,
) -> ApiError {
    if let Some(id) = id
        && error.is_conflict()
        && let Err(err) = conn.execute("INSERT OR IGNORE INTO conflicted_uploads VALUES (?1)", [id])
    {
        return err.into();
    }
    error
}

pub(crate) fn upload_reserved(conn: &Connection, id: &str) -> ApiResult<bool> {
    Ok(conn.query_row(
        "SELECT NOT EXISTS(SELECT 1 FROM conflicted_uploads WHERE upload_id = ?1)",
        [id],
        |row| row.get(0),
    )?)
}

pub(crate) fn pending_bytes(conn: &Connection, exclude: Option<&str>) -> ApiResult<u64> {
    let mut stmt = conn.prepare(
        "SELECT MAX(uploads.size_bytes - COALESCE(files.size_bytes, 0), 0)
         FROM uploads LEFT JOIN files ON uploads.path = files.path
         WHERE (?1 IS NULL OR uploads.id <> ?1)
           AND NOT EXISTS (SELECT 1 FROM conflicted_uploads WHERE upload_id = uploads.id)",
    )?;
    let mut values = stmt.query_map([exclude], |row| row.get::<_, u64>(0))?;
    values.try_fold(0_u64, |sum, size| Ok(sum.saturating_add(size?)))
}
