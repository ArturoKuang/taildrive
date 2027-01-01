//! OpenDAL's writer can abort while still alive, but doesn't expose its upload ID.
//! Record the ID from its own initiation response before it can send any parts.
//! Never infer ownership from a bucket listing, a key prefix or an upload's age.
use std::{
    fs::File,
    io::{self, Read, Write},
    path::{Path, PathBuf},
    sync::{Arc, OnceLock},
    time::Duration,
};

use axum::http::{Method, Request, Response, StatusCode};
use futures_util::stream;
use opendal::{Buffer, HttpBody, HttpTransport, HttpTransporter, Operator};
use reqsign_aws_v4::{Credential, RequestSigner, StaticCredentialProvider};
use reqsign_core::{Context, Signer};
use serde::{Deserialize, Serialize};
use taildrive_core::hash::sha256_hex;
use tokio::{fs, task::spawn_blocking};

use super::S3Config;

type Result<T> = std::result::Result<T, Box<dyn std::error::Error + Send + Sync>>;

pub(super) struct Recovery {
    dir: PathBuf,
    signer: Signer<Credential>,
    loopback: bool,
}

#[derive(Serialize, Deserialize)]
struct Upload {
    key: String,
    id: String,
}

impl Recovery {
    pub(super) fn new(config: &S3Config, data: &Path) -> Self {
        let scope = sha256_hex(format!(
            "{}\0{}\0{}",
            config.endpoint.as_deref().unwrap_or_default(),
            config.region,
            config.bucket
        ));
        Self {
            dir: data.join("s3-multipart").join(scope),
            loopback: super::is_loopback_endpoint(config.endpoint.as_deref()),
            signer: Signer::new(
                Context::new(),
                StaticCredentialProvider::new(&config.access_key, &config.secret_key),
                RequestSigner::new("s3", &config.region),
            ),
        }
    }

    pub(super) fn track(&self, op: &Operator, key: &str) -> (Operator, Record) {
        let record = Record::default();
        let ctx = op.base_context();
        let transport = Recorder {
            inner: ctx.http_transport().clone(),
            dir: self.dir.clone(),
            key: key.to_owned(),
            record: record.clone(),
        };
        let ctx = ctx.with_http_transport(HttpTransporter::new(transport));
        (op.clone().with_context(ctx), record)
    }

    pub(super) async fn sweep(&self, op: &Operator) -> Result<()> {
        let mut entries = match fs::read_dir(&self.dir).await {
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            other => other?,
        };
        // A redirect could drop the uploadId query and turn an abort into an object delete.
        let mut client = reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .redirect(reqwest::redirect::Policy::none());
        if self.loopback {
            client = client.no_proxy();
        }
        let client = client.build()?;
        while let Some(entry) = entries.next_entry().await? {
            let path = entry.path();
            if path.extension().is_some_and(|ext| ext == "json")
                && entry.file_type().await?.is_file()
                && self.recover(op, &client, path).await.is_err()
            {
                tracing::warn!("could not abort interrupted multipart upload, will retry");
            }
        }
        Ok(())
    }

    async fn recover(&self, op: &Operator, client: &reqwest::Client, path: PathBuf) -> Result<()> {
        let file = fs::File::open(&path).await?.into_std().await;
        // The publisher locks the inode before it becomes visible to a sweep.
        if file.try_lock().is_err() {
            return Ok(());
        }
        let (_lock, upload) = spawn_blocking(move || {
            let upload: Upload = serde_json::from_reader((&file).take(64 * 1024))?;
            Ok::<_, serde_json::Error>((file, upload))
        })
        .await??;
        if !valid_key(&upload.key) || upload.id.is_empty() {
            return Err("invalid multipart record".into());
        }
        // Use OpenDAL to resolve the *current* bucket URL. Replace the presigned
        // query entirely and sign only AbortMultipartUpload, never DeleteObject.
        let target = op
            .presign_stat(&upload.key, Duration::from_secs(60))
            .await?;
        let mut url = reqwest::Url::parse(&target.uri().to_string())?;
        url.set_query(None);
        url.query_pairs_mut().append_pair("uploadId", &upload.id);
        let (mut parts, _) = Request::delete(url.as_str()).body(())?.into_parts();
        self.signer.sign(&mut parts, None).await?;
        let response = client
            .delete(parts.uri.to_string())
            .headers(parts.headers)
            .send()
            .await?;
        match response.status() {
            StatusCode::NO_CONTENT | StatusCode::NOT_FOUND => fs::remove_file(path).await?,
            _ => return Err("multipart abort failed".into()),
        }
        Ok(())
    }
}

fn valid_key(key: &str) -> bool {
    let hex = |s: &str, n| s.len() == n && s.bytes().all(|b| b.is_ascii_hexdigit());
    match key.split_once('/') {
        Some(("reader", rest)) => rest.strip_prefix("sha256/").is_some_and(|s| hex(s, 64)),
        Some((bucket, name)) => {
            hex(bucket, 2) && name.strip_prefix("b_").is_some_and(|s| hex(s, 32))
        }
        None => false,
    }
}

#[derive(Clone, Default)]
pub(super) struct Record(Arc<OnceLock<(File, PathBuf)>>);

impl Record {
    pub(super) async fn forget(&self) {
        if let Some((_, path)) = self.0.get()
            && fs::remove_file(path).await.is_err()
        {
            tracing::warn!("could not forget completed multipart upload");
        }
    }
}

struct Recorder {
    inner: HttpTransporter,
    dir: PathBuf,
    key: String,
    record: Record,
}

impl Recorder {
    async fn record(&self, bytes: &[u8]) -> Result<()> {
        #[derive(Deserialize)]
        struct Initiated {
            #[serde(rename = "UploadId")]
            id: String,
        }
        let Initiated { id } = quick_xml::de::from_reader(bytes)?;
        let key = self.key.clone();
        let dir = self.dir.clone();
        let saved = spawn_blocking(move || -> Result<_> {
            std::fs::create_dir_all(&dir)?;
            let mut tmp = tempfile::NamedTempFile::new_in(&dir)?;
            tmp.as_file().try_lock()?;
            tmp.write_all(&serde_json::to_vec(&Upload { key, id })?)?;
            tmp.as_file().sync_all()?;
            let path = dir.join(format!("{}.json", uuid::Uuid::now_v7()));
            let file = tmp.persist_noclobber(&path)?;
            File::open(dir)?.sync_all()?;
            Ok((file, path))
        })
        .await??;
        self.record
            .0
            .set(saved)
            .map_err(|_| "duplicate multipart initiation")?;
        Ok(())
    }
}

impl HttpTransport for Recorder {
    async fn fetch(&self, req: Request<Buffer>) -> opendal::Result<Response<HttpBody>> {
        let initiate = req.method() == Method::POST
            && matches!(req.uri().query(), Some("uploads" | "uploads="));
        let mut response = self.inner.fetch(req).await?;
        if initiate && response.status() == StatusCode::OK {
            let data = response.body_mut().to_buffer().await?;
            self.record(&data.to_bytes()).await.map_err(|err| {
                opendal::Error::new(
                    opendal::ErrorKind::Unexpected,
                    "could not record multipart upload",
                )
                .set_source(io::Error::other(err))
            })?;
            *response.body_mut() = HttpBody::new(stream::iter([Ok(data)]), None);
        }
        Ok(response)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn sweeps_skip_live_uploads_and_other_buckets() {
        let dir = tempfile::tempdir().unwrap();
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let mut config = S3Config {
            region: "garage".into(),
            bucket: "shared".into(),
            endpoint: Some(format!("http://{}", listener.local_addr().unwrap())),
            access_key: "test".into(),
            secret_key: "test".into(),
        };
        let recovery = Recovery::new(&config, dir.path());
        let op = super::super::S3Storage::new(&config).unwrap().operator;
        let recorder = Recorder {
            inner: op.base_context().http_transport().clone(),
            dir: recovery.dir.clone(),
            key: format!("reader/sha256/{}", "a".repeat(64)),
            record: Record::default(),
        };
        recorder.record(b"<InitiateMultipartUploadResult><UploadId>active</UploadId></InitiateMultipartUploadResult>").await.unwrap();
        let (_, path) = recorder.record.0.get().unwrap();
        assert!(File::open(path).unwrap().try_lock().is_err());
        tokio::time::timeout(Duration::from_secs(1), recovery.sweep(&op))
            .await
            .unwrap()
            .unwrap();
        assert!(
            tokio::time::timeout(Duration::from_millis(50), listener.accept())
                .await
                .is_err()
        );
        assert!(path.exists());
        config.bucket = "other".into();
        assert_ne!(recovery.dir, Recovery::new(&config, dir.path()).dir);
        assert!(valid_key(&recorder.key));
        assert!(!valid_key(&format!("other/{}", recorder.key)));
        recorder.record.forget().await;
        assert!(!path.exists());
    }
}
