import { useEffect, useMemo, useRef, useState, type DragEvent } from 'react';
import { Cloud, Download, LayoutGrid, List, Upload, X } from 'lucide-react';
import { useDownloadQueue } from '../hooks/useDownloadQueue';
import { useUploadQueue, type QuotaBlockInfo } from '../hooks/useUploadQueue';
import {
  createFolder, createShare, deleteFile, listAllFilesInFolder, listShares, revokeShare, setSyncMode,
} from '../lib/api';
import { copyTextToClipboard, formatBytes, formatGigabytes, joinDrivePath, parentFolderPath } from '../lib/format';
import type { UiFixtureSnapshot } from '../lib/uiFixture';
import type { ConnectionState, FileItem, HealthResponse, NavTab, QuotaInfo, ShareItem, SortField, SyncMode } from '../types/api';
import { FileTable, type Sort, type ViewMode } from './FileTable';
import { Inspector } from './Inspector';
import { MediaViewer } from './MediaViewer';
import { SharedLinks } from './SharedLinks';
import { Sidebar } from './Sidebar';
import { StatusBanner } from './StatusBanner';
import { StorageStatus } from './StorageStatus';
import { Topbar } from './Topbar';
import { UploadTray } from './UploadTray';
import { WorkspaceDialog, type DialogDetails } from './WorkspaceDialog';

const nameOrder = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });

function fixtureFolders(fixture?: UiFixtureSnapshot) {
  const folders = new Map<string, FileItem[]>();
  if (fixture && !fixture.loading && !fixture.error) folders.set('', fixture.items);
  return folders;
}

interface WorkspaceProps {
  health: HealthResponse;
  hasToken: boolean;
  connection: ConnectionState;
  probing: boolean;
  onReconnect: () => void;
  onApiError: (error: unknown) => void;
  onLogout: () => void;
  onQuota: (quota: QuotaInfo) => void;
  theme: 'light' | 'dark';
  onToggleTheme: () => void;
  fixture?: UiFixtureSnapshot;
}

export function Workspace({
  health, hasToken, connection, probing, onReconnect, onApiError, onLogout, onQuota,
  theme, onToggleTheme, fixture,
}: WorkspaceProps) {
  const [tab, setTab] = useState<NavTab>('drive');
  const [path, setPath] = useState('');
  const [search, setSearch] = useState('');
  const [viewMode, setViewMode] = useState<ViewMode>(() => {
    try {
      return localStorage.getItem('taildrive_view_mode') === 'grid' ? 'grid' : 'list';
    } catch {
      return 'list';
    }
  });
  const [viewerPath, setViewerPath] = useState<string | null>(null);
  const [sort, setSort] = useState<Sort>({ field: 'name', direction: 'asc' });
  const [selection, setSelection] = useState<string | null>(fixture?.selectedPath ?? null);
  const [checkedPaths, setCheckedPaths] = useState<Set<string>>(() => new Set());
  const lastCheckedPath = useRef<string | null>(null);
  const [inspectedPath, setInspectedPath] = useState<string | null>(fixture?.selectedPath ?? null);
  const [folders, setFolders] = useState(() => fixtureFolders(fixture));
  const [folderError, setFolderError] = useState<string | null>(fixture?.error ?? null);
  const [loadingFolder, setLoadingFolder] = useState(fixture ? fixture.loading : true);
  const [folderRefresh, setFolderRefresh] = useState(0);
  const [busySyncPath, setBusySyncPath] = useState<string | null>(null);
  const [shares, setShares] = useState<ShareItem[] | null>(null);
  const [sharesError, setSharesError] = useState<string | null>(null);
  const [loadingShares, setLoadingShares] = useState(false);
  const [sharesRefresh, setSharesRefresh] = useState(0);
  const [mobileOpen, setMobileOpen] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [dialog, setDialog] = useState<DialogDetails | null>(null);
  const [notice, setNotice] = useState<{ text: string; tone: 'ok' | 'danger' } | null>(null);
  const searchInput = useRef<HTMLInputElement>(null);
  const fileInput = useRef<HTMLInputElement>(null);
  const tablePane = useRef<HTMLElement>(null);
  const dragDepth = useRef(0);

  const online = connection === 'connected';
  const writable = online;
  const cachedItems = folders.get(path);
  const effectiveBytes = (item: FileItem) => (item.type === 'folder' ? (item.folder_bytes ?? 0) : item.size_bytes);

  const currentFolderItem = useMemo(() => {
    if (!path) return null;
    const parent = parentFolderPath(path);
    return folders.get(parent)?.find((entry) => entry.path === path) ?? null;
  }, [folders, path]);

  const sortedItems = useMemo(() => {
    return [...(cachedItems ?? [])].sort((a, b) => {
      if (sort.field === 'name' && a.type !== b.type) return a.type === 'folder' ? -1 : 1;
      const order = sort.field === 'size' ? effectiveBytes(a) - effectiveBytes(b)
        : sort.field === 'modified' ? Date.parse(a.updated_at) - Date.parse(b.updated_at)
        : nameOrder.compare(a.name, b.name);
      return (sort.direction === 'asc' ? order : -order) || nameOrder.compare(a.name, b.name);
    });
  }, [cachedItems, sort]);

  const items = useMemo(() => {
    const query = search.trim().toLocaleLowerCase();
    return query ? sortedItems.filter((item) => item.name.toLocaleLowerCase().includes(query)) : sortedItems;
  }, [sortedItems, search]);

  const selected = items.find((item) => item.path === selection) ?? null;
  const inspected = items.find((item) => item.path === inspectedPath) ?? null;
  const checkedItems = useMemo(
    () => sortedItems.filter((item) => checkedPaths.has(item.path)),
    [sortedItems, checkedPaths],
  );
  const visibleCheckedCount = useMemo(() => {
    if (items === sortedItems) return checkedItems.length;
    return items.reduce((count, item) => checkedPaths.has(item.path) ? count + 1 : count, 0);
  }, [items, sortedItems, checkedItems, checkedPaths]);

  const refreshFolder = () => setFolderRefresh((value) => value + 1);
  const refreshShares = () => setSharesRefresh((value) => value + 1);

  useEffect(() => {
    // Search can hide an anchor. Unchecking or removing it ends the range.
    const anchor = lastCheckedPath.current;
    if (anchor && !checkedItems.some((item) => item.path === anchor)) lastCheckedPath.current = null;
  }, [checkedItems]);

  useEffect(() => {
    if (!fixture) return;
    setTab('drive');
    setPath('');
    setSearch('');
    setFolders(fixtureFolders(fixture));
    setSelection(fixture.selectedPath);
    setInspectedPath(fixture.selectedPath);
    setFolderError(fixture.error);
    setLoadingFolder(fixture.loading);
  }, [fixture]);

  useEffect(() => {
    if (fixture) return;
    if (!online) {
      setLoadingFolder(false);
      return;
    }
    if (tab !== 'drive') return;
    const controller = new AbortController();
    setLoadingFolder(true);
    setFolderError(null);

    void listAllFilesInFolder(path, controller.signal).then((result) => {
      if (!controller.signal.aborted) setFolders((current) => new Map(current).set(path, result));
    }).catch((error: unknown) => {
      if (controller.signal.aborted) return;
      setFolderError(error instanceof Error ? error.message : 'Unable to load files');
      onApiError(error);
    }).finally(() => {
      if (!controller.signal.aborted) setLoadingFolder(false);
    });
    return () => controller.abort();
  }, [fixture, path, tab, online, folderRefresh, onApiError]);

  useEffect(() => {
    if (fixture || !online) return;
    const controller = new AbortController();
    setLoadingShares(true);
    setSharesError(null);
    void listShares(controller.signal).then(({ items: result }) => {
      if (!controller.signal.aborted) setShares(result);
    }).catch((error: unknown) => {
      if (controller.signal.aborted) return;
      setSharesError(error instanceof Error ? error.message : 'Unable to load links');
      onApiError(error);
    }).finally(() => {
      if (!controller.signal.aborted) setLoadingShares(false);
    });
    return () => controller.abort();
  }, [fixture, tab, online, sharesRefresh, onApiError]);

  useEffect(() => {
    if (!notice) return;
    const timer = window.setTimeout(() => setNotice(null), 5000);
    return () => window.clearTimeout(timer);
  }, [notice]);

  useEffect(() => {
    const preventBrowserDrop = (event: globalThis.DragEvent) => {
      if (event.dataTransfer?.types.includes('Files')) event.preventDefault();
    };
    window.addEventListener('dragover', preventBrowserDrop);
    window.addEventListener('drop', preventBrowserDrop);
    return () => {
      window.removeEventListener('dragover', preventBrowserDrop);
      window.removeEventListener('drop', preventBrowserDrop);
    };
  }, []);

  function reportError(error: unknown) {
    onApiError(error);
    setNotice({ text: error instanceof Error ? error.message : 'Request failed', tone: 'danger' });
  }

  async function copy(value: string, label: string) {
    try {
      await copyTextToClipboard(value);
      setNotice({ text: label, tone: 'ok' });
      return true;
    } catch {
      setNotice({ text: 'Unable to copy to the clipboard.', tone: 'danger' });
      return false;
    }
  }

  function upsertItem(item: FileItem) {
    const parent = parentFolderPath(item.path);
    setFolders((current) => {
      const before = current.get(parent);
      return before ? new Map(current).set(parent, [...before.filter(({ path: p }) => p !== item.path), item]) : current;
    });
    refreshFolder();
  }

  function showQuotaBlock(info: QuotaBlockInfo) {
    const diskFloor = info.code === 'ERR_DISK_FLOOR';
    const details: DialogDetails = {
      title: diskFloor ? 'Disk free-space limit reached' : 'Storage limit reached',
      content: () => (
        <>
          <div>{info.message}</div>
          <div><strong>{info.fileName}</strong> · {formatBytes(info.fileSize)}</div>
          <div className="tabular">{formatGigabytes(info.usedBytes)} / {formatGigabytes(info.limitBytes)} GB used · {formatBytes(info.remainingBytes)} available</div>
          {diskFloor && info.diskFreeBytes !== null && (
            <div className="tabular">{formatBytes(info.diskFreeBytes)} disk free · {formatBytes(info.diskFloorBytes)} floor</div>
          )}
          <button className="btn" type="button" onClick={() => {
            setSort({ field: 'size', direction: 'desc' });
            setTab('drive');
            setDialog(null);
          }}>Sort by Largest</button>
        </>
      ),
    };
    setDialog((current) => current ?? details);
  }

  const queue = useUploadQueue({
    quota: health.quota,
    onUploaded: (item, quota) => {
      onQuota(quota);
      upsertItem(item);
    },
    onQuotaBlocked: showQuotaBlock,
    onQueueConflict: (conflictPath) => setNotice({ text: `An upload for ${conflictPath} is already in the tray.`, tone: 'danger' }),
    onFileConflict: (name) => {
      setNotice({ text: `${name} was not uploaded. Another version is on TailDrive.`, tone: 'danger' });
      refreshFolder();
    },
    onChecksumMismatch: (name) => setNotice({ text: `Integrity mismatch for ${name}. The upload was discarded.`, tone: 'danger' }),
    onApiError,
  });
  const downloadQueue = useDownloadQueue({
    hasToken,
    onApiError,
    onDuplicate: (dupPath) => setNotice({ text: `A download for ${dupPath} is already in progress.`, tone: 'danger' }),
  });
  const transfersPending =
    queue.tasks.some(({ phase }) => phase !== 'done' && phase !== 'failed' && phase !== 'mismatch') ||
    downloadQueue.tasks.some(({ phase }) => phase !== 'done' && phase !== 'failed');

  function navigate(folder: string) {
    if (folder === path) return;
    setPath(folder);
    setSearch('');
    setSelection(null);
    setCheckedPaths(new Set());
    lastCheckedPath.current = null;
    setInspectedPath(null);
    setViewerPath(null);
    setFolderError(null);
    setLoadingFolder(online);
  }

  function toggleCheck(item: FileItem, shiftKey: boolean) {
    const anchor = lastCheckedPath.current;
    setCheckedPaths((current) => {
      const next = new Set(current);
      if (shiftKey && anchor) {
        const startIdx = items.findIndex((entry) => entry.path === anchor);
        const endIdx = items.findIndex((entry) => entry.path === item.path);
        if (startIdx !== -1 && endIdx !== -1) {
          const [lo, hi] = startIdx < endIdx ? [startIdx, endIdx] : [endIdx, startIdx];
          for (let i = lo; i <= hi; i++) next.add(items[i].path);
          return next;
        }
      }
      if (next.has(item.path)) next.delete(item.path);
      else next.add(item.path);
      return next;
    });
    lastCheckedPath.current = item.path;
  }

  function toggleCheckAll() {
    setCheckedPaths((current) => {
      const allChecked = items.every((entry) => current.has(entry.path));
      const next = new Set(current);
      for (const item of items) {
        if (allChecked) next.delete(item.path);
        else next.add(item.path);
      }
      return next;
    });
  }

  function changeViewMode(next: ViewMode) {
    setViewMode(next);
    try {
      localStorage.setItem('taildrive_view_mode', next);
    } catch {
      // Ignore storage errors
    }
  }

  function openItem(item: FileItem) {
    if (item.type === 'folder') {
      navigate(item.path);
    } else {
      setSelection(item.path);
      setViewerPath(item.path);
    }
  }

  function viewItem(item: FileItem) {
    if (item.type === 'folder') {
      navigate(item.path);
      return;
    }
    setSelection(item.path);
    setViewerPath(item.path);
  }

  function inspectItem(item: FileItem) {
    setSelection(item.path);
    setInspectedPath(item.path);
  }

  function openNewFolder() {
    if (!writable) return;
    setDialog({
      title: 'New Folder',
      submitLabel: 'Create Folder',
      content: (disabled) => (
        <label className="field">
          <span className="field-label">Folder name</span>
          <input className="text-input" name="name" placeholder="Untitled folder" disabled={disabled} required autoFocus />
        </label>
      ),
      submit: async (data) => {
        const name = String(data.get('name') ?? '').trim();
        if (!name || name === '.' || name === '..' || /[/\\]/.test(name)) {
          throw new Error('Enter a single folder name.');
        }
        const item = await createFolder(joinDrivePath(path, name));
        upsertItem(item);
        setNotice({ text: `Created ${item.name}`, tone: 'ok' });
      },
    });
  }

  function openDelete(item: FileItem) {
    if (!writable) return;
    const folder = item.type === 'folder';
    setDialog({
      title: folder ? 'Delete folder?' : 'Delete file?',
      submitLabel: 'Delete',
      danger: true,
      content: () => <div><strong>{item.name}</strong> {folder ? 'and all its contents will be permanently deleted.' : 'will be permanently deleted.'}</div>,
      submit: async () => {
        const { quota } = await deleteFile(item.path, folder);
        onQuota(quota);
        const parent = parentFolderPath(item.path);
        setFolders((current) => {
          const next = new Map(current);
          const siblings = next.get(parent);
          if (siblings) next.set(parent, siblings.filter((entry) => entry.path !== item.path));
          for (const key of next.keys()) {
            if (key === item.path || key.startsWith(`${item.path}/`)) next.delete(key);
          }
          return next;
        });
        setShares((current) => current?.filter((share) =>
          share.path !== item.path && !share.path.startsWith(`${item.path}/`)) ?? null);
        if (selection === item.path) setSelection(null);
        setCheckedPaths((current) => {
          if (!current.has(item.path)) return current;
          const next = new Set(current);
          next.delete(item.path);
          return next;
        });
        if (inspectedPath === item.path) setInspectedPath(null);
        if (viewerPath === item.path) setViewerPath(null);
        refreshFolder();
        setNotice({ text: `Deleted ${item.name}`, tone: 'ok' });
      },
    });
  }

  function openCreateLink(item?: FileItem) {
    if (!writable) return;
    setDialog({
      title: 'Create Share Link',
      submitLabel: 'Create Link',
      content: (disabled) => (
        <>
          <label className="field">
            <span className="field-label">File path</span>
            <input className="text-input mono" name="path" defaultValue={item?.path} placeholder="folder/file.pdf" readOnly={Boolean(item)} disabled={disabled} required autoFocus={!item} />
          </label>
          <label className="field">
            <span className="field-label">Link expires in</span>
            <select className="text-input" name="expiry" defaultValue="86400" disabled={disabled} autoFocus={Boolean(item)}>
              <option value="3600">1 hour</option>
              <option value="86400">1 day</option>
              <option value="604800">7 days</option>
              <option value="2592000">30 days</option>
            </select>
          </label>
        </>
      ),
      submit: async (data) => {
        const targetPath = String(data.get('path') ?? '');
        const share = await createShare({ path: targetPath, expires_in_seconds: Number(data.get('expiry')) });
        setShares((current) => [share, ...(current ?? [])]);
        refreshShares();
        return { url: new URL(share.url, window.location.origin).href };
      },
    });
  }

  function openRevoke(share: ShareItem) {
    if (!writable) return;
    setDialog({
      title: 'Revoke share link?',
      submitLabel: 'Revoke Link',
      danger: true,
      content: () => <div>Anyone with this link to <strong>{share.path}</strong> will lose access immediately.</div>,
      submit: async () => {
        await revokeShare(share.id);
        setShares((current) => current?.filter(({ id }) => id !== share.id) ?? null);
        refreshShares();
        setNotice({ text: 'Share link revoked', tone: 'ok' });
      },
    });
  }

  async function changeSyncMode(item: FileItem, nextMode: SyncMode) {
    if (!writable || busySyncPath) return;
    setBusySyncPath(item.path);
    try {
      if (fixture) {
        const updated: FileItem = {
          ...item,
          sync_mode: nextMode,
          sync_mode_inherited: false,
        };
        setFolders((current) => {
          const parent = parentFolderPath(item.path);
          const before = current.get(parent);
          return before
            ? new Map(current).set(parent, before.map((entry) => (entry.path === item.path ? updated : entry)))
            : current;
        });
        setNotice({
          text: nextMode === 'online_only'
            ? `${item.name} set to Online-only on Macs.`
            : `${item.name} set to Available offline on Macs.`,
          tone: 'ok',
        });
        return;
      }
      const { item: updated, affected_count } = await setSyncMode(item.path, nextMode);
      const parent = parentFolderPath(updated.path);
      const affectsCurrentFolder = path === updated.path || path.startsWith(`${updated.path}/`);
      setFolders((current) => {
        const next = new Map(current);
        const before = next.get(parent);
        if (before) {
          next.set(parent, before.map((entry) => (entry.path === updated.path ? updated : entry)));
        }
        for (const key of next.keys()) {
          if (key !== path && (key === updated.path || key.startsWith(`${updated.path}/`))) {
            next.delete(key);
          }
        }
        return next;
      });
      if (affectsCurrentFolder) refreshFolder();
      const countText = item.type === 'folder' && affected_count > 1 ? ` (${affected_count.toLocaleString()} items)` : '';
      setNotice({
        text: nextMode === 'online_only'
          ? `${item.name} set to Online-only on Macs${countText}.`
          : `${item.name} set to Available offline on Macs${countText}.`,
        tone: 'ok',
      });
    } catch (error) {
      reportError(error);
    } finally {
      setBusySyncPath(null);
    }
  }

  async function expandItemsToFiles(targets: FileItem[]): Promise<FileItem[]> {
    const collected: FileItem[] = [];
    const seen = new Set<string>();
    const folderQueue: string[] = [];
    for (const target of targets) {
      if (target.type === 'folder') {
        folderQueue.push(target.path);
      } else if (!seen.has(target.path)) {
        seen.add(target.path);
        collected.push(target);
      }
    }
    while (folderQueue.length > 0) {
      const dir = folderQueue.shift()!;
      const children = await listAllFilesInFolder(dir);
      for (const child of children) {
        if (child.type === 'folder') {
          folderQueue.push(child.path);
        } else if (!seen.has(child.path)) {
          seen.add(child.path);
          collected.push(child);
        }
      }
    }
    return collected;
  }

  function download(item: FileItem) {
    if (!online) return;
    if (item.type === 'file') {
      downloadQueue.enqueueItems([item]);
      return;
    }
    void expandItemsToFiles([item])
      .then((files) => {
        if (files.length === 0) {
          setNotice({ text: `${item.name} contains no files to download.`, tone: 'ok' });
          return;
        }
        downloadQueue.enqueueItems(files);
      })
      .catch(reportError);
  }

  function downloadSelected() {
    if (!online || checkedItems.length === 0) return;
    const targets = checkedItems;
    setCheckedPaths(new Set());
    if (targets.every((entry) => entry.type === 'file')) {
      downloadQueue.enqueueItems(targets);
      return;
    }
    void expandItemsToFiles(targets)
      .then((files) => {
        if (files.length === 0) {
          setNotice({ text: 'No files found in the selected folders.', tone: 'ok' });
          return;
        }
        downloadQueue.enqueueItems(files);
      })
      .catch(reportError);
  }

  function startUpload(files: FileList) {
    if (!writable || !files.length) return;
    // Only the rows on screen. A file hidden by the search was not shown to the user.
    queue.enqueueFiles(files, path, items);
  }

  function changeSort(field: SortField) {
    setSort((current) => ({
      field,
      direction: current.field === field
        ? (current.direction === 'asc' ? 'desc' : 'asc')
        : (field === 'name' ? 'asc' : 'desc'),
    }));
  }

  function enterDrag(event: DragEvent) {
    if (!writable || !event.dataTransfer.types.includes('Files')) return;
    event.preventDefault();
    dragDepth.current++;
    setDragging(true);
  }

  function leaveDrag(event: DragEvent) {
    if (!event.dataTransfer.types.includes('Files')) return;
    dragDepth.current = Math.max(0, dragDepth.current - 1);
    if (!dragDepth.current) setDragging(false);
  }

  function drop(event: DragEvent) {
    event.preventDefault();
    dragDepth.current = 0;
    setDragging(false);
    startUpload(event.dataTransfer.files);
  }

  useEffect(() => {
    function keydown(event: KeyboardEvent) {
      if (dialog || viewerPath || event.isComposing) return;
      if (event.key === 'Escape') {
        setMobileOpen(false);
        if (document.activeElement === searchInput.current) {
          setSearch('');
          searchInput.current?.blur();
        } else {
          setInspectedPath(null);
          setSelection(null);
        }
        return;
      }
      const key = event.key.toLowerCase();
      if ((event.metaKey || event.ctrlKey) && key === 'k') {
        event.preventDefault();
        if (tab === 'drive') searchInput.current?.focus();
        else {
          setTab('drive');
          requestAnimationFrame(() => searchInput.current?.focus());
        }
        return;
      }
      if (tab !== 'drive') return;
      if ((event.metaKey || event.ctrlKey) && event.shiftKey && key === 'n' && writable) {
        event.preventDefault();
        openNewFolder();
        return;
      }
      if (event.target instanceof HTMLElement && event.target.closest('input, select, textarea, [contenteditable], a, button:not([data-file-row])')) return;
      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        if (!items.length) return;
        event.preventDefault();
        const index = items.findIndex((item) => item.path === selection);
        const next = index === -1 ? (event.key === 'ArrowDown' ? 0 : items.length - 1)
          : Math.max(0, Math.min(items.length - 1, index + (event.key === 'ArrowDown' ? 1 : -1)));
        setSelection(items[next].path);
        tablePane.current?.querySelectorAll<HTMLButtonElement>('[data-file-row]')[next]?.focus();
      } else if (!event.defaultPrevented && event.key === 'Enter' && selected) {
        event.preventDefault();
        openItem(selected);
      }
    }
    window.addEventListener('keydown', keydown);
    return () => window.removeEventListener('keydown', keydown);
  });

  function folderSummary() {
    const hidden = checkedItems.length - visibleCheckedCount;
    if (hidden) return `${checkedItems.length} selected (${hidden} hidden)`;
    if (checkedItems.length) return `${checkedItems.length} of ${items.length} selected`;
    if (online && loadingFolder && !cachedItems) return 'Loading…';
    if (!cachedItems) return null;
    if (search.trim()) return <>{items.length} of {cachedItems.length}<span className="sr-only"> matching the filter</span></>;
    return `${items.length} ${items.length === 1 ? 'item' : 'items'}`;
  }

  return (
    <div className="app-shell">
      <Sidebar
        health={health}
        connection={connection}
        activeTab={tab}
        shareCount={shares?.length ?? null}
        theme={theme}
        hasBearerToken={hasToken}
        logoutDisabled={transfersPending}
        mobileOpen={mobileOpen}
        onCloseMobile={() => setMobileOpen(false)}
        onSelectTab={setTab}
        onToggleTheme={onToggleTheme}
        onLogout={() => {
          queue.discardAll();
          onLogout();
        }}
      />
      <div className="workspace-column">
        <Topbar
          activeTab={tab}
          currentPath={path}
          searchQuery={search}
          searchInputRef={searchInput}
          disabledMutations={!writable}
          onOpenMobileMenu={() => setMobileOpen(true)}
          onNavigateFolder={navigate}
          onSearchChange={setSearch}
          onOpenNewFolder={openNewFolder}
          onTriggerUpload={() => fileInput.current?.click()}
        />
        <StatusBanner connection={connection} nodeName={health.node} retrying={probing} onRetry={onReconnect} />
        <div className={`workspace-body${inspected ? ' inspector-open' : ''}`}>
          {tab === 'drive' && (
            <>
              <main
                className="content-pane"
                ref={tablePane}
                onDragEnter={enterDrag}
                onDragLeave={leaveDrag}
                onDragOver={(event) => {
                  if (event.dataTransfer.types.includes('Files')) {
                    event.preventDefault();
                    event.dataTransfer.dropEffect = writable ? 'copy' : 'none';
                  }
                }}
                onDrop={drop}
              >
                <div className="folder-toolbar">
                  <div className="folder-toolbar-left">
                    <span className="folder-count tabular" role="status">{folderSummary()}</span>
                    {checkedItems.length > 0 ? (
                      <>
                        <button
                          type="button"
                          className="btn btn-primary btn-sm"
                          disabled={!online}
                          aria-label={`Download ${checkedItems.length} selected`}
                          onClick={downloadSelected}
                        >
                          <Download size={13} aria-hidden="true" />
                          <span>Download</span>
                        </button>
                        {visibleCheckedCount < items.length && (
                          <button
                            type="button"
                            className="btn btn-ghost btn-sm"
                            aria-label={search.trim() ? 'Select all matching items' : undefined}
                            title={search.trim() ? 'Select all matching items' : undefined}
                            onClick={toggleCheckAll}
                          >
                            Select all
                          </button>
                        )}
                        <button
                          type="button"
                          className="btn btn-ghost btn-sm"
                          onClick={() => setCheckedPaths(new Set())}
                        >
                          Clear
                        </button>
                      </>
                    ) : currentFolderItem && (currentFolderItem.sync_mode ?? 'offline') === 'online_only' ? (
                      <button
                        type="button"
                        className="folder-sync-chip"
                        disabled={!writable || busySyncPath === currentFolderItem.path}
                        title="Click to switch this folder to Available offline on Macs"
                        onClick={() => { void changeSyncMode(currentFolderItem, 'offline'); }}
                      >
                        <Cloud size={13} aria-hidden="true" />
                        <span>Online-only on Macs</span>
                      </button>
                    ) : null}
                  </div>
                  <div className="folder-toolbar-right">
                    <label className="sort-select-wrap">
                      <span className="sr-only">Sort files by</span>
                      <select
                        className="sort-select"
                        aria-label="Sort files"
                        value={`${sort.field}:${sort.direction}`}
                        onChange={(event) => {
                          const [field, direction] = event.target.value.split(':') as [SortField, 'asc' | 'desc'];
                          setSort({ field, direction });
                        }}
                      >
                        <option value="name:asc">Name (A–Z)</option>
                        <option value="name:desc">Name (Z–A)</option>
                        <option value="modified:desc">Modified (Newest)</option>
                        <option value="modified:asc">Modified (Oldest)</option>
                        <option value="size:desc">Size (Largest)</option>
                        <option value="size:asc">Size (Smallest)</option>
                      </select>
                    </label>
                    <div className="view-mode-toggle" role="group" aria-label="View mode">
                      <button
                        type="button"
                        className={`view-mode-btn${viewMode === 'list' ? ' active' : ''}`}
                        aria-pressed={viewMode === 'list'}
                        aria-label="List view"
                        title="List view"
                        onClick={() => changeViewMode('list')}
                      >
                        <List size={14} />
                      </button>
                      <button
                        type="button"
                        className={`view-mode-btn${viewMode === 'grid' ? ' active' : ''}`}
                        aria-pressed={viewMode === 'grid'}
                        aria-label="Grid gallery view"
                        title="Grid gallery view"
                        data-view-grid
                        onClick={() => changeViewMode('grid')}
                      >
                        <LayoutGrid size={14} />
                      </button>
                    </div>
                  </div>
                </div>

                <FileTable
                  items={items}
                  selectedPath={selection}
                  checkedPaths={checkedPaths}
                  visibleCheckedCount={visibleCheckedCount}
                  busySyncPath={busySyncPath}
                  sort={sort}
                  viewMode={viewMode}
                  loading={online && loadingFolder}
                  error={online ? folderError : null}
                  cached={cachedItems !== undefined}
                  filtering={Boolean(search.trim())}
                  writable={writable}
                  online={online}
                  onSort={changeSort}
                  onSelect={(item) => setSelection(item.path)}
                  onToggleCheck={toggleCheck}
                  onToggleCheckAll={toggleCheckAll}
                  onInspect={inspectItem}
                  onOpen={openItem}
                  onView={viewItem}
                  onShare={openCreateLink}
                  onToggleSyncMode={(item, nextMode) => { void changeSyncMode(item, nextMode); }}
                  onDownload={download}
                  onDelete={openDelete}
                  onUpload={() => fileInput.current?.click()}
                  onRefresh={refreshFolder}
                />
                {dragging && writable && (
                  <div className="dropzone-overlay"><Upload size={24} /><span className="dropzone-overlay-title">Drop files to upload</span><span className="dropzone-overlay-sub">{path || 'My Drive'}</span></div>
                )}
              </main>
              {inspected && (
                <Inspector
                  key={inspected.id}
                  item={inspected}
                  online={online}
                  writable={writable}
                  syncBusy={busySyncPath === inspected.path}
                  onClose={() => setInspectedPath(null)}
                  onOpen={openItem}
                  onView={viewItem}
                  onSetSyncMode={(item, mode) => { void changeSyncMode(item, mode); }}
                  onDownload={download}
                  onShare={openCreateLink}
                  onDelete={openDelete}
                  onCopy={(value, label) => { void copy(value, label); }}
                  onApiError={onApiError}
                />
              )}
              {viewerPath && (() => {
                const viewerItem = items.find((entry) => entry.path === viewerPath && entry.type === 'file');
                if (!viewerItem) return null;
                return (
                  <MediaViewer
                    item={viewerItem}
                    siblings={items}
                    online={online}
                    writable={writable}
                    syncBusy={busySyncPath === viewerItem.path}
                    dialogOpen={Boolean(dialog)}
                    onSelect={(next) => {
                      setSelection(next.path);
                      setViewerPath(next.path);
                    }}
                    onClose={() => setViewerPath(null)}
                    onDownload={download}
                    onShare={openCreateLink}
                    onDelete={openDelete}
                    onSetSyncMode={(target, mode) => { void changeSyncMode(target, mode); }}
                    onCopy={(value, label) => { void copy(value, label); }}
                    onApiError={onApiError}
                  />
                );
              })()}
            </>
          )}
          {tab === 'shares' && (
            <SharedLinks
              items={shares}
              loading={online && loadingShares}
              error={online ? sharesError : null}
              writable={writable}
              onCreate={() => openCreateLink()}
              onCopy={(share) => { void copy(new URL(share.url, window.location.origin).href, 'Share link copied'); }}
              onRevoke={openRevoke}
              onRefresh={refreshShares}
            />
          )}
          {tab === 'status' && <StorageStatus health={health} probing={probing} onRefresh={onReconnect} />}
        </div>
      </div>
      <input hidden ref={fileInput} type="file" multiple onChange={(event) => {
        if (event.currentTarget.files) startUpload(event.currentTarget.files);
        event.currentTarget.value = '';
      }} />
      <div className="transfer-overlays">
        <UploadTray
          tasks={queue.tasks}
          downloadTasks={downloadQueue.tasks}
          writable={writable}
          online={online}
          onRetry={queue.retryTask}
          onCancel={queue.cancelTask}
          onDismiss={queue.dismissTask}
          onClear={queue.clearFinished}
          onRetryDownload={downloadQueue.retryTask}
          onCancelDownload={downloadQueue.cancelTask}
          onDismissDownload={downloadQueue.dismissTask}
          onClearDownloads={downloadQueue.clearFinished}
        />
        {notice && (
          <div className="toast-stack">
            <div className={`toast ${notice.tone}`} role="status">
              <span className="toast-msg">{notice.text}</span>
              <button className="icon-btn" aria-label="Dismiss notification" onClick={() => setNotice(null)}><X size={14} /></button>
            </div>
          </div>
        )}
      </div>
      {dialog && (
        <WorkspaceDialog
          details={dialog}
          writable={writable}
          onClose={() => setDialog(null)}
          onApiError={onApiError}
          onCopy={copy}
        />
      )}
    </div>
  );
}
