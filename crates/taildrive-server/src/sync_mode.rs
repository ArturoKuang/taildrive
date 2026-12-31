use rusqlite::{Connection, OptionalExtension, params};
use taildrive_core::{
    models::{FileType, SetSyncModeResponse, SyncMode},
    path::DrivePath,
};

use crate::{
    db,
    error::{ApiError, ApiResult},
};

pub(crate) fn ensure_schema(conn: &Connection) -> rusqlite::Result<()> {
    let mut stmt = conn.prepare("PRAGMA table_info(files)")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let name: String = row.get(1)?;
        if name == "sync_mode" {
            return Ok(());
        }
    }
    conn.execute_batch(
        "ALTER TABLE files ADD COLUMN sync_mode TEXT CHECK (sync_mode IN ('offline', 'online_only'));",
    )
}

pub(crate) fn parse_column(raw: Option<&str>) -> Option<SyncMode> {
    match raw {
        Some("online_only") => Some(SyncMode::OnlineOnly),
        Some("offline") => Some(SyncMode::Offline),
        _ => None,
    }
}

pub(crate) fn as_column(mode: SyncMode) -> &'static str {
    match mode {
        SyncMode::Offline => "offline",
        SyncMode::OnlineOnly => "online_only",
    }
}

pub(crate) fn resolve(explicit: Option<SyncMode>, inherited: SyncMode) -> (SyncMode, bool) {
    match explicit {
        Some(mode) => (mode, false),
        None => (inherited, true),
    }
}

pub(crate) fn inherited_mode_for_folder(
    conn: &Connection,
    folder: &DrivePath,
) -> ApiResult<SyncMode> {
    if folder.is_root() {
        return Ok(SyncMode::Offline);
    }
    let mut chain = folder.ancestors();
    chain.push(folder.clone());
    let mut stmt = conn.prepare_cached("SELECT sync_mode FROM files WHERE path = ?1")?;
    for candidate in chain.iter().rev() {
        let raw: Option<Option<String>> = stmt
            .query_row([candidate.as_str()], |row| row.get(0))
            .optional()?;
        if let Some(Some(value)) = raw
            && let Some(mode) = parse_column(Some(&value))
        {
            return Ok(mode);
        }
    }
    Ok(SyncMode::Offline)
}

pub(crate) fn inherited_mode_for_path(conn: &Connection, path: &DrivePath) -> ApiResult<SyncMode> {
    inherited_mode_for_folder(conn, &path.parent())
}

pub(crate) fn folder_stats(conn: &Connection, path: &str) -> rusqlite::Result<(u64, u64)> {
    let lower = format!("{path}/");
    let upper = format!("{path}0");
    conn.query_row(
        "SELECT COALESCE(SUM(size_bytes), 0), COUNT(*) FROM files
         WHERE type = 'file' AND path >= ?1 AND path < ?2",
        params![lower, upper],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}

pub(crate) fn populate_folder_stats(
    conn: &Connection,
    item: &mut taildrive_core::models::FileItem,
) -> ApiResult<()> {
    if item.kind == FileType::Folder {
        let (bytes, count) = folder_stats(conn, &item.path)?;
        item.folder_bytes = Some(bytes);
        item.folder_file_count = Some(count);
    }
    Ok(())
}

/// Check the current tree in the same transaction that removes it.
pub(crate) fn check_delete(
    tx: &rusqlite::Transaction<'_>,
    path: &DrivePath,
    recursive: bool,
    sync_mode_aware: bool,
) -> ApiResult<()> {
    if !sync_mode_aware && touches_online_only(tx, path, recursive)? {
        return Err(ApiError::new(
            axum::http::StatusCode::CONFLICT,
            "ERR_CLIENT_OUTDATED",
            "this file or folder is online-only; update TailDrive before deleting it",
        ));
    }
    Ok(())
}

/// Returns `true` if `path` itself is effectively `online_only` or (when `recursive`)
/// any descendant inside `path` is explicitly marked `online_only`.
fn touches_online_only(
    conn: &Connection,
    path: &DrivePath,
    recursive: bool,
) -> ApiResult<bool> {
    let Some(entry) = db::get(conn, path)? else {
        return Ok(false);
    };
    if entry.item.sync_mode == SyncMode::OnlineOnly {
        return Ok(true);
    }
    if recursive && entry.item.kind == FileType::Folder {
        let lower = format!("{path}/");
        let upper = format!("{path}0");
        let found: Option<i64> = conn
            .query_row(
                "SELECT 1 FROM files WHERE sync_mode = 'online_only' AND path >= ?1 AND path < ?2 LIMIT 1",
                params![lower, upper],
                |row| row.get(0),
            )
            .optional()?;
        return Ok(found.is_some());
    }
    Ok(false)
}

pub(crate) fn set_mode(
    conn: &mut Connection,
    path: &DrivePath,
    mode: SyncMode,
) -> ApiResult<SetSyncModeResponse> {
    let tx = conn.transaction()?;
    let entry = db::require(&tx, path)?;
    let parent_mode = inherited_mode_for_path(&tx, path)?;
    let stored = if mode == parent_mode {
        None
    } else {
        Some(as_column(mode))
    };
    tx.execute(
        "UPDATE files SET sync_mode = ?1 WHERE path = ?2",
        params![stored, path.as_str()],
    )?;

    let affected_count = if entry.item.kind == FileType::Folder {
        let lower = format!("{path}/");
        let upper = format!("{path}0");
        tx.execute(
            "UPDATE files SET sync_mode = NULL WHERE path >= ?1 AND path < ?2",
            params![lower, upper],
        )?;
        let descendants: u64 = tx.query_row(
            "SELECT COUNT(*) FROM files WHERE path >= ?1 AND path < ?2",
            params![lower, upper],
            |row| row.get(0),
        )?;
        descendants.saturating_add(1)
    } else {
        1
    };

    let item = db::require(&tx, path)?.item;
    tx.commit()?;
    Ok(SetSyncModeResponse {
        item,
        affected_count,
    })
}
