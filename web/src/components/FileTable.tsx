import { useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import {
  ArrowDown,
  ArrowUp,
  Cloud,
  Download,
  Eye,
  FolderClosed,
  FolderOpen,
  HardDrive,
  Info,
  Link2,
  MoreHorizontal,
  Trash2,
  Upload,
} from 'lucide-react';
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
  checkedPaths: ReadonlySet<string>;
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
  onToggleCheck: (item: FileItem, shiftKey: boolean) => void;
  onToggleCheckAll: () => void;
  onInspect: (item: FileItem) => void;
  onOpen: (item: FileItem) => void;
  onView: (item: FileItem) => void;
  onShare: (item: FileItem) => void;
  onToggleSyncMode: (item: FileItem, nextMode: SyncMode) => void;
  onDownload: (item: FileItem) => void;
  onDelete: (item: FileItem) => void;
  onUpload: () => void;
  onRefresh: () => void;
}

interface MenuAnchor {
  item: FileItem;
  x: number;
  y: number;
}

export function FileTable({
  items, selectedPath, checkedPaths, busySyncPath, sort, viewMode, loading, error, cached, filtering, writable, online,
  onSort, onSelect, onToggleCheck, onToggleCheckAll, onInspect, onOpen, onView, onShare, onToggleSyncMode, onDownload, onDelete, onUpload, onRefresh,
}: FileTableProps) {
  const SortIcon = sort.direction === 'asc' ? ArrowUp : ArrowDown;
  const [menu, setMenu] = useState<MenuAnchor | null>(null);
  const menuRef = useRef<HTMLDivElement>(null);
  const fileItems = items.filter((entry) => entry.type === 'file');
  const allFilesChecked = fileItems.length > 0 && fileItems.every((entry) => checkedPaths.has(entry.path));
  const someFilesChecked = !allFilesChecked && fileItems.some((entry) => checkedPaths.has(entry.path));

  useEffect(() => {
    if (!menu) return;
    const onPointerDown = (event: MouseEvent) => {
      const target = event.target as HTMLElement | null;
      if (menuRef.current?.contains(target)) return;
      if (target?.closest('[data-menu-trigger]')) return;
      setMenu(null);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.stopPropagation();
        setMenu(null);
      }
    };
    const onScroll = () => setMenu(null);
    window.addEventListener('mousedown', onPointerDown);
    window.addEventListener('keydown', onKeyDown, true);
    window.addEventListener('scroll', onScroll, true);
    return () => {
      window.removeEventListener('mousedown', onPointerDown);
      window.removeEventListener('keydown', onKeyDown, true);
      window.removeEventListener('scroll', onScroll, true);
    };
  }, [menu]);

  function openMenuAt(item: FileItem, x: number, y: number) {
    const menuWidth = 232;
    const menuHeight = item.type === 'folder' ? 210 : 284;
    const clampedX = Math.max(8, Math.min(x, window.innerWidth - menuWidth - 8));
    const clampedY = Math.max(8, Math.min(y, window.innerHeight - menuHeight - 8));
    setMenu({ item, x: clampedX, y: clampedY });
  }

  function openMenuFromButton(item: FileItem, target: HTMLElement) {
    flushSync(() => {
      if (menu?.item.path === item.path) {
        setMenu(null);
        return;
      }
      const rect = target.getBoundingClientRect();
      openMenuAt(item, rect.right - 232, rect.bottom + 4);
    });
  }

  function activateItem(item: FileItem) {
    setMenu(null);
    if (item.type === 'folder') onOpen(item);
    else onView(item);
  }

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
              const checked = !folder && checkedPaths.has(item.path);
              const onlineOnly = (item.sync_mode ?? 'offline') === 'online_only';
              const sizeLabel = folder
                ? (item.folder_bytes !== undefined && item.folder_bytes > 0 ? formatBytes(item.folder_bytes) : 'Folder')
                : formatBytes(item.size_bytes);
              return (
                <div
                  key={item.id}
                  role="listitem"
                  className={`media-card${selected || checked ? ' selected' : ''}`}
                  onClick={() => activateItem(item)}
                  onContextMenu={(event) => {
                    event.preventDefault();
                    openMenuAt(item, event.clientX, event.clientY);
                  }}
                >
                  <button
                    type="button"
                    className="media-card-thumb"
                    data-file-row
                    aria-label={`${folder ? 'Open' : 'Preview'} ${item.name}`}
                    onFocus={() => onSelect(item)}
                    onClick={(event) => {
                      event.stopPropagation();
                      activateItem(item);
                    }}
                    onKeyDown={(event) => {
                      if (event.key === 'Enter' || event.key === ' ') {
                        event.preventDefault();
                        activateItem(item);
                      }
                    }}
                  >
                    <MediaThumb item={item} size="lg" online={online} />
                    {!folder && (
                      <label
                        className={`media-card-check${checked ? ' checked' : ''}`}
                        onClick={(event) => event.stopPropagation()}
                      >
                        <input
                          type="checkbox"
                          className="file-check"
                          checked={checked}
                          aria-label={`Select ${item.name}`}
                          onClick={(event) => {
                            event.stopPropagation();
                            onToggleCheck(item, event.shiftKey);
                          }}
                          onChange={() => {}}
                        />
                      </label>
                    )}
                    {onlineOnly && (
                      <span className="media-card-cloud-dot" title="Online-only on Macs" aria-label="Online-only on Macs">
                        <Cloud size={12} aria-hidden="true" />
                      </span>
                    )}
                  </button>
                  <div className="media-card-body">
                    <div className="media-card-name" title={item.name}>{item.name}</div>
                    <div className="media-card-foot">
                      <span className="media-card-meta tabular">{sizeLabel}</span>
                      <div className="media-card-actions" onClick={(e) => e.stopPropagation()}>
                        <button
                          type="button"
                          className="icon-btn"
                          data-menu-trigger={item.path}
                          aria-label={`More actions for ${item.name}`}
                          aria-haspopup="menu"
                          aria-expanded={menu?.item.path === item.path}
                          title="More actions"
                          onClick={(event) => openMenuFromButton(item, event.currentTarget)}
                        >
                          <MoreHorizontal size={15} />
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
                <th className="col-check" scope="col">
                  {fileItems.length > 0 && (
                    <input
                      type="checkbox"
                      className="file-check"
                      checked={allFilesChecked}
                      ref={(el) => {
                        if (el) el.indeterminate = someFilesChecked;
                      }}
                      aria-label="Select all files in this folder"
                      onChange={onToggleCheckAll}
                    />
                  )}
                </th>
                <th
                  className="col-name"
                  scope="col"
                  aria-sort={sort.field === 'name' ? (sort.direction === 'asc' ? 'ascending' : 'descending') : undefined}
                >
                  <button className={`sort-btn${sort.field === 'name' ? ' active' : ''}`} onClick={() => onSort('name')}>
                    Name{sort.field === 'name' && <SortIcon size={12} />}
                  </button>
                </th>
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
                <th className="col-actions" scope="col"><span className="sr-only">Actions</span></th>
              </tr>
            </thead>
            <tbody>
              {loading && !cached && Array.from({ length: 6 }, (_, row) => (
                <tr className="file-row" key={row} aria-hidden="true">
                  <td />
                  {['55%', '55%', '70%', '40%'].map((width, index) => (
                    <td key={index}><span className="shimmer-bar" style={{ width }} /></td>
                  ))}
                </tr>
              ))}
              {items.map((item) => {
                const folder = item.type === 'folder';
                const selected = item.path === selectedPath;
                const checked = !folder && checkedPaths.has(item.path);
                const onlineOnly = (item.sync_mode ?? 'offline') === 'online_only';
                return (
                  <tr
                    className={`file-row${selected || checked ? ' selected' : ''}${menu?.item.path === item.path ? ' menu-open' : ''}`}
                    key={item.id}
                    onClick={() => activateItem(item)}
                    onContextMenu={(event) => {
                      event.preventDefault();
                      openMenuAt(item, event.clientX, event.clientY);
                    }}
                  >
                    <td className="col-check-cell" onClick={(event) => event.stopPropagation()}>
                      {!folder && (
                        <input
                          type="checkbox"
                          className="file-check"
                          checked={checked}
                          aria-label={`Select ${item.name}`}
                          onClick={(event) => {
                            event.stopPropagation();
                            onToggleCheck(item, event.shiftKey);
                          }}
                          onChange={() => {}}
                        />
                      )}
                    </td>
                    <td>
                      <button
                        type="button"
                        className="file-name-cell file-name-button"
                        data-file-row
                        title={item.name}
                        aria-label={`${folder ? 'Open' : 'Preview'} ${item.name}`}
                        onFocus={() => onSelect(item)}
                        onClick={(event) => {
                          event.stopPropagation();
                          activateItem(item);
                        }}
                        onKeyDown={(event) => {
                          if (event.key === 'Enter' || event.key === ' ') {
                            event.preventDefault();
                            activateItem(item);
                          }
                        }}
                      >
                        <MediaThumb item={item} size="sm" online={online} />
                        <span className="file-name-text" title={item.name}>{item.name}</span>
                        {onlineOnly && (
                          <span className="sync-subtle-icon" title="Online-only on Macs" aria-label="Online-only on Macs">
                            <Cloud size={13} aria-hidden="true" />
                          </span>
                        )}
                      </button>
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
                    <td>
                      <div className="row-actions" onClick={(event) => event.stopPropagation()}>
                        {!folder && (
                          <button
                            type="button"
                            className="icon-btn desktop-only-action"
                            aria-label={`Copy share link for ${item.name}`}
                            title="Copy share link"
                            disabled={!writable}
                            onClick={() => onShare(item)}
                          >
                            <Link2 size={14} />
                          </button>
                        )}
                        <button
                          type="button"
                          className="icon-btn"
                          data-menu-trigger={item.path}
                          aria-label={`More actions for ${item.name}`}
                          aria-haspopup="menu"
                          aria-expanded={menu?.item.path === item.path}
                          title="More actions"
                          onClick={(event) => openMenuFromButton(item, event.currentTarget)}
                        >
                          <MoreHorizontal size={15} />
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

      {menu && (() => {
        const target = menu.item;
        const folder = target.type === 'folder';
        const onlineOnly = (target.sync_mode ?? 'offline') === 'online_only';
        const nextMode: SyncMode = onlineOnly ? 'offline' : 'online_only';
        const syncBusy = busySyncPath === target.path;
        return (
          <div
            ref={menuRef}
            className="row-menu"
            role="menu"
            aria-label={`Actions for ${target.name}`}
            style={{ left: menu.x, top: menu.y }}
          >
            <button
              type="button"
              className="row-menu-item"
              role="menuitem"
              onClick={() => activateItem(target)}
            >
              {folder ? <FolderOpen size={14} /> : <Eye size={14} />}
              <span>{folder ? 'Open folder' : 'Preview'}</span>
            </button>
            {!folder && (
              <button
                type="button"
                className="row-menu-item"
                role="menuitem"
                disabled={!online}
                onClick={() => {
                  setMenu(null);
                  onDownload(target);
                }}
              >
                <Download size={14} />
                <span>Download</span>
              </button>
            )}
            {!folder && (
              <button
                type="button"
                className="row-menu-item"
                role="menuitem"
                disabled={!writable}
                onClick={() => {
                  setMenu(null);
                  onShare(target);
                }}
              >
                <Link2 size={14} />
                <span>Copy share link</span>
              </button>
            )}
            <button
              type="button"
              className="row-menu-item"
              role="menuitem"
              onClick={() => {
                setMenu(null);
                onInspect(target);
              }}
            >
              <Info size={14} />
              <span>Details</span>
            </button>
            <div className="row-menu-divider" role="separator" />
            <button
              type="button"
              className="row-menu-item"
              role="menuitem"
              disabled={!writable || syncBusy}
              onClick={() => {
                setMenu(null);
                onToggleSyncMode(target, nextMode);
              }}
            >
              {onlineOnly ? <HardDrive size={14} /> : <Cloud size={14} />}
              <span>{onlineOnly ? 'Mac sync: Available offline' : 'Mac sync: Online-only'}</span>
            </button>
            <div className="row-menu-divider" role="separator" />
            <button
              type="button"
              className="row-menu-item danger"
              role="menuitem"
              disabled={!writable}
              onClick={() => {
                setMenu(null);
                onDelete(target);
              }}
            >
              <Trash2 size={14} />
              <span>Delete</span>
            </button>
          </div>
        );
      })()}

      <div className="table-footer tabular">
        <span>
          {loading && !cached
            ? 'Loading folder…'
            : `${items.length} ${items.length === 1 ? 'item' : 'items'}${!online ? ' (offline cache)' : ''}`}
        </span>
        <span>Click to open · ↑ ↓ Navigate</span>
      </div>
    </>
  );
}
