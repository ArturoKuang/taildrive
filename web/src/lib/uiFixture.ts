import type { ConnectionState, FileItem, HealthResponse, SyncMode } from '../types/api';

export type UiFixtureState = 'populated' | 'empty' | 'loading' | 'error' | 'offline' | 'extreme';

export interface UiFixtureSnapshot {
  state: UiFixtureState;
  connection: ConnectionState;
  health: HealthResponse;
  items: FileItem[];
  selectedPath: string | null;
  loading: boolean;
  error: string | null;
}

const BASE_HEALTH: HealthResponse = {
  status: 'ok',
  node: 'macmini-ci',
  tailnet_user: 'arturokuang@gmail.com',
  storage_driver: 's3',
  quota: {
    used_bytes: 21_215_771_295,
    limit_bytes: 536_870_912_000,
    remaining_bytes: 515_655_140_705,
    disk_free_bytes: null,
    disk_floor_bytes: 5_368_709_120,
    status: 'ok',
  },
};

function makeItem(
  id: string,
  name: string,
  path: string,
  type: 'file' | 'folder',
  sizeBytes: number,
  syncMode: SyncMode,
  inherited: boolean,
  updatedAt: string,
  sha256: string | null = null,
  mime: string | null = null,
  folderBytes?: number,
  folderFileCount?: number,
): FileItem {
  return {
    id,
    name,
    path,
    type,
    size_bytes: sizeBytes,
    mime,
    sha256,
    version: 1,
    etag: sha256 ? `"${sha256}"` : null,
    updated_at: updatedAt,
    sync_mode: syncMode,
    sync_mode_inherited: inherited,
    ...(folderBytes !== undefined ? { folder_bytes: folderBytes } : {}),
    ...(folderFileCount !== undefined ? { folder_file_count: folderFileCount } : {}),
  };
}

const POPULATED_ITEMS: FileItem[] = [
  makeItem('d_1', 'Camera Uploads', 'Camera Uploads', 'folder', 0, 'online_only', false, '2026-12-06T22:25:24Z', null, null, 205_520_896, 71),
  makeItem('d_2', 'SecondBrain', 'SecondBrain', 'folder', 0, 'offline', true, '2026-11-24T02:34:41Z', null, null, 618_659_840, 142),
  makeItem('d_3', 's23', 's23', 'folder', 0, 'online_only', false, '2026-12-06T22:45:19Z', null, null, 22_441_205_760, 8616),
  makeItem(
    'f_1',
    'taildrive-architecture.md',
    'taildrive-architecture.md',
    'file',
    18_420,
    'offline',
    true,
    '2026-12-06T18:10:00Z',
    'a3f8c1d09e41b72053f6e9a1c8b47d2f0e6a3b19c5d8f204e1a9b7c6d3e2f109',
    'text/markdown',
  ),
  makeItem(
    'f_2',
    'studio-backup-2026-12.tar.zst',
    'studio-backup-2026-12.tar.zst',
    'file',
    1_482_910_208,
    'online_only',
    false,
    '2026-12-05T09:14:22Z',
    '7b12e4a98f03c6d12490ab5e71c3d8f2a90e4b1c5d6f7a8b9c0d1e2f3a4b5c6d',
    'application/zstd',
  ),
];

const EXTREME_ITEMS: FileItem[] = [
  makeItem(
    'd_x1',
    'Aleksandra-Wisniewska-Kowalczyk-2026-Archive-Exports-Uncompressed',
    'Aleksandra-Wisniewska-Kowalczyk-2026-Archive-Exports-Uncompressed',
    'folder',
    0,
    'online_only',
    false,
    '2026-12-06T22:45:19Z',
    null,
    null,
    48_912_340_992,
    12480,
  ),
  makeItem(
    'f_x1',
    'Aleksandra-Wisniewska-Kowalczyk-2026-Tax-Return-Amended-Final-Signed.pdf',
    'Aleksandra-Wisniewska-Kowalczyk-2026-Tax-Return-Amended-Final-Signed.pdf',
    'file',
    21_068_224_512,
    'online_only',
    true,
    '2026-12-06T21:12:04Z',
    'f0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcde',
    'application/pdf',
  ),
  makeItem(
    'f_x2',
    'a',
    'a',
    'file',
    0,
    'offline',
    true,
    '2026-12-06T20:00:00Z',
    'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
    'text/plain',
  ),
];

export function isFixtureEnabled(): boolean {
  try {
    return new URLSearchParams(window.location.search).get('ui_fixture') === '1';
  } catch {
    return false;
  }
}

export function getFixtureSnapshot(state: UiFixtureState): UiFixtureSnapshot {
  switch (state) {
    case 'populated':
      return {
        state,
        connection: 'connected',
        health: BASE_HEALTH,
        items: POPULATED_ITEMS,
        selectedPath: 's23',
        loading: false,
        error: null,
      };
    case 'empty':
      return {
        state,
        connection: 'connected',
        health: BASE_HEALTH,
        items: [],
        selectedPath: null,
        loading: false,
        error: null,
      };
    case 'loading':
      return {
        state,
        connection: 'connected',
        health: BASE_HEALTH,
        items: [],
        selectedPath: null,
        loading: true,
        error: null,
      };
    case 'error':
      return {
        state,
        connection: 'connected',
        health: BASE_HEALTH,
        items: [],
        selectedPath: null,
        loading: false,
        error: 'Unable to reach macmini-ci storage index (HTTP 503).',
      };
    case 'offline':
      return {
        state,
        connection: 'offline',
        health: BASE_HEALTH,
        items: POPULATED_ITEMS,
        selectedPath: 'Camera Uploads',
        loading: false,
        error: null,
      };
    case 'extreme':
      return {
        state,
        connection: 'connected',
        health: BASE_HEALTH,
        items: EXTREME_ITEMS,
        selectedPath: 'Aleksandra-Wisniewska-Kowalczyk-2026-Tax-Return-Amended-Final-Signed.pdf',
        loading: false,
        error: null,
      };
  }
}
