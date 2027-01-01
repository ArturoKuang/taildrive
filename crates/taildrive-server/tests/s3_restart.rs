//! Kill a real writer after our S3 stand-in has accepted the parts but before
//! CompleteMultipartUpload returns. DELETE of the object cannot free these parts.
use std::{
    future::pending,
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

use axum::{
    Router,
    http::{HeaderMap, Method, StatusCode, Uri},
    response::{IntoResponse, Response},
};
use bytes::Bytes;
use taildrive_core::client::{TailDriveClient, UploadBody};
use taildrive_server::{
    App,
    config::{Config, StorageConfig},
    storage::S3Config,
};
use tokio::{
    net::TcpListener,
    process::Command,
    sync::{mpsc, oneshot},
    time::timeout,
};

fn config(dir: &Path, endpoint: &str) -> Config {
    let mut cfg = Config::new(dir);
    cfg.bind = "127.0.0.1:0".parse().unwrap();
    cfg.free_floor_bytes = 0;
    cfg.api_tokens = vec!["test".into()];
    cfg.storage = StorageConfig::S3(S3Config {
        bucket: "shared".into(),
        region: "garage".into(),
        access_key: "test".into(),
        secret_key: "test".into(),
        endpoint: Some(endpoint.into()),
    });
    cfg
}

#[tokio::test]
async fn writer_child() {
    let Some(dir) = std::env::var_os("TD_TEST_WRITER_DIR") else {
        return;
    };
    let cfg = config(Path::new(&dir), &std::env::var("TD_TEST_S3_URL").unwrap());
    let listener = TcpListener::bind(cfg.bind).await.unwrap();
    let url = format!("http://{}", listener.local_addr().unwrap());
    let app = App::new(cfg).await.unwrap();
    tokio::spawn(async move { app.serve(listener, pending()).await.unwrap() });
    let client = TailDriveClient::new(&url, Some("test".into())).unwrap();
    let body = UploadBody::from_bytes(Bytes::from(vec![7; 10 * 1024 * 1024]));
    let result = client.put_file("large", body, None, None).await;
    panic!("writer should still be waiting for S3: {result:?}");
}

#[tokio::test]
async fn restart_aborts_only_the_interrupted_multipart_write() {
    let dir = tempfile::tempdir().unwrap();
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}", listener.local_addr().unwrap());
    let (events, mut received) = mpsc::unbounded_channel();
    let slow = Arc::new(AtomicBool::new(true));
    let stall = slow.clone();
    let router = Router::new().fallback(move |method: Method, uri: Uri, headers: HeaderMap, _body: Bytes| {
        let stalled = stall.load(Ordering::SeqCst);
        let events = events.clone();
        async move {
            assert!(headers.contains_key("authorization"));
            events.send((method.clone(), uri.clone())).unwrap();
            match method {
                Method::POST if uri.query().unwrap_or_default().starts_with("uploads") =>
                    "<InitiateMultipartUploadResult><UploadId>mine+42</UploadId></InitiateMultipartUploadResult>".into_response(),
                Method::PUT => ([("etag", "\"part\"")], "").into_response(),
                Method::POST => pending::<Response>().await,
                Method::DELETE if stalled => pending::<Response>().await,
                Method::DELETE => StatusCode::NO_CONTENT.into_response(),
                _ => StatusCode::BAD_REQUEST.into_response(),
            }
        }
    }).layer(axum::extract::DefaultBodyLimit::max(16 * 1024 * 1024));
    let stand_in = tokio::spawn(async move { axum::serve(listener, router).await.unwrap() });
    let mut child = Command::new(std::env::current_exe().unwrap())
        .args(["--exact", "writer_child", "--nocapture"])
        .env("TD_TEST_WRITER_DIR", dir.path())
        .env("TD_TEST_S3_URL", &endpoint)
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let key = timeout(Duration::from_secs(15), async {
        let mut parts = 0;
        loop {
            let (method, uri) = received.recv().await.unwrap();
            if method == Method::PUT {
                parts += 1;
            }
            if method == Method::POST && uri.query() == Some("uploadId=mine%2B42") {
                assert!(parts >= 2);
                return uri.path().to_owned();
            }
        }
    })
    .await
    .unwrap();
    child.kill().await.unwrap();
    child.wait().await.unwrap();

    // On the first restart neither cleanup gets a response. The server must
    // still answer requests, shut down and retry both on the next start.
    for blocked in [true, false] {
        slow.store(blocked, Ordering::SeqCst);
        let cfg = config(dir.path(), &endpoint);
        let server = TcpListener::bind(cfg.bind).await.unwrap();
        let url = format!("http://{}", server.local_addr().unwrap());
        let app = timeout(Duration::from_secs(3), App::new(cfg))
            .await
            .unwrap()
            .unwrap();
        let (stop, shutdown) = oneshot::channel();
        let serving = tokio::spawn(async move {
            app.serve(server, async { shutdown.await.unwrap() })
                .await
                .unwrap()
        });
        let mut aborted = false;
        let mut deleted = false;
        while let Ok(Some((method, uri))) = timeout(Duration::from_secs(3), received.recv()).await {
            assert_eq!(method, Method::DELETE);
            assert_eq!(uri.path(), key);
            match uri.query() {
                Some("uploadId=mine%2B42") => aborted = true,
                None => deleted = true,
                _ => panic!("unexpected delete: {uri}"),
            }
            if aborted && deleted {
                break;
            }
        }
        let client = TailDriveClient::new(&url, Some("test".into())).unwrap();
        timeout(Duration::from_secs(3), client.health())
            .await
            .unwrap()
            .unwrap();
        if !blocked {
            let scope = std::fs::read_dir(dir.path().join("s3-multipart"))
                .unwrap()
                .next()
                .unwrap()
                .unwrap()
                .path();
            timeout(Duration::from_secs(3), async {
                while std::fs::read_dir(&scope).unwrap().next().is_some() {
                    tokio::time::sleep(Duration::from_millis(10)).await;
                }
            })
            .await
            .unwrap();
        }
        stop.send(()).unwrap();
        timeout(Duration::from_secs(3), serving)
            .await
            .unwrap()
            .unwrap();
        assert!(deleted, "missing ordinary object recovery");
        assert!(
            aborted,
            "restart deleted the key but left its multipart upload"
        );
    }
    stand_in.abort();
    let _ = stand_in.await;
}
