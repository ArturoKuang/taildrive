use std::{
    fmt::Write as _,
    time::{SystemTime, UNIX_EPOCH},
};

use axum::{
    Json,
    extract::{State, rejection::JsonRejection},
    http::{Method, StatusCode, Uri, header},
    response::IntoResponse,
};
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use ring::hmac;
use taildrive_core::{
    models::{CreateMediaTicketRequest, MediaTicketResponse},
    path::{DrivePath, parse_path},
};
use time::{OffsetDateTime, format_description::well_known::Rfc3339};

use crate::{
    App, db,
    error::{ApiError, ApiResult},
};

const DEFAULT_TTL_SECONDS: u64 = 900;
const MIN_TTL_SECONDS: u64 = 60;
const MAX_TTL_SECONDS: u64 = 3600;

pub(crate) struct MediaTicketSigner {
    key: hmac::Key,
}

impl MediaTicketSigner {
    pub(crate) fn new_random() -> Self {
        let mut secret = [0_u8; 32];
        rand::fill(&mut secret);
        Self {
            key: hmac::Key::new(hmac::HMAC_SHA256, &secret),
        }
    }

    pub(crate) fn issue(
        &self,
        path: &DrivePath,
        ttl_seconds: Option<u64>,
    ) -> ApiResult<MediaTicketResponse> {
        let ttl = ttl_seconds
            .unwrap_or(DEFAULT_TTL_SECONDS)
            .clamp(MIN_TTL_SECONDS, MAX_TTL_SECONDS);
        let now = unix_now_seconds();
        let exp = now.saturating_add(ttl);
        let msg = signing_message(exp, path.as_str());
        let tag = hmac::sign(&self.key, msg.as_bytes());
        let ticket = format!("{exp}.{}", URL_SAFE_NO_PAD.encode(tag.as_ref()));
        let encoded_path = encode_query_component(path.as_str());
        let encoded_ticket = encode_query_component(&ticket);
        let expires_at = OffsetDateTime::from_unix_timestamp(exp as i64)
            .ok()
            .and_then(|dt| dt.format(&Rfc3339).ok())
            .unwrap_or_else(|| exp.to_string());

        Ok(MediaTicketResponse {
            ticket,
            content_url: format!(
                "/v1/files/content?path={encoded_path}&inline=true&ticket={encoded_ticket}"
            ),
            preview_url: format!(
                "/v1/files/thumbnail?path={encoded_path}&size=1600&ticket={encoded_ticket}"
            ),
            expires_at,
        })
    }

    pub(crate) fn verify_request(&self, method: &Method, uri: &Uri) -> bool {
        if !matches!(*method, Method::GET | Method::HEAD) {
            return false;
        }
        let route = uri.path();
        if !matches!(
            route,
            "/files/content" | "/files/thumbnail" | "/v1/files/content" | "/v1/files/thumbnail"
        ) {
            return false;
        }
        let Some(query) = uri.query() else {
            return false;
        };
        let mut raw_path: Option<String> = None;
        let mut raw_ticket: Option<String> = None;
        for pair in query.split('&') {
            if let Some((key, value)) = pair.split_once('=') {
                if key == "path" {
                    raw_path = decode_query_component(value);
                } else if key == "ticket" {
                    raw_ticket = decode_query_component(value);
                }
            }
        }
        let (Some(path_str), Some(ticket)) = (raw_path, raw_ticket) else {
            return false;
        };
        let Ok(path) = parse_path(&path_str) else {
            return false;
        };
        self.verify(&path, &ticket, unix_now_seconds())
    }

    fn verify(&self, path: &DrivePath, ticket: &str, now_seconds: u64) -> bool {
        let Some((exp_raw, sig_raw)) = ticket.split_once('.') else {
            return false;
        };
        let Ok(exp) = exp_raw.parse::<u64>() else {
            return false;
        };
        if exp <= now_seconds {
            return false;
        }
        let Ok(sig_bytes) = URL_SAFE_NO_PAD.decode(sig_raw) else {
            return false;
        };
        let msg = signing_message(exp, path.as_str());
        hmac::verify(&self.key, msg.as_bytes(), &sig_bytes).is_ok()
    }
}

pub(crate) async fn create_media_ticket(
    State(app): State<App>,
    payload: Result<Json<CreateMediaTicketRequest>, JsonRejection>,
) -> ApiResult<impl IntoResponse> {
    let Json(payload) = payload.map_err(|error| {
        if error.status() == StatusCode::PAYLOAD_TOO_LARGE {
            ApiError::new(
                StatusCode::PAYLOAD_TOO_LARGE,
                "ERR_PAYLOAD_TOO_LARGE",
                error.body_text(),
            )
        } else {
            ApiError::bad(error.body_text())
        }
    })?;
    let path = parse_path(&payload.path)?;
    let check_path = path.clone();
    app.state
        .drive
        .db
        .run(move |conn| db::require(conn, &check_path)?.require_file())
        .await?;
    let ticket = app.state.media_tickets.issue(&path, payload.ttl_seconds)?;
    Ok((
        StatusCode::CREATED,
        [(header::CACHE_CONTROL, "private, no-store")],
        Json(ticket),
    ))
}

fn signing_message(exp: u64, path: &str) -> String {
    format!("v1|{exp}|{path}")
}

fn unix_now_seconds() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn encode_query_component(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for b in raw.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(char::from(b));
        } else {
            let _ = write!(out, "%{b:02X}");
        }
    }
    out
}

fn decode_query_component(raw: &str) -> Option<String> {
    let bytes = raw.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut idx = 0;
    while idx < bytes.len() {
        match bytes[idx] {
            b'+' => {
                out.push(b' ');
                idx += 1;
            }
            b'%' => {
                if idx + 2 >= bytes.len() {
                    return None;
                }
                let hi = hex_nibble(bytes[idx + 1])?;
                let lo = hex_nibble(bytes[idx + 2])?;
                out.push((hi << 4) | lo);
                idx += 3;
            }
            other => {
                out.push(other);
                idx += 1;
            }
        }
    }
    String::from_utf8(out).ok()
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ticket_verifies_only_for_exact_path_route_and_unexpired_window() {
        let signer = MediaTicketSigner::new_random();
        let path = parse_path("Camera Uploads/trip photo +1.heic").unwrap();
        let issued = signer.issue(&path, Some(300)).unwrap();

        let content_uri: Uri = issued.content_url.parse().unwrap();
        let preview_uri: Uri = issued.preview_url.parse().unwrap();
        assert!(signer.verify_request(&Method::GET, &content_uri));
        assert!(signer.verify_request(&Method::HEAD, &content_uri));
        assert!(signer.verify_request(&Method::GET, &preview_uri));

        // Disallowed HTTP methods and routes must fail.
        assert!(!signer.verify_request(&Method::DELETE, &content_uri));
        assert!(!signer.verify_request(&Method::PUT, &content_uri));
        let files_uri: Uri = format!(
            "/files?path=Camera%20Uploads%2Ftrip%20photo%20%2B1.heic&ticket={}",
            issued.ticket
        )
        .parse()
        .unwrap();
        assert!(!signer.verify_request(&Method::GET, &files_uri));

        // Tampered path must fail.
        let other_uri: Uri = format!("/files/content?path=other.jpg&ticket={}", issued.ticket)
            .parse()
            .unwrap();
        assert!(!signer.verify_request(&Method::GET, &other_uri));

        // Expired timestamp must fail.
        let far_future = unix_now_seconds() + 10_000;
        assert!(!signer.verify(&path, &issued.ticket, far_future));
    }
}
