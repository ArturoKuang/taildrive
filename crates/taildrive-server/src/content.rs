use std::ops::Range;

use axum::{
    Extension, Json,
    body::Body,
    extract::{
        Path, Query, State,
        rejection::{JsonRejection, PathRejection, QueryRejection},
    },
    http::{HeaderMap, HeaderValue, StatusCode, header, response::Builder},
    response::{IntoResponse, Response},
};
use serde::Deserialize;
use taildrive_core::path::parse_path;

use crate::{
    App,
    error::{ApiError, ApiResult},
    storage::ByteStream,
    stream_engine::OpenOutcome,
};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum CachePolicy {
    /// Public share links: never cache so revocation/expiry takes effect immediately.
    NoStore,
    /// Authenticated path-only download: cacheable by player/browser with ETag revalidation.
    Revalidate,
    /// Authenticated content-versioned URL (`?v=<matching-sha256>`): immutable client cache.
    Immutable,
}

impl CachePolicy {
    fn header_value(self) -> HeaderValue {
        match self {
            Self::NoStore => HeaderValue::from_static("private, no-store"),
            Self::Revalidate => HeaderValue::from_static("private, no-cache"),
            Self::Immutable => HeaderValue::from_static("private, max-age=31536000, immutable"),
        }
    }

    pub(crate) fn for_content(version_param: Option<&str>, sha256: Option<&str>) -> Self {
        match (version_param, sha256) {
            (Some(v), Some(sha)) if !v.is_empty() && v.eq_ignore_ascii_case(sha) => Self::Immutable,
            _ => Self::Revalidate,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Disposition {
    Attachment,
    Inline,
}

impl Disposition {
    pub(crate) fn from_query(
        disposition: Option<&str>,
        inline: Option<&str>,
        mime: Option<&str>,
    ) -> Self {
        let wants_inline = disposition.is_some_and(|v| v.eq_ignore_ascii_case("inline"))
            || inline.is_some_and(|v| v == "1" || v.eq_ignore_ascii_case("true"));
        if wants_inline && is_safe_inline_mime(mime) {
            Self::Inline
        } else {
            Self::Attachment
        }
    }
}

fn is_safe_inline_mime(mime: Option<&str>) -> bool {
    let lower = mime
        .unwrap_or("")
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    if lower == "image/svg+xml" {
        return false;
    }
    lower.starts_with("video/")
        || lower.starts_with("audio/")
        || lower.starts_with("image/")
        || lower == "application/pdf"
        || lower == "text/plain"
}

pub(crate) fn matches_if_none_match(headers: &HeaderMap, etag: Option<&str>) -> bool {
    let Some(etag) = etag.filter(|e| !e.is_empty()) else {
        return false;
    };
    let Some(raw) = headers
        .get(header::IF_NONE_MATCH)
        .and_then(|value| value.to_str().ok())
    else {
        return false;
    };
    raw.split(',').map(str::trim).any(|candidate| {
        candidate == "*" || candidate == etag || candidate.strip_prefix("W/") == Some(etag)
    })
}

/// RFC 9110 §13.1.5: honor `Range` only when `If-Range` is absent or matches the current ETag.
pub(crate) fn honor_range(headers: &HeaderMap, etag: Option<&str>) -> bool {
    let Some(if_range) = headers.get(header::IF_RANGE) else {
        return true;
    };
    let (Ok(candidate), Some(etag)) = (if_range.to_str(), etag) else {
        return false;
    };
    candidate.trim() == etag
}

pub(crate) fn byte_range(headers: &HeaderMap, size: u64) -> ApiResult<Option<Range<u64>>> {
    let mut values = headers.get_all(header::RANGE).iter();
    let Some(value) = values.next() else {
        return Ok(None);
    };
    if values.next().is_some() {
        return Err(ApiError::range(size));
    }
    let value = value.to_str().map_err(|_| ApiError::range(size))?;
    parse_range(value, size)
        .map(Some)
        .ok_or_else(|| ApiError::range(size))
}

fn parse_range(value: &str, size: u64) -> Option<Range<u64>> {
    let (unit, bounds) = value.trim().split_once('=')?;
    if size == 0 || !unit.eq_ignore_ascii_case("bytes") {
        return None;
    }
    let (first, last) = bounds.split_once('-')?;
    let start = if first.is_empty() {
        size.saturating_sub(decimal(last)?)
    } else {
        decimal(first)?
    };
    let end = if first.is_empty() || last.is_empty() {
        size
    } else {
        decimal(last)?.saturating_add(1).min(size)
    };
    (start < end).then_some(start..end)
}

fn decimal(s: &str) -> Option<u64> {
    if s.is_empty() || !s.bytes().all(|byte| byte.is_ascii_digit()) {
        return None;
    }
    // A huge suffix/end may still select a valid range.
    Some(s.bytes().fold(0_u64, |n, b| {
        n.saturating_mul(10).saturating_add(u64::from(b - b'0'))
    }))
}

fn filename_parameter(name: &str, disposition: Disposition) -> String {
    use std::fmt::Write as _;

    let prefix = match disposition {
        Disposition::Attachment => "attachment; filename*=UTF-8''",
        Disposition::Inline => "inline; filename*=UTF-8''",
    };
    let mut encoded = String::from(prefix);
    for b in name.bytes() {
        if b.is_ascii_alphanumeric() || b"!#$&+-.^_`|~".contains(&b) {
            encoded.push(char::from(b));
        } else {
            write!(encoded, "%{b:02X}").expect("writing to a String");
        }
    }
    encoded
}

fn base_headers(
    item: &taildrive_core::models::FileItem,
    cache_policy: CachePolicy,
    disposition: Disposition,
) -> Builder {
    Response::builder()
        .header(
            header::CONTENT_TYPE,
            item.mime.as_deref().unwrap_or("application/octet-stream"),
        )
        .header(header::ETAG, item.etag.as_deref().unwrap_or_default())
        .header(
            "x-content-sha256",
            item.sha256.as_deref().unwrap_or_default(),
        )
        .header(header::ACCEPT_RANGES, "bytes")
        .header(
            header::CONTENT_DISPOSITION,
            filename_parameter(&item.name, disposition),
        )
        .header(header::X_CONTENT_TYPE_OPTIONS, "nosniff")
        .header(header::CACHE_CONTROL, cache_policy.header_value())
}

pub(crate) fn download(
    entry: crate::db::Entry,
    range: Option<Range<u64>>,
    stream: ByteStream,
    cache_policy: CachePolicy,
    disposition: Disposition,
) -> ApiResult<Response> {
    let item = entry.item;
    let mut response = base_headers(&item, cache_policy, disposition);
    response = if let Some(range) = range {
        response
            .status(StatusCode::PARTIAL_CONTENT)
            .header(
                header::CONTENT_RANGE,
                format!(
                    "bytes {}-{}/{}",
                    range.start,
                    range.end - 1,
                    item.size_bytes
                ),
            )
            .header(header::CONTENT_LENGTH, range.end - range.start)
    } else {
        response.header(header::CONTENT_LENGTH, item.size_bytes)
    };
    response
        .body(Body::from_stream(stream))
        .map_err(ApiError::internal)
}

pub(crate) fn head(
    entry: crate::db::Entry,
    cache_policy: CachePolicy,
    disposition: Disposition,
) -> ApiResult<Response> {
    let item = entry.item;
    base_headers(&item, cache_policy, disposition)
        .status(StatusCode::OK)
        .header(header::CONTENT_LENGTH, item.size_bytes)
        .body(Body::empty())
        .map_err(ApiError::internal)
}

pub(crate) fn not_modified(
    entry: crate::db::Entry,
    cache_policy: CachePolicy,
) -> ApiResult<Response> {
    Response::builder()
        .status(StatusCode::NOT_MODIFIED)
        .header(header::ETAG, entry.item.etag.as_deref().unwrap_or_default())
        .header(
            "x-content-sha256",
            entry.item.sha256.as_deref().unwrap_or_default(),
        )
        .header(header::CACHE_CONTROL, cache_policy.header_value())
        .body(Body::empty())
        .map_err(ApiError::internal)
}

pub(crate) fn serve_outcome(
    outcome: OpenOutcome,
    version_param: Option<&str>,
    disposition_param: Option<&str>,
    inline_param: Option<&str>,
    is_share: bool,
) -> ApiResult<Response> {
    match outcome {
        OpenOutcome::NotModified(entry) => {
            let cache = if is_share {
                CachePolicy::NoStore
            } else {
                CachePolicy::for_content(version_param, entry.item.sha256.as_deref())
            };
            not_modified(entry, cache)
        }
        OpenOutcome::Stream(entry, range, stream) => {
            let cache = if is_share {
                CachePolicy::NoStore
            } else {
                CachePolicy::for_content(version_param, entry.item.sha256.as_deref())
            };
            let disposition = if is_share {
                Disposition::Attachment
            } else {
                Disposition::from_query(disposition_param, inline_param, entry.item.mime.as_deref())
            };
            download(entry, range, stream, cache, disposition)
        }
    }
}

pub(crate) fn serve_head(
    entry: crate::db::Entry,
    headers: &HeaderMap,
    version_param: Option<&str>,
    disposition_param: Option<&str>,
    inline_param: Option<&str>,
    is_share: bool,
) -> ApiResult<Response> {
    let cache = if is_share {
        CachePolicy::NoStore
    } else {
        CachePolicy::for_content(version_param, entry.item.sha256.as_deref())
    };
    if matches_if_none_match(headers, entry.item.etag.as_deref()) {
        return not_modified(entry, cache);
    }
    let disposition = if is_share {
        Disposition::Attachment
    } else {
        Disposition::from_query(disposition_param, inline_param, entry.item.mime.as_deref())
    };
    head(entry, cache, disposition)
}

#[derive(Deserialize)]
pub(crate) struct ContentQuery {
    path: Option<String>,
    v: Option<String>,
    disposition: Option<String>,
    inline: Option<String>,
}

pub(crate) async fn get_content(
    State(app): State<App>,
    query: Result<Query<ContentQuery>, QueryRejection>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let Query(q) = query.map_err(|error| ApiError::bad(error.body_text()))?;
    let path = parse_path(q.path.as_deref().unwrap_or_default())?;
    let outcome = app.state.drive.open_file(path, &headers).await?;
    serve_outcome(
        outcome,
        q.v.as_deref(),
        q.disposition.as_deref(),
        q.inline.as_deref(),
        false,
    )
}

pub(crate) async fn head_content(
    State(app): State<App>,
    query: Result<Query<ContentQuery>, QueryRejection>,
    headers: HeaderMap,
) -> ApiResult<Response> {
    let Query(q) = query.map_err(|error| ApiError::bad(error.body_text()))?;
    let path = parse_path(q.path.as_deref().unwrap_or_default())?;
    let entry = app.state.drive.head_file(path).await?;
    serve_head(
        entry,
        &headers,
        q.v.as_deref(),
        q.disposition.as_deref(),
        q.inline.as_deref(),
        false,
    )
}

#[derive(Deserialize)]
pub(crate) struct StreamTicketRequest {
    path: String,
    ttl_seconds: Option<u64>,
}

pub(crate) async fn create_stream_ticket(
    State(app): State<App>,
    payload: Result<Json<StreamTicketRequest>, JsonRejection>,
) -> ApiResult<impl IntoResponse> {
    let Json(req) = payload.map_err(|error| ApiError::bad(error.body_text()))?;
    let path = parse_path(&req.path)?;
    let _ = app.state.drive.head_file(path.clone()).await?;
    let (ticket, exp) = app
        .state
        .stream_signer
        .issue(path.as_str(), req.ttl_seconds);
    Ok((
        [(header::CACHE_CONTROL, "private, no-store")],
        Json(serde_json::json!({ "ticket": ticket, "expires_at_unix": exp })),
    ))
}

/// Marks only successful share responses, including ranges and revalidation.
#[derive(Clone)]
pub(crate) struct SharedFile;

pub(crate) async fn get_share(
    State(app): State<App>,
    path: Result<Path<String>, PathRejection>,
    headers: HeaderMap,
) -> ApiResult<impl IntoResponse> {
    let Path(token) = path.map_err(|error| ApiError::bad(error.body_text()))?;
    let outcome = app.state.drive.open_share(token, &headers).await?;
    let response = serve_outcome(outcome, None, None, None, true)?;
    Ok((Extension(SharedFile), response))
}

pub(crate) async fn head_share(
    State(app): State<App>,
    path: Result<Path<String>, PathRejection>,
    headers: HeaderMap,
) -> ApiResult<impl IntoResponse> {
    let Path(token) = path.map_err(|error| ApiError::bad(error.body_text()))?;
    let entry = app.state.drive.head_share(token).await?;
    let response = serve_head(entry, &headers, None, None, None, true)?;
    Ok((Extension(SharedFile), response))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn range_edges() {
        assert_eq!(parse_range("bytes=2-4", 10), Some(2..5));
        assert_eq!(parse_range("bytes=2-", 10), Some(2..10));
        assert_eq!(parse_range("bytes=-2", 10), Some(8..10));
        assert_eq!(
            parse_range("bytes=1-9999999999999999999999", 10),
            Some(1..10)
        );
        assert_eq!(
            parse_range("bytes=-9999999999999999999999", 10),
            Some(0..10)
        );
        for value in [
            "bytes=10-",
            "bytes=-0",
            "bytes=-",
            "bytes=+1-2",
            "bytes=1-2,3-4",
            "bytes=4-3",
            "chars=0-1",
        ] {
            assert_eq!(parse_range(value, 10), None, "{value}");
        }
        assert_eq!(parse_range("bytes=0-0", 0), None);
    }

    #[test]
    fn conditional_and_inline_disposition_rules() {
        let mut h = HeaderMap::new();
        h.insert(header::IF_NONE_MATCH, "\"abc\", W/\"def\"".parse().unwrap());
        assert!(matches_if_none_match(&h, Some("\"abc\"")));
        assert!(matches_if_none_match(&h, Some("\"def\"")));
        assert!(!matches_if_none_match(&h, Some("\"xyz\"")));

        let mut h2 = HeaderMap::new();
        h2.insert(header::IF_RANGE, "\"abc\"".parse().unwrap());
        assert!(honor_range(&h2, Some("\"abc\"")));
        assert!(!honor_range(&h2, Some("\"other\"")));

        assert_eq!(
            Disposition::from_query(Some("inline"), None, Some("video/mp4")),
            Disposition::Inline
        );
        assert_eq!(
            Disposition::from_query(None, Some("true"), Some("image/png")),
            Disposition::Inline
        );
        assert_eq!(
            Disposition::from_query(Some("inline"), None, Some("image/svg+xml")),
            Disposition::Attachment
        );
        assert_eq!(
            Disposition::from_query(Some("inline"), None, Some("text/html")),
            Disposition::Attachment
        );
    }
}
