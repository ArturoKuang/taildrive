import { useEffect, useRef, useState } from 'react';
import {
  ApiClientError,
  createStreamTicket,
  fetchFileRange,
  fileContentUrl,
  getContentUrl,
} from '../lib/api';
import type { FileItem } from '../types/api';

const MAX_CONCURRENT_DOWNLOADS = 4;
const STRIPE_CONCURRENCY = 4;
const PARALLEL_DOWNLOAD_MIN_BYTES = 4 * 1024 * 1024;
const PARALLEL_DOWNLOAD_MAX_BLOB_BYTES = 256 * 1024 * 1024;
const MOBILE_PARALLEL_DOWNLOAD_MAX_BLOB_BYTES = 64 * 1024 * 1024;
const BACKOFF_MS = [1000, 2000, 4000];
const PROGRESS_THROTTLE_MS = 80;
const SAVE_DISPATCH_SPACING_MS = 160;
const MOBILE_SAVE_DISPATCH_SPACING_MS = 260;

function isCoarsePointerDevice(): boolean {
  return typeof window !== 'undefined' && Boolean(window.matchMedia?.('(pointer: coarse)').matches);
}

export type DownloadPhase =
  | 'queued'
  | 'downloading'
  | 'retrying'
  | 'done'
  | 'failed';

export interface DownloadTask {
  id: string;
  item: FileItem;
  sizeBytes: number;
  downloadedBytes: number;
  progress: number;
  phase: DownloadPhase;
  errorMessage: string | null;
}

interface UseDownloadQueueOptions {
  hasToken: boolean;
  onApiError: (error: unknown) => void;
  onDuplicate?: (path: string) => void;
}

function stripeSizeFor(totalBytes: number): number {
  if (totalBytes <= 32 * 1024 * 1024) return 2 * 1024 * 1024;
  if (totalBytes <= 128 * 1024 * 1024) return 4 * 1024 * 1024;
  return 8 * 1024 * 1024;
}

function isRetryable(error: unknown): boolean {
  return error instanceof ApiClientError && (error.isNetworkError || error.retryable);
}

function retryDelay(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    signal.throwIfAborted();
    const onAbort = () => {
      window.clearTimeout(timer);
      reject(signal.reason);
    };
    const timer = window.setTimeout(() => {
      signal.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    signal.addEventListener('abort', onAbort, { once: true });
  });
}

// Browsers throttle/drop rapid programmatic `<a download>` clicks fired in the same tick.
// Spacing browser save triggers keeps parallel completions 100% reliable across Chrome & Safari.
let saveChain: Promise<void> = Promise.resolve();
function triggerBrowserSave(href: string, filename: string, revokeAfterMs?: number): Promise<void> {
  const next = saveChain.then(
    () =>
      new Promise<void>((resolve) => {
        const link = document.createElement('a');
        link.href = href;
        link.download = filename;
        document.body.append(link);
        link.click();
        link.remove();
        if (revokeAfterMs) {
          window.setTimeout(() => URL.revokeObjectURL(href), revokeAfterMs);
        }
        const spacing = isCoarsePointerDevice() ? MOBILE_SAVE_DISPATCH_SPACING_MS : SAVE_DISPATCH_SPACING_MS;
        window.setTimeout(resolve, spacing);
      }),
  );
  saveChain = next.catch(() => {});
  return next;
}

let nextDownloadId = 1;

export function useDownloadQueue(options: UseDownloadQueueOptions) {
  const [tasks, setTasks] = useState<DownloadTask[]>([]);
  const tasksRef = useRef<DownloadTask[]>([]);
  const controllers = useRef(new Map<string, AbortController>());
  const pendingQueue = useRef<string[]>([]);
  const optionsRef = useRef(options);
  optionsRef.current = options;

  useEffect(() => {
    const active = controllers.current;
    return () => {
      for (const controller of active.values()) controller.abort();
    };
  }, []);

  function replaceTasks(next: DownloadTask[]) {
    tasksRef.current = next;
    setTasks(next);
  }

  function updateTask(id: string, patch: Partial<DownloadTask>) {
    replaceTasks(tasksRef.current.map((task) => (task.id === id ? { ...task, ...patch } : task)));
  }

  function drainPendingQueue() {
    while (controllers.current.size < MAX_CONCURRENT_DOWNLOADS && pendingQueue.current.length > 0) {
      const nextId = pendingQueue.current.shift();
      if (!nextId) break;
      const task = tasksRef.current.find((entry) => entry.id === nextId);
      if (task && task.phase === 'queued') {
        void runTask(task);
      }
    }
  }

  async function runNativeStreamDownload(item: FileItem, signal: AbortSignal) {
    let url: string;
    if (optionsRef.current.hasToken) {
      const { ticket } = await createStreamTicket(item.path, signal);
      url = getContentUrl(item.path, {
        version: item.sha256,
        disposition: 'attachment',
        ticket,
      });
    } else {
      url = getContentUrl(item.path, { version: item.sha256, disposition: 'attachment' }) || fileContentUrl(item.path);
    }
    signal.throwIfAborted();
    await triggerBrowserSave(url, item.name);
  }

  async function runParallelStripedDownload(
    id: string,
    item: FileItem,
    signal: AbortSignal,
  ): Promise<{ blob: Blob; totalBytes: number } | 'mutated'> {
    const total = item.size_bytes;
    const stripeBytes = stripeSizeFor(total);
    const stripes: Array<{ index: number; start: number; endInclusive: number }> = [];
    let offset = 0;
    while (offset < total) {
      const endInclusive = Math.min(offset + stripeBytes - 1, total - 1);
      stripes.push({ index: stripes.length, start: offset, endInclusive });
      offset = endInclusive + 1;
    }

    const buffers: Array<ArrayBuffer | null> = new Array<ArrayBuffer | null>(stripes.length).fill(null);
    const inFlightLoaded = new Map<number, number>();
    let completedBytes = 0;
    let lastReportAt = 0;
    let contentType = item.mime || 'application/octet-stream';
    let nextIdx = 0;
    let firstError: unknown = null;
    let mutated = false;

    const attemptController = new AbortController();
    const onParentAbort = () => attemptController.abort();
    if (signal.aborted) {
      attemptController.abort();
    } else {
      signal.addEventListener('abort', onParentAbort, { once: true });
    }

    const emitProgress = (force = false) => {
      const now = performance.now();
      if (!force && now - lastReportAt < PROGRESS_THROTTLE_MS) return;
      lastReportAt = now;
      let live = completedBytes;
      for (const n of inFlightLoaded.values()) live += n;
      const clamped = Math.min(live, total);
      updateTask(id, {
        downloadedBytes: clamped,
        progress: total > 0 ? Math.min(0.99, clamped / total) : 1,
      });
    };

    const workerCount = Math.min(STRIPE_CONCURRENCY, stripes.length);
    try {
      await Promise.all(
        Array.from({ length: workerCount }, async () => {
          while (firstError === null && !mutated && !attemptController.signal.aborted) {
            const idx = nextIdx++;
            if (idx >= stripes.length) return;
            const stripe = stripes[idx];
            const expectedLen = stripe.endInclusive - stripe.start + 1;
            const range = `bytes=${stripe.start}-${stripe.endInclusive}`;

            for (let attempt = 0; ; attempt++) {
              try {
                attemptController.signal.throwIfAborted();
                inFlightLoaded.set(idx, 0);
                const res = await fetchFileRange(item.path, {
                  range,
                  ifRange: item.etag,
                  signal: attemptController.signal,
                  onProgress: (loaded) => {
                    inFlightLoaded.set(idx, Math.min(loaded, expectedLen));
                    emitProgress();
                  },
                });
                if (res.status !== 206) {
                  mutated = true;
                  attemptController.abort();
                  return;
                }
                if (res.buffer.byteLength !== expectedLen) {
                  throw new ApiClientError({
                    status: 0,
                    code: 'ERR_DOWNLOAD_INTEGRITY',
                    message: 'Download stripe size mismatch',
                    retryable: true,
                  });
                }
                if (stripe.index === 0 && res.contentType) {
                  contentType = res.contentType;
                }
                buffers[idx] = res.buffer;
                inFlightLoaded.delete(idx);
                completedBytes += expectedLen;
                emitProgress(true);
                break;
              } catch (err) {
                inFlightLoaded.delete(idx);
                if (mutated || attemptController.signal.aborted) return;
                const delay = BACKOFF_MS[attempt];
                if (delay !== undefined && isRetryable(err)) {
                  await retryDelay(delay, attemptController.signal);
                  continue;
                }
                if (firstError === null) {
                  firstError = err;
                  attemptController.abort();
                }
                return;
              }
            }
          }
        }),
      );
    } finally {
      signal.removeEventListener('abort', onParentAbort);
    }

    if (mutated) return 'mutated';
    if (firstError !== null) throw firstError;
    signal.throwIfAborted();

    const orderedParts: BlobPart[] = [];
    for (const part of buffers) {
      if (!part) {
        throw new ApiClientError({
          status: 0,
          code: 'ERR_DOWNLOAD_INTEGRITY',
          message: 'Incomplete parallel download',
          retryable: true,
        });
      }
      orderedParts.push(part);
    }
    return { blob: new Blob(orderedParts, { type: contentType }), totalBytes: total };
  }

  async function runSingleStreamDownload(
    id: string,
    item: FileItem,
    signal: AbortSignal,
  ): Promise<{ blob: Blob; totalBytes: number }> {
    let lastReportAt = 0;
    const expected = item.size_bytes;
    const res = await fetchFileRange(item.path, {
      signal,
      onProgress: (loaded) => {
        const now = performance.now();
        if (now - lastReportAt < PROGRESS_THROTTLE_MS && loaded < expected) return;
        lastReportAt = now;
        updateTask(id, {
          downloadedBytes: loaded,
          progress: expected > 0 ? Math.min(0.99, loaded / expected) : 0.5,
        });
      },
    });
    return {
      blob: new Blob([res.buffer], { type: res.contentType || item.mime || 'application/octet-stream' }),
      totalBytes: res.buffer.byteLength,
    };
  }

  async function runTask(task: DownloadTask) {
    const { id, item, sizeBytes } = task;
    if (controllers.current.has(id)) return;
    const controller = new AbortController();
    const { signal } = controller;
    controllers.current.set(id, controller);

    try {
      updateTask(id, { phase: 'downloading', errorMessage: null, downloadedBytes: 0, progress: 0 });

      // Very large files stream directly via the browser's native download manager using a
      // signed stream ticket so multi-file downloads never exhaust desktop or mobile browser RAM.
      const maxBlobBytes = isCoarsePointerDevice()
        ? MOBILE_PARALLEL_DOWNLOAD_MAX_BLOB_BYTES
        : PARALLEL_DOWNLOAD_MAX_BLOB_BYTES;

      for (let retry = 0; ; retry++) {
        try {
          signal.throwIfAborted();
          updateTask(id, { phase: 'downloading', errorMessage: null });

          if (sizeBytes > maxBlobBytes) {
            await runNativeStreamDownload(item, signal);
            updateTask(id, { phase: 'done', downloadedBytes: sizeBytes, progress: 1 });
            return;
          }

          let result: { blob: Blob; totalBytes: number };
          if (sizeBytes >= PARALLEL_DOWNLOAD_MIN_BYTES && Boolean(item.etag)) {
            const striped = await runParallelStripedDownload(id, item, signal);
            if (striped === 'mutated') {
              result = await runSingleStreamDownload(id, item, signal);
            } else {
              result = striped;
            }
          } else {
            result = await runSingleStreamDownload(id, item, signal);
          }

          signal.throwIfAborted();
          const url = URL.createObjectURL(result.blob);
          await triggerBrowserSave(url, item.name, 30_000);
          updateTask(id, {
            phase: 'done',
            sizeBytes: result.totalBytes,
            downloadedBytes: result.totalBytes,
            progress: 1,
          });
          return;
        } catch (error) {
          signal.throwIfAborted();
          optionsRef.current.onApiError(error);
          const delay = BACKOFF_MS[retry];
          if (delay === undefined || !isRetryable(error)) throw error;
          updateTask(id, { phase: 'retrying', errorMessage: `Retrying (${retry + 1}/${BACKOFF_MS.length})…` });
          await retryDelay(delay, signal);
        }
      }
    } catch (error) {
      if (signal.aborted) {
        replaceTasks(tasksRef.current.filter((entry) => entry.id !== id));
        return;
      }
      updateTask(id, {
        phase: 'failed',
        errorMessage: error instanceof Error ? error.message : 'Download failed',
      });
    } finally {
      controllers.current.delete(id);
      drainPendingQueue();
    }
  }

  function enqueueItems(items: FileItem[]) {
    const activePaths = new Set(
      tasksRef.current
        .filter((task) => task.phase !== 'done' && task.phase !== 'failed')
        .map((task) => task.item.path),
    );
    const toStart: DownloadTask[] = [];
    for (const item of items) {
      if (item.type !== 'file') continue;
      if (activePaths.has(item.path)) {
        optionsRef.current.onDuplicate?.(item.path);
        continue;
      }
      activePaths.add(item.path);
      toStart.push({
        id: `dl-${nextDownloadId++}`,
        item,
        sizeBytes: item.size_bytes,
        downloadedBytes: 0,
        progress: 0,
        phase: 'queued',
        errorMessage: null,
      });
    }
    if (toStart.length === 0) return;
    replaceTasks([...toStart, ...tasksRef.current]);
    for (const task of toStart) pendingQueue.current.push(task.id);
    drainPendingQueue();
  }

  return {
    tasks,
    enqueueItems,
    retryTask: (id: string) => {
      const task = tasksRef.current.find((entry) => entry.id === id);
      if (task?.phase !== 'failed') return;
      updateTask(id, { phase: 'queued', errorMessage: null, downloadedBytes: 0, progress: 0 });
      pendingQueue.current.push(id);
      drainPendingQueue();
    },
    cancelTask: (id: string) => {
      pendingQueue.current = pendingQueue.current.filter((queuedId) => queuedId !== id);
      const ctrl = controllers.current.get(id);
      if (ctrl) {
        ctrl.abort();
      } else {
        replaceTasks(tasksRef.current.filter((entry) => entry.id !== id));
      }
    },
    dismissTask: (id: string) => {
      if (controllers.current.has(id)) return;
      pendingQueue.current = pendingQueue.current.filter((queuedId) => queuedId !== id);
      replaceTasks(tasksRef.current.filter((entry) => entry.id !== id));
      drainPendingQueue();
    },
    clearFinished: () => replaceTasks(tasksRef.current.filter((entry) => entry.phase !== 'done')),
  };
}
