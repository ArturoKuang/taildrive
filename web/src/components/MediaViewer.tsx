import { useEffect, useMemo, useRef, useState } from 'react';
import {
  ChevronLeft,
  ChevronRight,
  Cloud,
  Copy,
  Download,
  File,
  HardDrive,
  Info,
  Link2,
  LoaderCircle,
  Music,
  Trash2,
  WrapText,
  X,
  ZoomIn,
  ZoomOut,
} from 'lucide-react';
import {
  createMediaTicket,
  fetchFileContent,
  getContentUrl,
  getThumbnailUrl,
  hasStoredToken,
} from '../lib/api';
import {
  formatAbsoluteTime,
  formatBytes,
  formatExactBytes,
  getPreviewKind,
  needsServerImagePreview,
} from '../lib/format';
import type { FileItem, SyncMode } from '../types/api';
import { MediaThumb } from './MediaThumb';

const TEXT_VIEWER_BYTES = 256 * 1024;
const DIRECT_ORIGINAL_IMAGE_LIMIT = 4 * 1024 * 1024;
const ZOOM_STEPS = [1, 1.5, 2, 3];

type ViewerContent =
  | { kind: 'loading' }
  | { kind: 'message'; text: string }
  | { kind: 'image'; previewUrl: string; fullUrl: string; serverOnly: boolean }
  | { kind: 'video'; url: string; posterUrl: string | null }
  | { kind: 'audio'; url: string }
  | { kind: 'pdf'; url: string }
  | { kind: 'text'; text: string; truncated: boolean };

interface MediaViewerProps {
  item: FileItem;
  siblings: FileItem[];
  online: boolean;
  writable: boolean;
  syncBusy: boolean;
  dialogOpen?: boolean;
  onSelect: (item: FileItem) => void;
  onClose: () => void;
  onDownload: (item: FileItem) => void;
  onShare: (item: FileItem) => void;
  onDelete: (item: FileItem) => void;
  onSetSyncMode: (item: FileItem, mode: SyncMode) => void;
  onCopy: (value: string, label: string) => void;
  onApiError: (error: unknown) => void;
}

export function MediaViewer({
  item,
  siblings,
  online,
  writable,
  syncBusy,
  dialogOpen = false,
  onSelect,
  onClose,
  onDownload,
  onShare,
  onDelete,
  onSetSyncMode,
  onCopy,
  onApiError,
}: MediaViewerProps) {
  const fileSiblings = useMemo(() => siblings.filter((entry) => entry.type === 'file'), [siblings]);
  const currentIndex = fileSiblings.findIndex((entry) => entry.path === item.path);
  const canPrev = currentIndex > 0;
  const canNext = currentIndex >= 0 && currentIndex + 1 < fileSiblings.length;

  const [content, setContent] = useState<ViewerContent>({ kind: 'loading' });
  const [zoomScale, setZoomScale] = useState<number | null>(null);
  const [showInfo, setShowInfo] = useState(false);
  const [wrapText, setWrapText] = useState(true);
  const [imgFallback, setImgFallback] = useState(false);
  const videoRef = useRef<HTMLVideoElement>(null);
  const audioRef = useRef<HTMLAudioElement>(null);
  const filmstripActiveRef = useRef<HTMLButtonElement>(null);
  const touchStartX = useRef<number | null>(null);

  const {
    path: itemPath,
    name: itemName,
    mime: itemMime,
    size_bytes: itemSize,
    sha256: itemSha256,
    version: itemVersion,
  } = item;

  useEffect(() => {
    setZoomScale(null);
    setImgFallback(false);
    const kind = getPreviewKind(itemName, itemMime);
    if (!online) {
      setContent({ kind: 'message', text: 'Reconnect to TailDrive to view this file.' });
      return;
    }
    if (itemSize === 0) {
      setContent({ kind: 'message', text: 'This file is empty.' });
      return;
    }
    if (kind === 'none') {
      setContent({ kind: 'message', text: 'Preview is not available for this file type. Download it to open locally.' });
      return;
    }

    const controller = new AbortController();
    setContent({ kind: 'loading' });

    void (async () => {
      try {
        if (kind === 'text') {
          const truncated = itemSize > TEXT_VIEWER_BYTES;
          const { blob } = await fetchFileContent(itemPath, {
            signal: controller.signal,
            range: truncated ? `bytes=0-${TEXT_VIEWER_BYTES - 1}` : undefined,
          });
          if (controller.signal.aborted) return;
          const text = await blob.slice(0, TEXT_VIEWER_BYTES).text();
          if (!controller.signal.aborted) setContent({ kind: 'text', text, truncated });
          return;
        }

        const usesToken = hasStoredToken();
        let contentUrl: string;
        let previewUrl: string;
        let posterUrl: string | null = null;

        const thumbVersion = itemSha256 || String(itemVersion);
        if (usesToken) {
          const ticket = await createMediaTicket(itemPath, 900, controller.signal);
          if (controller.signal.aborted) return;
          contentUrl = ticket.content_url;
          previewUrl = ticket.preview_url;
          posterUrl = getThumbnailUrl(itemPath, 512, ticket.ticket, thumbVersion);
        } else {
          contentUrl = getContentUrl(itemPath, { version: itemSha256, disposition: 'inline' });
          previewUrl = getThumbnailUrl(itemPath, 1600, null, thumbVersion);
          posterUrl = getThumbnailUrl(itemPath, 512, null, thumbVersion);
        }

        if (kind === 'image') {
          const serverOnly = needsServerImagePreview(itemName, itemMime);
          const preferPreview = serverOnly || itemSize > DIRECT_ORIGINAL_IMAGE_LIMIT;
          setContent({
            kind: 'image',
            previewUrl: preferPreview ? previewUrl : contentUrl,
            fullUrl: serverOnly ? previewUrl : contentUrl,
            serverOnly,
          });
        } else if (kind === 'video') {
          setContent({ kind: 'video', url: contentUrl, posterUrl });
        } else if (kind === 'audio') {
          setContent({ kind: 'audio', url: contentUrl });
        } else if (kind === 'pdf') {
          setContent({ kind: 'pdf', url: contentUrl });
        }
      } catch (error) {
        if (controller.signal.aborted) return;
        onApiError(error);
        setContent({ kind: 'message', text: error instanceof Error ? error.message : 'Unable to load file' });
      }
    })();

    return () => controller.abort();
  }, [itemPath, itemName, itemMime, itemSize, itemSha256, itemVersion, online, onApiError]);

  // Preload immediate adjacent image siblings (+/- 1) into browser cache for instant arrow navigation.
  useEffect(() => {
    if (!online || hasStoredToken() || currentIndex < 0) return;
    const neighbors = [fileSiblings[currentIndex + 1], fileSiblings[currentIndex - 1]];
    const preloads: HTMLImageElement[] = [];
    for (const neighbor of neighbors) {
      if (!neighbor || neighbor.size_bytes === 0 || neighbor.size_bytes > 24 * 1024 * 1024) continue;
      if (getPreviewKind(neighbor.name, neighbor.mime) !== 'image') continue;
      const img = new Image();
      img.decoding = 'async';
      const preferPreview =
        needsServerImagePreview(neighbor.name, neighbor.mime)
        || neighbor.size_bytes > DIRECT_ORIGINAL_IMAGE_LIMIT;
      img.src = preferPreview
        ? getThumbnailUrl(neighbor.path, 1600, null, neighbor.sha256 || String(neighbor.version))
        : getContentUrl(neighbor.path, { version: neighbor.sha256, disposition: 'inline' });
      preloads.push(img);
    }
    return () => {
      for (const img of preloads) img.src = '';
    };
  }, [currentIndex, fileSiblings, online]);

  useEffect(() => {
    filmstripActiveRef.current?.scrollIntoView({ behavior: 'smooth', inline: 'center', block: 'nearest' });
  }, [item.path]);

  function zoomIn() {
    setZoomScale((current) => {
      if (current === null) return 1;
      const next = ZOOM_STEPS.find((step) => step > current);
      return next ?? ZOOM_STEPS[ZOOM_STEPS.length - 1];
    });
  }

  function zoomOut() {
    setZoomScale((current) => {
      if (current === null) return null;
      const prev = [...ZOOM_STEPS].reverse().find((step) => step < current);
      return prev ?? null;
    });
  }

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (dialogOpen || event.isComposing || event.metaKey || event.ctrlKey || event.altKey) return;
      if (document.querySelector('dialog[open]')) return;
      if (event.target instanceof HTMLElement && event.target.closest('input, textarea, select')) return;
      if (event.key === 'Escape') {
        event.preventDefault();
        onClose();
      } else if (event.key === 'ArrowLeft' && canPrev) {
        event.preventDefault();
        onSelect(fileSiblings[currentIndex - 1]);
      } else if (event.key === 'ArrowRight' && canNext) {
        event.preventDefault();
        onSelect(fileSiblings[currentIndex + 1]);
      } else if (event.key.toLowerCase() === 'i') {
        event.preventDefault();
        setShowInfo((open) => !open);
      } else if (event.key.toLowerCase() === 'd' && online) {
        event.preventDefault();
        onDownload(item);
      } else if ((event.key === '+' || event.key === '=') && content.kind === 'image') {
        event.preventDefault();
        zoomIn();
      } else if (event.key === '-' && content.kind === 'image') {
        event.preventDefault();
        zoomOut();
      } else if (event.key === '0' && content.kind === 'image') {
        event.preventDefault();
        setZoomScale(null);
      } else if (event.key === ' ' && (content.kind === 'video' || content.kind === 'audio')) {
        if (event.target instanceof HTMLElement && event.target.closest('button, a, [role="button"]')) return;
        event.preventDefault();
        const media = content.kind === 'video' ? videoRef.current : audioRef.current;
        if (media) {
          if (media.paused) void media.play();
          else media.pause();
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [canNext, canPrev, content.kind, currentIndex, dialogOpen, fileSiblings, item, onClose, onDownload, onSelect, online]);

  const syncMode: SyncMode = item.sync_mode ?? 'offline';
  const onlineOnly = syncMode === 'online_only';
  const activeImageSrc = content.kind === 'image'
    ? (imgFallback ? content.fullUrl : (zoomScale !== null ? content.fullUrl : content.previewUrl))
    : null;

  return (
    <div
      className="viewer-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={`Viewing ${item.name}`}
    >
      <div className="viewer-shell">
        <header className="viewer-header">
          <div className="viewer-title-group">
            <button type="button" className="viewer-icon-btn" aria-label="Close viewer" onClick={onClose}>
              <X size={18} />
            </button>
            <div className="viewer-title-stack">
              <div className="viewer-title-row">
                <h2 className="viewer-title" title={item.name}>{item.name}</h2>
                {onlineOnly && (
                  <span className="viewer-cloud-dot" title="Online-only on Macs">
                    <Cloud size={13} aria-hidden="true" />
                  </span>
                )}
              </div>
              <span className="viewer-meta tabular">
                {formatBytes(item.size_bytes)}
                {currentIndex >= 0 && fileSiblings.length > 1 && ` · ${currentIndex + 1} of ${fileSiblings.length}`}
              </span>
            </div>
          </div>

          <div className="viewer-actions">
            {content.kind === 'image' && (
              <div className="viewer-zoom-group" role="group" aria-label="Image zoom">
                <button
                  type="button"
                  className="viewer-icon-btn"
                  aria-label="Zoom out"
                  disabled={zoomScale === null}
                  onClick={zoomOut}
                >
                  <ZoomOut size={15} />
                </button>
                <button
                  type="button"
                  className="viewer-pill-btn tabular"
                  onClick={() => setZoomScale((z) => (z === null ? 1 : null))}
                  aria-label={zoomScale === null ? 'Zoom to 100%' : 'Fit to screen'}
                >
                  {zoomScale === null ? 'Fit' : `${Math.round(zoomScale * 100)}%`}
                </button>
                <button
                  type="button"
                  className="viewer-icon-btn"
                  aria-label="Zoom in"
                  disabled={zoomScale !== null && zoomScale >= ZOOM_STEPS[ZOOM_STEPS.length - 1]}
                  onClick={zoomIn}
                >
                  <ZoomIn size={15} />
                </button>
              </div>
            )}
            {content.kind === 'text' && (
              <>
                <button
                  type="button"
                  className={`viewer-icon-btn${wrapText ? ' active' : ''}`}
                  aria-label="Toggle word wrap"
                  title="Toggle word wrap"
                  onClick={() => setWrapText((w) => !w)}
                >
                  <WrapText size={15} />
                </button>
                <button
                  type="button"
                  className="viewer-icon-btn"
                  aria-label="Copy text"
                  title="Copy text"
                  onClick={() => onCopy(content.text, 'File text copied')}
                >
                  <Copy size={15} />
                </button>
              </>
            )}
            <button
              type="button"
              className="viewer-action-btn"
              disabled={!online}
              onClick={() => onDownload(item)}
            >
              <Download size={14} />
              <span className="viewer-btn-label">Download</span>
            </button>
            <button
              type="button"
              className="viewer-action-btn primary"
              disabled={!writable}
              onClick={() => onShare(item)}
            >
              <Link2 size={14} />
              <span className="viewer-btn-label">Share</span>
            </button>
            <button
              type="button"
              className={`viewer-icon-btn${showInfo ? ' active' : ''}`}
              aria-label="Toggle file details"
              aria-pressed={showInfo}
              title="Details (I)"
              onClick={() => setShowInfo((open) => !open)}
            >
              <Info size={16} />
            </button>
            <button
              type="button"
              className="viewer-icon-btn danger"
              aria-label={`Delete ${item.name}`}
              title="Delete"
              disabled={!writable}
              onClick={() => onDelete(item)}
            >
              <Trash2 size={15} />
            </button>
          </div>
        </header>

        <div className="viewer-body">
          <div
            className="viewer-stage"
            onTouchStart={(event) => {
              if (zoomScale === null && event.touches.length === 1) {
                touchStartX.current = event.touches[0].clientX;
              }
            }}
            onTouchEnd={(event) => {
              if (touchStartX.current === null || zoomScale !== null) return;
              const delta = event.changedTouches[0].clientX - touchStartX.current;
              touchStartX.current = null;
              if (delta > 56 && canPrev) onSelect(fileSiblings[currentIndex - 1]);
              else if (delta < -56 && canNext) onSelect(fileSiblings[currentIndex + 1]);
            }}
          >
            {canPrev && (
              <button
                type="button"
                className="viewer-nav prev"
                aria-label="Previous file"
                onClick={() => onSelect(fileSiblings[currentIndex - 1])}
              >
                <ChevronLeft size={22} />
              </button>
            )}

            {content.kind === 'loading' && (
              <div className="viewer-placeholder">
                <LoaderCircle className="spin" size={26} />
                <span>Loading {item.name}…</span>
              </div>
            )}

            {content.kind === 'message' && (
              <div className="viewer-placeholder">
                <File size={34} />
                <p>{content.text}</p>
                <button type="button" className="btn btn-primary" disabled={!online} onClick={() => onDownload(item)}>
                  <Download size={14} /> Download {item.name}
                </button>
              </div>
            )}

            {content.kind === 'image' && activeImageSrc && (
              <div className={`viewer-image-scroll${zoomScale !== null ? ' zoomed' : ''}`}>
                <img
                  key={activeImageSrc}
                  src={activeImageSrc}
                  alt={item.name}
                  className={zoomScale !== null ? 'viewer-img zoomed' : 'viewer-img'}
                  style={zoomScale !== null ? { width: `${Math.round(zoomScale * 100)}%` } : undefined}
                  onClick={() => setZoomScale((z) => (z === null ? 1 : null))}
                  onError={() => {
                    if (!imgFallback && content.previewUrl !== content.fullUrl) {
                      setImgFallback(true);
                    } else {
                      setContent({ kind: 'message', text: 'Unable to display this image format in the browser.' });
                    }
                  }}
                />
              </div>
            )}

            {content.kind === 'video' && (
              <video
                ref={videoRef}
                key={content.url}
                className="viewer-video"
                src={content.url}
                poster={content.posterUrl ?? undefined}
                controls
                autoPlay
                playsInline
                preload="metadata"
                onError={() => setContent({ kind: 'message', text: 'Your browser cannot play this video codec. Download to open in QuickTime.' })}
              />
            )}

            {content.kind === 'audio' && (
              <div className="viewer-audio-card">
                <div className="viewer-audio-icon"><Music size={34} /></div>
                <div className="viewer-audio-name">{item.name}</div>
                <audio ref={audioRef} key={content.url} className="viewer-audio" src={content.url} controls autoPlay />
              </div>
            )}

            {content.kind === 'pdf' && (
              <iframe
                key={content.url}
                className="viewer-pdf"
                src={content.url}
                title={`PDF viewer for ${item.name}`}
              />
            )}

            {content.kind === 'text' && (
              <div className="viewer-text-wrap">
                <pre className={`viewer-text${wrapText ? ' wrap' : ''}`}>{content.text}</pre>
                {content.truncated && (
                  <div className="viewer-truncated-bar">
                    Showing first 256 KB — download for the complete file.
                  </div>
                )}
              </div>
            )}

            {canNext && (
              <button
                type="button"
                className="viewer-nav next"
                aria-label="Next file"
                onClick={() => onSelect(fileSiblings[currentIndex + 1])}
              >
                <ChevronRight size={22} />
              </button>
            )}
          </div>

          {showInfo && (
            <aside className="viewer-info-panel" aria-label="File details">
              <div className="viewer-info-head">
                <span>Details</span>
                <button type="button" className="viewer-icon-btn" aria-label="Close details" onClick={() => setShowInfo(false)}>
                  <X size={15} />
                </button>
              </div>
              <div className="viewer-info-body">
                <dl className="viewer-meta-list">
                  <div className="viewer-meta-row">
                    <dt>Path</dt>
                    <dd className="mono">{item.path}</dd>
                  </div>
                  <div className="viewer-meta-row">
                    <dt>Type</dt>
                    <dd>{item.mime ?? 'File'}</dd>
                  </div>
                  <div className="viewer-meta-row">
                    <dt>Size</dt>
                    <dd className="tabular">{formatExactBytes(item.size_bytes)}</dd>
                  </div>
                  <div className="viewer-meta-row">
                    <dt>Modified</dt>
                    <dd className="tabular">{formatAbsoluteTime(item.updated_at)}</dd>
                  </div>
                  <div className="viewer-meta-row">
                    <dt>Version</dt>
                    <dd className="tabular">{item.version}</dd>
                  </div>
                  {item.sha256 && (
                    <div className="viewer-meta-row">
                      <dt>
                        <span>SHA-256</span>
                        <button
                          type="button"
                          className="viewer-icon-btn"
                          aria-label="Copy SHA-256"
                          onClick={() => onCopy(item.sha256 ?? '', 'SHA-256 copied')}
                        >
                          <Copy size={13} />
                        </button>
                      </dt>
                      <dd className="mono viewer-sha">{item.sha256}</dd>
                    </div>
                  )}
                </dl>

                <section className="viewer-sync-card" aria-label="Mac sync mode">
                  <div className="viewer-sync-head">
                    <span>Sync on Macs</span>
                    <span className="viewer-sync-origin">
                      {item.sync_mode_inherited ? 'Inherited' : 'Custom'}
                    </span>
                  </div>
                  <div className="viewer-sync-toggle" role="radiogroup" aria-label={`Mac sync mode for ${item.name}`}>
                    <button
                      type="button"
                      role="radio"
                      aria-checked={!onlineOnly}
                      className={`viewer-sync-opt${!onlineOnly ? ' active' : ''}`}
                      disabled={!writable || syncBusy}
                      onClick={() => { if (onlineOnly) onSetSyncMode(item, 'offline'); }}
                    >
                      <HardDrive size={13} />
                      <span>Available offline</span>
                    </button>
                    <button
                      type="button"
                      role="radio"
                      aria-checked={onlineOnly}
                      className={`viewer-sync-opt${onlineOnly ? ' active' : ''}`}
                      disabled={!writable || syncBusy}
                      onClick={() => { if (!onlineOnly) onSetSyncMode(item, 'online_only'); }}
                    >
                      <Cloud size={13} />
                      <span>Online-only</span>
                    </button>
                  </div>
                  <p className="viewer-sync-help">
                    {onlineOnly
                      ? 'Stored in the cloud with a 0 B placeholder in Finder. Opening downloads it on demand.'
                      : 'Full local copy stays synced inside ~/TailDrive on your Macs.'}
                  </p>
                </section>
              </div>
            </aside>
          )}
        </div>

        {fileSiblings.length > 1 && (
          <nav className="viewer-filmstrip" aria-label="Files in this folder">
            {fileSiblings.map((sibling) => {
              const active = sibling.path === item.path;
              return (
                <button
                  key={sibling.id}
                  ref={active ? filmstripActiveRef : undefined}
                  type="button"
                  className={`viewer-strip-item${active ? ' active' : ''}`}
                  title={sibling.name}
                  aria-label={`View ${sibling.name}`}
                  aria-current={active ? 'true' : undefined}
                  onClick={() => onSelect(sibling)}
                >
                  <MediaThumb item={sibling} size="sm" online={online} />
                </button>
              );
            })}
          </nav>
        )}
      </div>
    </div>
  );
}
