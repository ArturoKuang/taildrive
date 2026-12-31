use std::collections::HashMap;

use axum::{
    Json,
    extract::{Query, State, rejection::QueryRejection},
};
use base64::{Engine as _, engine::general_purpose::URL_SAFE};
use rusqlite::{Connection, params};
use serde::Deserialize;
use taildrive_core::models::{FileItem, FileType, ListTreeResponse, SyncMode};

use crate::{
    App,
    error::{ApiError, ApiResult},
    sync_mode,
};

const TREE_META_SCHEMA: &str = "
CREATE TABLE IF NOT EXISTS drive_meta (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    change_seq INTEGER NOT NULL DEFAULT 1
);
INSERT OR IGNORE INTO drive_meta (singleton, change_seq) VALUES (1, 1);
CREATE TRIGGER IF NOT EXISTS files_insert_change_seq AFTER INSERT ON files BEGIN
    UPDATE drive_meta SET change_seq = change_seq + 1 WHERE singleton = 1;
END;
CREATE TRIGGER IF NOT EXISTS files_update_change_seq AFTER UPDATE ON files BEGIN
    UPDATE drive_meta SET change_seq = change_seq + 1 WHERE singleton = 1;
END;
CREATE TRIGGER IF NOT EXISTS files_delete_change_seq AFTER DELETE ON files BEGIN
    UPDATE drive_meta SET change_seq = change_seq + 1 WHERE singleton = 1;
END;
";

pub(crate) fn ensure_schema(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute_batch(TREE_META_SCHEMA)
}

pub(crate) fn current_change_seq(conn: &Connection) -> ApiResult<u64> {
    let seq: i64 = conn.query_row(
        "SELECT change_seq FROM drive_meta WHERE singleton = 1",
        [],
        |row| row.get(0),
    )?;
    Ok(seq.max(0) as u64)
}

struct RawRow {
    id: String,
    name: String,
    path: String,
    kind: FileType,
    size_bytes: u64,
    mime: Option<String>,
    sha256: Option<String>,
    version: u64,
    updated_at: String,
    explicit_mode: Option<SyncMode>,
}

/// Returns up to `limit` items after `after` (lexicographical path order) along with the
/// exact `change_seq` observed under the SQLite connection lock.
///
/// Computes inherited `sync_mode`, `folder_bytes`, and `folder_file_count` in a single O(N)
/// scan in memory instead of O(folders) SQLite range queries.
pub(crate) fn list_tree(
    conn: &Connection,
    after: &str,
    limit: usize,
) -> ApiResult<(Vec<FileItem>, u64)> {
    let change_seq = current_change_seq(conn)?;
    let mut stmt = conn.prepare_cached(
        "SELECT id, name, path, type, size_bytes, mime, sha256, version, updated_at, sync_mode
         FROM files ORDER BY path",
    )?;
    let mut rows = stmt.query(params![])?;

    let mut explicit_modes: HashMap<String, SyncMode> = HashMap::new();
    let mut folder_stats: HashMap<String, (u64, u64)> = HashMap::new();
    let mut page_rows: Vec<RawRow> = Vec::with_capacity(limit.min(1024));

    while let Some(row) = rows.next()? {
        let path: String = row.get(2)?;
        let kind = match row.get_ref(3)?.as_str().map_err(|err| {
            rusqlite::Error::FromSqlConversionFailure(3, rusqlite::types::Type::Text, Box::new(err))
        })? {
            "file" => FileType::File,
            _ => FileType::Folder,
        };
        let size_bytes: u64 = row.get(4)?;
        let explicit_raw: Option<String> = row.get(9)?;
        let explicit_mode = sync_mode::parse_column(explicit_raw.as_deref());

        if kind == FileType::Folder {
            if let Some(mode) = explicit_mode {
                explicit_modes.insert(path.clone(), mode);
            }
        } else {
            for (slash_idx, _) in path.match_indices('/') {
                let ancestor = &path[..slash_idx];
                if let Some((bytes, count)) = folder_stats.get_mut(ancestor) {
                    *bytes = bytes.saturating_add(size_bytes);
                    *count = count.saturating_add(1);
                } else {
                    folder_stats.insert(ancestor.to_owned(), (size_bytes, 1));
                }
            }
        }

        if path.as_str() > after && page_rows.len() < limit {
            page_rows.push(RawRow {
                id: row.get(0)?,
                name: row.get(1)?,
                path,
                kind,
                size_bytes,
                mime: row.get(5)?,
                sha256: row.get(6)?,
                version: row.get(7)?,
                updated_at: row.get(8)?,
                explicit_mode,
            });
        }
    }

    let mut items = Vec::with_capacity(page_rows.len());
    for raw in page_rows {
        let inherited = resolve_inherited(&raw.path, &explicit_modes);
        let (mode, mode_inherited) = sync_mode::resolve(raw.explicit_mode, inherited);
        let (folder_bytes, folder_file_count) = if raw.kind == FileType::Folder {
            let (bytes, count) = folder_stats.get(&raw.path).copied().unwrap_or((0, 0));
            (Some(bytes), Some(count))
        } else {
            (None, None)
        };
        let etag = raw.sha256.as_ref().map(|hash| format!("\"{hash}\""));
        items.push(FileItem {
            id: raw.id,
            name: raw.name,
            path: raw.path,
            kind: raw.kind,
            size_bytes: raw.size_bytes,
            mime: raw.mime,
            sha256: raw.sha256,
            version: raw.version,
            etag,
            updated_at: raw.updated_at,
            sync_mode: mode,
            sync_mode_inherited: mode_inherited,
            folder_bytes,
            folder_file_count,
        });
    }

    Ok((items, change_seq))
}

fn resolve_inherited(path: &str, explicit_modes: &HashMap<String, SyncMode>) -> SyncMode {
    if explicit_modes.is_empty() {
        return SyncMode::Offline;
    }
    let mut current = path;
    while let Some((parent, _)) = current.rsplit_once('/') {
        if let Some(&mode) = explicit_modes.get(parent) {
            return mode;
        }
        current = parent;
    }
    SyncMode::Offline
}

#[derive(Deserialize)]
pub(crate) struct ListTreeQuery {
    cursor: Option<String>,
    limit: Option<usize>,
}

pub(crate) async fn handle_list_tree(
    State(app): State<App>,
    query: Result<Query<ListTreeQuery>, QueryRejection>,
) -> ApiResult<Json<ListTreeResponse>> {
    let Query(query) = query.map_err(|error| ApiError::bad(error.body_text()))?;
    let limit = query.limit.unwrap_or(2000);
    if !(1..=5000).contains(&limit) {
        return Err(ApiError::bad("limit must be between 1 and 5000"));
    }
    let cursor = match query.cursor.as_deref() {
        None | Some("") => String::new(),
        Some(raw) => {
            let bytes = URL_SAFE
                .decode(raw)
                .map_err(|_| ApiError::bad("invalid cursor"))?;
            String::from_utf8(bytes).map_err(|_| ApiError::bad("invalid cursor"))?
        }
    };
    let (mut items, change_seq) = app
        .state
        .drive
        .db
        .run(move |conn| list_tree(conn, &cursor, limit + 1))
        .await?;
    let next_cursor = if items.len() > limit {
        items.truncate(limit);
        items.last().map(|item| URL_SAFE.encode(&item.path))
    } else {
        None
    };
    Ok(Json(ListTreeResponse {
        items,
        next_cursor,
        change_seq,
    }))
}

#[cfg(test)]
mod tests {
    use rusqlite::Connection;
    use taildrive_core::path::{DrivePath, parse_path};

    use super::*;
    use crate::db::{self, WriteFile};

    fn setup_db() -> Connection {
        let conn = Connection::open_in_memory().unwrap();
        conn.execute_batch(
            "CREATE TABLE files (
                id TEXT PRIMARY KEY,
                path TEXT NOT NULL UNIQUE,
                parent_path TEXT NOT NULL,
                name TEXT NOT NULL,
                type TEXT NOT NULL CHECK (type IN ('file', 'folder')),
                object_key TEXT,
                size_bytes INTEGER NOT NULL DEFAULT 0,
                mime TEXT,
                sha256 TEXT,
                version INTEGER NOT NULL DEFAULT 1,
                updated_at TEXT NOT NULL
            );
            CREATE INDEX files_parent_path ON files (parent_path, path);
            CREATE TABLE usage (singleton INTEGER PRIMARY KEY CHECK (singleton = 1), used_bytes INTEGER NOT NULL);
            INSERT INTO usage VALUES (1, 0);
            CREATE TABLE garbage (object_key TEXT PRIMARY KEY);",
        )
        .unwrap();
        sync_mode::ensure_schema(&conn).unwrap();
        ensure_schema(&conn).unwrap();
        conn
    }

    fn walk_recursive(conn: &Connection) -> Vec<FileItem> {
        let mut all = Vec::new();
        let mut stack = vec![DrivePath::ROOT];
        while let Some(folder) = stack.pop() {
            let items = db::list(conn, &folder, String::new(), 1000).unwrap();
            for item in items {
                if item.kind == FileType::Folder {
                    stack.push(parse_path(&item.path).unwrap());
                }
                all.push(item);
            }
        }
        all.sort_by(|a, b| a.path.cmp(&b.path));
        all
    }

    #[test]
    fn list_tree_matches_recursive_list_and_tracks_change_seq() {
        let mut conn = setup_db();
        let seq0 = current_change_seq(&conn).unwrap();

        db::create_folder(&conn, &parse_path("s23").unwrap()).unwrap();
        db::create_folder(&conn, &parse_path("s23/DCIM").unwrap()).unwrap();
        db::create_folder(&conn, &parse_path("s23-extra").unwrap()).unwrap();
        db::create_folder(&conn, &parse_path("s23 notes").unwrap()).unwrap();
        let sha_a = "a".repeat(64);
        let sha_b = "b".repeat(64);
        let sha_c = "c".repeat(64);
        db::write_file(
            &conn,
            &WriteFile {
                path: parse_path("s23/DCIM/photo.jpg").unwrap(),
                size: 1200,
                sha256: sha_a,
                mime: "image/jpeg".into(),
                condition: Default::default(),
            },
            "obj1",
            None,
        )
        .unwrap();
        db::write_file(
            &conn,
            &WriteFile {
                path: parse_path("s23-extra/readme.md").unwrap(),
                size: 300,
                sha256: sha_b,
                mime: "text/markdown".into(),
                condition: Default::default(),
            },
            "obj2",
            None,
        )
        .unwrap();
        db::write_file(
            &conn,
            &WriteFile {
                path: parse_path("s23/DCIM/override.txt").unwrap(),
                size: 50,
                sha256: sha_c,
                mime: "text/plain".into(),
                condition: Default::default(),
            },
            "obj3",
            None,
        )
        .unwrap();

        let seq1 = current_change_seq(&conn).unwrap();
        assert!(seq1 > seq0);

        sync_mode::set_mode(&mut conn, &parse_path("s23").unwrap(), SyncMode::OnlineOnly).unwrap();
        sync_mode::set_mode(
            &mut conn,
            &parse_path("s23/DCIM/override.txt").unwrap(),
            SyncMode::Offline,
        )
        .unwrap();

        let seq2 = current_change_seq(&conn).unwrap();
        assert!(seq2 > seq1);

        let expected = walk_recursive(&conn);
        // Paginate with tiny page size=2 to verify cursor pagination + exact field parity.
        let mut got = Vec::new();
        let mut after = String::new();
        loop {
            let (mut page, seq) = list_tree(&conn, &after, 3).unwrap();
            assert_eq!(seq, seq2);
            let has_more = page.len() > 2;
            if has_more {
                page.truncate(2);
                after = page.last().unwrap().path.clone();
            }
            got.extend(page);
            if !has_more {
                break;
            }
        }
        assert_eq!(got, expected);

        // Delete advances change_seq too.
        db::delete_tree(
            &conn,
            &parse_path("s23-extra").unwrap(),
            true,
            &Default::default(),
        )
        .unwrap();
        let seq3 = current_change_seq(&conn).unwrap();
        assert!(seq3 > seq2);
    }
}
