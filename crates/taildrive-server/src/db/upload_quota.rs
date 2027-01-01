//! Durable quota claims for resumable uploads. A conflict releases quota
//! without discarding verified parts. Aborting or committing removes both.
use rusqlite::Connection;

use super::{ApiError, ApiResult, require_upload};

pub(crate) fn release_quota_on_conflict(
    conn: &Connection,
    id: Option<&str>,
    error: ApiError,
) -> ApiError {
    // Another upload to the path may have ended this session.
    if let Some(id) = id
        && error.is_conflict()
        && let Err(err) = conn.execute(
            "INSERT OR IGNORE INTO conflicted_uploads SELECT id FROM uploads WHERE id = ?1",
            [id],
        )
    {
        return err.into();
    }
    error
}

pub(crate) fn upload_reserved(conn: &Connection, id: &str) -> ApiResult<bool> {
    require_upload(conn, id)?;
    Ok(conn.query_row(
        "SELECT NOT EXISTS(SELECT 1 FROM conflicted_uploads WHERE upload_id = ?1)",
        [id],
        |row| row.get(0),
    )?)
}

/// Only one session of a path can become its file, so a path promises the growth of its largest.
pub(crate) fn pending_bytes(conn: &Connection) -> ApiResult<u64> {
    let mut stmt = conn.prepare(
        "SELECT MAX(MAX(uploads.size_bytes) - COALESCE(files.size_bytes, 0), 0)
         FROM uploads LEFT JOIN files ON uploads.path = files.path
         WHERE NOT EXISTS (SELECT 1 FROM conflicted_uploads WHERE upload_id = uploads.id)
         GROUP BY uploads.path",
    )?;
    let mut values = stmt.query_map([], |row| row.get::<_, u64>(0))?;
    values.try_fold(0_u64, |sum, size| Ok(sum.saturating_add(size?)))
}
