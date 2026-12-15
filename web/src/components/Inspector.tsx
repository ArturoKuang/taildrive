import { Cloud, Copy, Download, Eye, FolderOpen, HardDrive, Link2, Trash2, X } from 'lucide-react';
import { formatAbsoluteTime, formatBytes, formatExactBytes } from '../lib/format';
import type { FileItem, SyncMode } from '../types/api';
import { MediaThumb } from './MediaThumb';

interface InspectorProps {
  item: FileItem;
  online: boolean;
  writable: boolean;
  syncBusy: boolean;
  onClose: () => void;
  onOpen: (item: FileItem) => void;
  onView: (item: FileItem) => void;
  onSetSyncMode: (item: FileItem, mode: SyncMode) => void;
  onDownload: (item: FileItem) => void;
  onShare: (item: FileItem) => void;
  onDelete: (item: FileItem) => void;
  onCopy: (value: string, label: string) => void;
  onApiError: (error: unknown) => void;
}

export function Inspector({
  item, online, writable, syncBusy, onClose, onOpen, onView, onSetSyncMode, onDownload, onShare, onDelete, onCopy,
}: InspectorProps) {
  const folder = item.type === 'folder';
  const fingerprint = item.sha256;
  const syncMode: SyncMode = item.sync_mode ?? 'offline';
  const onlineOnly = syncMode === 'online_only';
  const hasParent = item.path.includes('/');
  const provenance = item.sync_mode_inherited
    ? (syncMode === 'online_only' || hasParent ? 'Inherited' : 'Default')
    : 'Custom';

  return (
    <aside className="inspector" aria-label="Details">
      <div className="inspector-header">
        <div className="inspector-title-wrap">
          <h2 className="inspector-title">{item.name}</h2>
          <div className="inspector-subtitle" title={item.path}>{item.path}</div>
        </div>
        <button className="icon-btn" aria-label="Close details" onClick={onClose}><X size={16} /></button>
      </div>
      <div className="inspector-body">
        {!folder && (
          <button
            type="button"
            className="inspector-thumb-card"
            disabled={!online}
            onClick={() => onView(item)}
            aria-label={`Open full preview of ${item.name}`}
          >
            <MediaThumb item={item} size="lg" online={online} />
          </button>
        )}
        <div className="inspector-actions">
          {folder ? (
            <>
              <button className="btn btn-primary full-span" onClick={() => onOpen(item)}><FolderOpen size={14} /> Open Folder</button>
              <button className="btn full-span" disabled={!online} onClick={() => onDownload(item)}><Download size={14} /> Download Folder</button>
            </>
          ) : (
            <>
              <button className="btn btn-primary full-span" disabled={!online} onClick={() => onView(item)}><Eye size={14} /> Preview</button>
              <button className="btn" disabled={!online} onClick={() => onDownload(item)}><Download size={14} /> Download</button>
              <button className="btn" disabled={!writable} onClick={() => onShare(item)}><Link2 size={14} /> Copy Link</button>
            </>
          )}
          <button className="btn btn-danger-ghost full-span" disabled={!writable} onClick={() => onDelete(item)}><Trash2 size={14} /> Delete</button>
        </div>
        <section className="sync-section" aria-label="Mac sync mode">
          <div className="sync-section-head">
            <span className="meta-section-title">Sync on Macs</span>
            <span className="sync-provenance">{provenance}</span>
          </div>
          <div className="sync-segmented" role="radiogroup" aria-label={`Sync mode for ${item.name}`}>
            <button
              type="button"
              role="radio"
              aria-checked={!onlineOnly}
              className={`sync-segment${!onlineOnly ? ' active' : ''}`}
              disabled={!writable || syncBusy}
              onClick={() => { if (onlineOnly) onSetSyncMode(item, 'offline'); }}
            >
              <HardDrive size={13} aria-hidden="true" />
              <span>Available offline</span>
            </button>
            <button
              type="button"
              role="radio"
              aria-checked={onlineOnly}
              className={`sync-segment${onlineOnly ? ' active online-only' : ''}`}
              disabled={!writable || syncBusy}
              onClick={() => { if (!onlineOnly) onSetSyncMode(item, 'online_only'); }}
            >
              <Cloud size={13} aria-hidden="true" />
              <span>Online-only</span>
            </button>
          </div>
          <p className="sync-help">
            {!writable
              ? 'Connect to TailDrive to change Mac sync mode.'
              : onlineOnly
                ? folder
                  ? 'Files stay in the cloud as 0 B placeholders in Finder. Opening one downloads it on demand.'
                  : 'Stays in the cloud as a 0 B placeholder in Finder. Opening downloads it on demand.'
                : folder
                  ? 'Full copies of files in this folder stay synced to ~/TailDrive on your Macs.'
                  : 'Full local copy stays synced to ~/TailDrive on your Macs.'}
          </p>
        </section>
        <section className="meta-section" aria-label="File details">
          <div className="meta-section-title">Details</div>
          <dl className="meta-list inspector-details">
            <div className="meta-row"><dt className="meta-key">Type</dt><dd className="meta-val">{folder ? 'Folder' : item.mime ?? 'File'}</dd></div>
            {folder && item.folder_bytes !== undefined && (
              <div className="meta-row">
                <dt className="meta-key">Cloud size</dt>
                <dd className="meta-val tabular">
                  {formatBytes(item.folder_bytes)}
                  {item.folder_file_count !== undefined && ` · ${item.folder_file_count.toLocaleString()} ${item.folder_file_count === 1 ? 'file' : 'files'}`}
                </dd>
              </div>
            )}
            {!folder && <div className="meta-row"><dt className="meta-key">Size</dt><dd className="meta-val tabular">{formatExactBytes(item.size_bytes)}</dd></div>}
            <div className="meta-row"><dt className="meta-key">Modified</dt><dd className="meta-val tabular">{formatAbsoluteTime(item.updated_at)}</dd></div>
            {!folder && <div className="meta-row"><dt className="meta-key">Version</dt><dd className="meta-val tabular">{item.version}</dd></div>}
            {fingerprint && (
              <div className="meta-row">
                <dt className="meta-key">
                  SHA-256
                  <button className="icon-btn" aria-label="Copy SHA-256" onClick={() => onCopy(fingerprint, 'SHA-256 copied')}><Copy size={13} /></button>
                </dt>
                <dd className="sha-box">{fingerprint}</dd>
              </div>
            )}
          </dl>
        </section>
      </div>
    </aside>
  );
}
