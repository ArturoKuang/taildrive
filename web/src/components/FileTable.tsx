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
  visibleCheckedCount: number;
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
  trigger: HTMLElement | null;
}

export function FileTable({
  items, selectedPath, checkedPaths, visibleCheckedCount, busySyncPath, sort, viewMode, loading, error, cached, filtering, writable, online,
  onSort, onSelect, onToggleCheck, onToggleCheckAll, onInspect, onOpen, onView, onShare, onToggleSyncMode, onDownload, onDelete, onUpload, onRefresh,
}: FileTableProps) {
  const SortIcon = sort.direction === 'asc' ? ArrowUp : ArrowDown;
  const [menu, setMenu] = useState<MenuAnchor | null>(null);
  const menuRef = useRef<HTMLDivElement>(null);
  const allItemsChecked = items.length > 0 && visibleCheckedCount === items.length;
  const someItemsChecked = !allItemsChecked && visibleCheckedCount > 0;

  useEffect(() => {
    if (!menu) return;
    const actions = () => Array.from(
      menuRef.current?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]:enabled') ?? [],
    );
    actions()[0]?.focus({ preventScroll: true });
    const dismissOutside = (event: Event) => {
      const target = event.target as HTMLElement | null;
      if (menuRef.current?.contains(target)) return;
      if (target?.closest('[data-menu-trigger]')) return;
      setMenu(null);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' || event.key === 'Tab') {
        if (event.key === 'Escape') {
          event.preventDefault();
          event.stopPropagation();
        }
        // Let Tab continue from the row, not the end of the table.
        menu.trigger?.focus({ preventScroll: true });
        setMenu(null);
        return;
      }
      if (!menuRef.current?.contains(document.activeElement)) return;
      if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return;
      event.preventDefault();
      event.stopPropagation();
      const buttons = actions();
      const index = buttons.findIndex((button) => button === document.activeElement);
      const step = event.key === 'ArrowDown' ? 1 : -1;
      const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1
        : (index + step + buttons.length) % buttons.length;
      buttons[next]?.focus({ preventScroll: true });
    };
    const onScroll = () => setMenu(null);
    window.addEventListener('mousedown', dismissOutside);
    window.addEventListener('focusin', dismissOutside);
    window.addEventListener('keydown', onKeyDown, true);
    window.addEventListener('scroll', onScroll, true);
    return () => {
      window.removeEventListener('mousedown', dismissOutside);
      window.removeEventListener('focusin', dismissOutside);
      window.removeEventListener('keydown', onKeyDown, true);
      window.removeEventListener('scroll', onScroll, true);
    };
  }, [menu]);

  function openMenuAt(item: FileItem, x: number, y: number, trigger: HTMLElement | null) {
    const menuWidth = 232;
    const menuHeight = item.type === 'folder' ? 244 : 284;
    const clampedX = Math.max(8, Math.min(x, window.innerWidth - menuWidth - 8));
    const clampedY = Math.max(8, Math.min(y, window.innerHeight - menuHeight - 8));
    setMenu({ item, x: clampedX, y: clampedY, trigger });
  }

  function openMenuFromButton(item: FileItem, target: HTMLElement) {
    flushSync(() => {
      if (menu?.item.path === item.path) {
        setMenu(null);
        return;
      }
      const rect = target.getBoundingClientRect();
      openMenuAt(item, rect.right - 232, rect.bottom + 4, target);
    });
  }

  function activateItem(item: FileItem) {
    setMenu(null);
    if (item.type === 'folder') onOpen(item);
    else onView(item);
  }

  const results = (
    <div className="folder-results">
      {error && cached && (
        <div className="status-banner refresh-error">
          <div role="alert">
            <strong>Folder refresh failed.</strong> Files may be out of date. Try again shortly.
            <div>{error}</div>
          </div>
          {online && <button className="btn btn-sm" onClick={onRefresh}>Retry</button>}
        </div>
      )}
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
              const checked = checkedPaths.has(item.path);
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
                    openMenuAt(item, event.clientX, event.clientY, event.currentTarget.querySelector('[data-menu-trigger]'));
                  }}
                >
                  <div className="media-card-media">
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
                    </button>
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
                    {onlineOnly && (
                      <span className="media-card-cloud-dot" title="Online-only on Macs" aria-label="Online-only on Macs">
                        <Cloud size={12} aria-hidden="true" />
                      </span>
                    )}
                  </div>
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
                  {items.length > 0 && (
                    <label className="file-check-target">
                      <input
                        type="checkbox"
                        className="file-check"
                        checked={allItemsChecked}
                        ref={(el) => {
                          if (el) el.indeterminate = someItemsChecked;
                        }}
                        aria-label={filtering ? 'Select all matching items' : 'Select all items in this folder'}
                        title={filtering ? 'Select all matching items' : 'Select all items in this folder'}
                        onChange={onToggleCheckAll}
                      />
                    </label>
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
                const checked = checkedPaths.has(item.path);
                const suffix = folder ? undefined : item.name.match(/\.[a-z0-9]{1,8}$/i)?.[0];
                const onlineOnly = (item.sync_mode ?? 'offline') === 'online_only';
                return (
                  <tr
                    className={`file-row${selected || checked ? ' selected' : ''}${menu?.item.path === item.path ? ' menu-open' : ''}`}
                    key={item.id}
                    onClick={() => activateItem(item)}
                    onContextMenu={(event) => {
                      event.preventDefault();
                      openMenuAt(item, event.clientX, event.clientY, event.currentTarget.querySelector('[data-menu-trigger]'));
                    }}
                  >
                    <td className="col-check-cell" onClick={(event) => event.stopPropagation()}>
                      <label className="file-check-target">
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
                        <span className="file-name-text" title={item.name}>
                          <span>{suffix ? item.name.slice(0, -suffix.length) : item.name}</span>
                          {suffix}
                        </span>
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
        {error && !cached && (
          <div className="empty-state">
            <h3>Unable to load this folder</h3>
            <p role="alert">{error}</p>
            {online && (
              <>
                <p>Wait a moment, then try again.</p>
                <button className="btn btn-primary" onClick={onRefresh}>Retry</button>
              </>
            )}
          </div>
        )}
        {!loading && (!error || cached) && items.length === 0 && (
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
    </div>
  );

  return (
    <>
      {results}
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
              tabIndex={-1}
              onClick={() => activateItem(target)}
            >
              {folder ? <FolderOpen size={14} /> : <Eye size={14} />}
              <span>{folder ? 'Open folder' : 'Preview'}</span>
            </button>
            <button
              type="button"
              className="row-menu-item"
              role="menuitem"
              tabIndex={-1}
              disabled={!online}
              onClick={() => {
                setMenu(null);
                onDownload(target);
              }}
            >
              <Download size={14} />
              <span>{folder ? 'Download folder' : 'Download'}</span>
            </button>
            {!folder && (
              <button
                type="button"
                className="row-menu-item"
                role="menuitem"
                tabIndex={-1}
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
              tabIndex={-1}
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
              tabIndex={-1}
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
              tabIndex={-1}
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

      {items.length > 0 && (
        <div className="table-footer">
          {!online && <span>Offline cache</span>}
          <span>
            <span className="mouse-hint">Click to open · ↑ ↓ Navigate</span>
            <span className="touch-hint">Tap to open</span>
            <span className="keyboard-hint">Enter to open · ↑ ↓ Navigate</span>
          </span>
        </div>
      )}
    </>
  );
}
