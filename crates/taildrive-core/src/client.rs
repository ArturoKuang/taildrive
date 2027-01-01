use std::{future::Future, time::Duration};

pub use reqwest::Response;
use reqwest::{
    Method, StatusCode, Url,
    header::{CONTENT_TYPE, IF_MATCH, IF_NONE_MATCH, IF_RANGE, RANGE},
};
use serde::de::DeserializeOwned;

use crate::models::*;
pub use crate::upload_body::UploadBody;

#[derive(Debug, thiserror::Error)]
pub enum ClientError {
    #[error("invalid TailDrive base URL")]
    InvalidBaseUrl,
    #[error(transparent)]
    Transport(#[from] reqwest::Error),
    #[error("TailDrive returned {status}: {code}: {message}", code = .body.error.code, message = .body.error.message)]
    Api {
        status: StatusCode,
        body: Box<ErrorEnvelope>,
    },
    #[error("TailDrive returned {0} without an error envelope")]
    UnexpectedStatus(StatusCode),
    #[error("upload stalled: no progress for {0:?}")]
    UploadStalled(Duration),
}

impl ClientError {
    pub fn is_retryable(&self) -> bool {
        match self {
            Self::Transport(error) => {
                error.is_connect()
                    || error.is_timeout()
                    || error.is_body()
                    || is_retryable_decode(error)
                    || (error.is_request() && !error.is_builder())
            }
            Self::Api { status, body } => {
                body.error.retryable || *status == StatusCode::TOO_MANY_REQUESTS
            }
            Self::UnexpectedStatus(status) => {
                status.is_server_error() || *status == StatusCode::TOO_MANY_REQUESTS
            }
            Self::UploadStalled(_) => true,
            Self::InvalidBaseUrl => false,
        }
    }
}

/// In reqwest 0.13+, mid-stream response body I/O errors (`bytes_stream()`, `bytes()`,
/// `chunk()`) are tagged `Kind::Decode` ("error decoding response body") rather than
/// `Kind::Body`. Distinguish transient transport/truncation errors from JSON schema
/// errors by checking whether the source chain contains `serde_json::Error`.
fn is_retryable_decode(error: &reqwest::Error) -> bool {
    if !error.is_decode() {
        return false;
    }
    let mut source = std::error::Error::source(error);
    while let Some(err) = source {
        if err.is::<serde_json::Error>() {
            return false;
        }
        source = err.source();
    }
    true
}

/// Minimum read timeout for `complete_upload`, which streams all multipart chunks from object
/// storage, stages/hashes the combined file, and commits the final object before replying.
pub const COMPLETE_UPLOAD_MIN_READ_TIMEOUT: Duration = Duration::from_secs(600);

/// Minimum time an upload may wait for its socket to take more data, or for the reply after the
/// last byte. On a slow connection the socket takes nothing while it delivers what the system has
/// buffered: 1 MiB at 6 KiB/s, or 4 MiB at 24 KiB/s, fill this time.
pub const UPLOAD_MIN_STALL_TIMEOUT: Duration = Duration::from_secs(180);

/// Header declaring client protocol capabilities so the server can block outdated clients
/// from accidentally deleting online-only files they do not understand.
pub const CLIENT_CAPABILITIES_HEADER: &str = "x-taildrive-client-capabilities";
pub const SYNC_MODE_CAPABILITY: &str = "sync-mode-v1";

#[derive(Clone)]
pub struct TailDriveClient {
    http: reqwest::Client,
    /// Dedicated HTTP/1.1 pooled client for bulk parallel uploads and striped downloads so
    /// concurrent transfers over HTTPS/Tailscale use independent TCP connections without
    /// HTTP/2 single-connection head-of-line blocking or connection-window throttling.
    bulk_http: reqwest::Client,
    /// Like `bulk_http` but without a read timeout, which would limit how long a request body
    /// may take to send. `upload_stall` bounds uploads instead.
    upload_http: reqwest::Client,
    upload_stall: Option<Duration>,
    complete_http: reqwest::Client,
    base: Url,
    bearer: Option<String>,
}

/// What must be at the path for an upload to commit. A lost race is `409 ERR_CONFLICT` and
/// leaves the stored version untouched.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WriteCondition<'a> {
    /// Replace whatever is there.
    Overwrite,
    /// Replace only the version with this ETag.
    IfMatch(&'a str),
    /// Create the file. Never replace one.
    CreateOnly,
}

impl<'a> From<Option<&'a str>> for WriteCondition<'a> {
    fn from(if_match: Option<&'a str>) -> Self {
        if_match.map_or(Self::Overwrite, Self::IfMatch)
    }
}

impl TailDriveClient {
    pub fn new(base: &str, bearer: Option<String>) -> Result<Self, ClientError> {
        Self::with_http_builders(
            base,
            bearer,
            reqwest::Client::builder(),
            reqwest::Client::builder(),
            reqwest::Client::builder(),
            reqwest::Client::builder(),
            None,
        )
    }

    pub fn with_io_timeout(
        base: &str,
        bearer: Option<String>,
        timeout: Duration,
    ) -> Result<Self, ClientError> {
        Self::with_io_timeouts(
            base,
            bearer,
            timeout,
            timeout.max(UPLOAD_MIN_STALL_TIMEOUT),
            timeout.max(COMPLETE_UPLOAD_MIN_READ_TIMEOUT),
        )
    }

    /// `upload_stall` ends an upload once the socket has taken nothing for that long.
    pub fn with_io_timeouts(
        base: &str,
        bearer: Option<String>,
        io_timeout: Duration,
        upload_stall: Duration,
        complete_read_timeout: Duration,
    ) -> Result<Self, ClientError> {
        Self::with_http_builders(
            base,
            bearer,
            reqwest::Client::builder()
                .connect_timeout(io_timeout)
                .read_timeout(io_timeout),
            reqwest::Client::builder()
                .connect_timeout(io_timeout)
                .read_timeout(io_timeout),
            reqwest::Client::builder().connect_timeout(io_timeout),
            reqwest::Client::builder()
                .connect_timeout(io_timeout)
                .read_timeout(complete_read_timeout),
            Some(upload_stall),
        )
    }

    fn with_http_builders(
        base: &str,
        bearer: Option<String>,
        builder: reqwest::ClientBuilder,
        bulk_builder: reqwest::ClientBuilder,
        upload_builder: reqwest::ClientBuilder,
        complete_builder: reqwest::ClientBuilder,
        upload_stall: Option<Duration>,
    ) -> Result<Self, ClientError> {
        let base = Url::parse(base).map_err(|_| ClientError::InvalidBaseUrl)?;
        if !matches!(base.scheme(), "http" | "https")
            || base.host().is_none()
            || !base.username().is_empty()
            || base.password().is_some()
            || base.query().is_some()
            || base.fragment().is_some()
        {
            return Err(ClientError::InvalidBaseUrl);
        }
        let http = builder
            .tcp_nodelay(true)
            .tcp_keepalive(Duration::from_secs(30))
            .http2_adaptive_window(true)
            .pool_max_idle_per_host(16)
            .pool_idle_timeout(Duration::from_secs(30))
            .redirect(reqwest::redirect::Policy::none())
            .build()?;
        let bulk = |builder: reqwest::ClientBuilder| {
            builder
                .http1_only()
                .tcp_nodelay(true)
                .tcp_keepalive(Duration::from_secs(30))
                .pool_max_idle_per_host(32)
                .pool_idle_timeout(Duration::from_secs(30))
                .redirect(reqwest::redirect::Policy::none())
                .build()
        };
        let bulk_http = bulk(bulk_builder)?;
        let upload_http = bulk(upload_builder)?;
        let complete_http = complete_builder
            .tcp_nodelay(true)
            .tcp_keepalive(Duration::from_secs(30))
            .http2_adaptive_window(true)
            .pool_max_idle_per_host(8)
            .pool_idle_timeout(Duration::from_secs(30))
            .redirect(reqwest::redirect::Policy::none())
            .build()?;
        Ok(Self {
            http,
            bulk_http,
            upload_http,
            upload_stall,
            complete_http,
            base,
            bearer,
        })
    }

    fn request_with(
        &self,
        client: &reqwest::Client,
        method: Method,
        segments: &[&str],
    ) -> reqwest::RequestBuilder {
        let mut url = self.base.clone();
        url.path_segments_mut()
            .expect("validated base URL")
            .pop_if_empty()
            .extend(segments);
        let request = client.request(method, url);
        match &self.bearer {
            Some(token) => request.bearer_auth(token),
            None => request,
        }
    }

    fn request(&self, method: Method, segments: &[&str]) -> reqwest::RequestBuilder {
        self.request_with(&self.http, method, segments)
    }

    fn bulk_request(&self, method: Method, segments: &[&str]) -> reqwest::RequestBuilder {
        self.request_with(&self.bulk_http, method, segments)
    }

    fn upload_request(&self, method: Method, segments: &[&str]) -> reqwest::RequestBuilder {
        self.request_with(&self.upload_http, method, segments)
    }

    pub async fn health(&self) -> Result<HealthResponse, ClientError> {
        json(self.request(Method::GET, &["v1", "health"])).await
    }

    pub async fn list_files(
        &self,
        path: &str,
        cursor: Option<&str>,
        limit: Option<u16>,
    ) -> Result<ListFilesResponse, ClientError> {
        let mut request = self
            .request(Method::GET, &["v1", "files"])
            .query(&[("path", path)]);
        if let Some(cursor) = cursor {
            request = request.query(&[("cursor", cursor)]);
        }
        if let Some(limit) = limit {
            request = request.query(&[("limit", limit)]);
        }
        json(request).await
    }

    pub async fn list_tree(
        &self,
        cursor: Option<&str>,
        limit: Option<u16>,
    ) -> Result<ListTreeResponse, ClientError> {
        let mut request = self.request(Method::GET, &["v1", "files", "tree"]);
        if let Some(cursor) = cursor {
            request = request.query(&[("cursor", cursor)]);
        }
        if let Some(limit) = limit {
            request = request.query(&[("limit", limit)]);
        }
        json(request).await
    }

    pub async fn put_file(
        &self,
        path: &str,
        body: UploadBody,
        mime: Option<&str>,
        condition: impl Into<WriteCondition<'_>>,
    ) -> Result<UploadResponse, ClientError> {
        let mut request = self
            .upload_request(Method::PUT, &["v1", "files"])
            .query(&[("path", path)]);
        if let Some(mime) = mime {
            request = request.header(CONTENT_TYPE, mime);
        }
        let (request, progress) = body.attach(conditional(request, condition.into()));
        progress.run(self.upload_stall, json(request)).await
    }

    /// Returns response headers and a streaming body, including for a partial download.
    pub async fn download(&self, path: &str, range: Option<&str>) -> Result<Response, ClientError> {
        let mut request = self
            .bulk_request(Method::GET, &["v1", "files", "content"])
            .query(&[("path", path)]);
        if let Some(range) = range {
            request = request.header(RANGE, range);
        }
        checked(request).await
    }

    /// Lightweight HEAD probe returning Content-Length, ETag, X-Content-SHA256, and Accept-Ranges
    /// without transferring any file body bytes.
    pub async fn head_file(&self, path: &str) -> Result<Response, ClientError> {
        let request = self
            .request(Method::HEAD, &["v1", "files", "content"])
            .query(&[("path", path)]);
        checked(request).await
    }

    /// Conditional range fetch guarded by `If-Range: <etag>` so striped downloads detect
    /// concurrent overwrites atomically.
    pub async fn download_if_range(
        &self,
        path: &str,
        range: &str,
        if_range: &str,
    ) -> Result<Response, ClientError> {
        let request = self
            .bulk_request(Method::GET, &["v1", "files", "content"])
            .query(&[("path", path)])
            .header(RANGE, range)
            .header(IF_RANGE, if_range);
        checked(request).await
    }

    pub async fn delete_file(
        &self,
        path: &str,
        recursive: bool,
    ) -> Result<DeleteResponse, ClientError> {
        json(
            self.request(Method::DELETE, &["v1", "files"])
                .header(CLIENT_CAPABILITIES_HEADER, SYNC_MODE_CAPABILITY)
                .query(&[("path", path)])
                .query(&[("recursive", recursive)]),
        )
        .await
    }

    /// Deletes a file or empty folder only while it is still the item the caller saw, given its
    /// `id` and `etag` from a listing. Folders have no `etag`, so their `id` is the tag.
    pub async fn delete_unchanged(
        &self,
        path: &str,
        id: &str,
        etag: Option<&str>,
    ) -> Result<DeleteResponse, ClientError> {
        let tag = etag.map_or_else(|| format!("\"{id}\""), str::to_owned);
        json(
            self.request(Method::DELETE, &["v1", "files"])
                .header(CLIENT_CAPABILITIES_HEADER, SYNC_MODE_CAPABILITY)
                .header(IF_MATCH, tag)
                .query(&[("path", path), ("recursive", "false")]),
        )
        .await
    }

    pub async fn create_folder(&self, path: &str) -> Result<FileItem, ClientError> {
        json(
            self.request(Method::POST, &["v1", "folders"])
                .json(&serde_json::json!({ "path": path })),
        )
        .await
    }

    pub async fn set_sync_mode(
        &self,
        path: &str,
        sync_mode: SyncMode,
    ) -> Result<SetSyncModeResponse, ClientError> {
        let request = SetSyncModeRequest {
            path: path.to_owned(),
            sync_mode,
        };
        json(
            self.request(Method::PUT, &["v1", "files", "sync-mode"])
                .json(&request),
        )
        .await
    }

    pub async fn init_upload(
        &self,
        upload: &InitUploadRequest,
    ) -> Result<InitUploadResponse, ClientError> {
        json(self.request(Method::POST, &["v1", "uploads"]).json(upload)).await
    }

    pub async fn put_part(&self, id: &str, part: u64, body: UploadBody) -> Result<(), ClientError> {
        let (request, progress) = body.attach(self.upload_request(
            Method::PUT,
            &["v1", "uploads", id, "parts", &part.to_string()],
        ));
        progress.run(self.upload_stall, checked(request)).await?;
        Ok(())
    }

    pub async fn complete_upload(
        &self,
        id: &str,
        sha256: &str,
        condition: impl Into<WriteCondition<'_>>,
    ) -> Result<UploadResponse, ClientError> {
        let request = self
            .request_with(
                &self.complete_http,
                Method::POST,
                &["v1", "uploads", id, "complete"],
            )
            .header("x-content-sha256", sha256);
        json(conditional(request, condition.into())).await
    }

    pub async fn abort_upload(&self, id: &str) -> Result<(), ClientError> {
        checked(self.request(Method::DELETE, &["v1", "uploads", id])).await?;
        Ok(())
    }

    pub async fn create_share(&self, share: &CreateShareRequest) -> Result<ShareItem, ClientError> {
        json(self.request(Method::POST, &["v1", "shares"]).json(share)).await
    }

    pub async fn list_shares(&self) -> Result<ListSharesResponse, ClientError> {
        json(self.request(Method::GET, &["v1", "shares"])).await
    }

    pub async fn revoke_share(&self, id: &str) -> Result<(), ClientError> {
        checked(self.request(Method::DELETE, &["v1", "shares", id])).await?;
        Ok(())
    }

    pub async fn fetch_thumbnail(&self, path: &str, size: u32) -> Result<Vec<u8>, ClientError> {
        let size_str = size.to_string();
        let response = checked(
            self.request(Method::GET, &["v1", "files", "thumbnail"])
                .query(&[("path", path), ("size", size_str.as_str())]),
        )
        .await?;
        Ok(response.bytes().await?.to_vec())
    }

    pub async fn create_media_ticket(
        &self,
        path: &str,
        ttl_seconds: Option<u64>,
    ) -> Result<MediaTicketResponse, ClientError> {
        let request = CreateMediaTicketRequest {
            path: path.to_owned(),
            ttl_seconds,
        };
        json(
            self.request(Method::POST, &["v1", "files", "media-ticket"])
                .json(&request),
        )
        .await
    }
}

fn conditional(
    request: reqwest::RequestBuilder,
    condition: WriteCondition<'_>,
) -> reqwest::RequestBuilder {
    match condition {
        WriteCondition::Overwrite => request,
        WriteCondition::IfMatch(etag) => request.header(IF_MATCH, etag),
        WriteCondition::CreateOnly => request.header(IF_NONE_MATCH, "*"),
    }
}

async fn json<T: DeserializeOwned>(request: reqwest::RequestBuilder) -> Result<T, ClientError> {
    Ok(checked(request).await?.json().await?)
}

async fn checked(request: reqwest::RequestBuilder) -> Result<Response, ClientError> {
    let response = request.send().await?;
    let status = response.status();
    if status.is_success() {
        return Ok(response);
    }
    match response.json().await {
        Ok(body) => Err(ClientError::Api { status, body }),
        Err(_) => Err(ClientError::UnexpectedStatus(status)),
    }
}

pub const RETRY_BACKOFF: [Duration; 3] = [
    Duration::from_secs(1),
    Duration::from_secs(2),
    Duration::from_secs(4),
];

/// Retries a replayable operation after transient failures. The caller supplies
/// a new request/body each time and chooses which operations are safe to replay.
pub async fn retry<T, F, Fut>(mut operation: F) -> Result<T, ClientError>
where
    F: FnMut() -> Fut,
    Fut: Future<Output = Result<T, ClientError>>,
{
    for delay in RETRY_BACKOFF {
        match operation().await {
            Err(error) if error.is_retryable() => tokio::time::sleep(delay).await,
            result => return result,
        }
    }
    operation().await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test(start_paused = true)]
    async fn backoff_retries_only_transient_failures() {
        let start = tokio::time::Instant::now();
        let mut attempts = 0;
        let result = retry(|| {
            attempts += 1;
            let status = if attempts < 4 {
                StatusCode::SERVICE_UNAVAILABLE
            } else {
                StatusCode::CONFLICT
            };
            std::future::ready(Err::<(), _>(ClientError::UnexpectedStatus(status)))
        })
        .await;
        assert!(matches!(
            result,
            Err(ClientError::UnexpectedStatus(StatusCode::CONFLICT))
        ));
        assert_eq!(attempts, 4);
        assert_eq!(start.elapsed(), Duration::from_secs(7));

        let start = tokio::time::Instant::now();
        let _ = retry(|| std::future::ready(Err::<(), _>(ClientError::InvalidBaseUrl))).await;
        assert_eq!(start.elapsed(), Duration::ZERO);
    }

    #[tokio::test]
    async fn complete_upload_uses_extended_read_timeout() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            for _ in 0..2 {
                let (mut sock, _) = listener.accept().await.unwrap();
                let mut buf = [0u8; 2048];
                let n = sock.read(&mut buf).await.unwrap();
                let req = String::from_utf8_lossy(&buf[..n]);
                tokio::time::sleep(Duration::from_millis(250)).await;
                if req.starts_with("POST /v1/uploads/") {
                    let body = r#"{"item":{"id":"f_1","path":"a.m4b","name":"a.m4b","type":"file","size_bytes":10,"sha256":"abc","mime":"audio/mp4","updated_at":"2026-12-06T00:00:00Z","etag":"\"abc\"","version":1},"quota":{"used_bytes":10,"limit_bytes":1000,"remaining_bytes":990,"disk_free_bytes":1000,"disk_floor_bytes":0,"status":"ok"}}"#;
                    let resp = format!(
                        "HTTP/1.1 201 Created\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = sock.write_all(resp.as_bytes()).await;
                } else {
                    let _ = sock
                        .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}")
                        .await;
                }
            }
        });

        let client = TailDriveClient::with_io_timeouts(
            &format!("http://{addr}"),
            None,
            Duration::from_millis(80),
            Duration::from_millis(80),
            Duration::from_secs(2),
        )
        .unwrap();

        // Standard health request hits the 80ms io_timeout.
        let health_err = client.health().await.unwrap_err();
        assert!(health_err.is_retryable());

        // complete_upload waits 250ms cleanly under the extended 2s read timeout.
        let completed = client.complete_upload("u_test", "abc", None).await.unwrap();
        assert_eq!(completed.item.path, "a.m4b");

        server.await.unwrap();
    }

    #[tokio::test]
    async fn truncated_body_stream_is_retryable_but_invalid_json_is_not() {
        use futures_util::StreamExt;
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            // Request 1: truncated file body (simulates Android cutting a socket mid-download).
            let (mut sock, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 1024];
            let _ = sock.read(&mut buf).await;
            let _ = sock
                .write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Length: 4096\r\nConnection: close\r\n\r\npartial",
                )
                .await;
            drop(sock);

            // Request 2: malformed JSON body (non-retryable decode error).
            let (mut sock, _) = listener.accept().await.unwrap();
            let _ = sock.read(&mut buf).await;
            let _ = sock
                .write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 9\r\nConnection: close\r\n\r\nnot-json!",
                )
                .await;
        });

        let client = TailDriveClient::new(&format!("http://{addr}"), None).unwrap();

        let resp = client.download("clip.bin", None).await.unwrap();
        let mut stream = resp.bytes_stream();
        let mut body_err = None;
        while let Some(item) = stream.next().await {
            if let Err(err) = item {
                body_err = Some(ClientError::from(err));
                break;
            }
        }
        let body_err = body_err.expect("truncated body must fail");
        assert!(
            body_err.is_retryable(),
            "truncated body read should be retryable: {body_err}"
        );

        let json_err = client.health().await.unwrap_err();
        assert!(
            !json_err.is_retryable(),
            "malformed JSON must not be retryable: {json_err}"
        );

        server.await.unwrap();
    }
}
