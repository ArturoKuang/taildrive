//! When `Tailscale-User-Login` counts as a sign-in. Requests are written byte by byte, because an
//! HTTP client would fill in or refuse the headers these tests are about.

use std::{io, net::SocketAddr, process::Stdio, time::Duration};

use taildrive_server::{App, config::Config};
use tempfile::TempDir;
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    net::{TcpListener, TcpStream},
    process::Command,
    sync::oneshot,
    task::JoinHandle,
    time::timeout,
};

const TOKEN: &str = "request-host-test-token";
const LOGIN: &str = "Tailscale-User-Login: alice@example.com\r\n";
const PAIR: &str = "/v1/reader/v1/pairing/tokens";
const REDEEM: &str = "/v1/reader/v1/pairing/redeem";

struct Server {
    addr: SocketAddr,
    shutdown: oneshot::Sender<()>,
    task: JoinHandle<io::Result<()>>,
    _dir: TempDir,
}

impl Server {
    async fn start() -> Self {
        Self::start_with("127.0.0.1:0", |_| {}).await
    }

    async fn start_with(bind: &str, tweak: impl FnOnce(&mut Config)) -> Self {
        let dir = tempfile::tempdir().unwrap();
        let mut config = Config::new(dir.path());
        config.bind = bind.parse().unwrap();
        config.api_tokens = vec![TOKEN.to_owned()];
        config.free_floor_bytes = 0;
        tweak(&mut config);
        let listener = TcpListener::bind(config.bind).await.unwrap();
        let addr = listener.local_addr().unwrap();
        let app = App::new(config).await.unwrap();
        let (shutdown, signal) = oneshot::channel();
        let task = tokio::spawn(async move {
            app.serve(listener, async {
                let _ = signal.await;
            })
            .await
        });
        Self {
            addr,
            shutdown,
            task,
            _dir: dir,
        }
    }

    async fn send(&self, method: &str, path: &str, headers: &str, body: &str) -> (u16, String) {
        send(self.addr, method, path, headers, body).await
    }

    /// Status of a signed-in health request with these header lines.
    async fn health(&self, headers: &str) -> u16 {
        let headers = format!("{LOGIN}{headers}");
        self.send("GET", "/v1/health", &headers, "").await.0
    }

    async fn stop(self) {
        self.shutdown.send(()).unwrap();
        timeout(Duration::from_secs(10), self.task)
            .await
            .unwrap()
            .unwrap()
            .unwrap();
    }
}

/// Sends exactly these header lines, plus the ones that end the exchange.
async fn send(
    addr: SocketAddr,
    method: &str,
    path: &str,
    headers: &str,
    body: &str,
) -> (u16, String) {
    let request = format!(
        "{method} {path} HTTP/1.1\r\n{headers}Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let exchange = async {
        let mut stream = TcpStream::connect(addr).await.unwrap();
        stream.write_all(request.as_bytes()).await.unwrap();
        let mut response = Vec::new();
        stream.read_to_end(&mut response).await.unwrap();
        String::from_utf8_lossy(&response).into_owned()
    };
    let response = timeout(Duration::from_secs(10), exchange).await.unwrap();
    let (head, body) = response.split_once("\r\n\r\n").expect("a full response");
    let status = head.split(' ').nth(1).unwrap().parse().unwrap();
    (status, body.to_owned())
}

fn host(name: &str) -> String {
    format!("Host: {name}\r\n")
}

#[tokio::test]
async fn login_counts_on_every_address_clients_use() {
    let server = Server::start_with("127.0.0.1:0", |config| {
        config.reader_public_url = "https://Files.Example.com:8443/".to_owned();
    })
    .await;
    let port = server.addr.port();
    for name in [
        // The release health check, the storage script and Reader on the same machine.
        format!("127.0.0.1:{port}"),
        "127.0.0.1".to_owned(),
        format!("localhost:{port}"),
        "LocalHost".to_owned(),
        "localhost.".to_owned(),
        format!("[::1]:{port}"),
        "[::1]".to_owned(),
        // The Android emulator's address for this machine, and a tailnet address.
        format!("10.0.2.2:{port}"),
        "100.64.0.7:8787".to_owned(),
        // `tailscale serve` passes on the name the client used.
        "drive.example.ts.net".to_owned(),
        "drive.example.ts.net.".to_owned(),
        "Drive.Example.TS.Net".to_owned(),
        "drive.example.ts.net:443".to_owned(),
        "drive.example.ts.net:8443".to_owned(),
        format!("drive.example.ts.net:{port}"),
        // Its plain HTTP mode also answers to the short name.
        "drive".to_owned(),
        "my-drive:8787".to_owned(),
        // The configured public address, on any port.
        "files.example.com".to_owned(),
        "FILES.example.com.:8443".to_owned(),
    ] {
        assert_eq!(server.health(&host(&name)).await, 200, "{name}");
    }
    let (status, body) = server
        .send(
            "GET",
            "/v1/health",
            &format!("{LOGIN}{}", host("drive.example.ts.net")),
            "",
        )
        .await;
    assert_eq!(status, 200);
    assert!(
        body.contains("\"tailnet_user\":\"alice@example.com\""),
        "{body}"
    );
    server.stop().await;
}

#[tokio::test]
async fn login_needs_a_known_host() {
    let server = Server::start().await;
    let port = server.addr.port();
    for name in [
        format!("files.example.com:{port}"),
        "files.example.com".to_owned(),
        "files.example.com.".to_owned(),
        "FILES.EXAMPLE.COM".to_owned(),
        // Names that only look like an accepted one.
        "ts.net".to_owned(),
        "drive-ts.net".to_owned(),
        "drive.example.ts.net.example.com".to_owned(),
        "localhost.example.com".to_owned(),
        format!("127.0.0.1.example.com:{port}"),
        "drive.example.ts.net..".to_owned(),
        // Values that are not one host.
        String::new(),
        "drive.example.ts.net, files.example.com".to_owned(),
        "files.example.com/drive.example.ts.net".to_owned(),
        "[::1".to_owned(),
        "caf\u{e9}.ts.net".to_owned(),
    ] {
        assert_eq!(server.health(&host(&name)).await, 401, "{name:?}");
    }
    assert_eq!(server.health("").await, 401, "no Host");
    let good = host("drive.example.ts.net");
    let other = host("files.example.com");
    for (first, second) in [(&good, &other), (&other, &good), (&good, &good)] {
        let headers = format!("{first}{second}");
        assert_eq!(server.health(&headers).await, 401, "{headers:?}");
    }
    server.stop().await;
}

#[tokio::test]
async fn no_route_accepts_a_login_from_an_unknown_host() {
    let server = Server::start().await;
    let known = host(&server.addr.to_string());
    let checksum =
        "X-Content-SHA256: 2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824\r\n";
    let json = "Content-Type: application/json\r\n";
    let signed_in = format!("{LOGIN}{known}{checksum}");
    let (status, _) = server
        .send("PUT", "/v1/files?path=kept.txt", &signed_in, "hello")
        .await;
    assert_eq!(status, 201);

    let unknown = format!("{LOGIN}{}", host("files.example.com"));
    let id = "00000000-0000-0000-0000-000000000000";
    for (method, path, extra, body) in [
        ("GET", "/v1/files", "", ""),
        ("GET", "/v1/files/tree", "", ""),
        ("GET", "/v1/files/content?path=kept.txt", "", ""),
        ("GET", "/v1/files/thumbnail?path=kept.txt", "", ""),
        ("PUT", "/v1/files?path=new.txt", checksum, "hello"),
        ("DELETE", "/v1/files?path=kept.txt", "", ""),
        (
            "POST",
            "/v1/files/stream-ticket",
            json,
            r#"{"path":"kept.txt"}"#,
        ),
        (
            "POST",
            "/v1/files/media-ticket",
            json,
            r#"{"path":"kept.txt"}"#,
        ),
        (
            "PUT",
            "/v1/files/sync-mode",
            json,
            r#"{"path":"kept.txt","sync_mode":"online_only"}"#,
        ),
        ("POST", "/v1/folders", json, r#"{"path":"new"}"#),
        (
            "POST",
            "/v1/uploads",
            json,
            r#"{"path":"new.txt","size_bytes":5}"#,
        ),
        ("DELETE", &format!("/v1/uploads/{id}"), "", ""),
        ("POST", "/v1/shares", json, r#"{"path":"kept.txt"}"#),
        ("GET", "/v1/shares", "", ""),
        ("GET", "/v1/updates/manifest.json", "", ""),
        ("GET", "/v1/no-such-route", "", ""),
        ("POST", PAIR, json, r#"{"kind":"mac"}"#),
        ("DELETE", "/v1/reader/v1/devices/dev_any", "", ""),
    ] {
        let (status, body) = server
            .send(method, path, &format!("{unknown}{extra}"), body)
            .await;
        assert_eq!(status, 401, "{method} {path}: {body}");
    }

    let (status, body) = server.send("GET", "/v1/files", &signed_in, "").await;
    assert_eq!(status, 200);
    assert!(body.contains("kept.txt") && !body.contains("new"), "{body}");
    server.stop().await;
}

#[tokio::test]
async fn login_needs_a_matching_origin_when_one_is_sent() {
    let server = Server::start().await;
    for (name, origin) in [
        ("drive.example.ts.net", "https://drive.example.ts.net"),
        ("drive.example.ts.net", "http://drive.example.ts.net"),
        ("drive.example.ts.net:443", "https://drive.example.ts.net"),
        ("drive.example.ts.net.", "https://Drive.example.ts.net"),
        (
            "drive.example.ts.net:8443",
            "https://drive.example.ts.net:8443",
        ),
        // The development server keeps the browser's Host.
        ("localhost:5173", "http://localhost:5173"),
        ("[::1]:8787", "http://[::1]:8787"),
    ] {
        let headers = format!("{LOGIN}{}Origin: {origin}\r\n", host(name));
        let (status, body) = server
            .send("POST", PAIR, &headers, r#"{"kind":"phone"}"#)
            .await;
        assert_eq!(status, 200, "{name} from {origin}: {body}");
    }
    for (name, origin) in [
        ("drive.example.ts.net", "https://files.example.com"),
        ("drive.example.ts.net", "https://other.example.ts.net"),
        ("drive.example.ts.net", "https://drive.example.ts.net:8443"),
        ("drive.example.ts.net:8443", "https://drive.example.ts.net"),
        (
            "drive.example.ts.net",
            "https://drive.example.ts.net.example.com",
        ),
        ("drive.example.ts.net", "null"),
        ("null", "null"),
        ("drive.example.ts.net", ""),
        ("127.0.0.1:8787", "http://localhost:8787"),
        ("127.0.0.1:8787", "https://files.example.com"),
    ] {
        let headers = format!(
            "{LOGIN}{}Origin: {origin}\r\nContent-Type: text/plain\r\n",
            host(name)
        );
        let (status, body) = server
            .send("POST", PAIR, &headers, r#"{"kind":"mac"}"#)
            .await;
        assert_eq!(status, 401, "{name} from {origin:?}: {body}");
    }
    let same = "Origin: https://drive.example.ts.net\r\n";
    let other = "Origin: https://files.example.com\r\n";
    let headers = host("drive.example.ts.net") + same + other;
    assert_eq!(server.health(&headers).await, 401, "two origins");
    server.stop().await;
}

#[tokio::test]
async fn bearer_tokens_do_not_depend_on_host_or_origin() {
    let server = Server::start().await;
    let bearer = format!("Authorization: Bearer {TOKEN}\r\n");
    for rest in [
        host("files.example.com"),
        host("100.64.0.7:8787"),
        host("drive.example.ts.net"),
        String::new(),
        host("files.example.com") + "Origin: https://other.example.com\r\n",
        // A refused login must not take the token down with it.
        host("files.example.com") + LOGIN,
    ] {
        let headers = format!("{bearer}{rest}");
        let (status, body) = server.send("GET", "/v1/health", &headers, "").await;
        assert_eq!(status, 200, "{rest:?}");
        assert!(body.contains("\"tailnet_user\":null"), "{rest:?}: {body}");
        let (status, _) = server
            .send("POST", PAIR, &headers, r#"{"kind":"phone"}"#)
            .await;
        assert_eq!(status, 200, "{rest:?}");
    }
    server.stop().await;
}

#[tokio::test]
async fn login_works_over_ipv6_loopback() {
    let server = Server::start_with("[::1]:0", |_| {}).await;
    assert_eq!(server.health(&host(&server.addr.to_string())).await, 200);
    assert_eq!(server.health(&host("drive.example.ts.net")).await, 200);
    assert_eq!(server.health(&host("files.example.com")).await, 401);
    server.stop().await;
}

/// The limit counts per login, so a login that does not count must not start a new one.
#[tokio::test]
async fn ignored_logins_share_one_redeem_limit() {
    let server = Server::start().await;
    let body =
        r#"{"token":"WRONG","deviceId":"dev_a","name":"a","platform":"android","appVersion":"t"}"#;
    let mut statuses = Vec::new();
    for n in 0..11 {
        let headers = format!(
            "Tailscale-User-Login: user{n}@example.com\r\n{}",
            host("files.example.com")
        );
        statuses.push(server.send("POST", REDEEM, &headers, body).await.0);
    }
    assert_eq!(statuses[..10], [403; 10]);
    assert_eq!(statuses[10], 429);
    // Real logins keep their own count.
    let headers = format!("{LOGIN}{}", host("drive.example.ts.net"));
    assert_eq!(server.send("POST", REDEEM, &headers, body).await.0, 403);
    server.stop().await;
}

/// Runs the real program, because its log is what someone has to work with.
#[tokio::test]
async fn the_log_gives_the_reason_without_private_values() {
    let dir = tempfile::tempdir().unwrap();
    let mut process = Command::new(env!("CARGO_BIN_EXE_taildrive-server"))
        .env_clear()
        .env("NO_COLOR", "1")
        .env("TAILDRIVE_DATA_DIR", dir.path())
        .env("TAILDRIVE_BIND", "127.0.0.1:0")
        .env("TAILDRIVE_API_TOKENS", TOKEN)
        .stdout(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let mut output = BufReader::new(process.stdout.take().unwrap()).lines();
    let addr = timeout(Duration::from_secs(30), async {
        loop {
            let line = output.next_line().await.unwrap().expect("a running server");
            if let Some((_, rest)) = line.split_once("address=") {
                break rest.split(' ').next().unwrap().parse().unwrap();
            }
        }
    })
    .await
    .unwrap();

    let drive = host("drive.example.ts.net");
    let unknown = host("files.example.com");
    let bearer = format!("Authorization: Bearer {TOKEN}\r\n");
    assert_eq!(
        send(addr, "GET", "/v1/health", &format!("{LOGIN}{drive}"), "")
            .await
            .0,
        200
    );
    for (headers, expected) in [
        (format!("{unknown}{bearer}"), 200),
        (unknown.clone(), 401),
        // A client that keeps asking must not fill the disk: one line a minute for each reason.
        (unknown, 401),
        (String::new(), 401),
        (format!("{drive}Origin: https://files.example.com\r\n"), 401),
    ] {
        let headers = format!("{LOGIN}{headers}");
        assert_eq!(
            send(addr, "GET", "/v1/health", &headers, "").await.0,
            expected
        );
    }
    process.kill().await.unwrap();

    let mut log = Vec::new();
    while let Some(line) = output.next_line().await.unwrap() {
        log.push(line);
    }
    let text = log.join("\n");
    assert_eq!(log.len(), 3, "{text}");
    for (line, reason) in log.iter().zip([
        "TAILDRIVE_READER_PUBLIC_URL",
        "Host header is missing",
        "Origin header",
    ]) {
        assert!(line.contains("WARN") && line.contains(reason), "{text}");
        assert!(line.contains("ignored a Tailscale login"), "{text}");
    }
    for private in ["alice", "example", TOKEN] {
        assert!(!text.contains(private), "{private} is in the log: {text}");
    }
}
