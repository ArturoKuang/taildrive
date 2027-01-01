//! Write preconditions. Callers evaluate them inside the transaction that commits the change, so
//! no other device can slip in between the check and the write.

use axum::http::HeaderMap;
use serde_json::json;
use taildrive_core::{models::FileType, path::DrivePath};

use crate::{
    db::Entry,
    error::{ApiError, ApiResult},
};

/// `If-Match` and `If-None-Match`. The default has no condition, which is what clients that
/// predate a header send.
#[derive(Clone, Debug, Default)]
pub(crate) struct Precondition {
    if_match: Option<Tags>,
    if_none_match: Option<Tags>,
}

impl Precondition {
    pub(crate) fn from_headers(headers: &HeaderMap) -> ApiResult<Self> {
        Ok(Self {
            if_match: Tags::from_headers(headers, "if-match")?,
            if_none_match: Tags::from_headers(headers, "if-none-match")?,
        })
    }

    pub(crate) fn check(&self, path: &DrivePath, current: Option<&Entry>) -> ApiResult<()> {
        // RFC 9110: `If-Match` compares strongly, so a weak tag never matches.
        let message = if self
            .if_match
            .as_ref()
            .is_some_and(|tags| !tags.matches(current, false))
        {
            "If-Match does not match the current version"
        } else if self
            .if_none_match
            .as_ref()
            .is_some_and(|tags| tags.matches(current, true))
        {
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

#[derive(Clone, Debug)]
enum Tags {
    /// `*`
    Any,
    List(Vec<Tag>),
}

#[derive(Clone, Debug)]
struct Tag {
    value: String,
    weak: bool,
}

impl Tags {
    /// Repeated headers are one list. A value outside the grammar is an error: guessing its meaning
    /// could let through a write that the client asked the server to stop.
    fn from_headers(headers: &HeaderMap, name: &str) -> ApiResult<Option<Self>> {
        if !headers.contains_key(name) {
            return Ok(None);
        }
        let lines: Result<Vec<_>, _> = headers.get_all(name).iter().map(|v| v.to_str()).collect();
        lines
            .ok()
            .and_then(|lines| Self::parse(&lines.join(",")))
            .map(Some)
            .ok_or_else(|| ApiError::bad(format!("invalid {name} header")))
    }

    fn parse(list: &str) -> Option<Self> {
        if list.trim() == "*" {
            return Some(Self::Any);
        }
        let mut tags = Vec::new();
        let mut rest = list;
        loop {
            let (tag, after) = Tag::parse(rest.trim_start())?;
            tags.push(tag);
            let after = after.trim();
            if after.is_empty() {
                return Some(Self::List(tags));
            }
            rest = after.strip_prefix(',')?;
        }
    }

    /// A file answers to its SHA-256, which is also its ETag. A folder has no ETag, so it answers
    /// to its `id`, which a file that replaces the folder never shares.
    fn matches(&self, current: Option<&Entry>, allow_weak: bool) -> bool {
        let Some(Entry { item, .. }) = current else {
            return false;
        };
        let names = |tag: &Tag| match item.kind {
            FileType::File => item
                .sha256
                .as_deref()
                .is_some_and(|sha| sha.eq_ignore_ascii_case(&tag.value)),
            FileType::Folder => item.id == tag.value,
        };
        match self {
            Self::Any => true,
            Self::List(tags) => tags
                .iter()
                .any(|tag| (allow_weak || !tag.weak) && names(tag)),
        }
    }
}

impl Tag {
    /// The first tag in `text`, and what follows it.
    fn parse(text: &str) -> Option<(Self, &str)> {
        let (weak, text) = match text.strip_prefix("W/") {
            Some(text) => (true, text),
            None => (false, text),
        };
        let (value, after) = match text.strip_prefix('"') {
            Some(quoted) => quoted.split_once('"')?,
            // Older clients may send a bare SHA-256.
            None if !weak => text
                .split_at_checked(64)
                .filter(|(value, _)| value.bytes().all(|byte| byte.is_ascii_hexdigit()))?,
            None => return None,
        };
        let valid = !value.is_empty() && value.bytes().all(|byte| byte.is_ascii_graphic());
        let value = value.to_owned();
        valid.then_some((Self { value, weak }, after))
    }
}
