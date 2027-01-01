mod recovery;

use std::{ops::Range, path::Path, time::Duration};

use async_trait::async_trait;
use futures_util::{StreamExt, TryStreamExt, stream};
use opendal::{HttpTransporter, Operator, services::S3};
use opendal_http_transport_reqwest::ReqwestTransport;
use tokio::fs;
use tokio_util::io::ReaderStream;

use super::{ByteStream, StorageBackend, StorageError};

/// Threshold above which direct uncached S3 opens switch to parallel chunked OpenDAL reads.
const S3_PARALLEL_READ_THRESHOLD: u64 = 2 * 1024 * 1024;
const S3_PARALLEL_CHUNK_BYTES: usize = 2 * 1024 * 1024;
const S3_PARALLEL_CONCURRENCY: usize = 8;
const S3_PUBLISH_READ_BUF: usize = 2 * 1024 * 1024;
const S3_PUBLISH_PART_BYTES: usize = 8 * 1024 * 1024;

pub struct S3Config {
    pub endpoint: Option<String>,
    pub region: String,
    pub bucket: String,
    pub access_key: String,
    pub secret_key: String,
}

pub struct S3Storage {
    operator: Operator,
    recovery: Option<recovery::Recovery>,
}

impl S3Storage {
    pub fn new(config: &S3Config) -> Result<Self, StorageError> {
        opendal::install_default();
        let mut builder = S3::default()
            .region(&config.region)
            .bucket(&config.bucket)
            .access_key_id(&config.access_key)
            .secret_access_key(&config.secret_key)
            .disable_config_load()
            .disable_ec2_metadata();
        if let Some(endpoint) = &config.endpoint {
            builder = builder.endpoint(endpoint);
        }
        let operator = Operator::new(builder)?;
        let operator = match build_tuned_http_client(config.endpoint.as_deref()) {
            Ok(client) => {
                let transport = HttpTransporter::new(ReqwestTransport::new(client));
                let ctx = operator.base_context().with_http_transport(transport);
                operator.with_context(ctx)
            }
            Err(error) => {
                tracing::warn!(%error, "could not build tuned S3 HTTP client; falling back to default");
                operator
            }
        };
        Ok(Self::from_operator(operator))
    }

    pub fn from_operator(operator: Operator) -> Self {
        Self {
            operator,
            recovery: None,
        }
    }

    pub(crate) fn with_recovery(mut self, config: &S3Config, data: &Path) -> Self {
        self.recovery = Some(recovery::Recovery::new(config, data));
        self
    }
}

fn build_tuned_http_client(endpoint: Option<&str>) -> Result<reqwest::Client, reqwest::Error> {
    // OpenDAL's HTTP optimization guide recommends pooled HTTP/1.1 connections for large
    // concurrent S3/Garage transfers so parallel chunk reads aren't bottlenecked on a single TCP stream.
    let mut builder = reqwest::Client::builder()
        .http1_only()
        .tcp_nodelay(true)
        .pool_idle_timeout(Duration::from_secs(60))
        .pool_max_idle_per_host(64)
        .connect_timeout(Duration::from_secs(5))
        .read_timeout(Duration::from_secs(30));
    if is_loopback_endpoint(endpoint) {
        builder = builder.no_proxy();
    }
    builder.build()
}

fn is_loopback_endpoint(endpoint: Option<&str>) -> bool {
    let Some(raw) = endpoint else {
        return false;
    };
    let Ok(url) = reqwest::Url::parse(raw) else {
        return false;
    };
    match url.host_str() {
        Some("localhost") | Some("127.0.0.1") | Some("::1") | Some("[::1]") => true,
        Some(host) => host
            .parse::<std::net::IpAddr>()
            .is_ok_and(|ip| ip.is_loopback()),
        None => false,
    }
}

#[async_trait]
impl StorageBackend for S3Storage {
    fn driver_name(&self) -> &'static str {
        "s3"
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        let file = fs::File::open(staged).await?;
        let mut chunks = ReaderStream::with_capacity(file, S3_PUBLISH_READ_BUF);
        let (operator, record) = match &self.recovery {
            Some(recovery) => recovery.track(&self.operator, key),
            None => (self.operator.clone(), recovery::Record::default()),
        };
        let mut writer = operator
            .writer_with(key)
            .chunk(S3_PUBLISH_PART_BYTES)
            .concurrent(S3_PARALLEL_CONCURRENCY)
            .await?;
        let result: Result<(), StorageError> = async {
            while let Some(chunk) = chunks.try_next().await? {
                writer.write(chunk).await?;
            }
            writer.close().await?;
            Ok(())
        }
        .await;
        if result.is_err()
            && let Err(error) = writer.abort().await
        {
            tracing::warn!(%error, "could not abort S3 multipart write");
        } else {
            record.forget().await;
        }
        result
    }

    async fn recover_uploads(&self) {
        if let Some(recovery) = &self.recovery {
            loop {
                if recovery.sweep(&self.operator).await.is_err() {
                    tracing::warn!("could not check for interrupted multipart uploads");
                }
                tokio::time::sleep(Duration::from_secs(3600)).await;
            }
        }
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        if range.is_empty() {
            self.operator.stat(key).await?;
            return Ok(Box::pin(stream::empty()));
        }
        let len = range.end.saturating_sub(range.start);
        let reader = if len > S3_PARALLEL_READ_THRESHOLD {
            self.operator
                .reader_with(key)
                .chunk(S3_PARALLEL_CHUNK_BYTES)
                .concurrent(S3_PARALLEL_CONCURRENCY)
                .await?
        } else {
            self.operator.reader(key).await?
        };
        let mut bytes = reader
            .into_bytes_stream(range)
            .await?
            .map_err(StorageError::from);
        // The OpenDAL stream opens the GET on its first poll.
        let first = bytes.try_next().await?.ok_or(StorageError::NotFound)?;
        Ok(Box::pin(stream::once(async { Ok(first) }).chain(bytes)))
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        self.operator.delete(key).await?;
        Ok(())
    }

    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        Ok(None)
    }
}
