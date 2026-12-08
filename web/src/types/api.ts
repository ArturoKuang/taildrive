export type FileType = 'file' | 'folder';
export type SyncMode = 'offline' | 'online_only';

export interface FileItem {
  id: string;
  name: string;
  path: string;
  type: FileType;
  size_bytes: number;
  mime: string | null;
  sha256: string | null;
  version: number;
  etag: string | null;
  updated_at: string;
  sync_mode?: SyncMode;
  sync_mode_inherited?: boolean;
  folder_bytes?: number;
  folder_file_count?: number;
}

export interface SetSyncModeRequest {
  path: string;
  sync_mode: SyncMode;
}

export interface SetSyncModeResponse {
  item: FileItem;
  affected_count: number;
}

export type QuotaStatus = 'ok' | 'warn' | 'full';

export interface QuotaInfo {
  used_bytes: number;
  limit_bytes: number;
  remaining_bytes: number;
  disk_free_bytes: number | null;
  disk_floor_bytes: number;
  status: QuotaStatus;
}

export interface HealthResponse {
  status: string;
  node: string;
  tailnet_user: string | null;
  storage_driver: string;
  quota: QuotaInfo;
}

export interface ListFilesResponse {
  path: string;
  items: FileItem[];
  next_cursor: string | null;
}

export interface UploadResponse {
  item: FileItem;
  quota: QuotaInfo;
}

export interface DeleteResponse {
  deleted: boolean;
  path: string;
  freed_bytes: number;
  quota: QuotaInfo;
}

export interface InitUploadRequest {
  path: string;
  size_bytes: number;
  mime: string | null;
  part_size?: number;
}

export interface InitUploadResponse {
  upload_id: string;
  part_size: number;
}

export interface CreateShareRequest {
  path: string;
  expires_in_seconds: number;
}

export interface ShareItem {
  id: string;
  path: string;
  url: string;
  expires_at: string;
  created_at: string;
}

export interface ListSharesResponse {
  items: ShareItem[];
}

export interface MediaTicketResponse {
  ticket: string;
  content_url: string;
  preview_url: string;
  expires_at: string;
}

export interface ErrorBody {
  code: string;
  message: string;
  retryable: boolean;
  details: Record<string, unknown>;
}

export interface ErrorEnvelope {
  error: ErrorBody;
}

export type NavTab = 'drive' | 'shares' | 'status';
export type SortField = 'name' | 'size' | 'modified';
export type SortDirection = 'asc' | 'desc';

export type ConnectionState = 'connected' | 'offline' | 'disconnected';
