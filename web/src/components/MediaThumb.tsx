import { useEffect, useState } from 'react';
import { File, Film, FolderClosed, Image as ImageIcon, Music, Play } from 'lucide-react';
import { fetchThumbnailBlob, getThumbnailUrl, hasStoredToken } from '../lib/api';
import { getPreviewKind, isThumbnailable, isVideoFile } from '../lib/format';
import type { FileItem } from '../types/api';

interface MediaThumbProps {
  item: FileItem;
  size: 'sm' | 'lg';
  online: boolean;
}

/**
 * Lazy-loaded media thumbnail for file rows (`sm`, 32x32) and gallery cards (`lg`, 256px).
 * Uses direct `<img>` URLs in Tailscale identity mode for native browser HTTP caching,
 * and falls back to authenticated blob fetches when Bearer token mode is active.
 */
export function MediaThumb({ item, size, online }: MediaThumbProps) {
  const folder = item.type === 'folder';
  const onlineOnly = (item.sync_mode ?? 'offline') === 'online_only';
  const thumbnailable = !folder && online && item.size_bytes > 0 && isThumbnailable(item.name, item.mime);
  const video = !folder && isVideoFile(item.name, item.mime);
  const pixelSize = size === 'sm' ? 128 : 256;
  const thumbVersion = item.sha256 || String(item.version);
  const usesToken = hasStoredToken();

  const [blobUrl, setBlobUrl] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    setFailed(false);
    if (!thumbnailable || !usesToken) {
      setBlobUrl(null);
      return;
    }
    const controller = new AbortController();
    let created: string | undefined;
    void (async () => {
      try {
        const blob = await fetchThumbnailBlob(item.path, pixelSize, controller.signal, thumbVersion);
        if (controller.signal.aborted) return;
        created = URL.createObjectURL(blob);
        setBlobUrl(created);
      } catch {
        if (!controller.signal.aborted) setFailed(true);
      }
    })();
    return () => {
      controller.abort();
      if (created) URL.revokeObjectURL(created);
    };
  }, [item.path, thumbVersion, pixelSize, thumbnailable, usesToken]);

  const imgSrc = !thumbnailable || failed ? null : (usesToken ? blobUrl : getThumbnailUrl(item.path, pixelSize, null, thumbVersion));

  if (imgSrc) {
    return (
      <span className={`media-thumb media-thumb-${size}${onlineOnly ? ' online-only' : ''}`}>
        <img
          src={imgSrc}
          alt=""
          loading="lazy"
          decoding="async"
          onError={() => setFailed(true)}
        />
        {video && (
          <span className="media-thumb-play" aria-hidden="true">
            <Play size={size === 'sm' ? 10 : 18} fill="currentColor" />
          </span>
        )}
      </span>
    );
  }

  if (folder) {
    return (
      <FolderClosed
        size={size === 'sm' ? 16 : 36}
        className={`file-icon folder${onlineOnly ? ' online-only' : ''}`}
        aria-hidden="true"
      />
    );
  }

  const kind = getPreviewKind(item.name, item.mime);
  const iconSize = size === 'sm' ? 16 : 28;
  const cls = `file-icon${onlineOnly ? ' online-only' : ''}`;
  if (kind === 'image') return <ImageIcon size={iconSize} className={cls} aria-hidden="true" />;
  if (kind === 'video') return <Film size={iconSize} className={cls} aria-hidden="true" />;
  if (kind === 'audio') return <Music size={iconSize} className={cls} aria-hidden="true" />;
  return <File size={iconSize} className={cls} aria-hidden="true" />;
}
