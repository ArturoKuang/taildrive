//! Decides when `Tailscale-User-Login` may count as a sign-in.
//!
//! `tailscale serve` runs on this machine, sets the header and passes on the `Host` the client
//! used. So a login counts when it arrives over loopback for a host TailDrive is known by.
//! [`screen`] runs before every route and removes the header otherwise. Routes, including new
//! ones, never see a login that does not count.

use std::{
    collections::HashMap,
    net::{Ipv4Addr, Ipv6Addr, SocketAddr},
    sync::{Mutex, PoisonError},
    time::{Duration, Instant},
};

use axum::{
    extract::{ConnectInfo, Request, State},
    http::{Uri, header, uri::Authority},
    middleware::Next,
    response::Response,
};

use crate::App;

const LOGIN: &str = "tailscale-user-login";
const LOG_INTERVAL: Duration = Duration::from_secs(60);

pub(crate) struct LoginPolicy {
    /// Host of `TAILDRIVE_READER_PUBLIC_URL`, the address clients are told to use.
    public_host: Option<String>,
    /// When each reason was last logged. A client that keeps asking must not fill the disk.
    logged: Mutex<HashMap<&'static str, Instant>>,
}

impl LoginPolicy {
    pub(crate) fn new(public_url: &str) -> Self {
        Self {
            public_host: public_url
                .parse::<Uri>()
                .ok()
                .and_then(|url| url.host().map(normalized)),
            logged: Mutex::new(HashMap::new()),
        }
    }

    /// Why the login on this request does not count, or `None` if it does.
    fn refusal(&self, request: &Request) -> Option<&'static str> {
        let from_this_machine = request
            .extensions()
            .get::<ConnectInfo<SocketAddr>>()
            .is_some_and(|ConnectInfo(peer)| peer.ip().to_canonical().is_loopback());
        if !from_this_machine {
            return Some("the connection does not come from this machine");
        }
        let Some(authority) = authority(request) else {
            return Some("the Host header is missing, repeated or unreadable");
        };
        if !self.is_known_host(authority.host()) {
            return Some(
                "the Host is not an IP address, a name without dots, a *.ts.net name or the host \
                 in TAILDRIVE_READER_PUBLIC_URL",
            );
        }
        let same_site = request
            .headers()
            .get_all(header::ORIGIN)
            .iter()
            .all(|origin| {
                origin
                    .to_str()
                    .is_ok_and(|origin| is_same_site(origin, &authority))
            });
        (!same_site).then_some("the Origin header names another site than the Host header")
    }

    /// The hosts TailDrive is known by. They include every one that `tailscale serve` answers to
    /// and the ones programs on this machine use, so none of them needs a setting.
    fn is_known_host(&self, host: &str) -> bool {
        let host = normalized(host);
        is_ip_address(&host)
            || !host.contains('.')
            || host.ends_with(".ts.net")
            || self.public_host.as_ref() == Some(&host)
    }

    fn log(&self, reason: &'static str) {
        let mut logged = self.logged.lock().unwrap_or_else(PoisonError::into_inner);
        let due = logged
            .get(reason)
            .is_none_or(|at| at.elapsed() >= LOG_INTERVAL);
        if due {
            logged.insert(reason, Instant::now());
            tracing::warn!(
                reason,
                "ignored a Tailscale login; the request needs an API token instead"
            );
        }
    }
}

pub(crate) async fn screen(State(app): State<App>, mut request: Request, next: Next) -> Response {
    let policy = &app.state.login_policy;
    if request.headers().contains_key(LOGIN)
        && let Some(reason) = policy.refusal(&request)
    {
        policy.log(reason);
        request.headers_mut().remove(LOGIN);
    }
    next.run(request).await
}

/// The one host the request names. HTTP/2 puts it in the URI.
fn authority(request: &Request) -> Option<Authority> {
    let mut hosts = request.headers().get_all(header::HOST).iter();
    let authority = match (request.uri().authority(), hosts.next(), hosts.next()) {
        (_, _, Some(_)) | (None, None, None) => return None,
        (Some(authority), _, None) => authority.clone(),
        (None, Some(host), None) => host.to_str().ok()?.parse().ok()?,
    };
    (!authority.host().is_empty()).then_some(authority)
}

fn is_same_site(origin: &str, authority: &Authority) -> bool {
    let Ok(origin) = origin.parse::<Uri>() else {
        return false;
    };
    let default_port = match origin.scheme_str() {
        Some("https") => 443,
        Some("http") => 80,
        _ => return false,
    };
    origin
        .host()
        .is_some_and(|host| normalized(host) == normalized(authority.host()))
        && origin.port_u16().unwrap_or(default_port) == authority.port_u16().unwrap_or(default_port)
}

fn normalized(host: &str) -> String {
    host.strip_suffix('.').unwrap_or(host).to_ascii_lowercase()
}

fn is_ip_address(host: &str) -> bool {
    match host
        .strip_prefix('[')
        .and_then(|host| host.strip_suffix(']'))
    {
        Some(host) => host.parse::<Ipv6Addr>().is_ok(),
        None => host.parse::<Ipv4Addr>().is_ok(),
    }
}
