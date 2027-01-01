use std::{
    net::{Ipv4Addr, SocketAddr},
    ops::Range,
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
    },
    time::Duration,
};

use async_trait::async_trait;
use bytes::Bytes;
use futures_util::{future::join_all, stream};
use reqwest::{Client, Response, StatusCode};
use taildrive_core::{
    client::{ClientError, TailDriveClient, UploadBody, WriteCondition},
    hash::{Sha256Hasher, sha256_hex},
    models::{
        CreateShareRequest, ErrorEnvelope, FileType, InitUploadRequest, QuotaStatus, SyncMode,
        UploadResponse,
    },
};
use taildrive_server::{
    App,
    config::Config,
    storage::{ByteStream, LocalFsStorage, S3Storage, StorageBackend, StorageError},
};
use tempfile::TempDir;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    sync::{Barrier, Notify, mpsc, oneshot},
    task::JoinHandle,
    time::{sleep, timeout},
};

const TOKEN: &str = "integration-test-token";

struct Server {
    addr: SocketAddr,
    http: Client,
    shutdown: oneshot::Sender<()>,
    task: JoinHandle<std::io::Result<()>>,
}

impl Server {
    async fn start(config: Config, storage: Option<Arc<dyn StorageBackend>>) -> Self {
        Self::start_with_app(config, storage).await.0
    }

    async fn start_with_app(
        config: Config,
        storage: Option<Arc<dyn StorageBackend>>,
    ) -> (Self, App) {
        let listener = TcpListener::bind(config.bind).await.unwrap();
        let addr = listener.local_addr().unwrap();
        let app = match storage {
            Some(storage) => App::with_storage(config, storage).await.unwrap(),
            None => App::new(config).await.unwrap(),
        };
        let observed = app.clone();
        let (shutdown, signal) = oneshot::channel();
        let task = tokio::spawn(async move {
            app.serve(listener, async {
                let _ = signal.await;
            })
            .await
        });
        let http = Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(10))
            .build()
            .unwrap();
        (
            Self {
                addr,
                http,
                shutdown,
                task,
            },
            observed,
        )
    }

    fn url(&self, path: &str) -> String {
        format!("http://127.0.0.1:{}{path}", self.addr.port())
    }

    fn typed(&self) -> TailDriveClient {
        TailDriveClient::new(&self.url(""), Some(TOKEN.to_owned())).unwrap()
    }

    async fn stop(self) {
        self.shutdown.send(()).unwrap();
        timeout(Duration::from_secs(5), self.task)
            .await
            .unwrap()
            .unwrap()
            .unwrap();
    }
}

fn config(dir: &TempDir, quota: u64) -> Config {
    let mut config = Config::new(dir.path());
    config.api_tokens = vec!["separate-test-token".to_owned(), TOKEN.to_owned()];
    config.bind = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
    config.quota_bytes = quota;
    config.free_floor_bytes = 0;
    config
}

async fn assert_error(response: Response, status: StatusCode, code: &str) -> ErrorEnvelope {
    assert_eq!(response.status(), status);
    let body = response.json::<ErrorEnvelope>().await.unwrap();
    assert_eq!(body.error.code, code);
    assert!(!body.error.message.is_empty());
    assert!(body.error.details.is_object());
    body
}

fn client_error(error: ClientError, status: StatusCode, code: &str) {
    match error {
        ClientError::Api {
            status: actual,
            body,
        } => {
            assert_eq!(actual, status, "{body:?}");
            assert_eq!(body.error.code, code);
        }
        error => panic!("expected {status} {code}, got {error:?}"),
    }
}

fn files(root: &Path) -> Vec<PathBuf> {
    let mut files = Vec::new();
    for entry in std::fs::read_dir(root).unwrap() {
        let entry = entry.unwrap();
        if entry.file_type().unwrap().is_dir() {
            files.extend(self::files(&entry.path()));
        } else {
            files.push(entry.path());
        }
    }
    files
}

async fn until(condition: impl FnMut() -> bool) {
    until_within(Duration::from_secs(5), condition).await;
}

async fn until_within(limit: Duration, mut condition: impl FnMut() -> bool) {
    timeout(limit, async {
        while !condition() {
            sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .expect("condition was not met");
}

async fn put(client: &TailDriveClient, path: &str, bytes: &'static [u8]) -> UploadResponse {
    client
        .put_file(
            path,
            UploadBody::from_bytes(Bytes::from_static(bytes)),
            None,
            None,
        )
        .await
        .unwrap()
}

#[tokio::test]
async fn authentication_uses_the_real_tcp_peer() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let url = server.url("/v1/health");

    let proxy = server
        .http
        .get(&url)
        .header("tailscale-user-login", "alice@ts.net")
        .header("x-forwarded-for", "100.64.0.7")
        .send()
        .await
        .unwrap();
    assert_eq!(proxy.status(), StatusCode::OK);
    let health: taildrive_core::models::HealthResponse = proxy.json().await.unwrap();
    assert_eq!(health.tailnet_user.as_deref(), Some("alice@ts.net"));
    assert_eq!(health.storage_driver, "local-fs");
    assert_eq!(health.node, "macmini-ci");
    assert!(health.quota.disk_free_bytes.is_some());

    assert_error(
        server
            .http
            .get(&url)
            .header("x-forwarded-for", "127.0.0.1")
            .send()
            .await
            .unwrap(),
        StatusCode::UNAUTHORIZED,
        "ERR_UNAUTHORIZED",
    )
    .await;
    assert_error(
        server
            .http
            .get(&url)
            .bearer_auth("integration-test-tokeN")
            .send()
            .await
            .unwrap(),
        StatusCode::UNAUTHORIZED,
        "ERR_UNAUTHORIZED",
    )
    .await;
    assert!(
        server
            .typed()
            .health()
            .await
            .unwrap()
            .tailnet_user
            .is_none()
    );

    // A VPN or inactive adapter may be listed first. Require a real non-loopback
    // peer, but select an interface that can actually reach the loopback listener.
    let interfaces: Vec<_> = nix::ifaddrs::getifaddrs()
        .unwrap()
        .filter_map(|interface| {
            let address = interface.address?.as_sockaddr_in()?.ip();
            (!address.is_loopback() && !address.is_unspecified()).then_some(address)
        })
        .collect();
    let mut connected = None;
    for interface in interfaces {
        let remote = Client::builder()
            .no_proxy()
            .local_address(std::net::IpAddr::V4(interface))
            .connect_timeout(Duration::from_secs(1))
            .timeout(Duration::from_secs(10))
            .build()
            .unwrap();
        let forged = remote
            .get(&url)
            .header("x-forwarded-for", "127.0.0.1")
            .header("tailscale-user-login", "forged@ts.net")
            .send()
            .await;
        if forged.as_ref().is_err_and(reqwest::Error::is_connect) {
            continue;
        }
        connected = Some((remote, forged.unwrap()));
        break;
    }
    let (remote, forged) = connected.expect("no reachable non-loopback IPv4 interface");
    assert_error(forged, StatusCode::UNAUTHORIZED, "ERR_UNAUTHORIZED").await;
    let authorized = remote.get(&url).bearer_auth(TOKEN).send().await.unwrap();
    assert_eq!(authorized.status(), StatusCode::OK);
    server.stop().await;
}

#[tokio::test]
async fn file_lifecycle_pagination_unicode_preconditions_and_range() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let client = server.typed();
    assert!(
        client
            .list_files("", None, None)
            .await
            .unwrap()
            .items
            .is_empty()
    );
    let folder = client.create_folder("cafe\u{301}/🎉").await.unwrap();
    assert_eq!(folder.path, "café/🎉");
    assert_eq!(folder.kind, FileType::Folder);
    client_error(
        client.create_folder("café/🎉").await.unwrap_err(),
        StatusCode::CONFLICT,
        "ERR_ALREADY_EXISTS",
    );

    let target = "café/🎉/data.txt";
    let put = server
        .http
        .put(server.url("/v1/files"))
        .bearer_auth(TOKEN)
        .query(&[("path", "cafe\u{301}/🎉/data.txt")])
        .header("x-content-sha256", sha256_hex(b"abcdef").to_uppercase())
        .body("abcdef")
        .send()
        .await
        .unwrap();
    assert_eq!(put.status(), StatusCode::CREATED);
    let upload = put.json::<UploadResponse>().await.unwrap();
    assert_eq!(upload.item.path, target);
    assert_eq!(upload.item.mime.as_deref(), Some("text/plain"));
    assert_eq!(upload.item.version, 1);
    assert_eq!(upload.quota.used_bytes, 6);
    put_empty(&client, "café/🎉/empty").await;
    put_empty(&client, "café/🎉_keep").await;

    let page = client.list_files("café/🎉", None, Some(1)).await.unwrap();
    assert_eq!(page.items[0].path, target);
    let last = client
        .list_files("cafe\u{301}/🎉", page.next_cursor.as_deref(), Some(1))
        .await
        .unwrap();
    assert_eq!(last.items[0].name, "empty");
    assert!(last.next_cursor.is_none());

    let whole = client.download(target, None).await.unwrap();
    assert_eq!(whole.status(), StatusCode::OK);
    assert_eq!(
        whole.headers()["etag"],
        upload.item.etag.as_deref().unwrap()
    );
    assert_eq!(whole.headers()["x-content-sha256"], sha256_hex(b"abcdef"));
    assert_eq!(
        whole.headers()["content-disposition"],
        "attachment; filename*=UTF-8''data.txt"
    );
    assert_eq!(whole.bytes().await.unwrap(), b"abcdef"[..]);
    let part = client.download(target, Some("bytes=2-4")).await.unwrap();
    assert_eq!(part.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(part.headers()["content-range"], "bytes 2-4/6");
    assert_eq!(part.headers()["content-length"], "3");
    assert_eq!(part.bytes().await.unwrap(), b"cde"[..]);

    let invalid = server
        .http
        .get(server.url("/v1/files/content"))
        .bearer_auth(TOKEN)
        .query(&[("path", target)])
        .header("range", "bytes=6-")
        .send()
        .await
        .unwrap();
    assert_eq!(invalid.headers()["content-range"], "bytes */6");
    assert_error(
        invalid,
        StatusCode::RANGE_NOT_SATISFIABLE,
        "ERR_RANGE_NOT_SATISFIABLE",
    )
    .await;
    let empty = client.download("café/🎉/empty", None).await.unwrap();
    assert_eq!(empty.headers()["content-length"], "0");
    assert!(empty.bytes().await.unwrap().is_empty());
    client_error(
        client
            .download("café/🎉/empty", Some("bytes=0-0"))
            .await
            .unwrap_err(),
        StatusCode::RANGE_NOT_SATISFIABLE,
        "ERR_RANGE_NOT_SATISFIABLE",
    );

    let replacement = Bytes::from_static(b"new");
    let stale = client
        .put_file(
            target,
            UploadBody::from_bytes(replacement.clone()),
            None,
            Some("\"obsolete\""),
        )
        .await
        .unwrap_err();
    client_error(stale, StatusCode::CONFLICT, "ERR_CONFLICT");
    let response = server
        .http
        .put(server.url("/v1/files"))
        .bearer_auth(TOKEN)
        .query(&[("path", target)])
        .header("if-match", upload.item.etag.unwrap())
        .header("x-content-sha256", sha256_hex(&replacement))
        .body(replacement)
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::OK);
    let updated: UploadResponse = response.json().await.unwrap();
    assert_eq!(updated.item.version, 2);
    assert_eq!(updated.item.id, upload.item.id);
    assert_eq!(updated.quota.used_bytes, 3);
    assert_eq!(files(&dir.path().join("blobs")).len(), 3);
    client_error(
        client.delete_file("café/🎉", false).await.unwrap_err(),
        StatusCode::CONFLICT,
        "ERR_NOT_EMPTY",
    );
    assert_eq!(
        client
            .delete_file("café/🎉", true)
            .await
            .unwrap()
            .freed_bytes,
        3
    );
    assert_eq!(
        client.list_files("café", None, None).await.unwrap().items[0].name,
        "🎉_keep"
    );
    assert_eq!(files(&dir.path().join("blobs")).len(), 1);
    server.stop().await;
}

async fn put_empty(client: &TailDriveClient, name: &str) {
    put(client, name, b"").await;
}

#[tokio::test]
async fn validation_errors_have_envelopes_and_missing_blobs_fail_before_headers() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let client = server.typed();
    for name in ["../escape", "/absolute", "a/../b", "a//b", "a\\b", "a\0b"] {
        client_error(
            client
                .put_file(name, UploadBody::from_bytes(Bytes::new()), None, None)
                .await
                .unwrap_err(),
            StatusCode::BAD_REQUEST,
            "ERR_INVALID_PATH",
        );
    }
    let chunked = reqwest::Body::wrap_stream(stream::iter([Ok::<_, std::io::Error>(
        Bytes::from_static(b"abc"),
    )]));
    let missing = server
        .http
        .put(server.url("/v1/files?path=length"))
        .bearer_auth(TOKEN)
        .header("x-content-sha256", sha256_hex(b"abc"))
        .body(chunked)
        .send()
        .await
        .unwrap();
    assert_error(missing, StatusCode::LENGTH_REQUIRED, "ERR_LENGTH_REQUIRED").await;

    let mismatch = server
        .http
        .put(server.url("/v1/files?path=mismatch"))
        .bearer_auth(TOKEN)
        .header("x-content-sha256", sha256_hex(b"xyz"))
        .body("abc")
        .send()
        .await
        .unwrap();
    let mismatch = assert_error(
        mismatch,
        StatusCode::UNPROCESSABLE_ENTITY,
        "ERR_CHECKSUM_MISMATCH",
    )
    .await;
    assert_eq!(mismatch.error.details["actual_sha256"], sha256_hex(b"abc"));
    assert!(files(&dir.path().join("tmp")).is_empty());
    assert!(files(&dir.path().join("blobs")).is_empty());
    assert!(
        client
            .list_files("", None, None)
            .await
            .unwrap()
            .items
            .is_empty()
    );

    let invalid = server
        .http
        .post(server.url("/v1/folders"))
        .bearer_auth(TOKEN)
        .header("content-type", "application/json")
        .body("{")
        .send()
        .await
        .unwrap();
    assert_error(invalid, StatusCode::BAD_REQUEST, "ERR_BAD_REQUEST").await;
    let missing = server
        .http
        .get(server.url("/v1/missing"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_error(missing, StatusCode::NOT_FOUND, "ERR_NOT_FOUND").await;
    let wrong_method = server
        .http
        .post(server.url("/v1/health"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_error(
        wrong_method,
        StatusCode::METHOD_NOT_ALLOWED,
        "ERR_METHOD_NOT_ALLOWED",
    )
    .await;

    put(&client, "orphan.txt", b"missing blob").await;
    std::fs::remove_file(&files(&dir.path().join("blobs"))[0]).unwrap();
    for range in [None, Some("bytes=1-3")] {
        client_error(
            client.download("orphan.txt", range).await.unwrap_err(),
            StatusCode::NOT_FOUND,
            "ERR_NOT_FOUND",
        );
    }
    server.stop().await;
}

#[tokio::test]
async fn raw_tcp_disconnect_fin_and_rst_release_staging_and_quota() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1024), None).await;
    let tmp = dir.path().join("tmp");
    for reset in [false, true] {
        let mut socket = TcpStream::connect(server.addr).await.unwrap();
        let header = format!(
            "PUT /v1/files?path=interrupted HTTP/1.1\r\nHost: {}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Length: 1024\r\nX-Content-SHA256: {}\r\n\r\n",
            server.addr,
            sha256_hex([b'x'; 1024]),
        );
        socket.write_all(header.as_bytes()).await.unwrap();
        socket.write_all(&[b'x'; 128]).await.unwrap();
        until(|| {
            files(&tmp)
                .iter()
                .any(|path| std::fs::metadata(path).is_ok_and(|entry| entry.len() == 128))
        })
        .await;
        if reset {
            socket.set_zero_linger().unwrap();
        } else {
            socket.shutdown().await.unwrap();
        }
        drop(socket);
        until(|| files(&tmp).is_empty()).await;
        assert!(files(&dir.path().join("blobs")).is_empty());
        let client = server.typed();
        let response = client
            .put_file(
                "full",
                UploadBody::from_bytes(Bytes::from_static(&[b'x'; 1024])),
                None,
                None,
            )
            .await
            .unwrap();
        assert_eq!(response.quota.used_bytes, 1024);
        client.delete_file("full", false).await.unwrap();
    }
    assert!(
        server
            .typed()
            .list_files("", None, None)
            .await
            .unwrap()
            .items
            .is_empty()
    );
    server.stop().await;
}

#[tokio::test]
async fn streaming_overwrites_recheck_preconditions_and_quota_at_commit() {
    for check_etag in [true, false] {
        let dir = tempfile::tempdir().unwrap();
        let server = Server::start(config(&dir, 10), None).await;
        let client = server.typed();
        let original = put(&client, "target", b"original").await;
        let condition = original.item.etag.filter(|_| check_etag);
        let (send, receive) = mpsc::channel(2);
        let chunks = stream::unfold(receive, |mut receive| async {
            receive
                .recv()
                .await
                .map(|chunk| (Ok::<_, std::io::Error>(chunk), receive))
        });
        let pending_client = client.clone();
        let pending = tokio::spawn(async move {
            pending_client
                .put_file(
                    "target",
                    UploadBody::streaming(8, sha256_hex(b"modified"), chunks),
                    None,
                    condition.as_deref(),
                )
                .await
        });
        send.send(Bytes::from_static(b"modi")).await.unwrap();
        until(|| {
            files(&dir.path().join("tmp"))
                .iter()
                .any(|path| std::fs::metadata(path).is_ok_and(|entry| entry.len() == 4))
        })
        .await;

        put(&client, "target", b"x").await;
        put(&client, "fills-quota", b"123456789").await;
        send.send(Bytes::from_static(b"fied")).await.unwrap();
        drop(send);
        let error = pending.await.unwrap().unwrap_err();
        if check_etag {
            client_error(error, StatusCode::CONFLICT, "ERR_CONFLICT");
        } else {
            client_error(
                error,
                StatusCode::INSUFFICIENT_STORAGE,
                "ERR_QUOTA_EXCEEDED",
            );
        }
        assert_eq!(client.health().await.unwrap().quota.used_bytes, 10);
        let file = client
            .download("target", None)
            .await
            .unwrap()
            .bytes()
            .await
            .unwrap();
        assert_eq!(file, b"x"[..]);
        assert_eq!(files(&dir.path().join("blobs")).len(), 2);
        assert!(files(&dir.path().join("tmp")).is_empty());
        server.stop().await;
    }
}

struct DelayedStorage {
    local: LocalFsStorage,
    measured_free: AtomicU64,
    publishes: AtomicUsize,
    disk_calls: AtomicUsize,
    pause_disk: AtomicBool,
    disk_entered: Notify,
    release_disk: Notify,
    publish_entered: Notify,
    block_publish: AtomicBool,
    release_publish: Notify,
    deleted: AtomicUsize,
}

impl DelayedStorage {
    async fn new(dir: &TempDir, free: u64, block_publish: bool) -> Arc<Self> {
        Arc::new(Self {
            local: LocalFsStorage::new(dir.path()).await.unwrap(),
            measured_free: AtomicU64::new(free),
            publishes: AtomicUsize::new(0),
            disk_calls: AtomicUsize::new(0),
            pause_disk: AtomicBool::new(false),
            disk_entered: Notify::new(),
            release_disk: Notify::new(),
            publish_entered: Notify::new(),
            block_publish: AtomicBool::new(block_publish),
            release_publish: Notify::new(),
            deleted: AtomicUsize::new(0),
        })
    }
}

#[async_trait]
impl StorageBackend for DelayedStorage {
    fn driver_name(&self) -> &'static str {
        self.local.driver_name()
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        self.publishes.fetch_add(1, Ordering::SeqCst);
        self.local.publish(key, staged).await?;
        if self.block_publish.load(Ordering::SeqCst) {
            self.publish_entered.notify_one();
            self.release_publish.notified().await;
        }
        Ok(())
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        self.local.open(key, range).await
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        self.local.delete(key).await?;
        self.deleted.fetch_add(1, Ordering::SeqCst);
        Ok(())
    }

    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        self.disk_calls.fetch_add(1, Ordering::SeqCst);
        if self.pause_disk.swap(false, Ordering::SeqCst) {
            self.disk_entered.notify_one();
            self.release_disk.notified().await;
        }
        sleep(Duration::from_millis(25)).await;
        Ok(Some(self.measured_free.load(Ordering::SeqCst)))
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn quota_reservations_hold_across_a_delayed_capacity_probe() {
    let dir = tempfile::tempdir().unwrap();
    let storage = DelayedStorage::new(&dir, 10_000, false).await;
    let server = Server::start(config(&dir, 1000), Some(storage.clone())).await;
    let client = server.typed();
    let barrier = Barrier::new(8);
    let results = join_all((0..8).map(|index| {
        let client = &client;
        let barrier = &barrier;
        async move {
            barrier.wait().await;
            client
                .put_file(
                    &format!("upload-{index}"),
                    UploadBody::from_bytes(Bytes::from_static(&[1; 400])),
                    None,
                    None,
                )
                .await
        }
    }))
    .await;
    let mut accepted = 0;
    for result in results {
        match result {
            Ok(_) => accepted += 1,
            Err(error) => {
                assert!(!error.is_retryable());
                client_error(
                    error,
                    StatusCode::INSUFFICIENT_STORAGE,
                    "ERR_QUOTA_EXCEEDED",
                );
            }
        }
    }
    assert_eq!(accepted, 2);
    assert_eq!(storage.publishes.load(Ordering::SeqCst), 2);
    assert!(storage.disk_calls.load(Ordering::SeqCst) >= 4);
    assert_eq!(
        client.health().await.unwrap().quota.status,
        QuotaStatus::Warn
    );
    assert_eq!(client.health().await.unwrap().quota.used_bytes, 800);
    assert_eq!(files(&dir.path().join("blobs")).len(), 2);
    assert!(files(&dir.path().join("tmp")).is_empty());
    server.stop().await;
}

#[tokio::test]
async fn disk_floor_recheck_rolls_back_published_blob_after_disconnect() {
    let dir = tempfile::tempdir().unwrap();
    let storage = DelayedStorage::new(&dir, 2000, true).await;
    let mut config = config(&dir, 1000);
    config.free_floor_bytes = 1000;
    let server = Server::start(config, Some(storage.clone())).await;

    let request = |path: &str| {
        server
            .http
            .put(server.url("/v1/files"))
            .bearer_auth(TOKEN)
            .query(&[("path", path)])
            .header("x-content-sha256", sha256_hex(b"123"))
            .body("123")
    };
    let req = tokio::spawn(request("visible-error").send());
    wait_for_publish(&storage).await;
    storage.measured_free.store(999, Ordering::SeqCst);
    storage.release_publish.notify_one();
    assert_error(
        req.await.unwrap().unwrap(),
        StatusCode::INSUFFICIENT_STORAGE,
        "ERR_DISK_FLOOR",
    )
    .await;
    assert_eq!(storage.deleted.load(Ordering::SeqCst), 1);

    let too_low = request("fails-admission").send().await.unwrap();
    assert_error(too_low, StatusCode::INSUFFICIENT_STORAGE, "ERR_DISK_FLOOR").await;
    assert_eq!(storage.publishes.load(Ordering::SeqCst), 1);

    storage.measured_free.store(2000, Ordering::SeqCst);
    let mut socket = TcpStream::connect(server.addr).await.unwrap();
    let request = format!(
        "PUT /v1/files?path=disconnected HTTP/1.1\r\nHost: {}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Length: 3\r\nX-Content-SHA256: {}\r\n\r\n123",
        server.addr,
        sha256_hex(b"123"),
    );
    socket.write_all(request.as_bytes()).await.unwrap();
    wait_for_publish(&storage).await;
    socket.set_zero_linger().unwrap();
    drop(socket);
    storage.measured_free.store(999, Ordering::SeqCst);
    storage.release_publish.notify_one();
    server.stop().await;
    assert_eq!(storage.deleted.load(Ordering::SeqCst), 2);
    assert!(files(&dir.path().join("blobs")).is_empty());
    assert!(files(&dir.path().join("tmp")).is_empty());
}

#[tokio::test]
async fn resumable_upload_persists_parts_enforces_quota_and_allows_retry() {
    let dir = tempfile::tempdir().unwrap();
    let total = 8 * 1024 * 1024 + 4;
    let server = Server::start(config(&dir, total + 1), None).await;
    let client = server.typed();
    let init = InitUploadRequest {
        path: "resumable/payload.bin".to_owned(),
        size_bytes: total,
        mime: None,
        part_size: None,
    };
    let upload = client.init_upload(&init).await.unwrap();
    let first = Bytes::from(vec![b'a'; upload.part_size as usize]);
    let last = Bytes::from_static(b"tail");
    let mut hash = Sha256Hasher::new();
    hash.update(&first);
    hash.update(&last);
    let final_hash = hash.finish();
    client_error(
        client
            .put_file(
                "no-room",
                UploadBody::from_bytes(Bytes::from_static(b"12")),
                None,
                None,
            )
            .await
            .unwrap_err(),
        StatusCode::INSUFFICIENT_STORAGE,
        "ERR_QUOTA_EXCEEDED",
    );
    client_error(
        client
            .put_part(&upload.upload_id, 0, UploadBody::from_bytes(last.clone()))
            .await
            .unwrap_err(),
        StatusCode::BAD_REQUEST,
        "ERR_BAD_REQUEST",
    );
    client_error(
        client
            .complete_upload(&upload.upload_id, &final_hash, None)
            .await
            .unwrap_err(),
        StatusCode::CONFLICT,
        "ERR_CONFLICT",
    );
    // Trailer arrives first using HTTP chunked framing; expected length is in session metadata.
    let chunked = reqwest::Body::wrap_stream(stream::iter([
        Ok::<_, std::io::Error>(last.slice(..2)),
        Ok(last.slice(2..)),
    ]));
    let part_url = server.url(&format!("/v1/uploads/{}/parts/2", upload.upload_id));
    let response = server
        .http
        .put(part_url)
        .bearer_auth(TOKEN)
        .header("x-content-sha256", sha256_hex(&last))
        .body(chunked)
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::NO_CONTENT);
    assert_eq!(files(&dir.path().join("blobs")).len(), 1);
    server.stop().await;

    let server = Server::start(config(&dir, total + 1), None).await;
    let client = server.typed();
    let (a, b) = tokio::join!(
        client.put_part(&upload.upload_id, 1, UploadBody::from_bytes(first.clone())),
        client.put_part(&upload.upload_id, 2, UploadBody::from_bytes(last.clone())),
    );
    a.unwrap();
    b.unwrap();
    assert_eq!(files(&dir.path().join("blobs")).len(), 2);
    client_error(
        client
            .complete_upload(&upload.upload_id, &sha256_hex(b"wrong"), None)
            .await
            .unwrap_err(),
        StatusCode::UNPROCESSABLE_ENTITY,
        "ERR_CHECKSUM_MISMATCH",
    );
    client_error(
        client
            .complete_upload(&upload.upload_id, &final_hash, Some("\"no-match\""))
            .await
            .unwrap_err(),
        StatusCode::CONFLICT,
        "ERR_CONFLICT",
    );
    let response = client
        .complete_upload(&upload.upload_id, &final_hash, None)
        .await
        .unwrap();
    assert_eq!(response.item.sha256.as_deref(), Some(final_hash.as_str()));
    assert_eq!(response.quota.used_bytes, total);
    assert_eq!(files(&dir.path().join("blobs")).len(), 1);
    let bytes = client
        .download(&init.path, None)
        .await
        .unwrap()
        .bytes()
        .await
        .unwrap();
    assert_eq!(bytes.len() as u64, total);
    assert_eq!(sha256_hex(&bytes), final_hash);

    let next = client
        .init_upload(&InitUploadRequest {
            path: "abort".to_owned(),
            size_bytes: 1,
            mime: None,
            part_size: None,
        })
        .await
        .unwrap();
    client
        .put_part(
            &next.upload_id,
            1,
            UploadBody::from_bytes(Bytes::from_static(b"z")),
        )
        .await
        .unwrap();
    client.abort_upload(&next.upload_id).await.unwrap();
    client_error(
        client.abort_upload(&next.upload_id).await.unwrap_err(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    );
    assert_eq!(files(&dir.path().join("blobs")).len(), 1);
    assert!(files(&dir.path().join("tmp")).is_empty());
    server.stop().await;
}

fn upload_of(path: &str, size_bytes: u64) -> InitUploadRequest {
    InitUploadRequest {
        path: path.to_owned(),
        size_bytes,
        mime: None,
        part_size: None,
    }
}

/// Sends the headers and the first bytes of a request, then leaves the socket open.
async fn stalled_put(server: &Server, target: &str, body: &[u8], sent: usize) -> TcpStream {
    let mut socket = TcpStream::connect(server.addr).await.unwrap();
    let header = format!(
        "PUT {target} HTTP/1.1\r\nHost: {}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Length: {}\r\nX-Content-SHA256: {}\r\n\r\n",
        server.addr,
        body.len(),
        sha256_hex(body),
    );
    socket.write_all(header.as_bytes()).await.unwrap();
    socket.write_all(&body[..sent]).await.unwrap();
    socket
}

#[tokio::test]
async fn silent_client_does_not_block_its_upload_from_completing() {
    let dir = tempfile::tempdir().unwrap();
    let mut settings = config(&dir, 1 << 20);
    settings.body_idle_timeout = Duration::from_millis(300);
    let server = Server::start(settings, None).await;
    let client = server.typed();
    let body = vec![b'x'; 200_000];
    let upload = client
        .init_upload(&upload_of("roaming.bin", body.len() as u64))
        .await
        .unwrap();
    let part = format!("/v1/uploads/{}/parts/1", upload.upload_id);
    // The client loses its network mid-part. No FIN or RST ever reaches the server.
    let lost = stalled_put(&server, &part, &body, 1000).await;
    until(|| !files(&dir.path().join("tmp")).is_empty()).await;

    // It reconnects and finishes the same session.
    client
        .put_part(
            &upload.upload_id,
            1,
            UploadBody::from_bytes(Bytes::from(body.clone())),
        )
        .await
        .unwrap();
    let done = timeout(
        Duration::from_secs(5),
        client.complete_upload(&upload.upload_id, &sha256_hex(&body), None),
    )
    .await
    .expect("completion waited for the lost connection")
    .unwrap();
    assert_eq!(done.item.size_bytes, body.len() as u64);
    until(|| files(&dir.path().join("tmp")).is_empty()).await;
    drop(lost);
    server.stop().await;
}

/// A laptop that sleeps during an upload finds this answer when it wakes up.
#[tokio::test]
async fn upload_cut_off_after_a_pause_can_be_retried() {
    let dir = tempfile::tempdir().unwrap();
    let mut settings = config(&dir, 1 << 20);
    settings.body_idle_timeout = Duration::from_millis(300);
    let server = Server::start(settings, None).await;
    let client = server.typed();
    let body = vec![b'x'; 200_000];
    let upload = client
        .init_upload(&upload_of("parts.bin", body.len() as u64))
        .await
        .unwrap();
    let part = format!("/v1/uploads/{}/parts/1", upload.upload_id);
    for target in ["/v1/files?path=whole.bin", &part] {
        let mut paused = stalled_put(&server, target, &body, 1000).await;
        let mut answer = Vec::new();
        timeout(Duration::from_secs(5), paused.read_to_end(&mut answer))
            .await
            .expect("no answer")
            .unwrap();
        let answer = String::from_utf8(answer).unwrap();
        assert!(answer.starts_with("HTTP/1.1 408 "), "{target}: {answer}");
        assert!(answer.contains(r#""retryable":true"#), "{target}: {answer}");
    }
    server.stop().await;
}

#[tokio::test]
async fn rejected_upload_reports_its_error_instead_of_a_connection_reset() {
    use std::io::{BufRead, BufReader, Read, Write};

    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let addr = server.addr;
    let (head, body) = tokio::task::spawn_blocking(move || {
        let body = vec![b'x'; 16 * 1024 * 1024];
        let mut socket = std::net::TcpStream::connect(addr).unwrap();
        write!(
            socket,
            "PUT /v1/files?path=big.bin HTTP/1.1\r\nHost: {addr}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Length: {}\r\nX-Content-SHA256: {}\r\n\r\n",
            body.len(),
            sha256_hex(&body),
        )
        .unwrap();
        socket.write_all(&body)?;
        // Read the whole answer. Closing with part of it unread aborts the connection, and macOS
        // sometimes does not tell the server, which then waits for the body until its grace period.
        let mut answer = BufReader::new(socket);
        let (mut head, mut length) = (String::new(), 0);
        while !head.ends_with("\r\n\r\n") {
            let start = head.len();
            if answer.read_line(&mut head)? == 0 {
                return Err(std::io::ErrorKind::UnexpectedEof.into());
            }
            if let Some(value) = head[start..].to_lowercase().strip_prefix("content-length:") {
                length = value.trim().parse().unwrap();
            }
        }
        let mut body = vec![0; length];
        answer.read_exact(&mut body)?;
        Ok::<_, std::io::Error>((head, body))
    })
    .await
    .unwrap()
    .expect("the server reset the connection before the client read the 507");
    assert!(head.starts_with("HTTP/1.1 507"), "{head}");
    let body: ErrorEnvelope = serde_json::from_slice(&body).unwrap();
    assert_eq!(body.error.code, "ERR_QUOTA_EXCEEDED");
    server.stop().await;
}

/// Sends the head of an upload and the first half of its body.
async fn half_upload(server: &Server, path: &str, body: &[u8]) -> TcpStream {
    let mut socket = TcpStream::connect(server.addr).await.unwrap();
    let head = format!(
        "PUT /v1/files?path={path} HTTP/1.1\r\nHost: {}\r\nAuthorization: Bearer {TOKEN}\r\nContent-Length: {}\r\nX-Content-SHA256: {}\r\n\r\n",
        server.addr,
        body.len(),
        sha256_hex(body),
    );
    socket.write_all(head.as_bytes()).await.unwrap();
    socket.write_all(&body[..body.len() / 2]).await.unwrap();
    socket
}

async fn status_line(socket: &mut TcpStream) -> String {
    let mut status = [0; 12];
    socket.read_exact(&mut status).await.unwrap();
    String::from_utf8(status.to_vec()).unwrap()
}

#[tokio::test]
async fn shutdown_does_not_wait_for_the_rest_of_a_rejected_upload() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let mut silent = half_upload(&server, "big.bin", &[b'x'; 200_000]).await;
    assert_eq!(status_line(&mut silent).await, "HTTP/1.1 507");
    // `stop` fails when the server needs more than five seconds.
    server.stop().await;
    drop(silent);
}

#[tokio::test]
async fn uploads_that_still_arrive_during_shutdown_get_their_answers() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 300_000), None).await;
    let (good, big) = (vec![b'g'; 200_000], vec![b'b'; 400_000]);
    let mut accepted = half_upload(&server, "good.bin", &good).await;
    // Only this request can have staged bytes. Leave it paused throughout the slow send.
    until(|| {
        files(&dir.path().join("tmp")).iter().any(|path| {
            path.metadata()
                .is_ok_and(|entry| entry.len() == (good.len() / 2) as u64)
        })
    })
    .await;
    let mut rejected = half_upload(&server, "big.bin", &big).await;
    let mut silent = half_upload(&server, "silent.bin", &big).await;
    timeout(Duration::from_secs(10), async {
        assert_eq!(status_line(&mut silent).await, "HTTP/1.1 507");
        // Wait for the other rejection too, but read its answer after sending the body.
        assert_eq!(rejected.peek(&mut [0; 1]).await.unwrap(), 1);
    })
    .await
    .expect("rejected requests never reached the server");

    let Server { shutdown, task, .. } = server;
    // Include the send in the deadline so the ten-second shutdown grace cannot pass the test.
    timeout(Duration::from_secs(5), async {
        shutdown.send(()).unwrap();
        // 25 pieces over 1.625 s. Only the silent connection should time out after a second.
        for part in big[big.len() / 2..].chunks(8_000) {
            sleep(Duration::from_millis(65)).await;
            rejected.write_all(part).await.unwrap();
        }
        assert_eq!(status_line(&mut rejected).await, "HTTP/1.1 507");
        accepted.write_all(&good[good.len() / 2..]).await.unwrap();
        assert_eq!(status_line(&mut accepted).await, "HTTP/1.1 201");
        task.await.unwrap().unwrap();
    })
    .await
    .expect("shutdown exceeded five seconds");
    drop(silent);
}

#[tokio::test]
async fn shutdown_does_not_wait_for_a_client_that_stopped_reading() {
    let dir = tempfile::tempdir().unwrap();
    let mut settings = config(&dir, 64 << 20);
    settings.shutdown_grace = Duration::from_millis(300);
    let server = Server::start(settings, None).await;
    let client = server.typed();
    client
        .put_file(
            "film.bin",
            UploadBody::from_bytes(Bytes::from(vec![b'x'; 32 << 20])),
            None,
            None,
        )
        .await
        .unwrap();
    let mut stalled = client.download("film.bin", None).await.unwrap();
    stalled.chunk().await.unwrap().unwrap();
    // `stop` fails when the server needs more than five seconds.
    server.stop().await;
    drop(stalled);
}

/// Holds back the first block read until the test releases it.
struct SlowFirstRead {
    inner: LocalFsStorage,
    opens: AtomicUsize,
    entered: Notify,
    release: Notify,
}

#[async_trait]
impl StorageBackend for SlowFirstRead {
    fn driver_name(&self) -> &'static str {
        self.inner.driver_name()
    }
    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        self.inner.publish(key, staged).await
    }
    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        if self.opens.fetch_add(1, Ordering::SeqCst) == 0 {
            self.entered.notify_one();
            self.release.notified().await;
        }
        self.inner.open(key, range).await
    }
    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        self.inner.delete(key).await
    }
    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        self.inner.disk_free_bytes().await
    }
}

#[tokio::test]
async fn closing_one_download_does_not_fail_another_reader_of_the_same_block() {
    let dir = tempfile::tempdir().unwrap();
    let storage = Arc::new(SlowFirstRead {
        inner: LocalFsStorage::new(dir.path()).await.unwrap(),
        opens: AtomicUsize::new(0),
        entered: Notify::new(),
        release: Notify::new(),
    });
    let server = Server::start(config(&dir, 1000), Some(storage.clone())).await;
    let client = server.typed();
    put(&client, "clip.mp4", b"moving pictures").await;

    let first = tokio::spawn({
        let client = client.clone();
        async move { client.download("clip.mp4", None).await }
    });
    storage.entered.notified().await;
    let second = tokio::spawn({
        let client = client.clone();
        async move { client.download("clip.mp4", None).await }
    });
    // Let the second request join the read that the first one started.
    sleep(Duration::from_millis(200)).await;
    first.abort();
    let response = timeout(Duration::from_secs(5), second)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(response.bytes().await.unwrap(), b"moving pictures"[..]);
    storage.release.notify_one();
    server.stop().await;
}

/// Pretends the last activity of every resumable session was `age` ago.
fn age_uploads(dir: &TempDir, age: Duration) {
    let conn = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
    let changed = conn
        .execute(
            "UPDATE uploads SET last_active = last_active - ?1",
            [age.as_millis() as i64],
        )
        .unwrap();
    assert!(changed > 0);
}

#[tokio::test]
async fn abandoned_upload_session_gives_up_its_path_and_quota() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let client = server.typed();
    let first = client
        .init_upload(&upload_of("notes.bin", 600))
        .await
        .unwrap();
    let part = Bytes::from(vec![b'a'; 600]);
    client
        .put_part(&first.upload_id, 1, UploadBody::from_bytes(part.clone()))
        .await
        .unwrap();

    // A live session keeps its path, even when another request is slow to deliver.
    client_error(
        client
            .init_upload(&upload_of("notes.bin", 601))
            .await
            .unwrap_err(),
        StatusCode::CONFLICT,
        "ERR_CONFLICT",
    );
    age_uploads(&dir, Duration::from_secs(120));
    let target = format!("/v1/uploads/{}/parts/1", first.upload_id);
    let busy = stalled_put(&server, &target, &part, 10).await;
    until(|| !files(&dir.path().join("tmp")).is_empty()).await;
    client_error(
        client
            .init_upload(&upload_of("notes.bin", 601))
            .await
            .unwrap_err(),
        StatusCode::CONFLICT,
        "ERR_CONFLICT",
    );
    drop(busy);
    until(|| files(&dir.path().join("tmp")).is_empty()).await;

    // The client was killed and the file changed size. Its next attempt replaces the session.
    let second = client
        .init_upload(&upload_of("notes.bin", 601))
        .await
        .unwrap();
    assert_ne!(first.upload_id, second.upload_id);
    client_error(
        client.abort_upload(&first.upload_id).await.unwrap_err(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    );
    until(|| files(&dir.path().join("blobs")).is_empty()).await;

    // Nobody returns for the replacement. After a day its quota is available again.
    let body = || UploadBody::from_bytes(Bytes::from(vec![b'b'; 900]));
    client_error(
        client
            .put_file("other.bin", body(), None, None)
            .await
            .unwrap_err(),
        StatusCode::INSUFFICIENT_STORAGE,
        "ERR_QUOTA_EXCEEDED",
    );
    age_uploads(&dir, Duration::from_secs(25 * 60 * 60));
    client
        .put_file("other.bin", body(), None, None)
        .await
        .unwrap();
    client_error(
        client.abort_upload(&second.upload_id).await.unwrap_err(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    );
    server.stop().await;
}

#[tokio::test]
async fn upload_sessions_from_an_older_database_keep_working() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, CLIP), None).await;
    let client = server.typed();
    let old = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &old, 1, b'a').await.unwrap();
    server.stop().await;
    // The table as released servers create it: one session per path and no activity time.
    let conn = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
    conn.execute_batch(
        "PRAGMA foreign_keys = OFF;
         CREATE TABLE released (
             id TEXT PRIMARY KEY,
             path TEXT NOT NULL UNIQUE,
             size_bytes INTEGER NOT NULL,
             mime TEXT NOT NULL,
             part_size INTEGER NOT NULL
         );
         INSERT INTO released SELECT id, path, size_bytes, mime, part_size FROM uploads;
         DROP TABLE uploads;
         ALTER TABLE released RENAME TO uploads;",
    )
    .unwrap();
    drop(conn);

    // The part that was already stored survives the change, also across another restart.
    for _ in 0..2 {
        let server = Server::start(config(&dir, CLIP), None).await;
        let other = server.typed().init_upload(&clip()).await.unwrap();
        assert_ne!(other.upload_id, old);
        server.stop().await;
    }
    let server = Server::start(config(&dir, CLIP), None).await;
    let client = server.typed();
    clip_part(&client, &old, 2, b'a').await.unwrap();
    client
        .complete_upload(&old, &sha256_hex(clip_of(b'a')), None)
        .await
        .unwrap();
    assert!(read(&client, "clip.mov").await == clip_of(b'a'));

    // Foreign keys are on again: ending a session forgets its parts.
    let next = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &next, 1, b'b').await.unwrap();
    client.abort_upload(&next).await.unwrap();
    until(|| files(&dir.path().join("blobs")).len() == 1).await;
    server.stop().await;
    let conn = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
    let parts: i64 = conn
        .query_row("SELECT COUNT(*) FROM upload_parts", [], |row| row.get(0))
        .unwrap();
    assert_eq!(parts, 0);
}

const PART: usize = 1024 * 1024;
const CLIP: u64 = PART as u64 + 4;

/// Uploads one of the two parts of a `CLIP`, filled with the device's own byte.
async fn clip_part(
    client: &TailDriveClient,
    id: &str,
    number: u64,
    device: u8,
) -> Result<(), ClientError> {
    let body = vec![device; if number == 1 { PART } else { 4 }];
    client
        .put_part(id, number, UploadBody::from_bytes(Bytes::from(body)))
        .await
}

fn clip() -> InitUploadRequest {
    InitUploadRequest {
        part_size: Some(PART as u64),
        ..upload_of("clip.mov", CLIP)
    }
}

fn clip_of(device: u8) -> Vec<u8> {
    vec![device; CLIP as usize]
}

/// Two devices save different content of the same size at one path. Whatever happens to the first
/// upload, the second one must be able to finish with its own content.
#[tokio::test]
async fn a_failed_upload_leaves_another_device_s_upload_alone() {
    for first_completes in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        // Only one of them can end up at the path, so both fit in the quota for one.
        let server = Server::start(config(&dir, CLIP), None).await;
        let client = server.typed();
        let first = client.init_upload(&clip()).await.unwrap().upload_id;
        let second = client.init_upload(&clip()).await.unwrap().upload_id;
        clip_part(&client, &second, 1, b'b').await.unwrap();
        clip_part(&client, &first, 1, b'a').await.unwrap();
        if first_completes {
            clip_part(&client, &first, 2, b'a').await.unwrap();
            client_error(
                client
                    .complete_upload(&first, &sha256_hex(b"wrong"), None)
                    .await
                    .unwrap_err(),
                StatusCode::UNPROCESSABLE_ENTITY,
                "ERR_CHECKSUM_MISMATCH",
            );
        }
        client.abort_upload(&first).await.unwrap();

        clip_part(&client, &second, 2, b'b').await.unwrap();
        let done = client
            .complete_upload(&second, &sha256_hex(clip_of(b'b')), None)
            .await
            .unwrap();
        assert_eq!(done.quota.used_bytes, CLIP);
        assert!(read(&client, "clip.mov").await == clip_of(b'b'));
        assert_eq!(files(&dir.path().join("blobs")).len(), 1);
        server.stop().await;
    }
}

/// The hash of the whole file is the last defense if parts of different contents meet. Small files,
/// large files and object storage each assemble their parts in a different way.
#[tokio::test]
async fn parts_of_different_contents_are_never_committed_together() {
    const LARGE: usize = 8 * 1024 * 1024;
    for (part, object_storage) in [(PART, false), (LARGE, false), (PART, true)] {
        let dir = tempfile::tempdir().unwrap();
        let storage: Option<Arc<dyn StorageBackend>> = if object_storage {
            Some(DelayedStorage::new(&dir, u64::MAX / 2, false).await)
        } else {
            None
        };
        let server = Server::start(config(&dir, 100 * LARGE as u64), storage).await;
        let client = server.typed();
        put(&client, "clip.mov", b"before").await;
        let request = InitUploadRequest {
            part_size: Some(part as u64),
            ..upload_of("clip.mov", part as u64 + 4)
        };
        let id = client.init_upload(&request).await.unwrap().upload_id;
        for (number, body) in [(1, vec![b'a'; part]), (2, vec![b'b'; 4])] {
            let body = UploadBody::from_bytes(Bytes::from(body));
            client.put_part(&id, number, body).await.unwrap();
        }
        for device in *b"ab" {
            let whole = sha256_hex(vec![device; part + 4]);
            client_error(
                client.complete_upload(&id, &whole, None).await.unwrap_err(),
                StatusCode::UNPROCESSABLE_ENTITY,
                "ERR_CHECKSUM_MISMATCH",
            );
        }
        assert_eq!(read(&client, "clip.mov").await, "before");
        server.stop().await;
    }
}

/// Clients that predate `If-Match` complete without a condition. The second one to finish must not
/// silently replace a file it never saw.
#[tokio::test]
async fn the_first_finished_upload_ends_the_others_for_its_path() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, CLIP), None).await;
    let client = server.typed();
    let first = client.init_upload(&clip()).await.unwrap().upload_id;
    let second = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &first, 1, b'a').await.unwrap();
    clip_part(&client, &second, 1, b'b').await.unwrap();
    clip_part(&client, &second, 2, b'b').await.unwrap();
    clip_part(&client, &first, 2, b'a').await.unwrap();
    client
        .complete_upload(&first, &sha256_hex(clip_of(b'a')), None)
        .await
        .unwrap();

    let late_part = clip_part(&client, &second, 2, b'b').await.unwrap_err();
    client_error(late_part, StatusCode::NOT_FOUND, "ERR_NOT_FOUND");
    client_error(
        client
            .complete_upload(&second, &sha256_hex(clip_of(b'b')), None)
            .await
            .unwrap_err(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    );
    assert!(read(&client, "clip.mov").await == clip_of(b'a'));
    until(|| files(&dir.path().join("blobs")).len() == 1).await;
    assert!(files(&dir.path().join("tmp")).is_empty());
    server.stop().await;
}

// Bounds for deadlocks, including the local file and WAL syncs before publication.
const PUBLISH_GUARD: Duration = Duration::from_secs(30);

async fn wait_for_publish(storage: &DelayedStorage) {
    timeout(PUBLISH_GUARD, storage.publish_entered.notified())
        .await
        .expect("upload never reached the publication barrier");
}

/// The same rule holds when the second upload was already past its checks.
#[tokio::test]
async fn an_upload_that_was_completing_does_not_replace_the_first_to_finish() {
    for create_only in [false, true] {
        let dir = tempfile::tempdir().unwrap();
        let storage = DelayedStorage::new(&dir, 100 * CLIP, false).await;
        let server = Server::start(config(&dir, CLIP), Some(storage.clone())).await;
        let client = server.typed();
        let mut ids = Vec::new();
        for device in *b"ab" {
            let id = client.init_upload(&clip()).await.unwrap().upload_id;
            clip_part(&client, &id, 1, device).await.unwrap();
            clip_part(&client, &id, 2, device).await.unwrap();
            ids.push(id);
        }
        storage.block_publish.store(true, Ordering::SeqCst);
        let slow = tokio::spawn({
            let (client, id) = (client.clone(), ids[1].clone());
            async move {
                let condition = if create_only {
                    WriteCondition::CreateOnly
                } else {
                    WriteCondition::Overwrite
                };
                client
                    .complete_upload(&id, &sha256_hex(clip_of(b'b')), condition)
                    .await
            }
        });
        wait_for_publish(&storage).await;
        storage.block_publish.store(false, Ordering::SeqCst);
        let hash = sha256_hex(clip_of(b'a'));
        let first = client.complete_upload(&ids[0], &hash, None);
        timeout(Duration::from_secs(20), first)
            .await
            .expect("the uploads wait for each other")
            .unwrap();
        storage.release_publish.notify_one();
        let (status, code) = if create_only {
            (StatusCode::CONFLICT, "ERR_CONFLICT")
        } else {
            (StatusCode::NOT_FOUND, "ERR_NOT_FOUND")
        };
        client_error(slow.await.unwrap().unwrap_err(), status, code);
        assert!(read(&client, "clip.mov").await == clip_of(b'a'));
        // Both replies include cleanup of their retired parts and the losing blob.
        assert_eq!(files(&dir.path().join("blobs")).len(), 1);
        server.stop().await;
    }
}

/// Released apps start over after a crash, and the Web UI continues with the id it kept.
#[tokio::test]
async fn an_interrupted_upload_can_continue_or_start_over() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, CLIP), None).await;
    let client = server.typed();
    let kept = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &kept, 1, b'a').await.unwrap();
    server.stop().await;

    // Another device's attempt at the same path does not disturb it.
    let server = Server::start(config(&dir, CLIP), None).await;
    let client = server.typed();
    client.init_upload(&clip()).await.unwrap();
    clip_part(&client, &kept, 2, b'a').await.unwrap();
    client
        .complete_upload(&kept, &sha256_hex(clip_of(b'a')), None)
        .await
        .unwrap();
    assert!(read(&client, "clip.mov").await == clip_of(b'a'));

    // A killed app never aborts. Its next attempt needs no quota beyond the first one, and
    // finishing leaves nothing of either behind.
    let killed = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &killed, 1, b'x').await.unwrap();
    let again = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &again, 1, b'c').await.unwrap();
    clip_part(&client, &again, 2, b'c').await.unwrap();
    client
        .complete_upload(&again, &sha256_hex(clip_of(b'c')), None)
        .await
        .unwrap();
    assert!(read(&client, "clip.mov").await == clip_of(b'c'));
    assert_eq!(files(&dir.path().join("blobs")).len(), 1);
    server.stop().await;
}

/// An app that is killed again and again must not fill the disk with its unfinished attempts.
#[tokio::test]
async fn a_new_attempt_removes_the_parts_of_abandoned_ones() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, CLIP), None).await;
    let client = server.typed();
    let waiting = client.init_upload(&clip()).await.unwrap().upload_id;
    let killed = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &killed, 1, b'x').await.unwrap();
    age_uploads(&dir, Duration::from_secs(120));
    client.init_upload(&clip()).await.unwrap();
    until(|| files(&dir.path().join("blobs")).is_empty()).await;
    client_error(
        client.abort_upload(&killed).await.unwrap_err(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    );
    // A session without parts takes no disk, and its device may still be waiting for its turn.
    clip_part(&client, &waiting, 1, b'a').await.unwrap();
    server.stop().await;
}

/// Sends a request and hangs up before the server can answer it.
async fn hang_up<T>(request: impl Future<Output = T>) {
    let _ = timeout(Duration::from_millis(300), request).await;
    // Let the server notice that the connection is gone.
    sleep(Duration::from_millis(200)).await;
}

/// Run just the disappearing request on a separate connection to the same App.
/// The bodyless DELETE reaches Drive::abort on its first poll. For PUTs also
/// wait for storage to confirm that the entire body has been published.
/// Wait for the server to drop the handler before unblocking any work.
async fn disconnect_pending<F: Future>(
    app: &App,
    publishing: Option<&DelayedStorage>,
    send: impl FnOnce(TailDriveClient) -> F,
) {
    use axum::{
        extract::Request,
        middleware::{self, Next},
    };

    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let client = TailDriveClient::new(&url, Some(TOKEN.to_owned())).unwrap();
    let (started, mut pending) = mpsc::channel(1);
    let router = app
        .router()
        .layer(middleware::from_fn(move |req: Request, next: Next| {
            let started = started.clone();
            async move {
                let (done, dropped) = oneshot::channel();
                let mut response = std::pin::pin!(next.run(req));
                assert!(futures_util::poll!(&mut response).is_pending());
                started.try_send(dropped).unwrap();
                let response = response.await;
                let _ = done.send(());
                response
            }
        }));
    let (stop, stopped) = oneshot::channel();
    let server = tokio::spawn(async move {
        axum::serve(
            listener,
            router.into_make_service_with_connect_info::<SocketAddr>(),
        )
        .with_graceful_shutdown(async {
            let _ = stopped.await;
        })
        .await
        .unwrap();
    });
    let dropped = tokio::select! {
        _ = send(client) => panic!("server answered before disconnect"),
        dropped = timeout(PUBLISH_GUARD, async {
            let dropped = pending.recv().await;
            if let Some(storage) = publishing {
                storage.publish_entered.notified().await;
            }
            dropped
        }) => dropped.expect("request never reached the barrier").expect("handler never started"),
    };
    assert!(
        timeout(PUBLISH_GUARD, dropped)
            .await
            .expect("handler still running")
            .is_err()
    );
    stop.send(()).unwrap();
    timeout(Duration::from_secs(5), server)
        .await
        .unwrap()
        .unwrap();
}

/// A part can take longer to publish than a client waits for its abort.
#[tokio::test]
async fn an_abort_does_not_depend_on_a_part_or_a_waiting_client() {
    for client_waits in [true, false] {
        let dir = tempfile::tempdir().unwrap();
        let storage = DelayedStorage::new(&dir, 100 * CLIP, true).await;
        let (server, app) =
            Server::start_with_app(config(&dir, CLIP + 1), Some(storage.clone())).await;
        let client = server.typed();
        let id = client.init_upload(&clip()).await.unwrap().upload_id;
        let part = tokio::spawn({
            let (client, id) = (client.clone(), id.clone());
            async move { clip_part(&client, &id, 1, b'a').await }
        });
        wait_for_publish(&storage).await;
        let other_size = upload_of("clip.mov", CLIP + 1);
        if client_waits {
            let abort = timeout(Duration::from_secs(5), client.abort_upload(&id));
            abort.await.expect("waited for the part").unwrap();
        } else {
            // Hold reservations until the DELETE handler has gone away. The
            // abort must survive even if it has yet to acquire that lock.
            storage.pause_disk.store(true, Ordering::SeqCst);
            let holder = tokio::spawn({
                let client = client.clone();
                async move { client.init_upload(&upload_of("hold", 0)).await }
            });
            timeout(PUBLISH_GUARD, storage.disk_entered.notified())
                .await
                .unwrap();
            let id = &id;
            disconnect_pending(
                &app,
                None,
                |client| async move { client.abort_upload(id).await },
            )
            .await;
            storage.release_disk.notify_one();
            holder.await.unwrap().unwrap();
            let db = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
            until_within(PUBLISH_GUARD, || {
                db.query_row(
                    "SELECT NOT EXISTS(SELECT 1 FROM uploads WHERE id = ?1)",
                    [id],
                    |r| r.get(0),
                )
                .unwrap()
            })
            .await;
        }
        // Neither the path nor the quota waits for the cancelled upload.
        client.init_upload(&other_size).await.unwrap();
        storage.block_publish.store(false, Ordering::SeqCst);
        storage.release_publish.notify_one();
        client_error(
            part.await.unwrap().unwrap_err(),
            StatusCode::NOT_FOUND,
            "ERR_NOT_FOUND",
        );
        assert!(files(&dir.path().join("blobs")).is_empty());
        drop(app);
        server.stop().await;
    }
}

#[tokio::test]
async fn an_abort_stops_a_completion_that_has_not_committed() {
    let dir = tempfile::tempdir().unwrap();
    let storage = DelayedStorage::new(&dir, 100 * CLIP, false).await;
    let server = Server::start(config(&dir, 10 * CLIP), Some(storage.clone())).await;
    let client = server.typed();
    put(&client, "clip.mov", b"before").await;
    let id = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &id, 1, b'a').await.unwrap();
    clip_part(&client, &id, 2, b'a').await.unwrap();
    storage.block_publish.store(true, Ordering::SeqCst);
    let complete = tokio::spawn({
        let (client, id) = (client.clone(), id.clone());
        async move {
            let hash = sha256_hex(clip_of(b'a'));
            client.complete_upload(&id, &hash, None).await
        }
    });
    storage.publish_entered.notified().await;
    let abort = timeout(Duration::from_secs(5), client.abort_upload(&id));
    abort.await.expect("waited for the completion").unwrap();
    storage.block_publish.store(false, Ordering::SeqCst);
    storage.release_publish.notify_one();
    client_error(
        complete.await.unwrap().unwrap_err(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    );
    assert_eq!(read(&client, "clip.mov").await, "before");
    until(|| files(&dir.path().join("blobs")).len() == 1).await;
    server.stop().await;
}

/// Either the upload finishes and the abort finds nothing, or the abort wins and no file appears.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn an_abort_never_removes_a_finished_file() {
    use futures_util::StreamExt;

    const RACES: u64 = 200;
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1_000_000), None).await;
    let client = &server.typed();
    // Overlap independent paths while keeping every original abort delay.
    let run = |round| async move {
        let path = format!("race-{round}");
        let id = client
            .init_upload(&upload_of(&path, 4))
            .await
            .unwrap()
            .upload_id;
        let body = UploadBody::from_bytes(Bytes::from_static(b"race"));
        client.put_part(&id, 1, body).await.unwrap();
        let hash = sha256_hex(b"race");
        let complete = client.complete_upload(&id, &hash, None);
        let (complete, abort) = if round == RACES {
            // With slow syncs every race can go to abort. Also exercise a late abort.
            (complete.await, client.abort_upload(&id).await)
        } else {
            tokio::join!(complete, async {
                sleep(Duration::from_micros(round * 50)).await;
                client.abort_upload(&id).await
            })
        };
        let finished = complete.is_ok();
        let lost = if finished {
            assert_eq!(read(client, &path).await, "race");
            abort.unwrap_err()
        } else {
            assert_ne!(round, RACES, "uncontested completion failed: {complete:?}");
            abort.unwrap();
            client_error(
                client.download(&path, None).await.unwrap_err(),
                StatusCode::NOT_FOUND,
                "ERR_NOT_FOUND",
            );
            complete.unwrap_err()
        };
        client_error(lost, StatusCode::NOT_FOUND, "ERR_NOT_FOUND");
        usize::from(finished)
    };
    let finished = stream::iter(0..=RACES)
        .map(run)
        .buffer_unordered(4)
        .fold(0, |count, n| async move { count + n })
        .await;
    until_within(PUBLISH_GUARD, || {
        files(&dir.path().join("blobs")).len() == finished
    })
    .await;
    server.stop().await;
}

/// A write that commits also removes what it replaced, whether or not its client is still there.
#[tokio::test]
async fn replaced_content_is_removed_after_the_client_has_gone() {
    let dir = tempfile::tempdir().unwrap();
    let storage = DelayedStorage::new(&dir, 100 * CLIP, false).await;
    let (server, app) =
        Server::start_with_app(config(&dir, 10 * CLIP), Some(storage.clone())).await;
    let client = server.typed();
    put(&client, "note.md", b"old").await;
    let id = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &id, 1, b'a').await.unwrap();

    storage.block_publish.store(true, Ordering::SeqCst);
    let release = async |replaced| {
        storage.release_publish.notify_one();
        until_within(PUBLISH_GUARD, || {
            storage.deleted.load(Ordering::SeqCst) == replaced
        })
        .await;
        assert_eq!(files(&dir.path().join("blobs")).len(), 2);
    };

    disconnect_pending(&app, Some(&storage), |client| async move {
        put(&client, "note.md", b"new").await
    })
    .await;
    release(1).await;
    disconnect_pending(&app, Some(&storage), |client| async move {
        clip_part(&client, &id, 1, b'b').await
    })
    .await;
    release(2).await;
    let blobs = files(&dir.path().join("blobs"));
    assert!(
        blobs
            .iter()
            .any(|p| std::fs::read(p).unwrap() == vec![b'b'; PART])
    );
    drop(app);
    storage.block_publish.store(false, Ordering::SeqCst);
    assert_eq!(read(&client, "note.md").await, "new");
    server.stop().await;
}

/// A disk that is full until something is deleted.
struct SmallDisk {
    local: LocalFsStorage,
    blobs: PathBuf,
    capacity: u64,
}

#[async_trait]
impl StorageBackend for SmallDisk {
    fn driver_name(&self) -> &'static str {
        self.local.driver_name()
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        self.local.publish(key, staged).await
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        self.local.open(key, range).await
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        self.local.delete(key).await
    }

    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        let used: u64 = files(&self.blobs)
            .iter()
            .filter_map(|path| Some(path.metadata().ok()?.len()))
            .sum();
        Ok(Some(self.capacity.saturating_sub(used)))
    }
}

#[tokio::test]
async fn expired_uploads_make_room_before_a_write_is_refused() {
    let part_of = |bytes: &'static [u8]| UploadBody::from_bytes(Bytes::from_static(bytes));
    for write in ["put", "init", "part", "complete"] {
        let dir = tempfile::tempdir().unwrap();
        let server = Server::start(config(&dir, 100 * CLIP), None).await;
        let client = server.typed();
        let expired = client.init_upload(&clip()).await.unwrap().upload_id;
        clip_part(&client, &expired, 1, b'x').await.unwrap();
        let live = client.init_upload(&upload_of("live", 4)).await.unwrap();
        let live = live.upload_id;
        if write == "complete" {
            client.put_part(&live, 1, part_of(b"live")).await.unwrap();
        }
        server.stop().await;
        let conn = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
        conn.execute(
            "UPDATE uploads SET last_active = 1 WHERE id = ?1",
            [&expired],
        )
        .unwrap();
        drop(conn);

        // Without the expired part there is room for a small file above the floor, with it none.
        let mut config = config(&dir, 100 * CLIP);
        config.free_floor_bytes = PART as u64;
        let disk = SmallDisk {
            local: LocalFsStorage::new(dir.path()).await.unwrap(),
            blobs: dir.path().join("blobs"),
            capacity: PART as u64 + 100,
        };
        let server = Server::start(config, Some(Arc::new(disk))).await;
        let client = server.typed();
        let result = match write {
            "put" => client
                .put_file("small", part_of(b"tiny"), None, None)
                .await
                .map(drop),
            "init" => client.init_upload(&upload_of("new", 4)).await.map(drop),
            "part" => client.put_part(&live, 1, part_of(b"live")).await,
            _ => client
                .complete_upload(&live, &sha256_hex(b"live"), None)
                .await
                .map(drop),
        };
        assert!(result.is_ok(), "{write}: {result:?}");
        client_error(
            client.abort_upload(&expired).await.unwrap_err(),
            StatusCode::NOT_FOUND,
            "ERR_NOT_FOUND",
        );
        server.stop().await;
    }
}

/// Removing an abandoned session belongs to the upload that replaces it. If that one is refused,
/// the session and its parts are still there.
#[tokio::test]
async fn a_refused_upload_does_not_end_the_session_it_would_replace() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 2 * CLIP), None).await;
    let client = server.typed();
    let id = client.init_upload(&clip()).await.unwrap().upload_id;
    clip_part(&client, &id, 1, b'a').await.unwrap();
    age_uploads(&dir, Duration::from_secs(120));
    for _ in 0..2 {
        let too_large = upload_of("clip.mov", 3 * CLIP);
        client_error(
            client.init_upload(&too_large).await.unwrap_err(),
            StatusCode::INSUFFICIENT_STORAGE,
            "ERR_QUOTA_EXCEEDED",
        );
    }
    clip_part(&client, &id, 2, b'a').await.unwrap();
    client
        .complete_upload(&id, &sha256_hex(clip_of(b'a')), None)
        .await
        .unwrap();
    assert!(read(&client, "clip.mov").await == clip_of(b'a'));
    server.stop().await;
}

/// A browser that crashed, or a tab closed just as its upload was refused, never aborts.
#[tokio::test]
async fn a_session_left_by_a_closed_page_expires() {
    for refused in [false, true] {
        for same_name in [false, true] {
            let dir = tempfile::tempdir().unwrap();
            let server = Server::start(config(&dir, 2 * CLIP), None).await;
            let client = server.typed();
            put(&client, "clip.mov", b"already here").await;
            let id = client.init_upload(&clip()).await.unwrap().upload_id;
            clip_part(&client, &id, 1, b'a').await.unwrap();
            clip_part(&client, &id, 2, b'a').await.unwrap();
            if refused {
                let hash = sha256_hex(clip_of(b'a'));
                let complete = client.complete_upload(&id, &hash, WriteCondition::CreateOnly);
                client_error(
                    complete.await.unwrap_err(),
                    StatusCode::CONFLICT,
                    "ERR_CONFLICT",
                );
            }
            assert_eq!(files(&dir.path().join("blobs")).len(), 3);

            if same_name {
                // A different file with the same name needs to wait for a minute at most.
                age_uploads(&dir, Duration::from_secs(61));
                let next = client.init_upload(&upload_of("clip.mov", CLIP + 1)).await;
                client.abort_upload(&next.unwrap().upload_id).await.unwrap();
            } else {
                // After a day any write ends the session, frees its quota and its disk space.
                age_uploads(&dir, Duration::from_secs(25 * 60 * 60));
                put(&client, "clip.mov", b"still used").await;
            }
            until(|| files(&dir.path().join("blobs")).len() == 1).await;
            client_error(
                client.abort_upload(&id).await.unwrap_err(),
                StatusCode::NOT_FOUND,
                "ERR_NOT_FOUND",
            );
            let used = client.health().await.unwrap().quota.used_bytes;
            let rest = upload_of("rest", 2 * CLIP - used);
            client.init_upload(&rest).await.unwrap();
            server.stop().await;
        }
    }
}

#[tokio::test]
async fn browser_policies_cover_the_router_and_allow_shared_files() {
    let dir = tempfile::tempdir().unwrap();
    let web = tempfile::tempdir().unwrap();
    std::fs::write(web.path().join("index.html"), "app").unwrap();
    std::fs::create_dir_all(web.path().join("s/extra")).unwrap();
    std::fs::write(web.path().join("s/extra/app.js"), "app").unwrap();
    let mut cfg = config(&dir, 1000);
    cfg.web_dir = Some(web.path().to_owned());
    let server = Server::start(cfg, None).await;
    let client = server.typed();
    put(&client, "sample.txt", b"sample").await;
    let share = client
        .create_share(&CreateShareRequest {
            path: "sample.txt".into(),
            expires_in_seconds: 600,
        })
        .await
        .unwrap();
    let shared = server.url(&share.url);
    let file = server.url("/v1/files/content?path=sample.txt&inline=1");
    let http = &server.http;
    let get = |path| http.get(server.url(path)).bearer_auth(TOKEN);
    let content = || http.get(&file).bearer_auth(TOKEN);
    for (request, status) in [
        (http.get(server.url("/")), 200),
        (http.get(server.url("/s/extra/app.js")), 200),
        (get("/v1/health"), 200),
        (get("/v1/reader/v1/health"), 200),
        (get("/v1/shares"), 200),
        (http.get(server.url("/v1/health")), 401),
        (get("/v1/reader/v1/missing"), 404),
        (get("/s/extra/path"), 404),
        (http.get(&shared).header("range", "bytes=10-"), 416),
        (http.post(&shared), 405),
        (content(), 200),
        (http.head(&file).bearer_auth(TOKEN), 200),
        (content().header("range", "bytes=1-3"), 206),
        (content().header("if-none-match", "*"), 304),
        (content().header("range", "bytes=10-"), 416),
    ] {
        let response = request.send().await.unwrap();
        assert_eq!(response.status(), status);
        let headers = response.headers();
        assert_eq!(headers["content-security-policy"], "frame-ancestors 'self'");
        assert_eq!(headers["x-frame-options"], "SAMEORIGIN");
        assert_eq!(headers["cross-origin-resource-policy"], "same-origin");
        if status == 206 {
            assert_eq!(headers["content-range"], "bytes 1-3/6");
            assert_eq!(response.bytes().await.unwrap(), b"amp"[..]);
        }
    }
    for (request, status) in [
        (http.get(&shared), 200),
        (http.head(&shared), 200),
        (http.get(&shared).header("range", "bytes=1-3"), 206),
        (http.get(&shared).header("if-none-match", "*"), 304),
    ] {
        let response = request.send().await.unwrap();
        assert_eq!(response.status(), status);
        let headers = response.headers();
        assert_eq!(headers["cross-origin-resource-policy"], "cross-origin");
        assert!(!headers.contains_key("content-security-policy"));
        assert!(!headers.contains_key("x-frame-options"));
        assert_eq!(headers["cache-control"], "private, no-store");
    }
    server.stop().await;
}

#[tokio::test]
async fn public_shares_are_read_only_expire_and_can_be_revoked() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 200), None).await;
    let client = server.typed();
    put(&client, "docs/📄.txt", b"shared").await;
    let create = |ttl| CreateShareRequest {
        path: "docs/📄.txt".to_owned(),
        expires_in_seconds: ttl,
    };
    let revoked = client.create_share(&create(60)).await.unwrap();
    let expiring = client.create_share(&create(1)).await.unwrap();
    let expired_at = time::OffsetDateTime::parse(
        &expiring.expires_at,
        &time::format_description::well_known::Rfc3339,
    )
    .unwrap();
    assert_eq!(client.list_shares().await.unwrap().items.len(), 2);

    let link = server.url(&revoked.url);
    let download = server
        .http
        .get(&link)
        .header("range", "bytes=-3")
        .send()
        .await
        .unwrap();
    assert_eq!(download.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(download.headers()["cache-control"], "private, no-store");
    assert_eq!(
        download.headers()["content-disposition"],
        "attachment; filename*=UTF-8''%F0%9F%93%84.txt"
    );
    assert_eq!(download.bytes().await.unwrap(), b"red"[..]);
    let attempted_write = server.http.put(&link).body("bad").send().await.unwrap();
    assert_error(
        attempted_write,
        StatusCode::METHOD_NOT_ALLOWED,
        "ERR_METHOD_NOT_ALLOWED",
    )
    .await;
    client.revoke_share(&revoked.id).await.unwrap();
    assert_error(
        server.http.get(&link).send().await.unwrap(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    )
    .await;
    assert_error(
        server
            .http
            .get(server.url("/v1/shares"))
            .send()
            .await
            .unwrap(),
        StatusCode::UNAUTHORIZED,
        "ERR_UNAUTHORIZED",
    )
    .await;

    let wait = expired_at - time::OffsetDateTime::now_utc();
    sleep(Duration::try_from(wait).unwrap_or_default() + Duration::from_millis(10)).await;
    assert_error(
        server
            .http
            .get(server.url(&expiring.url))
            .send()
            .await
            .unwrap(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    )
    .await;
    assert!(client.list_shares().await.unwrap().items.is_empty());

    let deleted = client.create_share(&create(60)).await.unwrap();
    client.delete_file("docs/📄.txt", false).await.unwrap();
    put(&client, "docs/📄.txt", b"private file").await;
    assert_error(
        server
            .http
            .get(server.url(&deleted.url))
            .send()
            .await
            .unwrap(),
        StatusCode::NOT_FOUND,
        "ERR_NOT_FOUND",
    )
    .await;
    server.stop().await;
}

#[tokio::test]
async fn static_ui_and_opendal_backend_use_the_normal_server_entry_point() {
    let dir = tempfile::tempdir().unwrap();
    let web = tempfile::tempdir().unwrap();
    tokio::fs::write(web.path().join("index.html"), "<h1>TailDrive</h1>")
        .await
        .unwrap();
    let mut cfg = config(&dir, 1000);
    cfg.web_dir = Some(web.path().to_owned());
    let backing = opendal::Operator::new(opendal::services::Memory::default()).unwrap();
    let storage = Arc::new(S3Storage::from_operator(backing.clone()));
    let server = Server::start(cfg, Some(storage)).await;
    let index = server.http.get(server.url("/")).send().await.unwrap();
    assert_eq!(index.status(), StatusCode::OK);
    assert_eq!(index.text().await.unwrap(), "<h1>TailDrive</h1>");
    let error = server
        .http
        .get(server.url("/v1/unknown"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_error(error, StatusCode::NOT_FOUND, "ERR_NOT_FOUND").await;

    let client = server.typed();
    let health = client.health().await.unwrap();
    assert_eq!(health.storage_driver, "s3");
    assert_eq!(health.quota.disk_free_bytes, None);
    put(&client, "remote", b"object").await;
    let response = client.download("remote", Some("bytes=1-2")).await.unwrap();
    assert_eq!(response.bytes().await.unwrap(), b"bj"[..]);
    assert!(files(&dir.path().join("tmp")).is_empty());
    client.delete_file("remote", false).await.unwrap();
    assert!(
        backing
            .list_with("/")
            .recursive(true)
            .await
            .unwrap()
            .iter()
            .all(|entry| entry.metadata().is_dir())
    );
    server.stop().await;
}

#[tokio::test]
async fn updates_served_by_server_with_health_signal_and_fallback() {
    use std::collections::BTreeMap;
    use taildrive_core::update::{
        BuildInfo, ReleaseArtifact, ReleaseManifest, UpdateCheck, UpdaterClient,
        generate_signing_keypair, sign_manifest_bytes,
    };

    let (priv_b64, pub_b64) = generate_signing_keypair().unwrap();
    let dir = tempfile::tempdir().unwrap();
    let releases_dir = dir.path().join("releases");
    tokio::fs::create_dir_all(releases_dir.join("artifacts"))
        .await
        .unwrap();

    let payload = b"taildrive-macos-bundle-zip-bytes";
    let payload_sha = sha256_hex(payload);
    tokio::fs::write(
        releases_dir.join("artifacts/TailDrive-macos-arm64-abcdef1.zip"),
        payload,
    )
    .await
    .unwrap();

    let mut artifacts = BTreeMap::new();
    artifacts.insert(
        "macos-app-arm64".to_owned(),
        ReleaseArtifact {
            url: "/v1/updates/artifacts/TailDrive-macos-arm64-abcdef1.zip".to_owned(),
            sha256: payload_sha,
            size: payload.len() as u64,
        },
    );
    let manifest = ReleaseManifest {
        schema_version: 1,
        channel: "main".to_owned(),
        version: "0.1.0-main.99+abcdef1".to_owned(),
        build_number: 99,
        commit_sha: "abcdef1234567890abcdef1234567890abcdef12".to_owned(),
        published_at: "2026-11-28T04:00:00Z".to_owned(),
        release_url: "https://github.com/ArturoKuang/taildrive/releases/tag/main-99".to_owned(),
        notes: "Local TailDrive server release".to_owned(),
        artifacts,
    };
    let manifest_bytes = serde_json::to_vec(&manifest).unwrap();
    let sig = sign_manifest_bytes(&manifest_bytes, &priv_b64).unwrap();
    tokio::fs::write(releases_dir.join("manifest.json"), &manifest_bytes)
        .await
        .unwrap();
    tokio::fs::write(releases_dir.join("manifest.json.sig"), &sig)
        .await
        .unwrap();

    let mut cfg = config(&dir, 1000);
    cfg.releases_dir = Some(releases_dir);
    let server = Server::start(cfg, None).await;

    let health = server.typed().health().await.unwrap();
    assert!(health.server_version.is_some());
    assert_eq!(health.latest_build_number, Some(99));

    // Reject path traversal on /v1/updates/artifacts/{name}.
    let bad_name = server
        .http
        .get(server.url("/v1/updates/artifacts/..secret"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_error(bad_name, StatusCode::BAD_REQUEST, "ERR_BAD_REQUEST").await;

    // Server-first check resolves relative /v1/updates/artifacts/... and downloads with Bearer auth.
    let updater = UpdaterClient::new().unwrap();
    let current = BuildInfo {
        version: "0.1.0-main.98+0000000".to_owned(),
        channel: "main".to_owned(),
        build_number: 98,
        commit_sha: "0000000000000000000000000000000000000000".to_owned(),
        short_sha: "0000000".to_owned(),
        built_at: String::new(),
    };
    let base_url = format!("http://{}", server.addr);
    let check = updater
        .check_for_update_server_first(
            &current,
            "macos-app-arm64",
            Some(&base_url),
            Some(TOKEN),
            "http://127.0.0.1:9/unreachable/manifest.json",
            &pub_b64,
            false,
        )
        .await
        .unwrap();
    let release = match check {
        UpdateCheck::Available { release, .. } => release,
        UpdateCheck::UpToDate { .. } => panic!("expected server update"),
    };
    assert_eq!(
        release.download_url,
        format!("{base_url}/v1/updates/artifacts/TailDrive-macos-arm64-abcdef1.zip")
    );

    let dest = dir.path().join("downloaded.zip");
    updater
        .download_verified_artifact_with_auth(
            &release,
            &dest,
            Some(&base_url),
            Some(TOKEN),
            |_, _| true,
        )
        .await
        .unwrap();
    assert_eq!(std::fs::read(&dest).unwrap(), payload);

    // Fallback check: when primary server has no releases_dir (404), it falls back cleanly.
    let dir2 = tempfile::tempdir().unwrap();
    let empty_server = Server::start(config(&dir2, 1000), None).await;
    assert_eq!(
        empty_server
            .typed()
            .health()
            .await
            .unwrap()
            .latest_build_number,
        None
    );

    let fallback_err = updater
        .check_for_update_server_first(
            &current,
            "macos-app-arm64",
            Some(&format!("http://{}", empty_server.addr)),
            Some(TOKEN),
            "http://127.0.0.1:9/fallback/manifest.json",
            &pub_b64,
            false,
        )
        .await;
    assert!(fallback_err.is_err());

    empty_server.stop().await;
    server.stop().await;
}

#[tokio::test]
async fn sync_mode_defaults_inherits_overrides_and_migrates_legacy_db() {
    let dir = TempDir::new().unwrap();
    // Seed a legacy SQLite DB (without sync_mode column) to verify additive migration.
    {
        let conn = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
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
            );",
        )
        .unwrap();
    }

    let server = Server::start(config(&dir, 1024 * 1024), None).await;
    let client = server.typed();

    let s23 = client.create_folder("s23").await.unwrap();
    assert_eq!(s23.sync_mode, SyncMode::Offline);
    assert!(s23.sync_mode_inherited);

    let uploaded = client
        .put_file(
            "s23/DCIM/photo.jpg",
            UploadBody::from_bytes(Bytes::from_static(b"jpeg-bytes")),
            Some("image/jpeg"),
            None,
        )
        .await
        .unwrap();
    assert_eq!(uploaded.item.sync_mode, SyncMode::Offline);
    assert!(uploaded.item.sync_mode_inherited);

    // Mark s23 online-only: folder + DCIM + photo.jpg (3 items) affected.
    let updated = client
        .set_sync_mode("s23", SyncMode::OnlineOnly)
        .await
        .unwrap();
    assert_eq!(updated.item.sync_mode, SyncMode::OnlineOnly);
    assert!(!updated.item.sync_mode_inherited);
    assert_eq!(updated.affected_count, 3);

    let dcim_items = client
        .list_files("s23/DCIM", None, None)
        .await
        .unwrap()
        .items;
    assert_eq!(dcim_items.len(), 1);
    assert_eq!(dcim_items[0].sync_mode, SyncMode::OnlineOnly);
    assert!(dcim_items[0].sync_mode_inherited);

    // New uploads under s23 automatically inherit OnlineOnly.
    let next_photo = client
        .put_file(
            "s23/DCIM/photo2.jpg",
            UploadBody::from_bytes(Bytes::from_static(b"jpeg-bytes-2")),
            Some("image/jpeg"),
            None,
        )
        .await
        .unwrap();
    assert_eq!(next_photo.item.sync_mode, SyncMode::OnlineOnly);
    assert!(next_photo.item.sync_mode_inherited);

    // Pinning a single file inside an online-only folder to Offline overrides its parent.
    let pinned = client
        .set_sync_mode("s23/DCIM/photo.jpg", SyncMode::Offline)
        .await
        .unwrap();
    assert_eq!(pinned.item.sync_mode, SyncMode::Offline);
    assert!(!pinned.item.sync_mode_inherited);
    assert_eq!(pinned.affected_count, 1);

    let dcim_after_pin = client
        .list_files("s23/DCIM", None, None)
        .await
        .unwrap()
        .items;
    assert_eq!(dcim_after_pin[0].sync_mode, SyncMode::Offline);
    assert!(!dcim_after_pin[0].sync_mode_inherited);
    assert_eq!(dcim_after_pin[1].sync_mode, SyncMode::OnlineOnly);
    assert!(dcim_after_pin[1].sync_mode_inherited);

    // Re-applying OnlineOnly to s23 clears descendant overrides cleanly.
    let reset = client
        .set_sync_mode("s23", SyncMode::OnlineOnly)
        .await
        .unwrap();
    assert_eq!(reset.affected_count, 4);
    let dcim_after_reset = client
        .list_files("s23/DCIM", None, None)
        .await
        .unwrap()
        .items;
    assert!(
        dcim_after_reset
            .iter()
            .all(|item| { item.sync_mode == SyncMode::OnlineOnly && item.sync_mode_inherited })
    );

    // Outdated client (missing X-TailDrive-Client-Capabilities: sync-mode-v1) is BLOCKED
    // from deleting online-only files or folders, preventing accidental data loss.
    let blocked_file = server
        .http
        .delete(server.url("/v1/files?path=s23/DCIM/photo.jpg"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_error(blocked_file, StatusCode::CONFLICT, "ERR_CLIENT_OUTDATED").await;
    let blocked_folder = server
        .http
        .delete(server.url("/v1/files?path=s23&recursive=true"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_error(blocked_folder, StatusCode::CONFLICT, "ERR_CLIENT_OUTDATED").await;
    assert_eq!(
        client
            .list_files("s23/DCIM", None, None)
            .await
            .unwrap()
            .items
            .len(),
        2
    );

    // Sync-mode-aware client can still delete online-only items intentionally.
    let temp = client
        .put_file(
            "s23/DCIM/ephemeral.jpg",
            UploadBody::from_bytes(Bytes::from_static(b"temp")),
            Some("image/jpeg"),
            None,
        )
        .await
        .unwrap();
    assert_eq!(temp.item.sync_mode, SyncMode::OnlineOnly);
    client
        .delete_file("s23/DCIM/ephemeral.jpg", false)
        .await
        .unwrap();

    // Switching s23 back to Offline restores default offline mode.
    let back_offline = client
        .set_sync_mode("s23", SyncMode::Offline)
        .await
        .unwrap();
    assert_eq!(back_offline.item.sync_mode, SyncMode::Offline);
    assert!(back_offline.item.sync_mode_inherited);

    // Missing path returns 404 ERR_NOT_FOUND.
    let missing = client
        .set_sync_mode("does-not-exist", SyncMode::OnlineOnly)
        .await
        .unwrap_err();
    client_error(missing, StatusCode::NOT_FOUND, "ERR_NOT_FOUND");

    // Folder listings report recursive byte totals and file counts without touching size_bytes.
    let root_items = client.list_files("", None, None).await.unwrap().items;
    let s23_root = root_items.iter().find(|it| it.path == "s23").unwrap();
    assert_eq!(s23_root.size_bytes, 0);
    assert_eq!(s23_root.folder_bytes, Some(22)); // "jpeg-bytes" (10) + "jpeg-bytes-2" (12)
    assert_eq!(s23_root.folder_file_count, Some(2));

    server.stop().await;
}

#[tokio::test]
async fn static_web_ui_sets_no_cache_on_html_and_immutable_on_assets() {
    let dir = TempDir::new().unwrap();
    let web_dir = dir.path().join("web-dist");
    std::fs::create_dir_all(web_dir.join("assets")).unwrap();
    std::fs::write(
        web_dir.join("index.html"),
        "<!doctype html><title>TD</title>",
    )
    .unwrap();
    std::fs::write(web_dir.join("assets/app-abc123.js"), "console.log(1);").unwrap();

    let mut cfg = config(&dir, 1024 * 1024);
    cfg.web_dir = Some(web_dir);
    let server = Server::start(cfg, None).await;

    let html_resp = server.http.get(server.url("/")).send().await.unwrap();
    assert_eq!(html_resp.status(), StatusCode::OK);
    assert_eq!(
        html_resp
            .headers()
            .get(reqwest::header::CACHE_CONTROL)
            .and_then(|v| v.to_str().ok()),
        Some("no-cache, no-store, must-revalidate")
    );

    let asset_resp = server
        .http
        .get(server.url("/assets/app-abc123.js"))
        .send()
        .await
        .unwrap();
    assert_eq!(asset_resp.status(), StatusCode::OK);
    assert_eq!(
        asset_resp
            .headers()
            .get(reqwest::header::CACHE_CONTROL)
            .and_then(|v| v.to_str().ok()),
        Some("public, max-age=31536000, immutable")
    );

    server.stop().await;
}

#[tokio::test]
async fn thumbnail_endpoint_generates_caches_and_rejects_non_media() {
    let dir = TempDir::new().unwrap();
    let server = Server::start(config(&dir, 4 * 1024 * 1024), None).await;
    let client = server.typed();

    let mut png_bytes = std::io::Cursor::new(Vec::new());
    let img = image::DynamicImage::ImageRgb8(image::RgbImage::from_pixel(
        320,
        160,
        image::Rgb([18, 120, 210]),
    ));
    img.write_to(&mut png_bytes, image::ImageFormat::Png)
        .unwrap();
    client
        .put_file(
            "s23/photo.png",
            UploadBody::from_bytes(Bytes::from(png_bytes.into_inner())),
            None,
            None,
        )
        .await
        .unwrap();
    put(&client, "s23/note.txt", b"hello world").await;

    let thumb = client.fetch_thumbnail("s23/photo.png", 256).await.unwrap();
    assert!(thumb.len() > 20);
    assert_eq!(&thumb[..2], &[0xff, 0xd8]);

    let resp = server
        .http
        .get(server.url("/v1/files/thumbnail"))
        .bearer_auth(TOKEN)
        .query(&[("path", "s23/photo.png"), ("size", "256")])
        .send()
        .await
        .unwrap();
    assert_eq!(resp.status(), StatusCode::OK);
    assert_eq!(resp.headers()["cache-control"], "private, no-cache");
    assert_eq!(
        resp.headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok()),
        Some("image/jpeg")
    );
    let etag = resp
        .headers()
        .get(reqwest::header::ETAG)
        .and_then(|v| v.to_str().ok())
        .unwrap()
        .to_owned();

    let cached = server
        .http
        .get(server.url("/v1/files/thumbnail"))
        .bearer_auth(TOKEN)
        .query(&[("path", "s23/photo.png"), ("size", "256")])
        .header(reqwest::header::IF_NONE_MATCH, etag)
        .send()
        .await
        .unwrap();
    assert_eq!(cached.status(), StatusCode::NOT_MODIFIED);
    assert_eq!(cached.headers()["cache-control"], "private, no-cache");

    let unsupported = server
        .http
        .get(server.url("/v1/files/thumbnail"))
        .bearer_auth(TOKEN)
        .query(&[("path", "s23/note.txt"), ("size", "256")])
        .send()
        .await
        .unwrap();
    assert_eq!(unsupported.status(), StatusCode::UNSUPPORTED_MEDIA_TYPE);

    server.stop().await;
}

struct CountingStorage {
    inner: LocalFsStorage,
    opens: AtomicUsize,
}

impl CountingStorage {
    async fn new(dir: &TempDir) -> Arc<Self> {
        Arc::new(Self {
            inner: LocalFsStorage::new(dir.path()).await.unwrap(),
            opens: AtomicUsize::new(0),
        })
    }
}

#[async_trait]
impl StorageBackend for CountingStorage {
    fn driver_name(&self) -> &'static str {
        self.inner.driver_name()
    }
    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        self.inner.publish(key, staged).await
    }
    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        self.opens.fetch_add(1, Ordering::SeqCst);
        self.inner.open(key, range).await
    }
    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        self.inner.delete(key).await
    }
    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        self.inner.disk_free_bytes().await
    }
}

#[tokio::test]
async fn streaming_head_conditional_cache_if_range_and_invalidation() {
    let dir = TempDir::new().unwrap();
    let storage = CountingStorage::new(&dir).await;
    let server = Server::start(config(&dir, 4 * 1024 * 1024), Some(storage.clone())).await;
    let client = server.typed();

    let v1 = Bytes::from_static(b"0123456789abcdef");
    let up1 = client
        .put_file(
            "media/clip.mp4",
            UploadBody::from_bytes(v1.clone()),
            Some("video/mp4"),
            None,
        )
        .await
        .unwrap();
    let sha1 = up1.item.sha256.clone().unwrap();
    let etag1 = up1.item.etag.clone().unwrap();
    storage.opens.store(0, Ordering::SeqCst);

    // 1. HEAD never opens storage.
    let head = server
        .http
        .head(server.url(&format!(
            "/v1/files/content?path=media/clip.mp4&v={sha1}&disposition=inline"
        )))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_eq!(head.status(), StatusCode::OK);
    assert_eq!(head.headers()["content-length"], "16");
    assert_eq!(head.headers()["accept-ranges"], "bytes");
    assert_eq!(
        head.headers()["cache-control"],
        "private, max-age=31536000, immutable"
    );
    assert_eq!(
        head.headers()["content-disposition"],
        "inline; filename*=UTF-8''clip.mp4"
    );
    assert_eq!(storage.opens.load(Ordering::SeqCst), 0);

    // 2. If-None-Match returns 304 without opening storage.
    let not_mod = server
        .http
        .get(server.url("/v1/files/content?path=media/clip.mp4"))
        .bearer_auth(TOKEN)
        .header("if-none-match", &etag1)
        .send()
        .await
        .unwrap();
    assert_eq!(not_mod.status(), StatusCode::NOT_MODIFIED);
    assert_eq!(not_mod.headers()["cache-control"], "private, no-cache");
    assert_eq!(storage.opens.load(Ordering::SeqCst), 0);

    // 3. Matching If-Range returns 206; stale If-Range returns full 200.
    let ranged = client
        .download_if_range("media/clip.mp4", "bytes=4-7", &etag1)
        .await
        .unwrap();
    assert_eq!(ranged.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(ranged.bytes().await.unwrap(), b"4567"[..]);
    assert_eq!(storage.opens.load(Ordering::SeqCst), 1);

    let full = client
        .download_if_range("media/clip.mp4", "bytes=4-7", "\"stale-etag\"")
        .await
        .unwrap();
    assert_eq!(full.status(), StatusCode::OK);
    assert_eq!(full.bytes().await.unwrap(), v1);
    // Block 0 was cached by the first range read -> 0 additional storage opens!
    assert_eq!(storage.opens.load(Ordering::SeqCst), 1);

    // 4. Unsafe SVG never served with inline disposition.
    client
        .put_file(
            "media/vector.svg",
            UploadBody::from_bytes(Bytes::from_static(b"<svg/>")),
            Some("image/svg+xml"),
            None,
        )
        .await
        .unwrap();
    let svg = server
        .http
        .get(server.url("/v1/files/content?path=media/vector.svg&disposition=inline"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_eq!(
        svg.headers()["content-disposition"],
        "attachment; filename*=UTF-8''vector.svg"
    );

    // 5. Overwriting immediately invalidates both metadata cache and stream cache.
    let v2 = Bytes::from_static(b"UPDATED-PAYLOAD-V2!");
    client
        .put_file(
            "media/clip.mp4",
            UploadBody::from_bytes(v2.clone()),
            Some("video/mp4"),
            None,
        )
        .await
        .unwrap();
    // Stale ?v= falls back to private, no-cache instead of immutable.
    let refreshed = server
        .http
        .get(server.url(&format!("/v1/files/content?path=media/clip.mp4&v={sha1}")))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_eq!(refreshed.status(), StatusCode::OK);
    assert_eq!(refreshed.headers()["cache-control"], "private, no-cache");
    assert_eq!(refreshed.bytes().await.unwrap(), v2);

    // 6. Share HEAD preserves private, no-store without opening storage.
    let share = client
        .create_share(&CreateShareRequest {
            path: "media/clip.mp4".to_owned(),
            expires_in_seconds: 60,
        })
        .await
        .unwrap();
    let opens_before_share_head = storage.opens.load(Ordering::SeqCst);
    let share_head = server
        .http
        .head(server.url(&share.url))
        .send()
        .await
        .unwrap();
    assert_eq!(share_head.status(), StatusCode::OK);
    assert_eq!(share_head.headers()["cache-control"], "private, no-store");
    assert_eq!(
        storage.opens.load(Ordering::SeqCst),
        opens_before_share_head
    );

    // 7. Deleting immediately invalidates metadata cache.
    client.delete_file("media/clip.mp4", false).await.unwrap();
    let gone = server
        .http
        .head(server.url("/v1/files/content?path=media/clip.mp4"))
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_eq!(gone.status(), StatusCode::NOT_FOUND);

    server.stop().await;
}

#[tokio::test]
async fn stream_ticket_enables_scoped_range_streaming_and_blocks_misuse() {
    let dir = TempDir::new().unwrap();
    let server = Server::start(config(&dir, 4 * 1024 * 1024), None).await;
    let client = server.typed();

    put(&client, "videos/a.mp4", b"0123456789abcdefghij").await;
    put(&client, "videos/b.mp4", b"secret-other-video!!").await;

    // Minting a ticket requires normal authentication.
    let unauth = server
        .http
        .post(server.url("/v1/files/stream-ticket"))
        .json(&serde_json::json!({ "path": "videos/a.mp4" }))
        .send()
        .await
        .unwrap();
    assert_eq!(unauth.status(), StatusCode::UNAUTHORIZED);

    let minted: serde_json::Value = server
        .http
        .post(server.url("/v1/files/stream-ticket"))
        .bearer_auth(TOKEN)
        .json(&serde_json::json!({ "path": "videos/a.mp4", "ttl_seconds": 300 }))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    let ticket = minted["ticket"].as_str().unwrap().to_owned();

    // Ticket grants unauthenticated Range GET & HEAD for exact bound path.
    let ok_range = server
        .http
        .get(server.url(&format!(
            "/v1/files/content?path=videos/a.mp4&ticket={ticket}"
        )))
        .header("range", "bytes=5-14")
        .send()
        .await
        .unwrap();
    assert_eq!(ok_range.status(), StatusCode::PARTIAL_CONTENT);
    assert_eq!(ok_range.bytes().await.unwrap(), b"56789abcde"[..]);

    let ok_head = server
        .http
        .head(server.url(&format!(
            "/v1/files/content?path=videos/a.mp4&ticket={ticket}"
        )))
        .send()
        .await
        .unwrap();
    assert_eq!(ok_head.status(), StatusCode::OK);

    // Ticket CANNOT access a different path.
    let wrong_path = server
        .http
        .get(server.url(&format!(
            "/v1/files/content?path=videos/b.mp4&ticket={ticket}"
        )))
        .send()
        .await
        .unwrap();
    assert_eq!(wrong_path.status(), StatusCode::UNAUTHORIZED);

    // Ticket CANNOT perform mutations or non-content endpoints.
    let wrong_endpoint = server
        .http
        .delete(server.url(&format!("/v1/files?path=videos/a.mp4&ticket={ticket}")))
        .send()
        .await
        .unwrap();
    assert_eq!(wrong_endpoint.status(), StatusCode::UNAUTHORIZED);

    server.stop().await;
}

#[tokio::test]
async fn media_ticket_enables_inline_range_streaming_and_highres_preview_only() {
    let dir = TempDir::new().unwrap();
    let server = Server::start(config(&dir, 4 * 1024 * 1024), None).await;
    let client = server.typed();

    let mut png_bytes = std::io::Cursor::new(Vec::new());
    let img = image::DynamicImage::ImageRgb8(image::RgbImage::from_pixel(
        1800,
        900,
        image::Rgb([24, 100, 220]),
    ));
    img.write_to(&mut png_bytes, image::ImageFormat::Png)
        .unwrap();
    let raw_png = png_bytes.into_inner();
    client
        .put_file(
            "Camera Uploads/trip photo.png",
            UploadBody::from_bytes(Bytes::from(raw_png.clone())),
            Some("image/png"),
            None,
        )
        .await
        .unwrap();
    client
        .put_file(
            "Camera Uploads/page.html",
            UploadBody::from_bytes(Bytes::from_static(b"<script>alert(1)</script>")),
            Some("text/html"),
            None,
        )
        .await
        .unwrap();

    let ticket = client
        .create_media_ticket("Camera Uploads/trip photo.png", Some(300))
        .await
        .unwrap();

    // Unauthenticated Range stream with signed ticket returns 206 + inline disposition.
    let partial = server
        .http
        .get(server.url(&ticket.content_url))
        .header(reqwest::header::RANGE, "bytes=0-15")
        .send()
        .await
        .unwrap();
    assert_eq!(partial.status(), StatusCode::PARTIAL_CONTENT);
    assert!(
        partial.headers()[reqwest::header::CONTENT_DISPOSITION]
            .to_str()
            .unwrap()
            .starts_with("inline;")
    );
    assert_eq!(partial.bytes().await.unwrap().as_ref(), &raw_png[..16]);

    // Unauthenticated 1600px preview rendition with signed ticket succeeds.
    let preview = server
        .http
        .get(server.url(&ticket.preview_url))
        .send()
        .await
        .unwrap();
    assert_eq!(preview.status(), StatusCode::OK);
    let preview_bytes = preview.bytes().await.unwrap();
    let decoded = image::load_from_memory(&preview_bytes).unwrap();
    assert_eq!(decoded.width(), 1600);
    assert_eq!(decoded.height(), 800);

    // Ticket is rejected for other paths and for non-read methods.
    let wrong_path = server
        .http
        .get(server.url("/v1/files/content"))
        .query(&[
            ("path", "Camera Uploads/page.html"),
            ("ticket", ticket.ticket.as_str()),
        ])
        .send()
        .await
        .unwrap();
    assert_eq!(wrong_path.status(), StatusCode::UNAUTHORIZED);

    let delete_attempt = server
        .http
        .delete(server.url("/v1/files"))
        .query(&[
            ("path", "Camera Uploads/trip photo.png"),
            ("ticket", ticket.ticket.as_str()),
        ])
        .send()
        .await
        .unwrap();
    assert_eq!(delete_attempt.status(), StatusCode::UNAUTHORIZED);

    // XSS safeguard: HTML is forced to attachment even with disposition=inline.
    let html_ticket = client
        .create_media_ticket("Camera Uploads/page.html", Some(300))
        .await
        .unwrap();
    let html_resp = server
        .http
        .get(server.url(&html_ticket.content_url))
        .send()
        .await
        .unwrap();
    assert_eq!(html_resp.status(), StatusCode::OK);
    assert!(
        html_resp.headers()[reqwest::header::CONTENT_DISPOSITION]
            .to_str()
            .unwrap()
            .starts_with("attachment;")
    );

    server.stop().await;
}

#[tokio::test]
async fn health_change_seq_and_tree_endpoint_track_mutations_and_pagination() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1024 * 1024), None).await;
    let client = server.typed();

    let h0 = client.health().await.unwrap();
    let seq0 = h0.change_seq.expect("health must expose change_seq");

    client.create_folder("s23/DCIM").await.unwrap();
    put(&client, "s23/DCIM/a.jpg", b"photo-a").await;
    put(&client, "s23/DCIM/b.jpg", b"photo-b-longer").await;
    put(&client, "notes/todo.md", b"hello").await;
    client
        .set_sync_mode("s23", taildrive_core::models::SyncMode::OnlineOnly)
        .await
        .unwrap();

    let h1 = client.health().await.unwrap();
    let seq1 = h1.change_seq.expect("health must expose change_seq");
    assert!(seq1 > seq0);

    // Paginate /v1/files/tree with limit=2 and verify complete ordered tree + inherited sync modes.
    let mut items = Vec::new();
    let mut cursor: Option<String> = None;
    let mut pages = 0usize;
    loop {
        let page = client.list_tree(cursor.as_deref(), Some(2)).await.unwrap();
        assert_eq!(page.change_seq, seq1);
        pages += 1;
        items.extend(page.items);
        cursor = page.next_cursor;
        if cursor.is_none() {
            break;
        }
    }
    assert!(pages >= 3);
    let paths: Vec<&str> = items.iter().map(|i| i.path.as_str()).collect();
    assert_eq!(
        paths,
        vec![
            "notes",
            "notes/todo.md",
            "s23",
            "s23/DCIM",
            "s23/DCIM/a.jpg",
            "s23/DCIM/b.jpg",
        ]
    );
    let s23 = items.iter().find(|i| i.path == "s23").unwrap();
    assert_eq!(s23.sync_mode, taildrive_core::models::SyncMode::OnlineOnly);
    assert!(!s23.sync_mode_inherited);
    assert_eq!(s23.folder_file_count, Some(2));
    assert_eq!(
        s23.folder_bytes,
        Some((b"photo-a".len() + b"photo-b-longer".len()) as u64)
    );

    let dcim = items.iter().find(|i| i.path == "s23/DCIM").unwrap();
    assert_eq!(dcim.sync_mode, taildrive_core::models::SyncMode::OnlineOnly);
    assert!(dcim.sync_mode_inherited);

    let todo = items.iter().find(|i| i.path == "notes/todo.md").unwrap();
    assert_eq!(todo.sync_mode, taildrive_core::models::SyncMode::Offline);
    assert!(todo.sync_mode_inherited);

    // Deleting a file advances change_seq again.
    client.delete_file("notes/todo.md", false).await.unwrap();
    let h2 = client.health().await.unwrap();
    assert!(h2.change_seq.unwrap() > seq1);

    server.stop().await;
}

#[tokio::test]
async fn legacy_delete_rechecks_online_only_after_storage_probe() {
    let dir = tempfile::tempdir().unwrap();
    let storage = DelayedStorage::new(&dir, 10000, false).await;
    let server = Server::start(config(&dir, 10000), Some(storage.clone())).await;
    let client = server.typed();
    put(&client, "album/image", b"photo").await;
    storage.pause_disk.store(true, Ordering::SeqCst);
    let delete = server
        .http
        .delete(server.url("/v1/files?path=album&recursive=true"))
        .bearer_auth(TOKEN);
    let task = tokio::spawn(delete.send());
    timeout(Duration::from_secs(5), storage.disk_entered.notified())
        .await
        .unwrap();
    client
        .set_sync_mode("album/image", SyncMode::OnlineOnly)
        .await
        .unwrap();
    storage.release_disk.notify_one();
    let result = task.await.unwrap().unwrap();
    assert_error(result, StatusCode::CONFLICT, "ERR_CLIENT_OUTDATED").await;
    server.stop().await;
}

#[tokio::test]
async fn restart_reclaims_abandoned_spool_files_only() {
    let dir = TempDir::new().unwrap();
    let spool = dir.path().join("tmp");
    std::fs::create_dir(&spool).unwrap();
    let abandoned = tempfile::NamedTempFile::new_in(&spool)
        .unwrap()
        .into_temp_path()
        .keep()
        .unwrap();
    std::fs::write(&abandoned, b"interrupted upload").unwrap();
    let unrelated = spool.join("unrelated");
    std::fs::write(&unrelated, b"keep").unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    assert!(!abandoned.exists());
    assert!(unrelated.exists());
    let mut second = config(&dir, 1000);
    second.shutdown_grace = Duration::from_millis(100);
    assert!(
        App::new(second).await.is_err(),
        "must not sweep an active spool"
    );
    server.stop().await;
}

/// A service manager can start the next server while the last one still finishes its responses.
#[tokio::test]
async fn a_restart_waits_for_the_previous_server_to_exit() {
    let dir = TempDir::new().unwrap();
    let old = Server::start(config(&dir, 1000), None).await;
    let next = tokio::spawn(App::new(config(&dir, 1000)));
    sleep(Duration::from_millis(300)).await;
    assert!(!next.is_finished(), "gave up while the old server runs");
    old.stop().await;
    let next = timeout(Duration::from_secs(5), next).await.unwrap();
    assert!(next.unwrap().is_ok());
}

/// Leftovers only cost disk space. They must not take the whole drive offline.
#[cfg(unix)]
#[tokio::test]
async fn leftovers_that_cannot_be_removed_do_not_stop_startup() {
    use std::os::unix::fs::PermissionsExt;
    let dir = TempDir::new().unwrap();
    Server::start(config(&dir, 1000), None).await.stop().await;
    let reader = dir.path().join("reader/uploads");
    let hash = sha256_hex(b"book");
    std::fs::write(reader.join(format!("{hash}.part")), b"bo").unwrap();
    rusqlite::Connection::open(dir.path().join("reader.db"))
        .unwrap()
        .execute("INSERT INTO uploads VALUES (?1, 4, 0)", [&hash])
        .unwrap();
    let spool = dir.path().join("tmp");
    std::fs::write(spool.join(".tmpAbC123"), b"cut off").unwrap();
    for locked in [&spool, &reader] {
        let mode = |mode| std::fs::Permissions::from_mode(mode);
        std::fs::set_permissions(locked, mode(0o500)).unwrap();
        let started = App::new(config(&dir, 1000)).await;
        std::fs::set_permissions(locked, mode(0o700)).unwrap();
        assert!(started.is_ok(), "{locked:?}: {:?}", started.err());
    }
}

#[tokio::test]
async fn restart_reclaims_objects_published_before_metadata_commit() {
    let dir = TempDir::new().unwrap();
    let storage = DelayedStorage::new(&dir, 10000, true).await;
    let server = Server::start(config(&dir, 10000), Some(storage.clone())).await;
    let client = server.typed();
    let upload = tokio::spawn(async move { put(&client, "sample", b"xyz").await });
    wait_for_publish(&storage).await;

    // Snapshot persistent state while publish is blocked. The restarted copy has
    // no in-memory rollback guard, as after abrupt process termination.
    let snapshot = TempDir::new().unwrap();
    let conn = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
    conn.execute(
        "VACUUM INTO ?1",
        [snapshot.path().join("taildrive.db").to_str().unwrap()],
    )
    .unwrap();
    for blob in files(&dir.path().join("blobs")) {
        let dest = snapshot.path().join(blob.strip_prefix(dir.path()).unwrap());
        std::fs::create_dir_all(dest.parent().unwrap()).unwrap();
        std::fs::copy(blob, dest).unwrap();
    }
    storage.release_publish.notify_one();
    upload.await.unwrap();
    server.stop().await;
    let committed = Server::start(config(&dir, 10000), None).await;
    assert_eq!(files(&dir.path().join("blobs")).len(), 1);
    committed.stop().await;
    let recovered = Server::start(config(&snapshot, 10000), None).await;
    assert!(files(&snapshot.path().join("blobs")).is_empty());
    recovered.stop().await;
}

#[tokio::test]
async fn active_media_stream_survives_overwrite_and_releases_blob() {
    let dir = TempDir::new().unwrap();
    let mut cfg = config(&dir, 40 * 1024 * 1024);
    cfg.stream_cache_bytes = 4 * 1024 * 1024;
    let server = Server::start(cfg, None).await;
    let client = server.typed();
    let video = Bytes::from(vec![7; 32 * 1024 * 1024]);
    client
        .put_file(
            "video.mp4",
            UploadBody::from_bytes(video.clone()),
            None,
            None,
        )
        .await
        .unwrap();
    let url = server.url("/v1/files/content?path=video.mp4");
    let mut response = server
        .http
        .get(&url)
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    let first = response.chunk().await.unwrap().unwrap();
    let share = client
        .create_share(&CreateShareRequest {
            path: "video.mp4".to_owned(),
            expires_in_seconds: 60,
        })
        .await
        .unwrap();
    let shared = server
        .http
        .get(server.url(&share.url))
        .send()
        .await
        .unwrap();
    assert_eq!(shared.status(), StatusCode::OK);
    put(&client, "video.mp4", b"replacement").await;
    let current = server
        .http
        .get(&url)
        .bearer_auth(TOKEN)
        .send()
        .await
        .unwrap();
    assert_eq!(current.bytes().await.unwrap(), &b"replacement"[..]);
    assert_eq!(first, video.slice(..first.len()));
    assert_eq!(response.bytes().await.unwrap(), video.slice(first.len()..));
    assert_eq!(files(&dir.path().join("blobs")).len(), 2);
    drop(shared); // A cancelled public GET must release the remaining lease too.
    until(|| files(&dir.path().join("blobs")).len() == 1).await;
    server.stop().await;
}

/// Pairs a device with Reader and returns its credential.
async fn pair_reader(server: &Server) -> String {
    let pairing = server.url("/v1/reader/v1/pairing");
    let token = server
        .http
        .post(format!("{pairing}/tokens"))
        .bearer_auth(TOKEN)
        .json(&serde_json::json!({"kind": "mac"}));
    let token: serde_json::Value = token.send().await.unwrap().json().await.unwrap();
    let redeem = server
        .http
        .post(format!("{pairing}/redeem"))
        .json(&serde_json::json!({
            "token": token["token"], "deviceId": "reader", "platform": "macos", "name": "test"
        }));
    let device: serde_json::Value = redeem.send().await.unwrap().json().await.unwrap();
    device["credential"].as_str().unwrap().to_owned()
}

#[tokio::test]
async fn a_received_book_is_recorded_after_its_client_has_gone() {
    let dir = tempfile::tempdir().unwrap();
    let storage = DelayedStorage::new(&dir, 1000, true).await;
    let server = Server::start(config(&dir, 100), Some(storage.clone())).await;
    let device = pair_reader(&server).await;
    let url = server.url(&format!("/v1/reader/v1/blobs/{}", sha256_hex(b"book")));
    hang_up(
        server
            .http
            .put(&url)
            .bearer_auth(&device)
            .body("book")
            .send(),
    )
    .await;
    storage.block_publish.store(false, Ordering::SeqCst);
    storage.release_publish.notify_one();
    let stored = async {
        loop {
            let head = server.http.head(&url).bearer_auth(&device).send().await;
            if head.unwrap().status() == StatusCode::OK {
                return;
            }
            sleep(Duration::from_millis(10)).await;
        }
    };
    timeout(Duration::from_secs(5), stored)
        .await
        .expect("the book is in storage, but the server does not know it");
    server.stop().await;
}

#[tokio::test]
async fn reader_book_admission_observes_inflight_drive_disk_reservations() {
    let dir = TempDir::new().unwrap();
    let storage = DelayedStorage::new(&dir, 10, false).await;
    let server = Server::start(config(&dir, 100), Some(storage)).await;
    let device = pair_reader(&server).await;
    let mut socket = TcpStream::connect(server.addr).await.unwrap();
    let headers = format!(
        "PUT /v1/files?path=pending HTTP/1.1\r\nHost: test\r\nAuthorization: Bearer {TOKEN}\r\nContent-Length: 8\r\nX-Content-SHA256: {}\r\n\r\nx",
        sha256_hex(b"xxxxxxxx")
    );
    socket.write_all(headers.as_bytes()).await.unwrap();
    until(|| !files(&dir.path().join("tmp")).is_empty()).await;
    let book = server
        .http
        .put(server.url(&format!("/v1/reader/v1/blobs/{}", sha256_hex(b"book"))))
        .bearer_auth(&device)
        .body("book")
        .send()
        .await
        .unwrap();
    assert_eq!(book.status(), StatusCode::INSUFFICIENT_STORAGE);
    assert_eq!(
        book.json::<serde_json::Value>().await.unwrap()["error"]["code"],
        "disk_full"
    );
    drop(socket);
    server.stop().await;
}

async fn read(client: &TailDriveClient, path: &str) -> Bytes {
    let response = client.download(path, None).await.unwrap();
    response.bytes().await.unwrap()
}

fn delete_if_match(server: &Server, path: &str, tag: &str) -> reqwest::RequestBuilder {
    server
        .http
        .delete(server.url("/v1/files"))
        .bearer_auth(TOKEN)
        .query(&[("path", path)])
        .header("if-match", tag)
}

fn create_only(server: &Server, path: &str, body: Bytes) -> reqwest::RequestBuilder {
    server
        .http
        .put(server.url("/v1/files"))
        .bearer_auth(TOKEN)
        .query(&[("path", path)])
        .header("if-none-match", "*")
        .header("x-content-sha256", sha256_hex(&body))
        .body(body)
}

/// Force the condition to fail *after* publication, past the admission check.
/// Only the losing object may be rolled back, even if the winner retired a file.
#[tokio::test]
async fn conditional_commit_conflict_reclaims_loser_and_preserves_winner() {
    for (replace, multipart) in [(false, false), (true, false), (false, true), (true, true)] {
        let dir = tempfile::tempdir().unwrap();
        let storage = DelayedStorage::new(&dir, 1000, false).await;
        let server = Server::start(config(&dir, 16), Some(storage.clone())).await;
        let client = server.typed();
        let path = "race";
        let (header, tag) = if replace {
            (
                "if-match",
                put(&client, path, b"old").await.item.etag.unwrap(),
            )
        } else {
            ("if-none-match", "*".to_owned())
        };
        let body = Bytes::from_static(b"0123456789");
        let (request, upload) = if multipart {
            let session = client
                .init_upload(&InitUploadRequest {
                    path: path.to_owned(),
                    size_bytes: body.len() as u64,
                    mime: None,
                    part_size: None,
                })
                .await
                .unwrap();
            let id = session.upload_id;
            client
                .put_part(&id, 1, UploadBody::from_bytes(body.clone()))
                .await
                .unwrap();
            let url = server.url(&format!("/v1/uploads/{id}/complete"));
            (server.http.post(url), Some(id))
        } else {
            let url = server.url("/v1/files?path=race");
            (server.http.put(url).body(body.clone()), None)
        };
        storage.block_publish.store(true, Ordering::SeqCst);
        let loser = tokio::spawn(
            request
                .bearer_auth(TOKEN)
                .timeout(PUBLISH_GUARD * 2)
                .header(header, tag)
                .header("x-content-sha256", sha256_hex(&body))
                .send(),
        );
        wait_for_publish(&storage).await;
        storage.block_publish.store(false, Ordering::SeqCst);
        let winner = put(&client, path, b"winner").await;
        let seq = client.health().await.unwrap().change_seq;
        storage.release_publish.notify_one();
        let conflict = assert_error(
            loser.await.unwrap().unwrap(),
            StatusCode::CONFLICT,
            "ERR_CONFLICT",
        )
        .await;
        assert_eq!(
            conflict.error.details["current_etag"].as_str(),
            winner.item.etag.as_deref()
        );
        assert_eq!(client.health().await.unwrap().change_seq, seq);
        assert!(files(&dir.path().join("tmp")).is_empty());
        let db = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
        let pending: i64 = db
            .query_row("SELECT COUNT(*) FROM publishing", [], |r| r.get(0))
            .unwrap();
        assert_eq!(pending, 0);
        let blobs = files(&dir.path().join("blobs"));
        assert_eq!(blobs.len(), if multipart { 2 } else { 1 });
        assert!(blobs.iter().any(|p| std::fs::read(p).unwrap() == b"winner"));
        assert_eq!(read(&client, path).await, "winner");
        // Consume every remaining byte before aborting the resumable session.
        let filled = put(&client, "other", b"0123456789").await;
        assert_eq!(filled.quota.used_bytes, 16);
        if let Some(id) = upload {
            // A retry must acquire quota again, but can reuse the original part.
            let etag = winner.item.etag.as_deref();
            client_error(
                client
                    .complete_upload(&id, &sha256_hex(&body), etag)
                    .await
                    .unwrap_err(),
                StatusCode::INSUFFICIENT_STORAGE,
                "ERR_QUOTA_EXCEEDED",
            );
            client.delete_file("other", false).await.unwrap();
            client
                .complete_upload(&id, &sha256_hex(&body), etag)
                .await
                .unwrap();
            assert_eq!(read(&client, path).await, body);
            assert_eq!(files(&dir.path().join("blobs")).len(), 1);
        }
        server.stop().await;
    }
}

/// One device deletes the version it last saw while another uploads a new one.
#[tokio::test]
async fn conditional_delete_keeps_a_version_the_deleter_never_saw() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let client = server.typed();
    let seen = put(&client, "note.md", b"v1").await.item.etag.unwrap();
    let newer = put(&client, "note.md", b"v2 from another device").await;

    let lost = delete_if_match(&server, "note.md", &seen)
        .send()
        .await
        .unwrap();
    let error = assert_error(lost, StatusCode::CONFLICT, "ERR_CONFLICT").await;
    assert_eq!(
        error.error.details["current_etag"].as_str(),
        newer.item.etag.as_deref()
    );
    assert!(!error.error.retryable);
    assert_eq!(read(&client, "note.md").await, "v2 from another device");

    let current = newer.item.etag.unwrap();
    let done = delete_if_match(&server, "note.md", &current)
        .send()
        .await
        .unwrap();
    assert_eq!(done.status(), StatusCode::OK);
    let gone = delete_if_match(&server, "note.md", &current)
        .send()
        .await
        .unwrap();
    assert_error(gone, StatusCode::NOT_FOUND, "ERR_NOT_FOUND").await;

    // Clients that predate the header keep their unconditional delete.
    put(&client, "legacy.md", b"v1").await;
    client.delete_file("legacy.md", false).await.unwrap();
    server.stop().await;
}

/// `recursive=false` protects a folder's children, not a file that took the folder's place.
#[tokio::test]
async fn conditional_folder_delete_keeps_the_file_that_replaced_it() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let client = server.typed();
    let seen = client.create_folder("Notes").await.unwrap();
    client.delete_file("Notes", false).await.unwrap();
    put(&client, "Notes", b"now a file").await;

    let lost = delete_if_match(&server, "Notes", &format!("\"{}\"", seen.id))
        .send()
        .await
        .unwrap();
    assert_error(lost, StatusCode::CONFLICT, "ERR_CONFLICT").await;
    assert_eq!(read(&client, "Notes").await, "now a file");

    let folder = client.create_folder("Empty").await.unwrap();
    let done = delete_if_match(&server, "Empty", &format!("\"{}\"", folder.id))
        .send()
        .await
        .unwrap();
    assert_eq!(done.status(), StatusCode::OK);
    server.stop().await;
}

/// A condition the server cannot read is refused. It never becomes an unconditional write.
#[tokio::test]
async fn malformed_preconditions_are_refused_and_change_nothing() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let client = server.typed();
    let item = put(&client, "note.md", b"v1").await.item;
    let sha = item.sha256.clone().unwrap();
    let body = Bytes::from_static(b"must not land");
    let session = client
        .init_upload(&InitUploadRequest {
            path: "note.md".to_owned(),
            size_bytes: body.len() as u64,
            mime: None,
            part_size: None,
        })
        .await
        .unwrap();
    client
        .put_part(&session.upload_id, 1, UploadBody::from_bytes(body.clone()))
        .await
        .unwrap();
    let complete = format!("/v1/uploads/{}/complete", session.upload_id);
    let write = |method: &str, name: &str, values: &[&[u8]]| {
        let request = match method {
            "PUT" => server.http.put(server.url("/v1/files")).body(body.clone()),
            "DELETE" => server.http.delete(server.url("/v1/files")),
            _ => server.http.post(server.url(&complete)),
        };
        let request = request
            .bearer_auth(TOKEN)
            .query(&[("path", "note.md")])
            .header("x-content-sha256", sha256_hex(&body));
        let request = values
            .iter()
            .fold(request, |request, value| request.header(name, *value));
        async move { request.send().await.unwrap() }
    };

    let half_open = format!("\"{sha}");
    let weak_bare = format!("W/{sha}");
    let malformed: &[&[&[u8]]] = &[
        &[b""],
        &[b" "],
        &[b","],
        &[b"\"\""],
        &[b"\"other\","],
        &[b"\"other\",,\"more\""],
        &[b"\"other\" \"more\""],
        &[b"\"a b\""],
        &[b"*, \"other\""],
        &[b"\"other\", *"],
        &[b"W/*"],
        &[b"w/\"other\""],
        &[b"other"],
        &[b"true"],
        &[b"\"caf\xc3\xa9\""],
        &[half_open.as_bytes()],
        &[weak_bare.as_bytes()],
        // Repeated headers are one list.
        &[b"\"other\"", b"*"],
        &[b"\"other\"", b""],
        &[b"*", b"*"],
    ];
    for name in ["if-match", "if-none-match"] {
        for values in malformed {
            for method in ["PUT", "DELETE", "complete"] {
                let response = write(method, name, values).await;
                let shown: Vec<_> = values.iter().map(|v| String::from_utf8_lossy(v)).collect();
                assert_eq!(
                    response.status(),
                    StatusCode::BAD_REQUEST,
                    "{method} {name}: {shown:?}"
                );
                assert_error(response, StatusCode::BAD_REQUEST, "ERR_BAD_REQUEST").await;
                assert_eq!(read(&client, "note.md").await, "v1");
            }
        }
    }

    // Valid conditions that must refuse the write.
    let strong = format!("\"{sha}\"");
    let weak = format!("W/{strong}");
    let upper = format!("\"{}\"", sha.to_uppercase());
    let refused: &[(&str, &[&[u8]])] = &[
        ("if-none-match", &[weak.as_bytes()]),
        ("if-none-match", &[b"\"other\"", strong.as_bytes()]),
        ("if-none-match", &[b"\"a,b\", W/\"c\"", weak.as_bytes()]),
        ("if-none-match", &[sha.as_bytes()]),
        ("if-none-match", &[upper.as_bytes()]),
        // If-Match uses the strong comparison.
        ("if-match", &[weak.as_bytes()]),
        ("if-match", &[b"\"other\"", b"\"more\""]),
    ];
    for (name, values) in refused {
        for method in ["PUT", "DELETE", "complete"] {
            let response = write(method, name, values).await;
            assert_error(response, StatusCode::CONFLICT, "ERR_CONFLICT").await;
            assert_eq!(read(&client, "note.md").await, "v1", "{method} {name}");
        }
    }

    // The current version may be anywhere in the list. Older clients may send the bare SHA-256.
    let done = write("PUT", "if-match", &[b"\"other\"", strong.as_bytes()]).await;
    assert_eq!(done.status(), StatusCode::OK);
    let current = sha256_hex(&body);
    let done = write("DELETE", "if-match", &[current.as_bytes()]).await;
    assert_eq!(done.status(), StatusCode::OK);
    client.abort_upload(&session.upload_id).await.unwrap();
    server.stop().await;
}

/// Every device believes the path is free. Exactly one may create it.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn create_only_uploads_have_one_winner_and_never_overwrite() {
    let dir = tempfile::tempdir().unwrap();
    let server = Server::start(config(&dir, 100_000), None).await;
    let client = server.typed();
    let barrier = Barrier::new(8);
    let results = join_all((0..8).map(|index| {
        let (server, barrier) = (&server, &barrier);
        async move {
            let body = Bytes::from(format!("device {index}"));
            barrier.wait().await;
            let response = create_only(server, "new.md", body.clone())
                .send()
                .await
                .unwrap();
            (response, body)
        }
    }))
    .await;
    let mut winners = Vec::new();
    for (response, body) in results {
        if response.status() == StatusCode::CREATED {
            winners.push(body);
        } else {
            assert_error(response, StatusCode::CONFLICT, "ERR_CONFLICT").await;
        }
    }
    assert_eq!(winners.len(), 1);
    assert_eq!(read(&client, "new.md").await, winners[0]);
    let stored = client.list_files("", None, None).await.unwrap().items;
    assert_eq!(stored[0].version, 1);

    // A multipart upload finds out when it completes.
    let body = Bytes::from_static(b"multipart loser");
    let session = client
        .init_upload(&InitUploadRequest {
            path: "new.md".to_owned(),
            size_bytes: body.len() as u64,
            mime: None,
            part_size: None,
        })
        .await
        .unwrap();
    client
        .put_part(&session.upload_id, 1, UploadBody::from_bytes(body.clone()))
        .await
        .unwrap();
    let complete = server
        .http
        .post(server.url(&format!("/v1/uploads/{}/complete", session.upload_id)))
        .bearer_auth(TOKEN)
        .header("if-none-match", "*")
        .header("x-content-sha256", sha256_hex(&body))
        .send()
        .await
        .unwrap();
    assert_error(complete, StatusCode::CONFLICT, "ERR_CONFLICT").await;
    // A condition that fails before assembly also frees the quota claim,
    // even if the client disappears and the server restarts before abort.
    server.stop().await;
    // On a multi-thread runtime Axum can signal shutdown just before the
    // final connection drops its router. Wait for exclusive ownership.
    let lock = std::fs::File::options()
        .read(true)
        .write(true)
        .open(dir.path().join("spool.lock"))
        .unwrap();
    until(|| lock.try_lock().is_ok()).await;
    drop(lock);
    let server = Server::start(config(&dir, 100_000), None).await;
    let client = server.typed();
    assert_eq!(read(&client, "new.md").await, winners[0]);
    let free = client
        .init_upload(&InitUploadRequest {
            path: "other".to_owned(),
            size_bytes: 100_000 - winners[0].len() as u64,
            mime: None,
            part_size: None,
        })
        .await
        .unwrap();
    client.abort_upload(&free.upload_id).await.unwrap();
    client.abort_upload(&session.upload_id).await.unwrap();
    until(|| files(&dir.path().join("blobs")).len() == 1).await;
    assert!(files(&dir.path().join("tmp")).is_empty());
    server.stop().await;
}

#[cfg(unix)]
#[tokio::test]
async fn a_directory_sync_failure_cannot_retire_the_previous_file() {
    use std::os::unix::fs::PermissionsExt;

    let dir = TempDir::new().unwrap();
    let server = Server::start(config(&dir, 1000), None).await;
    let client = server.typed();
    put(&client, "keep", b"old").await;
    // A new bucket also needs to persist its name in blobs.
    let blobs = dir.path().join("blobs");
    let permissions = blobs.metadata().unwrap().permissions();
    std::fs::set_permissions(&blobs, std::fs::Permissions::from_mode(0o300)).unwrap();
    let fresh = client
        .put_file("keep", UploadBody::from_bytes(Bytes::from_static(b"new")), None, None)
        .await;
    std::fs::set_permissions(&blobs, permissions).unwrap();
    assert!(fresh.is_err());

    // Both hashes start with cb. Exercise the cached bucket path too. Allow
    // rename/unlink but deny opening the directory for sync.
    let bucket = dir.path().join("blobs/cb");
    let permissions = bucket.metadata().unwrap().permissions();
    std::fs::set_permissions(&bucket, std::fs::Permissions::from_mode(0o300)).unwrap();
    let replacement = client
        .put_file("keep", UploadBody::from_bytes(Bytes::from_static(b"176")), None, None)
        .await;
    std::fs::set_permissions(&bucket, permissions).unwrap();
    assert!(replacement.is_err());
    server.stop().await;
    let restarted = Server::start(config(&dir, 1000), None).await;
    let response = restarted.typed().download("keep", None).await.unwrap();
    assert_eq!(response.bytes().await.unwrap(), "old");
    assert_eq!(files(&bucket).len(), 1);
    restarted.stop().await;
}

#[tokio::test]
async fn hourly_cleanup_reclaims_idle_parts_but_skips_a_running_write() {
    let dir = TempDir::new().unwrap();
    let storage = DelayedStorage::new(&dir, 100 * CLIP, false).await;
    let server = Server::start(config(&dir, 3 * CLIP), Some(storage.clone())).await;
    let client = server.typed();
    let mut abandoned = clip();
    abandoned.path = "abandoned.mov".into();
    let expired = client.init_upload(&abandoned).await.unwrap().upload_id;
    clip_part(&client, &expired, 1, b'a').await.unwrap();
    let recent = client.init_upload(&clip()).await.unwrap().upload_id;
    let active = client.init_upload(&clip()).await.unwrap().upload_id;
    storage.block_publish.store(true, Ordering::SeqCst);
    let part = tokio::spawn({
        let (client, id) = (client.clone(), active.clone());
        async move { clip_part(&client, &id, 1, b'b').await }
    });
    storage.publish_entered.notified().await;
    let conn = rusqlite::Connection::open(dir.path().join("taildrive.db")).unwrap();
    conn.execute(
        "UPDATE uploads SET last_active = CASE WHEN id = ?1 THEN last_active - 120000 ELSE 1 END",
        [&recent],
    ).unwrap();
    // No subsequent requests. Advance just the server timer. The DB clock is real.
    tokio::time::pause();
    tokio::time::advance(Duration::from_secs(3601)).await;
    tokio::time::resume();
    until(|| storage.deleted.load(Ordering::SeqCst) == 1).await;
    let exists = |id: &str| {
        conn.query_row("SELECT EXISTS(SELECT 1 FROM uploads WHERE id = ?1)", [id], |r| r.get::<_, bool>(0)).unwrap()
    };
    assert!(!exists(&expired));
    assert!(exists(&recent));
    assert!(exists(&active));
    storage.block_publish.store(false, Ordering::SeqCst);
    storage.release_publish.notify_one();
    part.await.unwrap().unwrap();
    clip_part(&client, &active, 2, b'b').await.unwrap();
    client.complete_upload(&active, &sha256_hex(clip_of(b'b')), None).await.unwrap();
    assert!(read(&client, "clip.mov").await == clip_of(b'b'));
    server.stop().await;
}
