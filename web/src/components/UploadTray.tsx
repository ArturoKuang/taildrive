import { useState } from 'react';
import { ArrowDownUp, ChevronDown, ChevronUp, Download, RotateCcw, Upload, X } from 'lucide-react';
import type { DownloadPhase, DownloadTask } from '../hooks/useDownloadQueue';
import type { UploadPhase, UploadTask } from '../hooks/useUploadQueue';
import { formatBytes } from '../lib/format';

const uploadPhaseLabel: Record<UploadPhase, string> = {
  queued: 'Queued',
  hashing: 'Hashing SHA-256…',
  uploading: 'Uploading…',
  completing: 'Verifying upload…',
  retrying: 'Retrying…',
  done: 'Uploaded',
  mismatch: 'Checksum mismatch',
  failed: 'Failed',
};

const downloadPhaseLabel: Record<DownloadPhase, string> = {
  queued: 'Queued',
  downloading: 'Downloading…',
  retrying: 'Retrying…',
  done: 'Downloaded',
  failed: 'Failed',
};

interface UploadTrayProps {
  tasks: UploadTask[];
  downloadTasks?: DownloadTask[];
  writable: boolean;
  online?: boolean;
  onRetry: (id: string, rehash: boolean) => void;
  onCancel: (id: string) => void;
  onDismiss: (id: string) => void;
  onClear: () => void;
  onRetryDownload?: (id: string) => void;
  onCancelDownload?: (id: string) => void;
  onDismissDownload?: (id: string) => void;
  onClearDownloads?: () => void;
}

export function UploadTray({
  tasks,
  downloadTasks = [],
  writable,
  online = true,
  onRetry,
  onCancel,
  onDismiss,
  onClear,
  onRetryDownload,
  onCancelDownload,
  onDismissDownload,
  onClearDownloads,
}: UploadTrayProps) {
  const [expanded, setExpanded] = useState(true);
  const totalCount = tasks.length + downloadTasks.length;
  if (!totalCount) return null;

  const hasUploads = tasks.length > 0;
  const hasDownloads = downloadTasks.length > 0;
  const hasCompleted =
    tasks.some((task) => task.phase === 'done') ||
    downloadTasks.some((task) => task.phase === 'done');
  const activeCount =
    tasks.filter((task) => task.phase !== 'done' && task.phase !== 'failed' && task.phase !== 'mismatch').length +
    downloadTasks.filter((task) => task.phase !== 'done' && task.phase !== 'failed').length;

  const titleLabel =
    hasUploads && hasDownloads
      ? 'Transfers'
      : hasDownloads
        ? 'Downloads'
        : 'Uploads';

  return (
    <section className="upload-tray" aria-label={hasDownloads ? 'Transfers Tray' : 'Upload Tray'}>
      <div className="upload-tray-header">
        <div className="upload-tray-title">
          {hasUploads && hasDownloads ? (
            <ArrowDownUp size={14} />
          ) : hasDownloads ? (
            <Download size={14} />
          ) : (
            <Upload size={14} />
          )}
          <span>
            {titleLabel} ({totalCount}{activeCount > 1 ? ` · ${activeCount} active` : ''})
          </span>
        </div>
        <div className="row-actions">
          {hasCompleted && (
            <button
              className="btn btn-ghost btn-sm"
              onClick={() => {
                onClear();
                onClearDownloads?.();
              }}
            >
              Clear completed
            </button>
          )}
          <button
            className="icon-btn"
            aria-label={expanded ? 'Collapse transfer tray' : 'Expand transfer tray'}
            aria-expanded={expanded}
            onClick={() => setExpanded(!expanded)}
          >
            {expanded ? <ChevronDown size={15} /> : <ChevronUp size={15} />}
          </button>
        </div>
      </div>
      {expanded && (
        <div className="upload-tray-list">
          {downloadTasks.map((task) => {
            const failed = task.phase === 'failed';
            const done = task.phase === 'done';
            const retrying = task.phase === 'retrying';
            const percent = Math.round(task.progress * 100);
            return (
              <div className="upload-item" key={task.id}>
                <div className="upload-item-top">
                  <span className="upload-item-name-wrap">
                    <Download size={12} className="upload-item-dir" aria-hidden="true" />
                    <span className="upload-item-name" title={task.item.path}>{task.item.name}</span>
                  </span>
                  <span className={`upload-badge ${failed ? 'danger' : retrying ? 'warn' : done ? 'ok' : ''}`} role="status">
                    {retrying ? task.errorMessage : downloadPhaseLabel[task.phase]}
                  </span>
                </div>
                <div className="upload-progress-track" role="progressbar" aria-label={`Download ${task.item.name}`} aria-valuenow={percent}>
                  <div className={`upload-progress-bar ${failed ? 'danger' : retrying ? 'warn' : done ? 'done' : ''}`} style={{ transform: `scaleX(${percent / 100})` }} />
                </div>
                <div className="upload-item-meta tabular">
                  <span>{formatBytes(task.downloadedBytes)} / {formatBytes(task.sizeBytes)}</span>
                  <span>{percent}%</span>
                </div>
                {failed && <div className="upload-item-meta">{task.errorMessage}</div>}
                <div className="upload-item-actions">
                  {failed && onRetryDownload && (
                    <button
                      className="btn btn-sm" disabled={!online}
                      aria-label={`Retry download of ${task.item.name}`}
                      onClick={() => onRetryDownload(task.id)}
                    >
                      <RotateCcw size={12} /> Retry
                    </button>
                  )}
                  {done || failed ? (
                    onDismissDownload && (
                      <button
                        className="btn btn-ghost btn-sm"
                        aria-label={`Dismiss download of ${task.item.name}`}
                        onClick={() => onDismissDownload(task.id)}
                      >
                        <X size={12} /> Dismiss
                      </button>
                    )
                  ) : (
                    onCancelDownload && (
                      <button
                        className="btn btn-ghost btn-sm"
                        aria-label={`Cancel download of ${task.item.name}`}
                        onClick={() => onCancelDownload(task.id)}
                      >
                        <X size={12} /> Cancel
                      </button>
                    )
                  )}
                </div>
              </div>
            );
          })}
          {tasks.map((task) => {
            const retryLabel = task.phase === 'mismatch' ? 'Re-hash & Retry' : task.conflict ? 'Replace' : 'Retry';
            const failed = task.phase === 'failed' || task.phase === 'mismatch';
            const done = task.phase === 'done';
            const retrying = task.phase === 'retrying';
            const percent = Math.round(task.progress * 100);
            return (
              <div className="upload-item" key={task.id}>
                <div className="upload-item-top">
                  <span className="upload-item-name-wrap">
                    <Upload size={12} className="upload-item-dir" aria-hidden="true" />
                    <span className="upload-item-name" title={task.targetPath}>{task.file.name}</span>
                  </span>
                  <span className={`upload-badge ${failed ? 'danger' : retrying ? 'warn' : done ? 'ok' : ''}`} role="status">
                    {retrying ? task.errorMessage : uploadPhaseLabel[task.phase]}
                  </span>
                </div>
                <div className="upload-progress-track" role="progressbar" aria-label={`Upload ${task.file.name}`} aria-valuenow={percent}>
                  <div className={`upload-progress-bar ${failed ? 'danger' : retrying ? 'warn' : done ? 'done' : ''}`} style={{ transform: `scaleX(${percent / 100})` }} />
                </div>
                <div className="upload-item-meta tabular">
                  <span>{formatBytes(task.uploadedBytes)} / {formatBytes(task.sizeBytes)}</span>
                  <span>{percent}%</span>
                </div>
                {failed && <div className="upload-item-meta">{task.errorMessage}</div>}
                <div className="upload-item-actions">
                  {failed && (
                    <button
                      className="btn btn-sm" disabled={!writable}
                      aria-label={`${retryLabel} upload of ${task.file.name}`}
                      onClick={() => onRetry(task.id, task.phase === 'mismatch')}
                    >
                      <RotateCcw size={12} />{retryLabel}
                    </button>
                  )}
                  {done || failed ? (
                    <button
                      className="btn btn-ghost btn-sm"
                      aria-label={`Dismiss upload of ${task.file.name}`}
                      onClick={() => onDismiss(task.id)}
                    >
                      <X size={12} /> Dismiss
                    </button>
                  ) : (
                    <button
                      className="btn btn-ghost btn-sm" disabled={task.phase === 'completing'}
                      aria-label={`Cancel upload of ${task.file.name}`}
                      onClick={() => onCancel(task.id)}
                    >
                      <X size={12} /> Cancel
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
}
