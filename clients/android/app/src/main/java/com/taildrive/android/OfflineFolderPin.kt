package com.taildrive.android

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class StagedPin(val item: DriveItem, val file: File, val sha: String)
internal data class FolderPinResult(val total: Int, val reconcile: Boolean)

internal class OfflineFolderPin(
    private val offline: OfflineStore,
    private val coordinator: TransferCoordinator,
    private val cacheDir: File,
) {
    suspend fun pin(
        account: String,
        path: String,
        repository: TailDriveRepository,
        active: () -> Boolean,
        connected: () -> Boolean,
        progress: (OfflinePinEvent.Progress) -> Unit,
    ): FolderPinResult? {
        repeat(2) {
            try {
                return download(account, path, repository, active, connected, progress)
            } catch (_: MirrorMoved) {
                // The user allowed file access meanwhile. Everything moves there first, then the rest follows.
            }
        }
        return download(account, path, repository, active, connected, progress)
    }

    private suspend fun download(
        account: String,
        path: String,
        repository: TailDriveRepository,
        active: () -> Boolean,
        connected: () -> Boolean,
        progress: (OfflinePinEvent.Progress) -> Unit,
    ): FolderPinResult? = withContext(Dispatchers.IO) {
        val root = offline.openMirror(account)
        offline.load(account).placeTakenBy(DrivePaths.normalize(path))?.let { throw IOException(sameNameHere(it)) }
        offline.forgetMissingFiles(account, path, root)
        val dir = offline.resolveMirrorPath(root, path)
        var reconcile = dir.isDirectory && dir.listFiles().orEmpty().any { !isIgnoredMirrorName(it.name) }
        val folders = mutableListOf(DrivePaths.normalize(path))
        val files = mutableListOf<DriveItem>()
        var cursor = 0
        while (cursor < folders.size) {
            ensureActive()
            if (!active()) return@withContext null
            val end = minOf(cursor + coordinator.downloadConcurrency, folders.size)
            val listings = coroutineScope {
                folders.subList(cursor, end).map { folder ->
                    async { retryTransfer({}) { repository.listAll(folder) } }
                }.awaitAll()
            }
            cursor = end
            for (children in listings) {
                for (child in children) {
                    if (isIgnoredMirrorName(child.name)) continue
                    if (child.isFolder) folders += child.path else files += child
                }
            }
        }
        // The sync pass that follows reports everything left out here, and why.
        val paths = offline.mirrorPaths(account, root, folders.first(), folders.toSet() + files.map { it.path })
        val left = HashSet(paths.homeless.keys)
        fun isLeftOut(item: String) = left.isNotEmpty() && (item in left || ancestorsOf(item).any { it in left })
        for (folder in folders.filterNot(::isLeftOut)) {
            ensureActive()
            if (!active()) return@withContext null
            if (isLeftOut(folder)) continue
            val target = offline.resolveMirrorPath(root, folder)
            if (!target.isDirectory && !target.mkdirs() && !target.isDirectory) {
                if (folder == folders.first()) throw IOException("Could not create offline folder: $folder")
                left += folder
            }
        }
        if (left.isNotEmpty()) reconcile = true
        folders.removeAll(::isLeftOut)
        files.removeAll { isLeftOut(it.path) }

        offline.markFolder(account, folders.first(), root)

        // A wave of large attachments must not hold up every small note.
        files.sortBy { it.sizeBytes }
        val total = files.size
        val tracker = FolderPinProgress(files, progress)
        val next = AtomicInteger()
        val lock = Mutex()
        val pending = mutableListOf<StagedPin>()
        var pendingBytes = 0L
        // Limit both extra cache space and manifest rewrites for large vaults.
        val batchSize = maxOf(64, total / 32)
        fun flush() {
            if (pending.isEmpty()) return
            try {
                if (active()) {
                    val installed = offline.installPinnedFiles(account, pending, mirrorRoot = root)
                    if (installed.size != pending.size) reconcile = true
                }
            } finally {
                pending.forEach { it.file.delete() }
                pending.clear()
                pendingBytes = 0L
            }
        }

        suspend fun process(item: DriveItem) {
            // Existing notes, including edits made during a previous attempt, go
            // through the three-way planner instead of being replaced here.
            if (offline.resolveMirrorPath(root, item.path).isFile) {
                lock.withLock {
                    reconcile = true
                    tracker.completed(item)
                }
                return
            }
            val download = try {
                coordinator.downloadPermits.withPermit {
                    currentCoroutineContext().ensureActive()
                    if (!active()) return
                    if (!connected()) throw DriveFailure("ERR_NO_VPN", "Waiting for Tailscale.", retryable = true)
                    stage(repository, item, tracker)
                }
            } catch (failure: DriveFailure) {
                // Something is wrong with this item only. Leave it to the sync pass that follows
                // instead of failing the whole folder.
                if (failure.status == 401 || failure.retryable && failure.code !in ITEM_FAILURES) throw failure
                lock.withLock {
                    reconcile = true
                    tracker.completed(item)
                }
                return
            }
            var staged = false
            try {
                lock.withLock {
                    pending += download
                    staged = true
                    pendingBytes += download.file.length()
                    if (pending.size >= batchSize || pendingBytes >= 16L * 1024 * 1024) flush()
                    tracker.completed(item)
                }
            } finally {
                if (!staged) download.file.delete()
            }
        }

        try {
            coroutineScope {
                repeat(minOf(coordinator.downloadConcurrency, total)) {
                    launch {
                        while (active()) {
                            ensureActive()
                            val item = files.getOrNull(next.getAndIncrement()) ?: break
                            process(item)
                        }
                    }
                }
            }
        } finally {
            // All workers have stopped. Persist completed files even on a network retry.
            flush()
        }
        ensureActive()
        if (!active()) return@withContext null
        offline.markFolderPinned(account, path, extraSyncedFolders = folders, mirrorRoot = root)
        FolderPinResult(total, reconcile)
    }

    private suspend fun stage(
        repository: TailDriveRepository,
        item: DriveItem,
        tracker: FolderPinProgress,
    ): StagedPin {
        val tmp = File.createTempFile("pin-", ".part", cacheDir)
        try {
            repository.download(item.path, tmp) { tracker.transferring(item, it) }
            currentCoroutineContext().ensureActive()
            val digest = tmp.digest()
            if (item.sha256 != null && !digest.hex.equals(item.sha256, ignoreCase = true)) {
                throw DriveFailure("ERR_CHANGED", "${item.path} changed during download.", retryable = true)
            }
            return StagedPin(item, tmp, digest.hex)
        } catch (failure: Throwable) {
            tmp.delete()
            throw failure
        }
    }

    private companion object {
        val ITEM_FAILURES = setOf("ERR_CHANGED", "ERR_NOT_FOUND", "ERR_DOWNLOAD_INTEGRITY")
    }
}
