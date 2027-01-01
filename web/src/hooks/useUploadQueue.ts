import { useEffect, useRef, useState } from 'react';
import {
  ApiClientError,
  abortResumableUpload,
  completeResumableUpload,
  initResumableUpload,
  listAllFilesInFolder,
  probeHealth,
  putSingleFileXhr,
  putUploadPartXhr,
} from '../lib/api';
import { joinDrivePath, parentFolderPath } from '../lib/format';
import { Sha256, hashFile, sha256Buffer } from '../lib/sha256';
import type { FileItem, QuotaInfo } from '../types/api';

const SINGLE_SHOT_THRESHOLD = 8 * 1024 * 1024;
const PART_UPLOAD_CONCURRENCY = 4;
const MAX_CONCURRENT_FILES = 4;
const BACKOFF_MS = [1000, 2000, 4000];

function preferredPartSize(sizeBytes: number): number {
  if (sizeBytes <= 32 * 1024 * 1024) return 4 * 1024 * 1024;
  if (sizeBytes <= 128 * 1024 * 1024) return 8 * 1024 * 1024;
  return 16 * 1024 * 1024;
}

export type UploadPhase =
  | 'queued'
  | 'hashing'
  | 'uploading'
  | 'completing'
  | 'retrying'
  | 'done'
  | 'mismatch'
  | 'failed';

interface Checkpoint {
  id: string;
  partSize: number;
  confirmedParts: number[];
  confirmedBytes: number;
}

export interface UploadTask {
  id: string;
  file: File;
  targetPath: string;
  sizeBytes: number;
  growthBytes: number;
  /** ETag of the version the user was shown and chose to replace. Null creates the file. */
  ifMatch: string | null;
  /** The upload stopped because another version is at the path. Retrying replaces that version. */
  conflict: boolean;
  uploadedBytes: number;
  progress: number;
  phase: UploadPhase;
  sha256: string | null;
  checkpoint: Checkpoint | null;
  errorMessage: string | null;
}

export interface QuotaBlockInfo {
  fileName: string;
  fileSize: number;
  code: 'ERR_QUOTA_EXCEEDED' | 'ERR_DISK_FLOOR';
  message: string;
  usedBytes: number;
  limitBytes: number;
  remainingBytes: number;
  diskFreeBytes: number | null;
  diskFloorBytes: number;
}

interface UseUploadQueueOptions {
  quota: QuotaInfo;
  onUploaded: (item: FileItem, quota: QuotaInfo) => void;
  onQuotaBlocked: (info: QuotaBlockInfo) => void;
  onQueueConflict: (path: string) => void;
  onFileConflict: (fileName: string) => void;
  onChecksumMismatch: (fileName: string) => void;
  onApiError: (error: unknown) => void;
}

function retryDelay(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    signal.throwIfAborted();
    const onAbort = () => {
      clearTimeout(timer);
      reject(signal.reason);
    };
    const timer = window.setTimeout(() => {
      signal.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    signal.addEventListener('abort', onAbort, { once: true });
  });
}

function isRetryable(error: unknown) {
  return error instanceof ApiClientError && (error.isNetworkError || error.retryable);
}

/** The ETag now at the path if the server refused a conditional upload. Null means nothing is there. */
function refusedByEtag(error: ApiClientError | null): string | null | undefined {
  if (error?.code !== 'ERR_CONFLICT' || !('current_etag' in error.details)) return undefined;
  return typeof error.details.current_etag === 'string' ? error.details.current_etag : null;
}

function quotaNumber(value: unknown, fallback: number): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : fallback;
}

function isActive(task: UploadTask) {
  return task.phase !== 'done' && task.phase !== 'failed' && task.phase !== 'mismatch';
}

async function discardCheckpoint(checkpoint: Checkpoint) {
  try {
    await abortResumableUpload(checkpoint.id);
  } catch (error) {
    if (!(error instanceof ApiClientError) || error.status !== 404) throw error;
  }
}

let nextTaskId = 1;

export function useUploadQueue(options: UseUploadQueueOptions) {
  const [tasks, setTasks] = useState<UploadTask[]>([]);
  const tasksRef = useRef<UploadTask[]>([]);
  const controllers = useRef(new Map<string, AbortController>());
  const pendingQueue = useRef<string[]>([]);
  const optionsRef = useRef(options);
  optionsRef.current = options;

  // Nothing can resume these uploads once the page is gone, and an open session holds the path and
  // its quota. One that is completing may be about to commit.
  function endSessions() {
    for (const { checkpoint, phase } of tasksRef.current) {
      if (checkpoint && phase !== 'completing') void discardCheckpoint(checkpoint).catch(() => {});
    }
  }

  useEffect(() => {
    const active = controllers.current;
    // This includes a page the browser keeps for the Back button. It may drop that page later without
    // an event, and if the page does come back, its uploads start again.
    window.addEventListener('pagehide', endSessions);
    return () => {
      window.removeEventListener('pagehide', endSessions);
      endSessions();
      for (const controller of active.values()) controller.abort();
    };
  }, []);

  function replaceTasks(next: UploadTask[]) {
    tasksRef.current = next;
    setTasks(next);
  }

  function updateTask(id: string, patch: Partial<UploadTask>) {
    replaceTasks(tasksRef.current.map((task) => task.id === id ? { ...task, ...patch } : task));
  }

  const pendingRehash = useRef(new Set<string>());

  function drainPendingQueue() {
    while (controllers.current.size < MAX_CONCURRENT_FILES && pendingQueue.current.length > 0) {
      const nextId = pendingQueue.current.shift();
      if (!nextId) break;
      const task = tasksRef.current.find((entry) => entry.id === nextId);
      if (task && task.phase === 'queued') {
        const rehash = pendingRehash.current.delete(nextId);
        void runTask(task, rehash);
      }
    }
  }

  async function runTask(task: UploadTask, rehash = false) {
    const { id, file, sizeBytes, targetPath } = task;
    if (controllers.current.has(id)) return;
    const controller = new AbortController();
    const { signal } = controller;
    controllers.current.set(id, controller);
    let checkpoint = task.checkpoint;
    let ifMatch = task.ifMatch;

    function finish(response: { item: FileItem; quota: QuotaInfo }) {
      updateTask(id, { phase: 'done', uploadedBytes: sizeBytes, progress: 1, checkpoint: null });
      optionsRef.current.onUploaded(response.item, response.quota);
    }

    try {
      let sha256 = rehash ? null : task.sha256;
      if (rehash && checkpoint) {
        checkpoint = { ...checkpoint, confirmedParts: [], confirmedBytes: 0 };
      }

      // Single-shot files (<= 8 MiB) use hardware Web Crypto SHA-256 fast-path upfront.
      // Multipart files (> 8 MiB) pipeline full-file hashing with 4-way parallel part uploads
      // so bytes hit the wire immediately with zero serial pre-hash stall and a single disk pass.
      if (sizeBytes <= SINGLE_SHOT_THRESHOLD && !sha256) {
        updateTask(id, { phase: 'hashing', uploadedBytes: 0, progress: 0, errorMessage: null, checkpoint });
        sha256 = await hashFile(file, (ratio) => updateTask(id, { progress: ratio * 0.15 }), signal);
        updateTask(id, { sha256, progress: 0.15 });
      }

      for (let retry = 0; ; retry++) {
        let completing = false;
        try {
          signal.throwIfAborted();
          updateTask(id, { phase: 'uploading', errorMessage: null });

          if (sizeBytes <= SINGLE_SHOT_THRESHOLD) {
            const digest = sha256 ?? await hashFile(file, undefined, signal);
            sha256 = digest;
            finish(await putSingleFileXhr({
              path: targetPath, file, sha256: digest, ifMatch, signal,
              onProgress: (loaded) => updateTask(id, {
                uploadedBytes: loaded,
                progress: 0.15 + (sizeBytes ? loaded / sizeBytes : 1) * 0.85,
              }),
            }));
            return;
          }

          if (!checkpoint) {
            const init = await initResumableUpload({
              path: targetPath,
              size_bytes: sizeBytes,
              mime: file.type || null,
              part_size: preferredPartSize(sizeBytes),
            });
            checkpoint = { id: init.upload_id, partSize: init.part_size, confirmedParts: [], confirmedBytes: 0 };
            updateTask(id, { checkpoint, uploadedBytes: 0, progress: 0.02 });
            signal.throwIfAborted();
          }

          const { partSize, id: uploadId } = checkpoint;
          if (!Number.isSafeInteger(partSize) || partSize <= 0) throw new Error('Server supplied an invalid part size.');

          const totalParts = Math.ceil(sizeBytes / partSize);
          const confirmedSet = new Set<number>(checkpoint.confirmedParts);
          const inFlightLoaded = new Map<number, number>();
          let confirmedBytes = checkpoint.confirmedBytes;

          const reportParallelProgress = () => {
            let liveBytes = confirmedBytes;
            for (const loaded of inFlightLoaded.values()) liveBytes += loaded;
            const clamped = Math.min(liveBytes, sizeBytes);
            updateTask(id, {
              uploadedBytes: clamped,
              progress: Math.min(0.95, 0.02 + (clamped / sizeBytes) * 0.93),
            });
          };

          // Single sequential read + incremental full-file SHA-256 overlapped with 4-way
          // parallel part uploads (each part hashed via hardware SubtleCrypto where available).
          const needFullHash = !sha256;
          const fullHasher = needFullHash ? new Sha256() : null;
          let nextPartNum = 1;
          let firstError: unknown = null;
          const attemptController = new AbortController();
          const onParentAbort = () => attemptController.abort();
          if (signal.aborted) {
            attemptController.abort();
          } else {
            signal.addEventListener('abort', onParentAbort, { once: true });
          }

          // Serialized reader step ensures fullHasher always sees parts in strict 1..N order
          // while up to PART_UPLOAD_CONCURRENCY workers upload parts simultaneously.
          let readGate: Promise<void> = Promise.resolve();
          const takeNextPart = async (): Promise<{ partNum: number; buffer: ArrayBuffer; skipUpload: boolean } | null> => {
            let release!: () => void;
            const prev = readGate;
            readGate = new Promise<void>((resolve) => { release = resolve; });
            await prev;
            try {
              while (nextPartNum <= totalParts) {
                if (firstError !== null || attemptController.signal.aborted) return null;
                const partNum = nextPartNum++;
                const alreadyConfirmed = confirmedSet.has(partNum);
                if (alreadyConfirmed && !fullHasher) continue;
                const start = (partNum - 1) * partSize;
                const end = Math.min(start + partSize, sizeBytes);
                const buffer = await file.slice(start, end).arrayBuffer();
                if (fullHasher) {
                  fullHasher.update(new Uint8Array(buffer));
                }
                if (alreadyConfirmed) continue;
                return { partNum, buffer, skipUpload: false };
              }
              return null;
            } finally {
              release();
            }
          };

          const workerCount = Math.min(PART_UPLOAD_CONCURRENCY, totalParts);
          try {
            await Promise.all(
              Array.from({ length: workerCount }, async () => {
                while (firstError === null && !attemptController.signal.aborted) {
                  const next = await takeNextPart();
                  if (!next || next.skipUpload) return;
                  const { partNum, buffer } = next;
                  const partLen = buffer.byteLength;
                  try {
                    const partHash = await sha256Buffer(buffer);
                    if (attemptController.signal.aborted) return;
                    const blob = new Blob([buffer]);
                    await putUploadPartXhr({
                      uploadId,
                      partNum,
                      blob,
                      sha256: partHash,
                      signal: attemptController.signal,
                      onProgress: (loaded) => {
                        inFlightLoaded.set(partNum, loaded);
                        reportParallelProgress();
                      },
                    });
                    inFlightLoaded.delete(partNum);
                    confirmedSet.add(partNum);
                    confirmedBytes += partLen;
                    if (checkpoint) {
                      checkpoint = {
                        ...checkpoint,
                        confirmedParts: Array.from(confirmedSet),
                        confirmedBytes,
                      };
                      updateTask(id, { checkpoint });
                    }
                    reportParallelProgress();
                  } catch (err) {
                    inFlightLoaded.delete(partNum);
                    if (firstError === null) {
                      firstError = err;
                      attemptController.abort();
                    }
                    return;
                  }
                }
              }),
            );
          } finally {
            signal.removeEventListener('abort', onParentAbort);
          }

          if (firstError !== null) {
            throw firstError;
          }
          signal.throwIfAborted();

          if (fullHasher) {
            sha256 = fullHasher.digestHex();
            updateTask(id, { sha256 });
          }

          completing = true;
          updateTask(id, { phase: 'completing', progress: 0.96 });
          finish(await completeResumableUpload(uploadId, sha256!, ifMatch));
          return;
        } catch (error) {
          signal.throwIfAborted();
          optionsRef.current.onApiError(error);
          const apiError = error instanceof ApiClientError ? error : null;
          if (apiError?.status === 422) {
            if (checkpoint) {
              try {
                await discardCheckpoint(checkpoint);
                checkpoint = null;
              } catch (cleanupError) {
                optionsRef.current.onApiError(cleanupError);
              }
            }
            updateTask(id, {
              phase: 'mismatch', checkpoint, sha256: null,
              errorMessage: 'Integrity mismatch. The upload was discarded.',
            });
            optionsRef.current.onChecksumMismatch(file.name);
            return;
          }
          if (apiError?.status === 507 || apiError?.status === 413) {
            const { quota } = optionsRef.current;
            const details = apiError.details;
            const code = apiError.code === 'ERR_DISK_FLOOR' ? 'ERR_DISK_FLOOR' : 'ERR_QUOTA_EXCEEDED';
            updateTask(id, { phase: 'failed', errorMessage: apiError.message });
            optionsRef.current.onQuotaBlocked({
              fileName: file.name, fileSize: sizeBytes, code, message: apiError.message,
              usedBytes: quotaNumber(details.used_bytes, quota.used_bytes),
              limitBytes: quotaNumber(details.limit_bytes, quota.limit_bytes),
              remainingBytes: quotaNumber(details.remaining_bytes, quota.remaining_bytes),
              diskFreeBytes: typeof details.disk_free_bytes === 'number' ? details.disk_free_bytes : quota.disk_free_bytes,
              diskFloorBytes: quotaNumber(details.disk_floor_bytes, quota.disk_floor_bytes),
            });
            return;
          }

          const currentEtag = refusedByEtag(apiError);
          if (currentEtag === null && ifMatch) {
            // The version to replace is gone, so creating the file overwrites nothing.
            ifMatch = null;
            updateTask(id, { ifMatch });
            continue;
          }
          const sameContent = currentEtag === `"${sha256}"`;
          if (currentEtag && !sameContent) {
            updateTask(id, {
              phase: 'failed', conflict: true, ifMatch: currentEtag,
              errorMessage: ifMatch
                ? 'This file changed on TailDrive after you last saw it.'
                : 'A file with this name is already on TailDrive.',
            });
            optionsRef.current.onFileConflict(file.name);
            return;
          }

          const missingSession = checkpoint !== null && apiError?.status === 404;
          if (missingSession) {
            checkpoint = null;
            updateTask(id, { checkpoint });
          }
          // An upload may have committed before its response was lost.
          if (sameContent || (missingSession && completing && sha256)) {
            try {
              const items = await listAllFilesInFolder(parentFolderPath(targetPath), signal);
              const item = items.find((entry) => entry.path === targetPath && entry.sha256 === sha256 && entry.size_bytes === sizeBytes);
              if (item) {
                if (checkpoint) await discardCheckpoint(checkpoint);
                const { quota } = await probeHealth(undefined, signal);
                finish({ item, quota });
                return;
              }
            } catch (lookupError) {
              if (!isRetryable(lookupError)) throw lookupError;
              optionsRef.current.onApiError(lookupError);
            }
          }

          const delay = BACKOFF_MS[retry];
          if (delay === undefined || (!missingSession && !sameContent && !isRetryable(error))) throw error;
          updateTask(id, { phase: 'retrying', errorMessage: `Retrying (${retry + 1}/${BACKOFF_MS.length})…` });
          await retryDelay(delay, signal);
        }
      }
    } catch (error) {
      if (signal.aborted) {
        try {
          if (checkpoint) await discardCheckpoint(checkpoint);
          replaceTasks(tasksRef.current.filter((entry) => entry.id !== id));
          return;
        } catch (cleanupError) {
          error = cleanupError;
          optionsRef.current.onApiError(cleanupError);
        }
      }
      updateTask(id, {
        phase: 'failed', checkpoint,
        errorMessage: error instanceof Error ? error.message : 'Upload failed',
      });
    } finally {
      controllers.current.delete(id);
      drainPendingQueue();
    }
  }

  function enqueueFiles(files: FileList, folder: string, existing: FileItem[]) {
    const { quota, onQuotaBlocked, onQueueConflict } = optionsRef.current;
    const toStart: UploadTask[] = [];
    const pending = tasksRef.current.filter(isActive);
    const reservedPaths = new Set(tasksRef.current.filter((task) => task.phase !== 'done').map((task) => task.targetPath));
    let pendingGrowth = pending.reduce((total, task) => total + task.growthBytes, 0);
    let pendingDisk = pending.reduce((total, task) => total + Math.max(0, task.sizeBytes - (task.checkpoint?.confirmedBytes ?? 0)), 0);

    for (const file of files) {
      const targetPath = joinDrivePath(folder, file.name);
      if (reservedPaths.has(targetPath)) {
        onQueueConflict(targetPath);
        continue;
      }
      const shown = existing.find((item) => item.path === targetPath);
      const oldSize = shown?.size_bytes ?? 0;
      const growthBytes = Math.max(0, file.size - oldSize);
      const diskFull = quota.disk_free_bytes !== null && quota.disk_free_bytes - pendingDisk - file.size < quota.disk_floor_bytes;
      if (diskFull || growthBytes > Math.max(0, quota.remaining_bytes - pendingGrowth)) {
        onQuotaBlocked({
          fileName: file.name, fileSize: file.size,
          code: diskFull ? 'ERR_DISK_FLOOR' : 'ERR_QUOTA_EXCEEDED',
          message: diskFull ? 'This upload would exceed the disk free-space floor.' : 'This upload exceeds the remaining storage quota.',
          usedBytes: quota.used_bytes, limitBytes: quota.limit_bytes,
          remainingBytes: quota.remaining_bytes, diskFreeBytes: quota.disk_free_bytes, diskFloorBytes: quota.disk_floor_bytes,
        });
        continue;
      }

      reservedPaths.add(targetPath);
      pendingGrowth += growthBytes;
      pendingDisk += file.size;
      toStart.push({
        id: String(nextTaskId++), file, targetPath, growthBytes,
        ifMatch: shown?.etag ?? null, conflict: false,
        sizeBytes: file.size, phase: 'queued', progress: 0, uploadedBytes: 0,
        sha256: null, checkpoint: null, errorMessage: null,
      });
    }

    if (toStart.length === 0) return;
    replaceTasks([...toStart, ...tasksRef.current]);
    for (const task of toStart) pendingQueue.current.push(task.id);
    drainPendingQueue();
  }

  async function dismissTask(id: string) {
    const task = tasksRef.current.find((entry) => entry.id === id);
    if (!task || controllers.current.has(id)) return;
    pendingQueue.current = pendingQueue.current.filter((queuedId) => queuedId !== id);
    if (task.checkpoint) {
      const controller = new AbortController();
      controllers.current.set(id, controller);
      try {
        await discardCheckpoint(task.checkpoint);
      } catch (error) {
        optionsRef.current.onApiError(error);
        updateTask(id, {
          phase: 'failed',
          errorMessage: error instanceof Error ? error.message : 'Unable to discard upload',
        });
        return;
      } finally {
        // Also after a failed discard, or uploads waiting for this slot would stay queued.
        controllers.current.delete(id);
        drainPendingQueue();
      }
    }
    replaceTasks(tasksRef.current.filter((entry) => entry.id !== id));
    drainPendingQueue();
  }

  return {
    tasks,
    enqueueFiles,
    retryTask: (id: string, rehash: boolean) => {
      const task = tasksRef.current.find((entry) => entry.id === id);
      if (task?.phase !== 'failed' && task?.phase !== 'mismatch') return;
      if (rehash) pendingRehash.current.add(id);
      updateTask(id, { phase: 'queued', errorMessage: null, conflict: false });
      pendingQueue.current.push(id);
      drainPendingQueue();
    },
    cancelTask: (id: string) => {
      pendingQueue.current = pendingQueue.current.filter((queuedId) => queuedId !== id);
      pendingRehash.current.delete(id);
      const ctrl = controllers.current.get(id);
      if (ctrl) {
        ctrl.abort();
      } else {
        const task = tasksRef.current.find((entry) => entry.id === id);
        if (task?.checkpoint) {
          void dismissTask(id);
        } else {
          replaceTasks(tasksRef.current.filter((entry) => entry.id !== id));
        }
      }
    },
    dismissTask: (id: string) => { void dismissTask(id); },
    clearFinished: () => replaceTasks(tasksRef.current.filter((entry) => entry.phase !== 'done')),
    /** Call before signing out. The requests take the token now, and nothing waits for the answers. */
    discardAll: () => {
      endSessions();
      replaceTasks([]);
    },
  };
}
