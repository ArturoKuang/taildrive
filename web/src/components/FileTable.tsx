import { ArrowDown, ArrowUp, Cloud, Download, Eye, FolderClosed, HardDrive, Trash2, Upload } from 'lucide-react';
import { formatAbsoluteTime, formatBytes, formatTimestamp } from '../lib/format';
import type { FileItem, SortDirection, SortField, SyncMode } from '../types/api';
import { MediaThumb } from './MediaThumb';

export interface Sort {
  field: SortField;
  direction: SortDirection;
}

export type ViewMode = 'list' | 'grid';

interface FileTableProps {
  items: FileItem[];
  selectedPath: string | null;
  busySyncPath: string | null;
  sort: Sort;
  viewMode: ViewMode;
  loading: boolean;
  error: string | null;
  cached: boolean;
  filtering: boolean;
  writable: boolean;
  online: boolean;
  onSort: (field: SortField) => void;
  onSelect: (item: FileItem) => void;
  onOpen: (item: FileItem) => void;
  onView: (item: FileItem) => void;
  onToggleSyncMode: (item: FileItem, nextMode: SyncMode) => void;
  onDownload: (item: FileItem) => void;
  onDelete: (item: FileItem) => void;
  onUpload: () => void;
  onRefresh: () => void;
}

export function FileTable({
  items, selectedPath, busySyncPath, sort, viewMode, loading, error, cached, filtering, writable, online,
  onSort, onSelect, onOpen, onView, onToggleSyncMode, onDownload, onDelete, onUpload, onRefresh,
}: FileTableProps) {
  const SortIcon = sort.direction === 'asc' ? ArrowUp : ArrowDown;

  return (
    <>
      <div className="table-scroll" aria-busy={loading}>
        {viewMode === 'grid' ? (
          <div className="media-grid" role="list" aria-label="Files in this folder">
            {loading && !cached && Array.from({ length: 8 }, (_, idx) => (
              <div className="media-card skeleton" key={idx} aria-hidden="true">
                <div className="media-card-thumb shimmer-bar" />
                <div className="media-card-body">
                  <span className="shimmer-bar" style={{ width: '75%' }} />
                  <span className="shimmer-bar" style={{ width: '45%' }} />
                </div>
              </div>
            ))}
            {items.map((item) => {
              const folder = item.type === 'folder';
              const selected = item.path === selectedPath;
              const syncMode: SyncMode = item.sync_mode ?? 'offline';
              const onlineOnly = syncMode === 'online_only';
              const nextMode: SyncMode = onlineOnly ? 'offline' : 'online_only';
              const syncBusy = busySyncPath === item.path;
              const sizeLabel = folder
                ? (item.folder_bytes !== undefined && item.folder_bytes > 0 ? formatBytes(item.folder_bytes) : 'Folder')
                : formatBytes(item.size_bytes);
              return (
                <div
                  key={item.id}
                  role="listitem"
                  className={`media-card${selected ? ' selected' : ''}`}
                  onClick={() => onSelect(item)}
                  onDoubleClick={() => (folder ? onOpen(item) : onView(item))}
                >
                  <button
                    type="button"
                    className="media-card-thumb"
                    data-file-row
                    aria-pressed={selected}
                    aria-label={`${folder ? 'Open' : 'Select'} ${item.name}`}
                    onClick={(event) => {
                      event.stopPropagation();
                      onSelect(item);
                    }}
                    onDoubleClick={(event) => {
                      event.stopPropagation();
                      if (folder) onOpen(item);
                      else onView(item);
                    }}
                    onKeyDown={(event) => {
                      if (event.key === 'Enter') {
                        event.preventDefault();
                        if (folder) onOpen(item);
                        else onView(item);
                      }
                    }}
                  >
                    <MediaThumb item={item} size="lg" online={online} />
                    {onlineOnly && (
                      <span className="media-card-cloud-pill" title="Online-only">
                        <Cloud size={11} aria-hidden="true" />
                        <span>Online-only</span>
                      </span>
                    )}
                  </button>
                  <div className="media-card-body">
                    <div className="media-card-name" title={item.name}>{item.name}</div>
                    <div className="media-card-foot">
                      <span className="media-card-meta tabular">{sizeLabel}</span>
                      <div className="media-card-actions" onClick={(e) => e.stopPropagation()} onDoubleClick={(e) => e.stopPropagation()}>
                        {!folder && (
                          <button
                            type="button"
                            className="icon-btn"
                            aria-label={`View ${item.name}`}
                            title="View"
                            disabled={!online}
                            onClick={() => onView(item)}
                          >
                            <Eye size={13} />
                          </button>
                        )}
                        <button
                          type="button"
                          className={`icon-btn${onlineOnly ? ' cloud-active' : ''}`}
                          aria-label={onlineOnly ? `Make ${item.name} available offline` : `Make ${item.name} online-only`}
                          title={onlineOnly ? 'Make available offline' : 'Make online-only'}
                          disabled={!writable || syncBusy}
                          onClick={() => onToggleSyncMode(item, nextMode)}
                        >
                          {onlineOnly ? <HardDrive size={13} /> : <Cloud size={13} />}
                        </button>
                      </div>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        ) : (
        <table className="file-table" aria-label="Files in this folder">
          <thead>
            <tr>
              <th
                className="col-name"
                scope="col"
                aria-sort={sort.field === 'name' ? (sort.direction === 'asc' ? 'ascending' : 'descending') : undefined}
              >
                <button className={`sort-btn${sort.field === 'name' ? ' active' : ''}`} onClick={() => onSort('name')}>
                  Name{sort.field === 'name' && <SortIcon size={12} />}
                </button>
              </th>
              <th className="col-sync" scope="col">Sync</th>
              <th
                className="col-size"
                scope="col"
                aria-sort={sort.field === 'size' ? (sort.direction === 'asc' ? 'ascending' : 'descending') : undefined}
              >
                <button className={`sort-btn${sort.field === 'size' ? ' active' : ''}`} onClick={() => onSort('size')}>
                  Size{sort.field === 'size' && <SortIcon size={12} />}
                </button>
              </th>
              <th
                className="col-modified"
                scope="col"
                aria-sort={sort.field === 'modified' ? (sort.direction === 'asc' ? 'ascending' : 'descending') : undefined}
              >
                <button className={`sort-btn${sort.field === 'modified' ? ' active' : ''}`} onClick={() => onSort('modified')}>
                  Modified{sort.field === 'modified' && <SortIcon size={12} />}
                </button>
              </th>
              <th className="col-sha" scope="col">SHA-256</th>
              <th className="col-actions" scope="col">Actions</th>
            </tr>
          </thead>
          <tbody>
            {loading && !cached && Array.from({ length: 6 }, (_, row) => (
              <tr className="file-row" key={row} aria-hidden="true">
                {['55%', '65%', '60%', '75%', '75%', '60%'].map((width, index) => (
                  <td key={index}><span className="shimmer-bar" style={{ width }} /></td>
                ))}
              </tr>
            ))}
            {items.map((item) => {
              const folder = item.type === 'folder';
              const selected = item.path === selectedPath;
              const syncMode: SyncMode = item.sync_mode ?? 'offline';
              const onlineOnly = syncMode === 'online_only';
              const nextMode: SyncMode = onlineOnly ? 'offline' : 'online_only';
              const syncBusy = busySyncPath === item.path;
              const syncTitle = onlineOnly
                ? (item.sync_mode_inherited ? 'Online-only (inherited from parent folder)' : 'Online-only — stored in cloud with local placeholders')
                : 'Available offline — synced as full local files';
              return (
                <tr
                  className={`file-row${selected ? ' selected' : ''}`}
                  key={item.id}
                  onClick={() => onSelect(item)}
                  onDoubleClick={() => (folder ? onOpen(item) : onView(item))}
                >
                  <td>
                    <button
                      className="file-name-cell file-name-button"
                      data-file-row
                      title={item.name}
                      aria-pressed={selected}
                      onClick={(event) => {
                        event.stopPropagation();
                        onSelect(item);
                      }}
                      onKeyDown={(event) => {
                        if (event.key === 'Enter') {
                          event.preventDefault();
                          if (folder) onOpen(item);
                          else onView(item);
                        }
                      }}
                    >
                      <MediaThumb item={item} size="sm" online={online} />
                      <span className="file-name-text" title={item.name}>{item.name}</span>
                      {onlineOnly && (
                        <span className="sync-inline-indicator" aria-hidden="true">
                          <Cloud size={13} />
                        </span>
                      )}
                    </button>
                  </td>
                  <td>
                    <span className={`sync-badge ${onlineOnly ? 'online-only' : 'offline'}`} title={syncTitle}>
                      {onlineOnly ? <Cloud size={12} aria-hidden="true" /> : <HardDrive size={12} aria-hidden="true" />}
                      <span>{onlineOnly ? 'Online-only' : 'Offline'}</span>
                    </span>
                  </td>
                  <td
                    className="cell-meta mono tabular"
                    title={folder
                      ? (item.folder_bytes !== undefined
                        ? `${formatBytes(item.folder_bytes)} across ${(item.folder_file_count ?? 0).toLocaleString()} ${(item.folder_file_count ?? 0) === 1 ? 'file' : 'files'}`
                        : undefined)
                      : formatBytes(item.size_bytes)}
                  >
                    {folder
                      ? (item.folder_bytes !== undefined && item.folder_bytes > 0 ? formatBytes(item.folder_bytes) : '—')
                      : formatBytes(item.size_bytes)}
                  </td>
                  <td className="cell-meta tabular" title={formatAbsoluteTime(item.updated_at)}>{formatTimestamp(item.updated_at)}</td>
                  <td className="cell-sha" title={item.sha256 ?? undefined}>{item.sha256?.slice(0, 10) ?? '—'}</td>
                  <td>
                    <div className="row-actions" onClick={(event) => event.stopPropagation()} onDoubleClick={(event) => event.stopPropagation()}>
                      {!folder && (
                        <button
                          className="icon-btn"
                          aria-label={`View ${item.name}`}
                          title="View"
                          disabled={!online}
                          onClick={() => onView(item)}
                        >
                          <Eye size={14} />
                        </button>
                      )}
                      <button
                        className={`icon-btn${onlineOnly ? ' cloud-active' : ''}`}
                        aria-label={onlineOnly ? `Make ${item.name} available offline` : `Make ${item.name} online-only`}
                        title={onlineOnly ? 'Make available offline' : 'Make online-only'}
                        disabled={!writable || syncBusy}
                        onClick={() => onToggleSyncMode(item, nextMode)}
                      >
                        {onlineOnly ? <HardDrive size={14} /> : <Cloud size={14} />}
                      </button>
                      {!folder && (
                        <button className="icon-btn desktop-only-action" aria-label={`Download ${item.name}`} title="Download" disabled={!online} onClick={() => onDownload(item)}>
                          <Download size={14} />
                        </button>
                      )}
                      <button className="icon-btn danger desktop-only-action" aria-label={`Delete ${item.name}`} title="Delete" disabled={!writable} onClick={() => onDelete(item)}>
                        <Trash2 size={14} />
                      </button>
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
        )}
        {error && (
          <div className="empty-state">
            <h3>Unable to load this folder</h3>
            <p role="alert">{error}</p>
            {online && <button className="btn" onClick={onRefresh}>Retry</button>}
          </div>
        )}
        {!loading && !error && items.length === 0 && (
          <div className="empty-state">
            <div className="empty-state-icon"><FolderClosed size={19} /></div>
            <h3>{filtering ? 'No matching files' : cached ? 'This folder is empty' : 'Folder unavailable offline'}</h3>
            {!filtering && writable && (
              <>
                <p>Drop files here or choose files to upload.</p>
                <button className="btn btn-primary" onClick={onUpload}><Upload size={14} /> Upload First File</button>
              </>
            )}
          </div>
        )}
      </div>
      <div className="table-footer tabular">
        <span>
          {loading && !cached
            ? 'Loading folder…'
            : `${items.length} ${items.length === 1 ? 'item' : 'items'}${!online ? ' (offline cache)' : ''}`}
        </span>
        <span>↑ ↓ Select · Enter / Double-click View</span>
      </div>
    </>
  );
}
