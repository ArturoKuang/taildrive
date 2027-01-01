use std::net::SocketAddr;

use axum::{
    extract::{ConnectInfo, Query, Request, State},
    http::{HeaderMap, Method, StatusCode, header},
    middleware::Next,
    response::Response,
};
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use ring::hmac;
use serde::Deserialize;
use subtle::{Choice, ConstantTimeEq};
use taildrive_core::{hash::sha256_hex, path::parse_path};
use time::OffsetDateTime;

use crate::{
    App,
    error::{ApiError, ApiResult},
};

const MIN_TICKET_TTL_SECS: u64 = 60;
const MAX_TICKET_TTL_SECS: u64 = 3600;
const DEFAULT_TICKET_TTL_SECS: u64 = 1800;

#[derive(Clone)]
pub(crate) struct Principal {
    pub tailnet_user: Option<String>,
}

/// Stateless, short-lived, path-scoped HMAC-SHA256 signer for browser `<video>` / `<audio>`
/// Range streaming when authenticating via Bearer token (avoids leaking long-lived API tokens
/// into URLs while allowing native zero-copy Range streaming of arbitrarily large media).
#[derive(Clone)]
pub(crate) struct StreamSigner {
    key: hmac::Key,
}

impl StreamSigner {
    pub(crate) fn new_ephemeral() -> Self {
        let mut secret = [0_u8; 32];
        rand::fill(&mut secret);
        Self {
            key: hmac::Key::new(hmac::HMAC_SHA256, &secret),
        }
    }

    pub(crate) fn issue(&self, canonical_path: &str, ttl_seconds: Option<u64>) -> (String, i64) {
        let ttl = ttl_seconds
            .unwrap_or(DEFAULT_TICKET_TTL_SECS)
            .clamp(MIN_TICKET_TTL_SECS, MAX_TICKET_TTL_SECS);
        let now = OffsetDateTime::now_utc().unix_timestamp();
        let exp = now.saturating_add(ttl as i64);
        let msg = ticket_message(exp, canonical_path);
        let tag = hmac::sign(&self.key, &msg);
        let mut raw = Vec::with_capacity(8 + tag.as_ref().len());
        raw.extend_from_slice(&exp.to_be_bytes());
        raw.extend_from_slice(tag.as_ref());
        (URL_SAFE_NO_PAD.encode(raw), exp)
    }

    pub(crate) fn verify(&self, ticket: &str, canonical_path: &str) -> bool {
        let Ok(raw) = URL_SAFE_NO_PAD.decode(ticket) else {
            return false;
        };
        if raw.len() != 40 {
            return false;
        }
        let Ok(exp_bytes) = <[u8; 8]>::try_from(&raw[..8]) else {
            return false;
        };
        let exp = i64::from_be_bytes(exp_bytes);
        if OffsetDateTime::now_utc().unix_timestamp() > exp {
            return false;
        }
        let msg = ticket_message(exp, canonical_path);
        hmac::verify(&self.key, &msg, &raw[8..]).is_ok()
    }
}

fn ticket_message(exp: i64, canonical_path: &str) -> Vec<u8> {
    let mut msg = Vec::with_capacity(9 + canonical_path.len());
    msg.extend_from_slice(&exp.to_be_bytes());
    msg.push(0);
    msg.extend_from_slice(canonical_path.as_bytes());
    msg
}

#[derive(Deserialize)]
struct TicketQuery {
    path: Option<String>,
    ticket: Option<String>,
}

fn is_ticket_eligible(method: &Method, uri_path: &str) -> bool {
    matches!(*method, Method::GET | Method::HEAD)
        && matches!(
            uri_path,
            "/files/content" | "/v1/files/content" | "/files/thumbnail" | "/v1/files/thumbnail"
        )
}

pub(crate) async fn require_auth(
    State(app): State<App>,
    mut request: Request,
    next: Next,
) -> ApiResult<Response> {
    let peer = request
        .extensions()
        .get::<ConnectInfo<SocketAddr>>()
        .map(|ConnectInfo(addr)| *addr);
    let principal = match authenticate(peer, request.headers(), &app.state.token_hashes) {
        Ok(principal) => principal,
        Err(err) => {
            if is_ticket_eligible(request.method(), request.uri().path())
                && let Ok(Query(q)) = Query::<TicketQuery>::try_from_uri(request.uri())
                && let (Some(raw_path), Some(ticket)) = (q.path.as_deref(), q.ticket.as_deref())
                && let Ok(canonical) = parse_path(raw_path)
                && app.state.stream_signer.verify(ticket, canonical.as_str())
            {
                Principal { tailnet_user: None }
            } else {
                return Err(err);
            }
        }
    };
    request.extensions_mut().insert(principal);
    Ok(next.run(request).await)
}

pub(crate) fn authenticate(
    peer: Option<SocketAddr>,
    headers: &HeaderMap,
    token_hashes: &[String],
) -> ApiResult<Principal> {
    // `tailnet_login::screen` has already removed a login that came with an unknown host.
    if peer.is_some_and(|peer| peer.ip().to_canonical().is_loopback())
        && let Some(login) = headers
            .get("tailscale-user-login")
            .and_then(|value| value.to_str().ok())
        && !login.trim().is_empty()
    {
        return Ok(Principal {
            tailnet_user: Some(login.trim().to_owned()),
        });
    }
    if let Some((scheme, token)) = headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.split_once(' '))
        && scheme.eq_ignore_ascii_case("bearer")
        && !token.is_empty()
    {
        let candidate = sha256_hex(token);
        let mut matched = Choice::from(0);
        for hash in token_hashes {
            matched |= hash.as_bytes().ct_eq(candidate.as_bytes());
        }
        if bool::from(matched) {
            return Ok(Principal { tailnet_user: None });
        }
    }
    Err(ApiError::new(
        StatusCode::UNAUTHORIZED,
        "ERR_UNAUTHORIZED",
        "authentication required",
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mapped_loopback_is_trusted_but_missing_connect_info_is_not() {
        let mut headers = HeaderMap::new();
        headers.insert("tailscale-user-login", "alice@ts.net".parse().unwrap());
        headers.insert("x-forwarded-for", "127.0.0.1".parse().unwrap());
        assert!(
            authenticate(
                Some("[::ffff:127.0.0.1]:15".parse().unwrap()),
                &headers,
                &[]
            )
            .is_ok()
        );
        assert!(authenticate(None, &headers, &[]).is_err());
        assert!(
            authenticate(
                Some("[::ffff:192.0.2.10]:15".parse().unwrap()),
                &headers,
                &[]
            )
            .is_err()
        );
    }

    #[test]
    fn stream_ticket_binds_strictly_to_path_and_detects_tampering() {
        let signer = StreamSigner::new_ephemeral();
        let (ticket, _) = signer.issue("videos/clip.mp4", Some(300));
        assert!(signer.verify(&ticket, "videos/clip.mp4"));
        assert!(!signer.verify(&ticket, "videos/other.mp4"));
        let mut tampered = ticket.clone();
        tampered.pop();
        tampered.push(if ticket.ends_with('A') { 'B' } else { 'A' });
        assert!(!signer.verify(&tampered, "videos/clip.mp4"));
        assert!(!StreamSigner::new_ephemeral().verify(&ticket, "videos/clip.mp4"));
    }
}
