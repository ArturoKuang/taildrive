import { useEffect, useMemo, useState } from 'react';
import {
  ChevronLeft,
  ChevronRight,
  Cloud,
  Download,
  File,
  HardDrive,
  Link2,
  LoaderCircle,
  Maximize2,
  Minimize2,
  Music,
  X,
} from 'lucide-react';
import {
  createStreamTicket,
  fetchFileContent,
  getContentUrl,
  getThumbnailUrl,
  hasStoredToken,
} from '../lib/api';
import { formatBytes, getPreviewKind } from '../lib/format';
import type { FileItem } from '../types/api';

const TEXT_VIEWER_BYTES = 256 * 1024;
const BLOB_FALLBACK_LIMIT_BYTES = 64 * 1024 * 1024;

type ViewerContent =
  | { kind: 'loading' }
  | { kind: 'message'; text: string }
  | { kind: 'image'; url: string; posterUrl?: string }
  | { kind: 'video'; url: string; posterUrl?: string }
  | { kind: 'audio'; url: string }
  | { kind: 'pdf'; url: string }
  | { kind: 'text'; text: string; truncated: boolean };

interface MediaViewerProps {
  item: FileItem;
  siblings: FileItem[];
  online: boolean;
  writable: boolean;
  onSelect: (item: FileItem) => void;
  onClose: () => void;
  onDownload: (item: FileItem) => void;
  onShare: (item: FileItem) => void;
  onApiError: (error: unknown) => void;
}

export function MediaViewer({
  item,
  siblings,
  online,
  writable,
  onSelect,
  onClose,
  onDownload,
  onShare,
  onApiError,
}: MediaViewerProps) {
  const fileSiblings = useMemo(() => siblings.filter((entry) => entry.type === 'file'), [siblings]);
  const currentIndex = fileSiblings.findIndex((entry) => entry.path === item.path);
  const canPrev = currentIndex > 0;
  const canNext = currentIndex >= 0 && currentIndex + 1 < fileSiblings.length;

  const [content, setContent] = useState<ViewerContent>({ kind: 'loading' });
  const [zoomed, setZoomed] = useState(false);
  const [fullImageLoaded, setFullImageLoaded] = useState(false);

  useEffect(() => {
    setZoomed(false);
    setFullImageLoaded(false);
    const kind = getPreviewKind(item.name, item.mime);
    if (!online) {
      setContent({ kind: 'message', text: 'Reconnect to TailDrive to view online-only files.' });
      return;
    }
    if (item.size_bytes === 0) {
      setContent({ kind: 'message', text: 'This file is empty.' });
      return;
    }
    if (kind === 'none') {
      setContent({ kind: 'message', text: 'Inline preview is not available for this file type. Download it to open locally.' });
      return;
    }

    const usesToken = hasStoredToken();

    // Direct streaming via HTTP Range requests with content-addressed immutable caching (`?v=<sha256>`)
    // when using Tailscale same-origin identity — zero JS memory copy and instant scrubbing.
    if (!usesToken && (kind === 'video' || kind === 'audio' || kind === 'image' || kind === 'pdf')) {
      const directUrl = getContentUrl(item.path, { version: item.sha256, disposition: 'inline' });
      const posterUrl = kind === 'video' || kind === 'image' ? getThumbnailUrl(item.path, 512) : undefined;
      if (kind === 'video' || kind === 'image') {
        setContent({ kind, url: directUrl, posterUrl });
      } else {
        setContent({ kind, url: directUrl });
      }
      return;
    }

    const controller = new AbortController();
    let objectUrl: string | undefined;
    const truncated = kind === 'text' && item.size_bytes > TEXT_VIEWER_BYTES;
    setContent({ kind: 'loading' });

    void (async () => {
      try {
        // In Bearer-token mode, mint a short-lived path-scoped HMAC stream ticket so <video>,
        // <audio>, <img>, and <object> stream natively via HTTP Range with zero RAM copy and no size cap.
        if (usesToken && (kind === 'video' || kind === 'audio' || kind === 'image' || kind === 'pdf')) {
          try {
            const { ticket } = await createStreamTicket(item.path, controller.signal);
            if (controller.signal.aborted) return;
            const streamUrl = getContentUrl(item.path, {
              version: item.sha256,
              disposition: 'inline',
              ticket,
            });
            const posterUrl = kind === 'video' || kind === 'image'
              ? getThumbnailUrl(item.path, 512, ticket)
              : undefined;
            if (kind === 'video' || kind === 'image') {
              setContent({ kind, url: streamUrl, posterUrl });
            } else {
              setContent({ kind, url: streamUrl });
            }
            return;
          } catch (ticketErr) {
            if (controller.signal.aborted) return;
            if (item.size_bytes > BLOB_FALLBACK_LIMIT_BYTES) {
              throw ticketErr;
            }
          }
        }

        const { blob } = await fetchFileContent(item.path, {
          signal: controller.signal,
          range: truncated ? `bytes=0-${TEXT_VIEWER_BYTES - 1}` : undefined,
        });
        if (controller.signal.aborted) return;
        if (kind === 'text') {
          const text = await blob.slice(0, TEXT_VIEWER_BYTES).text();
          if (!controller.signal.aborted) setContent({ kind: 'text', text, truncated });
        } else {
          const typedBlob = kind === 'pdf'
            ? blob.slice(0, blob.size, 'application/pdf')
            : (item.mime ? blob.slice(0, blob.size, item.mime) : blob);
          objectUrl = URL.createObjectURL(typedBlob);
          setContent({ kind, url: objectUrl });
        }
      } catch (error) {
        if (controller.signal.aborted) return;
        onApiError(error);
        setContent({ kind: 'message', text: error instanceof Error ? error.message : 'Unable to load file' });
      }
    })();

    return () => {
      controller.abort();
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [item, online, onApiError]);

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
      img.src = getContentUrl(neighbor.path, { version: neighbor.sha256, disposition: 'inline' });
      preloads.push(img);
    }
    return () => {
      for (const img of preloads) img.src = '';
    };
  }, [currentIndex, fileSiblings, online]);

  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        onClose();
      } else if (event.key === 'ArrowLeft' && canPrev) {
        event.preventDefault();
        onSelect(fileSiblings[currentIndex - 1]);
      } else if (event.key === 'ArrowRight' && canNext) {
        event.preventDefault();
        onSelect(fileSiblings[currentIndex + 1]);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [canNext, canPrev, currentIndex, fileSiblings, onClose, onSelect]);

  const onlineOnly = (item.sync_mode ?? 'offline') === 'online_only';

  return (
    <div
      className="viewer-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={`Viewing ${item.name}`}
      onClick={onClose}
    >
      <div className="viewer-shell" onClick={(event) => event.stopPropagation()}>
        <header className="viewer-header">
          <div className="viewer-title-group">
            <h2 className="viewer-title" title={item.name}>{item.name}</h2>
            <span className={`sync-badge ${onlineOnly ? 'online-only' : 'offline'}`}>
              {onlineOnly ? <Cloud size={12} aria-hidden="true" /> : <HardDrive size={12} aria-hidden="true" />}
              <span>{onlineOnly ? 'Online-only' : 'Offline'}</span>
            </span>
            <span className="viewer-meta tabular">
              {formatBytes(item.size_bytes)}
              {currentIndex >= 0 && fileSiblings.length > 1 && ` · ${currentIndex + 1} / ${fileSiblings.length}`}
            </span>
          </div>
          <div className="viewer-actions">
            {content.kind === 'image' && (
              <button
                type="button"
                className="btn btn-sm"
                onClick={() => setZoomed((z) => !z)}
                aria-label={zoomed ? 'Fit image to screen' : 'Zoom image to actual size'}
              >
                {zoomed ? <Minimize2 size={14} /> : <Maximize2 size={14} />}
                <span>{zoomed ? 'Fit' : '100%'}</span>
              </button>
            )}
            <button type="button" className="btn btn-sm" disabled={!online} onClick={() => onDownload(item)}>
              <Download size={14} />
              <span>Download</span>
            </button>
            <button type="button" className="btn btn-sm" disabled={!writable} onClick={() => onShare(item)}>
              <Link2 size={14} />
              <span>Share</span>
            </button>
            <button type="button" className="icon-btn" aria-label="Close viewer" onClick={onClose}>
              <X size={16} />
            </button>
          </div>
        </header>

        <div className="viewer-stage">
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
              <LoaderCircle className="spin" size={24} />
              <span>Loading {item.name}…</span>
            </div>
          )}

          {content.kind === 'message' && (
            <div className="viewer-placeholder">
              <File size={32} />
              <p>{content.text}</p>
              <button type="button" className="btn btn-primary" disabled={!online} onClick={() => onDownload(item)}>
                <Download size={14} /> Download {item.name}
              </button>
            </div>
          )}

          {content.kind === 'image' && (
            <div className={`viewer-image-scroll${zoomed ? ' zoomed' : ''}`}>
              {!fullImageLoaded && content.posterUrl && (
                <img
                  src={content.posterUrl}
                  alt=""
                  aria-hidden="true"
                  className="viewer-img"
                  onError={(event) => {
                    event.currentTarget.style.display = 'none';
                  }}
                />
              )}
              <img
                src={content.url}
                alt={item.name}
                decoding="async"
                className={zoomed ? 'viewer-img zoomed' : 'viewer-img'}
                style={!fullImageLoaded && content.posterUrl ? { display: 'none' } : undefined}
                onLoad={() => setFullImageLoaded(true)}
                onClick={() => setZoomed((z) => !z)}
                onError={() => setContent({ kind: 'message', text: 'Unable to display this image format in the browser.' })}
              />
            </div>
          )}

          {content.kind === 'video' && (
            <video
              key={content.url}
              className="viewer-video"
              src={content.url}
              poster={content.posterUrl}
              preload="auto"
              controls
              autoPlay
              playsInline
              onError={() => setContent({ kind: 'message', text: 'Your browser cannot play this video codec. Download to open in QuickTime.' })}
            />
          )}

          {content.kind === 'audio' && (
            <div className="viewer-audio-card">
              <div className="viewer-audio-icon"><Music size={34} /></div>
              <div className="viewer-audio-name">{item.name}</div>
              <audio key={content.url} className="viewer-audio" src={content.url} preload="auto" controls autoPlay />
            </div>
          )}

          {content.kind === 'pdf' && (
            <object
              className="viewer-pdf"
              data={content.url}
              type="application/pdf"
              aria-label={`PDF viewer for ${item.name}`}
            >
              <div className="viewer-placeholder">
                <p>PDF preview unavailable in this browser.</p>
                <button type="button" className="btn btn-primary" onClick={() => onDownload(item)}>
                  <Download size={14} /> Download PDF
                </button>
              </div>
            </object>
          )}

          {content.kind === 'text' && (
            <div className="viewer-text-wrap">
              <pre className="viewer-text">{content.text}</pre>
              {content.truncated && (
                <div className="preview-truncated-bar">
                  Showing first 256 KB — click Download for the complete file.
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
      </div>
    </div>
  );
}
