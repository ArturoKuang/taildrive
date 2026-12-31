mod commit;
mod control;
mod download;
mod leftovers;
mod models;
mod source;
#[cfg(unix)]
mod stripes;
mod sync;
mod transfer;
mod update;

#[cfg(target_os = "android")]
mod android;

use std::{fs::File, io::Read, sync::Arc, time::Duration};

use taildrive_core::{
    client::{ClientError, TailDriveClient, WriteCondition},
    hash::Sha256Hasher,
    models::CreateShareRequest,
    path::{PathError, conflict_path, parse_folder_path, parse_path},
};
use tokio::{
    runtime::{Builder, Runtime},
    sync::Semaphore,
};

use leftovers::Leftovers;

#[cfg(target_os = "android")]
const GLOBAL_UPLOAD_PERMITS: usize = 8;
#[cfg(not(target_os = "android"))]
const GLOBAL_UPLOAD_PERMITS: usize = 12;

#[cfg(target_os = "android")]
const GLOBAL_DOWNLOAD_PERMITS: usize = 8;
#[cfg(not(target_os = "android"))]
const GLOBAL_DOWNLOAD_PERMITS: usize = 12;

pub use models::*;
pub use sync::*;
pub use transfer::TransferObserver;
pub use update::*;

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FfiError {
    #[error("{message}")]
    InvalidPath { message: String },
    #[error("{message}")]
    Configuration { message: String },
    #[error("{message}")]
    Io { message: String },
    #[error("{message}")]
    Transport { message: String, retryable: bool },
    #[error("HTTP {status}: {code}: {message}")]
    Http {
        status: u16,
        code: String,
        message: String,
        retryable: bool,
    },
    #[error("{message}")]
    Integrity { message: String },
    #[error("transfer cancelled")]
    Cancelled,
}

impl From<PathError> for FfiError {
    fn from(error: PathError) -> Self {
        Self::InvalidPath {
            message: error.to_string(),
        }
    }
}

impl From<std::io::Error> for FfiError {
    fn from(error: std::io::Error) -> Self {
        Self::Io {
            message: error.to_string(),
        }
    }
}

impl From<ClientError> for FfiError {
    fn from(error: ClientError) -> Self {
        let retryable = error.is_retryable();
        match error {
            ClientError::Api { status, body } => Self::Http {
                status: status.as_u16(),
                code: body.error.code,
                message: body.error.message,
                retryable,
            },
            ClientError::UnexpectedStatus(status) => Self::Http {
                status: status.as_u16(),
                code: String::new(),
                message: status.to_string(),
                retryable,
            },
            ClientError::Transport(error) => Self::Transport {
                message: error.without_url().to_string(),
                retryable,
            },
            ClientError::UploadStalled(_) => Self::Transport {
                message: error.to_string(),
                retryable,
            },
            ClientError::InvalidBaseUrl => Self::Configuration {
                message: error.to_string(),
            },
        }
    }
}

#[derive(uniffi::Object)]
pub struct TailDriveFfiClient {
    client: TailDriveClient,
    runtime: Runtime,
    upload_slots: Arc<Semaphore>,
    download_slots: Arc<Semaphore>,
    leftovers: Arc<Leftovers>,
}

#[uniffi::export]
impl TailDriveFfiClient {
    #[uniffi::constructor]
    pub fn new(base_url: String, bearer_token: Option<String>) -> Result<Arc<Self>, FfiError> {
        let client =
            TailDriveClient::with_io_timeout(&base_url, bearer_token, Duration::from_secs(30))?;
        let threads = std::thread::available_parallelism()
            .map(|n| n.get().clamp(2, 4))
            .unwrap_or(4);
        let runtime = Builder::new_multi_thread()
            .worker_threads(threads)
            .enable_all()
            .build()?;
        Ok(Arc::new(Self {
            client,
            runtime,
            upload_slots: Arc::new(Semaphore::new(GLOBAL_UPLOAD_PERMITS)),
            download_slots: Arc::new(Semaphore::new(GLOBAL_DOWNLOAD_PERMITS)),
            leftovers: Arc::default(),
        }))
    }

    pub fn health(&self) -> Result<HealthResponse, FfiError> {
        Ok(self.runtime.block_on(self.client.health())?)
    }

    pub fn list_files(
        &self,
        path: String,
        cursor: Option<String>,
        limit: Option<u16>,
    ) -> Result<ListFilesResponse, FfiError> {
        let path = parse_folder_path(Some(&path))?;
        Ok(self.runtime.block_on(self.client.list_files(
            path.as_str(),
            cursor.as_deref(),
            limit,
        ))?)
    }

    pub fn list_tree(
        &self,
        cursor: Option<String>,
        limit: Option<u16>,
    ) -> Result<ListTreeResponse, FfiError> {
        Ok(self
            .runtime
            .block_on(self.client.list_tree(cursor.as_deref(), limit))?)
    }

    pub fn create_folder(&self, path: String) -> Result<FileItem, FfiError> {
        let path = parse_path(&path)?;
        Ok(self
            .runtime
            .block_on(self.client.create_folder(path.as_str()))?)
    }

    pub fn set_sync_mode(
        &self,
        path: String,
        sync_mode: SyncMode,
    ) -> Result<SetSyncModeResponse, FfiError> {
        let path = parse_path(&path)?;
        Ok(self
            .runtime
            .block_on(self.client.set_sync_mode(path.as_str(), sync_mode))?)
    }

    /// See `upload_with_progress` for `if_match`.
    pub fn upload_file(
        &self,
        remote_path: String,
        local_file_path: String,
        if_match: Option<String>,
    ) -> Result<UploadResult, FfiError> {
        self.upload_with_progress(remote_path, local_file_path, if_match, None)
    }

    /// `if_match` is the ETag of the version to replace. `None` creates the file. When another
    /// device changed or created the path first, the server keeps its version and this fails with
    /// `409 ERR_CONFLICT`, or `404 ERR_NOT_FOUND` if another upload to the path ended the session
    /// of a large file. There is no unconditional overwrite. If the server's version has the
    /// content being uploaded, as after an earlier attempt whose reply was lost, this succeeds
    /// and returns that version.
    pub fn upload_with_progress(
        &self,
        remote_path: String,
        local_file_path: String,
        if_match: Option<String>,
        observer: Option<Box<dyn TransferObserver>>,
    ) -> Result<UploadResult, FfiError> {
        let remote = parse_path(&remote_path)?;
        self.runtime.block_on(transfer::upload(
            &self.client,
            remote.as_str(),
            local_file_path.as_ref(),
            if_match
                .as_deref()
                .map_or(WriteCondition::CreateOnly, WriteCondition::IfMatch),
            observer.map(Arc::from),
            &self.upload_slots,
            &self.leftovers,
        ))
    }

    pub fn download_file(
        &self,
        remote_path: String,
        dest_local_path: String,
    ) -> Result<(), FfiError> {
        self.download_with_progress(remote_path, dest_local_path, None)
    }

    pub fn download_with_progress(
        &self,
        remote_path: String,
        dest_local_path: String,
        observer: Option<Box<dyn TransferObserver>>,
    ) -> Result<(), FfiError> {
        let remote = parse_path(&remote_path)?;
        self.runtime.block_on(download::download(
            &self.client,
            remote.as_str(),
            dest_local_path.as_ref(),
            observer.map(Arc::from),
            &self.download_slots,
        ))
    }

    /// Deletes a file or empty folder that is still the item from the caller's listing. Sync
    /// uses this so it never removes a version it has not seen. Fails with `409 ERR_CONFLICT`
    /// when the item changed and `409 ERR_NOT_EMPTY` when the folder gained children.
    pub fn delete_unchanged(
        &self,
        path: String,
        id: String,
        etag: Option<String>,
    ) -> Result<DeleteResponse, FfiError> {
        let path = parse_path(&path)?;
        Ok(self.runtime.block_on(self.client.delete_unchanged(
            path.as_str(),
            &id,
            etag.as_deref(),
        ))?)
    }

    pub fn delete_path(&self, path: String, recursive: bool) -> Result<DeleteResponse, FfiError> {
        let path = parse_path(&path)?;
        Ok(self
            .runtime
            .block_on(self.client.delete_file(path.as_str(), recursive))?)
    }

    pub fn create_share(
        &self,
        path: String,
        expires_in_seconds: u64,
    ) -> Result<ShareItem, FfiError> {
        let request = CreateShareRequest {
            path: parse_path(&path)?.to_string(),
            expires_in_seconds,
        };
        Ok(self.runtime.block_on(self.client.create_share(&request))?)
    }

    pub fn list_shares(&self) -> Result<Vec<ShareItem>, FfiError> {
        Ok(self.runtime.block_on(self.client.list_shares())?.items)
    }

    pub fn revoke_share(&self, id: String) -> Result<(), FfiError> {
        Ok(self.runtime.block_on(self.client.revoke_share(&id))?)
    }

    pub fn fetch_thumbnail(&self, path: String, size: u32) -> Result<Vec<u8>, FfiError> {
        let path = parse_path(&path)?;
        Ok(self
            .runtime
            .block_on(self.client.fetch_thumbnail(path.as_str(), size))?)
    }

    pub fn create_media_ticket(
        &self,
        path: String,
        ttl_seconds: Option<u64>,
    ) -> Result<MediaTicketResponse, FfiError> {
        let path = parse_path(&path)?;
        Ok(self
            .runtime
            .block_on(self.client.create_media_ticket(path.as_str(), ttl_seconds))?)
    }
}

#[uniffi::export]
pub fn normalize_drive_path(raw: String) -> Result<String, FfiError> {
    Ok(parse_path(&raw)?.to_string())
}

#[uniffi::export]
pub fn format_conflict_path(path: String, host: String, ts: String) -> Result<String, FfiError> {
    Ok(conflict_path(&parse_path(&path)?, &host, &ts).to_string())
}

#[uniffi::export]
pub fn hash_file_sha256(local_path: String) -> Result<String, FfiError> {
    let mut file = File::open(local_path)?;
    let mut buffer = vec![0; 1024 * 1024];
    let mut sha256 = Sha256Hasher::new();
    loop {
        let read = file.read(&mut buffer)?;
        if read == 0 {
            return Ok(sha256.finish());
        }
        sha256.update(&buffer[..read]);
    }
}
