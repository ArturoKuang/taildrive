//! Write preconditions. Callers evaluate them inside the transaction that commits the change, so
//! no other device can slip in between the check and the write.

use axum::http::HeaderMap;
use serde_json::json;
use taildrive_core::{models::FileType, path::DrivePath};

use crate::{
    api::header_text,
    db::Entry,
    error::{ApiError, ApiResult},
};

/// `If-Match` and `If-None-Match`. The default has no condition, which is what clients that
/// predate a header send.
#[derive(Clone, Debug, Default)]
pub(crate) struct Precondition {
    if_match: Option<String>,
    if_none_match: Option<String>,
}

impl Precondition {
    pub(crate) fn from_headers(headers: &HeaderMap) -> ApiResult<Self> {
        Ok(Self {
            if_match: header_text(headers, "if-match")?.map(str::to_owned),
            if_none_match: header_text(headers, "if-none-match")?.map(str::to_owned),
        })
    }

    pub(crate) fn check(&self, path: &DrivePath, current: Option<&Entry>) -> ApiResult<()> {
        let matches = |tags: &str| current.is_some_and(|entry| tags_match(tags, entry));
        let message = if self.if_match.as_deref().is_some_and(|tags| !matches(tags)) {
            "If-Match does not match the current version"
        } else if self.if_none_match.as_deref().is_some_and(matches) {
            "If-None-Match matches the current version"
        } else {
            return Ok(());
        };
        Err(ApiError::conflict(message).details(json!({
            "path": path.as_str(),
            "current_etag": current.and_then(|entry| entry.item.etag.as_deref()),
        })))
    }
}

/// `tags` is `*` or a comma-separated list. A file answers to its ETag or bare SHA-256. A folder
/// has neither, so it answers to its `id`, which a file that replaces the folder never shares.
fn tags_match(tags: &str, entry: &Entry) -> bool {
    let item = &entry.item;
    tags.trim() == "*"
        || tags.split(',').map(str::trim).any(|tag| match item.kind {
            FileType::File => {
                Some(tag) == item.etag.as_deref() || Some(tag) == item.sha256.as_deref()
            }
            FileType::Folder => tag.trim_matches('"') == item.id,
        })
}
