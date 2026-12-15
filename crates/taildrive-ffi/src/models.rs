pub use taildrive_core::models::{
    DeleteResponse, FileItem, FileType, HealthResponse, ListFilesResponse, ListTreeResponse,
    MediaTicketResponse, QuotaInfo, QuotaStatus, SetSyncModeResponse, ShareItem, SyncMode,
};

#[uniffi::remote(Enum)]
enum FileType {
    File,
    Folder,
}

#[uniffi::remote(Enum)]
enum SyncMode {
    Offline,
    OnlineOnly,
}

#[uniffi::remote(Enum)]
enum QuotaStatus {
    Ok,
    Warn,
    Full,
}

#[uniffi::remote(Record)]
struct FileItem {
    id: String,
    name: String,
    path: String,
    kind: FileType,
    size_bytes: u64,
    mime: Option<String>,
    sha256: Option<String>,
    version: u64,
    etag: Option<String>,
    updated_at: String,
    sync_mode: SyncMode,
    sync_mode_inherited: bool,
    folder_bytes: Option<u64>,
    folder_file_count: Option<u64>,
}

#[uniffi::remote(Record)]
struct SetSyncModeResponse {
    item: FileItem,
    affected_count: u64,
}

#[uniffi::remote(Record)]
struct QuotaInfo {
    used_bytes: u64,
    limit_bytes: u64,
    remaining_bytes: u64,
    disk_free_bytes: Option<u64>,
    disk_floor_bytes: u64,
    status: QuotaStatus,
}

#[uniffi::remote(Record)]
struct HealthResponse {
    status: String,
    node: String,
    tailnet_user: Option<String>,
    storage_driver: String,
    quota: QuotaInfo,
    server_version: Option<String>,
    latest_build_number: Option<u64>,
    change_seq: Option<u64>,
}

#[uniffi::remote(Record)]
struct ListFilesResponse {
    path: String,
    items: Vec<FileItem>,
    next_cursor: Option<String>,
}

#[uniffi::remote(Record)]
struct ListTreeResponse {
    items: Vec<FileItem>,
    next_cursor: Option<String>,
    change_seq: u64,
}

#[derive(uniffi::Record)]
pub struct UploadResult {
    pub item: FileItem,
    pub quota: QuotaInfo,
}

#[uniffi::remote(Record)]
struct DeleteResponse {
    deleted: bool,
    path: String,
    freed_bytes: u64,
    quota: QuotaInfo,
}

#[uniffi::remote(Record)]
struct ShareItem {
    id: String,
    path: String,
    url: String,
    expires_at: String,
    created_at: String,
}

#[uniffi::remote(Record)]
struct MediaTicketResponse {
    ticket: String,
    content_url: String,
    preview_url: String,
    expires_at: String,
}
