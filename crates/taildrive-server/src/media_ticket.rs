use std::fmt::Write as _;

use axum::{
    Json,
    extract::{State, rejection::JsonRejection},
    http::{StatusCode, header},
    response::IntoResponse,
};
use taildrive_core::{
    models::{CreateMediaTicketRequest, MediaTicketResponse},
    path::{DrivePath, parse_path},
};
use time::{OffsetDateTime, format_description::well_known::Rfc3339};

use crate::{
    App,
    auth::StreamSigner,
    error::{ApiError, ApiResult},
};

pub(crate) fn build_media_ticket(
    signer: &StreamSigner,
    path: &DrivePath,
    sha256: Option<&str>,
    ttl_seconds: Option<u64>,
) -> MediaTicketResponse {
    let (ticket, exp) = signer.issue(path.as_str(), ttl_seconds);
    let encoded_path = encode_query_component(path.as_str());
    let encoded_ticket = encode_query_component(&ticket);
    let version_suffix = sha256
        .filter(|sha| !sha.is_empty())
        .map(|sha| format!("&v={}", encode_query_component(sha)))
        .unwrap_or_default();
    let expires_at = OffsetDateTime::from_unix_timestamp(exp)
        .ok()
        .and_then(|dt| dt.format(&Rfc3339).ok())
        .unwrap_or_else(|| exp.to_string());

    MediaTicketResponse {
        ticket,
        content_url: format!(
            "/v1/files/content?path={encoded_path}{version_suffix}&disposition=inline&ticket={encoded_ticket}"
        ),
        preview_url: format!(
            "/v1/files/thumbnail?path={encoded_path}&size=1600&ticket={encoded_ticket}"
        ),
        expires_at,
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
    let entry = app.state.drive.head_file(path.clone()).await?;
    let ticket = build_media_ticket(
        &app.state.stream_signer,
        &path,
        entry.item.sha256.as_deref(),
        payload.ttl_seconds,
    );
    Ok((
        StatusCode::CREATED,
        [(header::CACHE_CONTROL, "private, no-store")],
        Json(ticket),
    ))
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn media_ticket_builds_signed_inline_and_preview_urls() {
        let signer = StreamSigner::new_ephemeral();
        let path = parse_path("Camera Uploads/trip photo +1.heic").unwrap();
        let issued = build_media_ticket(&signer, &path, Some("deadbeef"), Some(300));

        assert!(signer.verify(&issued.ticket, path.as_str()));
        assert!(!signer.verify(&issued.ticket, "Camera Uploads/other.heic"));
        assert!(issued.content_url.contains("disposition=inline"));
        assert!(issued.content_url.contains("v=deadbeef"));
        assert!(
            issued
                .content_url
                .contains("Camera%20Uploads%2Ftrip%20photo%20%2B1.heic")
        );
        assert!(issued.preview_url.contains("size=1600"));
        assert!(issued.preview_url.contains(&issued.ticket));
    }
}
