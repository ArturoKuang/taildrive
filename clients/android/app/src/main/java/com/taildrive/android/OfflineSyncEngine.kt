package com.taildrive.android

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal data class OfflineSyncSummary(
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val deletedRemote: Int = 0,
    val deletedLocal: Int = 0,
    val conflicts: Int = 0,
    val skippedErrors: Int = 0,
    /** Why items were skipped, as "path: reason". Holds a few examples, not every item. */
    val problems: List<String> = emptyList(),
) {
    val totalChanges: Int get() = uploaded + downloaded + deletedRemote + deletedLocal + conflicts

    operator fun plus(other: OfflineSyncSummary): OfflineSyncSummary = OfflineSyncSummary(
        uploaded = uploaded + other.uploaded,
        downloaded = downloaded + other.downloaded,
        deletedRemote = deletedRemote + other.deletedRemote,
        deletedLocal = deletedLocal + other.deletedLocal,
        conflicts = conflicts + other.conflicts,
        skippedErrors = skippedErrors + other.skippedErrors,
        problems = (problems + other.problems).distinct().take(MAX_PROBLEMS),
    )

    /** Shown wherever the user looks for sync status. Null when everything is in sync. */
    fun problemMessage(): String? {
        if (skippedErrors == 0) return null
        val count = "$skippedErrors ${if (skippedErrors == 1) "item" else "items"} could not be synced"
        return problems.firstOrNull()?.let { "$count. $it" } ?: "$count."
    }

    fun formatMessage(): String {
        val parts = buildList {
            if (uploaded > 0) add("$uploaded uploaded")
            if (downloaded > 0) add("$downloaded downloaded")
            val deleted = deletedRemote + deletedLocal
            if (deleted > 0) add("$deleted removed")
            if (conflicts > 0) add("$conflicts conflict ${if (conflicts == 1) "copy" else "copies"}")
            if (skippedErrors > 0) add("$skippedErrors skipped")
        }
        return if (parts.isEmpty()) "Everything up to date" else "Synced · ${parts.joinToString(", ")}"
    }

    companion object {
        const val MAX_PROBLEMS = 3
    }
}

internal data class OfflineSyncState(
    val syncing: Boolean = false,
    val lastSyncedAt: Long? = null,
    val lastMessage: String? = null,
    val lastError: String? = null,
)

internal class OfflineSyncEngine(
    private val offline: OfflineStore,
    private val cacheDir: File,
    private val coordinator: TransferCoordinator = TransferCoordinator(),
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class CachedStamp(val size: Long, val mtimeMs: Long, val sha256: String)
    private data class LocalScanned(
        val path: String,
        val kind: SyncNodeKind,
        val file: File,
        val size: Long,
        val sha256: String?,
    )
    /** [unreadable] paths exist on the phone but cannot be read, so nothing may be concluded from them. */
    private class LocalScan(
        val entries: MutableMap<String, LocalScanned> = LinkedHashMap(),
        val unreadable: MutableMap<String, String> = ConcurrentHashMap(),
    ) {
        fun isUnreadable(path: String): Boolean =
            unreadable.isNotEmpty() && (path in unreadable || ancestorsOf(path).any { it in unreadable })
    }

    private val syncLock = Mutex()
    private val hashCache = ConcurrentHashMap<String, CachedStamp>()
    private val mutableState = MutableStateFlow<Map<String, OfflineSyncState>>(emptyMap())
    val states = mutableState.asStateFlow()

    suspend fun syncAccount(
        accountKey: String,
        repository: TailDriveRepository,
        onlyFolder: String? = null,
    ): OfflineSyncSummary = syncLock.withLock {
        setState(accountKey) { it.copy(syncing = true, lastError = null) }
        try {
            withContext(Dispatchers.IO) {
                offline.migrateToActiveMirrorIfNeeded(accountKey)
            }
            val index = withContext(Dispatchers.IO) { offline.load(accountKey) }
            val foldersToSync = if (onlyFolder != null) {
                val normalized = DrivePaths.normalize(onlyFolder)
                val root = index.pinnedAncestorOf(normalized) ?: normalized
                if (root in index.pinnedFolders) listOf(root) else listOf(normalized)
            } else {
                index.topLevelPinnedFolders()
            }
            val standaloneFiles = if (onlyFolder != null) {
                emptyList()
            } else {
                index.pinnedFiles.filter { index.pinnedAncestorOf(it) == null }.sorted()
            }

            if (foldersToSync.isEmpty() && standaloneFiles.isEmpty()) {
                val now = clockMs()
                setState(accountKey) {
                    it.copy(syncing = false, lastSyncedAt = now, lastMessage = "No offline folders to sync", lastError = null)
                }
                return@withLock OfflineSyncSummary()
            }

            val quotaBox = QuotaBox(repository.health().quota)
            var total = OfflineSyncSummary()

            for (folder in foldersToSync) {
                currentCoroutineContext().ensureActive()
                total += syncPinnedFolder(accountKey, repository, folder, quotaBox)
            }
            if (standaloneFiles.isNotEmpty()) {
                total += syncStandaloneFiles(accountKey, repository, standaloneFiles, quotaBox)
            }

            val now = clockMs()
            withContext(Dispatchers.IO) {
                offline.updateIndex(accountKey) { current ->
                    current.copy(
                        mirrorRoot = offline.activeMirrorRoot(accountKey).absolutePath,
                        lastSyncedAt = now,
                    )
                }
            }
            setState(accountKey) {
                it.copy(
                    syncing = false,
                    lastSyncedAt = now,
                    lastMessage = total.formatMessage(),
                    lastError = total.problemMessage(),
                )
            }
            total
        } catch (cancelled: CancellationException) {
            setState(accountKey) { it.copy(syncing = false) }
            throw cancelled
        } catch (failure: Exception) {
            setState(accountKey) {
                it.copy(syncing = false, lastError = failure.message ?: "Offline sync failed.")
            }
            throw failure
        }
    }

    private suspend fun syncPinnedFolder(
        accountKey: String,
        repository: TailDriveRepository,
        folderPath: String,
        quotaBox: QuotaBox,
    ): OfflineSyncSummary {
        var combined = OfflineSyncSummary()
        repeat(2) { passIndex ->
            val (summary, needsFollowUp) = runFolderSyncPass(accountKey, repository, folderPath, quotaBox)
            // The follow-up pass meets the same broken items again. Report only what is left.
            combined = combined.copy(skippedErrors = 0, problems = emptyList()) + summary
            if (!needsFollowUp || passIndex == 1) return combined
        }
        return combined
    }

    private suspend fun runFolderSyncPass(
        accountKey: String,
        repository: TailDriveRepository,
        folderPath: String,
        quotaBox: QuotaBox,
    ): Pair<OfflineSyncSummary, Boolean> = withContext(Dispatchers.IO) {
        val normalizedFolder = DrivePaths.normalize(folderPath)
        val prefix = "$normalizedFolder/"
        val remoteItems = ConcurrentHashMap(fetchRemoteSubtree(repository, normalizedFolder))
        val mirrorRoot = offline.activeMirrorRoot(accountKey)
        val localRootDir = offline.resolveMirrorPath(mirrorRoot, normalizedFolder)
        val index = offline.load(accountKey)
        val scan = if (localRootDir.exists()) {
            val knownPaths = remoteItems.keys + index.syncedFiles.keys + index.syncedFolders
            scanLocalSubtree(localRootDir, normalizedFolder, MirrorNames.aliases(knownPaths))
        } else {
            LocalScan()
        }
        val localItems = ConcurrentHashMap(scan.entries)
        remoteItems.keys.removeAll(scan::isUnreadable)

        // Safety guard: if the pinned folder vanished locally or lost every file at once (fresh or
        // cleared storage, a cleaner app) while still present remotely, re-hydrate what is missing
        // from remote instead of wiping the server copy. Hidden files do not count as "something
        // is left": file managers skip them, so an emptied Obsidian vault still has .obsidian.
        // Deleting some of the files still syncs as a delete.
        fun lostEvery(counts: (String) -> Boolean) =
            localItems.values.none { it.kind == SyncNodeKind.File && counts(it.path) } &&
                index.syncedFiles.keys.count { it.startsWith(prefix) && !scan.isUnreadable(it) && counts(it) } > 1
        val rehydrateMissing = remoteItems[normalizedFolder]?.isFolder == true &&
            (localItems.isEmpty() || lostEvery { true } || lostEvery { "/." !in it.removePrefix(normalizedFolder) })
        fun isForgotten(path: String) =
            rehydrateMissing && !localItems.containsKey(path) && !scan.isUnreadable(path)

        val baselineNodes = buildList {
            val filePaths = HashSet<String>()
            for ((path, base) in index.syncedFiles) {
                if (path == normalizedFolder || path.startsWith(prefix)) {
                    add(SyncNode(path, SyncNodeKind.File, base.sha256))
                    filePaths += path
                }
            }
            for (dir in index.syncedFolders) {
                if ((dir == normalizedFolder || dir.startsWith(prefix)) && dir !in filePaths) {
                    add(SyncNode(dir, SyncNodeKind.Folder, null))
                }
            }
        }.filterNot { scan.isUnreadable(it.path) || isForgotten(it.path) }

        val localNodes = localItems.values.map { SyncNode(it.path, it.kind, it.sha256) }
        val remoteNodes = remoteItems.values.mapNotNull { item ->
            if (item.isFolder) SyncNode(item.path, SyncNodeKind.Folder, null)
            else item.sha256?.let { SyncNode(item.path, SyncNodeKind.File, it) }
        }

        val actions = ThreeWaySyncPlanner.plan(localNodes, remoteNodes, baselineNodes)

        // Immediately record items already matching on both sides and prune absent baseline entries.
        val presentPaths = localItems.keys + remoteItems.keys
        fun isGone(path: String) =
            (path == normalizedFolder || path.startsWith(prefix)) && path !in presentPaths && !scan.isUnreadable(path)
        offline.updateIndex(accountKey) { current ->
            val nextEntries = LinkedHashMap(current.entries)
            val nextSyncedFiles = LinkedHashMap(current.syncedFiles)
            val nextSyncedFolders = LinkedHashSet(current.syncedFolders)

            // Prune stale baseline entries under this folder that exist nowhere.
            nextSyncedFiles.keys.removeAll(::isGone)
            nextSyncedFolders.removeAll(::isGone)
            nextEntries.keys.removeAll {
                (it == normalizedFolder || it.startsWith(prefix)) && !localItems.containsKey(it) && !scan.isUnreadable(it)
            }

            nextSyncedFiles.keys.removeAll { (it == normalizedFolder || it.startsWith(prefix)) && isForgotten(it) }
            nextSyncedFolders.removeAll { (it == normalizedFolder || it.startsWith(prefix)) && isForgotten(it) }

            val now = clockMs()
            for ((path, remote) in remoteItems) {
                val local = localItems[path] ?: continue
                if (remote.isFolder && local.kind == SyncNodeKind.Folder) {
                    nextSyncedFolders += path
                } else if (!remote.isFolder && local.kind == SyncNodeKind.File &&
                    remote.sha256 != null && local.sha256.equals(remote.sha256, ignoreCase = true)
                ) {
                    val sha = remote.sha256
                    nextSyncedFiles[path] = SyncBaselineFile(
                        sha256 = sha,
                        etag = remote.etag,
                        sizeBytes = remote.sizeBytes,
                        updatedAt = remote.updatedAt,
                        localSha256 = local.sha256,
                    )
                    nextEntries[path] = OfflineEntry(
                        item = remote,
                        localPath = local.file.absolutePath,
                        pinnedAt = nextEntries[path]?.pinnedAt ?: now,
                        localSha256 = local.sha256,
                    )
                }
            }
            current.copy(
                entries = nextEntries,
                syncedFiles = nextSyncedFiles,
                syncedFolders = nextSyncedFolders,
                mirrorRoot = mirrorRoot.absolutePath,
            )
        }

        val problems = ConcurrentLinkedQueue(scan.unreadable.map { (path, reason) -> "$path: $reason" })
        if (actions.isEmpty()) {
            return@withContext OfflineSyncSummary(skippedErrors = problems.size, problems = problems.toList()) to false
        }

        val unavailable = ConcurrentHashMap.newKeySet<String>().apply { addAll(scan.unreadable.keys) }
        val needsFollowUp = AtomicBoolean(false)
        val uploaded = AtomicInteger(0)
        val downloaded = AtomicInteger(0)
        val deletedRemote = AtomicInteger(0)
        val deletedLocal = AtomicInteger(0)
        val conflicts = AtomicInteger(0)
        fun skip(path: String, reason: String) {
            unavailable += path
            problems += "$path: $reason"
        }
        fun skip(path: String, failure: Throwable) = skip(path, failure.syncReason())

        val localStructural = mutableListOf<SyncPlanAction>()
        val remoteFoldersByDepth = TreeMap<Int, MutableList<SyncPlanAction>>()
        val uploadActions = mutableListOf<SyncPlanAction.Upload>()
        val downloadActions = mutableListOf<SyncPlanAction.Download>()
        val deletesByDepth = TreeMap<Int, MutableList<SyncPlanAction>>(compareByDescending { it })

        for (action in actions) {
            when (action) {
                is SyncPlanAction.CreateLocalFolder, is SyncPlanAction.Conflict -> localStructural += action
                is SyncPlanAction.CreateRemoteFolder ->
                    remoteFoldersByDepth.getOrPut(pathDepth(action.path)) { mutableListOf() } += action
                is SyncPlanAction.Upload -> uploadActions += action
                is SyncPlanAction.Download -> downloadActions += action
                is SyncPlanAction.DeleteLocal, is SyncPlanAction.DeleteRemote ->
                    deletesByDepth.getOrPut(pathDepth(action.path)) { mutableListOf() } += action
            }
        }

        // Wave A1: local folder creation & conflict preservation (serial top-down).
        for (action in localStructural) {
            ensureActive()
            val path = action.path
            if (hasAncestorIn(path, unavailable)) {
                unavailable += path
                continue
            }
            when (action) {
                is SyncPlanAction.CreateLocalFolder -> {
                    val target = offline.resolveMirrorPath(mirrorRoot, path)
                    if (target.exists() && !target.isDirectory) {
                        unavailable += path
                        needsFollowUp.set(true)
                        continue
                    }
                    if (!target.exists() && !target.mkdirs()) {
                        skip(path, "This phone could not create the folder.")
                        continue
                    }
                    localItems[path] = LocalScanned(path, SyncNodeKind.Folder, target, 0L, null)
                    offline.updateIndex(accountKey) { it.copy(syncedFolders = it.syncedFolders + path) }
                }
                is SyncPlanAction.Conflict -> {
                    val local = localItems[path]
                    if (local == null || !validateLocalUnchanged(local)) {
                        unavailable += path
                        needsFollowUp.set(true)
                        continue
                    }
                    try {
                        preserveLocalConflict(mirrorRoot, local, remoteItems.keys)
                        localItems.remove(path)
                        offline.updateIndex(accountKey) { current ->
                            current.copy(
                                entries = current.entries - path,
                                syncedFiles = current.syncedFiles - path,
                                syncedFolders = current.syncedFolders - path,
                            )
                        }
                        conflicts.incrementAndGet()
                        needsFollowUp.set(true)
                    } catch (failure: Exception) {
                        skip(path, failure)
                    }
                }
                else -> {}
            }
        }

        // Wave A2: remote folder creations top-down by depth.
        for ((_, wave) in remoteFoldersByDepth) {
            coroutineScope {
                wave.map { action ->
                    async(Dispatchers.IO) {
                        coordinator.uploadPermits.withPermit {
                            ensureActive()
                            val path = action.path
                            if (hasAncestorIn(path, unavailable)) {
                                unavailable += path
                                return@withPermit
                            }
                            val local = localItems[path]
                            if (local == null || !local.file.isDirectory) {
                                unavailable += path
                                return@withPermit
                            }
                            try {
                                val created = try {
                                    repository.createFolder(path)
                                } catch (failure: DriveFailure) {
                                    if (failure.code == "ERR_ALREADY_EXISTS") {
                                        DriveItem(
                                            id = "folder:$path",
                                            name = path.substringAfterLast('/'),
                                            path = path,
                                            type = "folder",
                                            sizeBytes = 0L,
                                            updatedAt = Instant.ofEpochMilli(clockMs()).toString(),
                                        )
                                    } else {
                                        throw failure
                                    }
                                }
                                remoteItems[path] = created
                                offline.updateIndex(accountKey) { it.copy(syncedFolders = it.syncedFolders + path) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: DriveFailure) {
                                if (failure.retryable || failure.status == 401) throw failure
                                skip(path, failure)
                            } catch (failure: Exception) {
                                skip(path, failure)
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        // Wave B: full-duplex parallel uploads AND downloads.
        val checkpoint = DownloadCheckpoint(accountKey, mirrorRoot)
        try { coroutineScope {
            val uploadJobs = uploadActions.map { action ->
                async(Dispatchers.IO) {
                    coordinator.uploadPermits.withPermit {
                        ensureActive()
                        val path = action.path
                        if (hasAncestorIn(path, unavailable)) {
                            unavailable += path
                            return@withPermit
                        }
                        val local = localItems[path]
                        if (local == null || local.kind != SyncNodeKind.File || !validateLocalUnchanged(local)) {
                            unavailable += path
                            needsFollowUp.set(true)
                            return@withPermit
                        }
                        val existingRemote = remoteItems[path]
                        val oldSize = existingRemote?.sizeBytes ?: 0L
                        val growth = (local.size - oldSize).coerceAtLeast(0L)
                        if (!quotaBox.tryReserve(growth)) {
                            skip(path, "Not enough space left in TailDrive.")
                            return@withPermit
                        }
                        try {
                            val mime = LocalMirrorAccess.inferMimeType(local.file.name, existingRemote?.mime)
                                .takeUnless { it == "*/*" }
                            val digest = Digest(local.size, checkNotNull(local.sha256))
                            val result = repository.upload(
                                path = path,
                                source = UploadSource(local.file, digest, mime),
                                progress = {},
                                ifMatch = existingRemote?.etag,
                            )
                            quotaBox.commit(growth, result.quota)
                            remoteItems[path] = result.item
                            val now = clockMs()
                            val remoteSha = result.item.sha256 ?: digest.hex
                            offline.updateIndex(accountKey) { current ->
                                current.copy(
                                    entries = current.entries + (
                                        path to OfflineEntry(
                                            item = result.item,
                                            localPath = local.file.absolutePath,
                                            pinnedAt = current.entries[path]?.pinnedAt ?: now,
                                            localSha256 = digest.hex,
                                        )
                                    ),
                                    syncedFiles = current.syncedFiles + (
                                        path to SyncBaselineFile(
                                            sha256 = remoteSha,
                                            etag = result.item.etag,
                                            sizeBytes = result.item.sizeBytes,
                                            updatedAt = result.item.updatedAt,
                                            localSha256 = digest.hex,
                                        )
                                    ),
                                    mirrorRoot = mirrorRoot.absolutePath,
                                )
                            }
                            uploaded.incrementAndGet()
                        } catch (cancelled: CancellationException) {
                            quotaBox.release(growth)
                            throw cancelled
                        } catch (failure: DriveFailure) {
                            quotaBox.release(growth)
                            if (failure.isLostRace) {
                                runCatching {
                                    val winner = if (existingRemote == null) repository.find(path) else null
                                    if (existingRemote == null && winner == null) {
                                        skip(path, "Another device is still uploading this file.")
                                    } else if (winner != null && winner.sha256.equals(local.sha256, ignoreCase = true)) {
                                        unavailable += path
                                        needsFollowUp.set(true)
                                    } else if (validateLocalUnchanged(local)) {
                                        preserveLocalConflict(mirrorRoot, local, remoteItems.keys)
                                        localItems.remove(path)
                                        offline.updateIndex(accountKey) { current ->
                                            current.copy(
                                                entries = current.entries - path,
                                                syncedFiles = current.syncedFiles - path,
                                            )
                                        }
                                        conflicts.incrementAndGet()
                                        needsFollowUp.set(true)
                                    }
                                }.onFailure {
                                    if (it is CancellationException) throw it
                                    skip(path, it)
                                }
                            } else if (failure.retryable || failure.status == 401) {
                                throw failure
                            } else {
                                skip(path, failure)
                            }
                        } catch (failure: Exception) {
                            quotaBox.release(growth)
                            skip(path, failure)
                        }
                    }
                }
            }

            val downloadJobs = downloadActions.map { action ->
                async(Dispatchers.IO) {
                    coordinator.downloadPermits.withPermit {
                        ensureActive()
                        val path = action.path
                        if (hasAncestorIn(path, unavailable)) {
                            unavailable += path
                            return@withPermit
                        }
                        val remote = remoteItems[path]
                        val expectedRemoteSha = remote?.sha256
                        if (remote == null || remote.isFolder || expectedRemoteSha == null) {
                            unavailable += path
                            return@withPermit
                        }
                        val expectedLocal = localItems[path]
                        cacheDir.mkdirs()
                        val tmp = File.createTempFile("sync-dl-", ".part", cacheDir)
                        try {
                            repository.download(path, tmp)
                            val downloadedSha = tmp.digest().hex
                            if (!downloadedSha.equals(expectedRemoteSha, ignoreCase = true)) {
                                needsFollowUp.set(true)
                                unavailable += path
                                return@withPermit
                            }
                            val target = offline.resolveMirrorPath(mirrorRoot, path)
                            // TOCTOU check: never overwrite if user edited local file while downloading.
                            if (!validateTargetBeforeOverwrite(target, expectedLocal)) {
                                val twin = localItems.keys.firstOrNull { it != path && it.equals(path, ignoreCase = true) }
                                if (expectedLocal == null && twin != null) {
                                    skip(path, "Android cannot tell its name from ${twin.substringAfterLast('/')}.")
                                    return@withPermit
                                }
                                unavailable += path
                                needsFollowUp.set(true)
                                return@withPermit
                            }
                            installFileAtomically(tmp, target)
                            val installedSize = target.length()
                            localItems[path] = LocalScanned(path, SyncNodeKind.File, target, installedSize, downloadedSha)
                            cacheStamp(target, installedSize, downloadedSha)
                            checkpoint.add(remote, target, downloadedSha, expectedRemoteSha)
                            downloaded.incrementAndGet()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: DriveFailure) {
                            if (failure.retryable || failure.status == 401) throw failure
                            skip(path, failure)
                        } catch (failure: Exception) {
                            skip(path, failure)
                        } finally {
                            tmp.delete()
                        }
                    }
                }
            }

            (uploadJobs + downloadJobs).awaitAll()
        } } finally {
            checkpoint.flush()
        }

        // Wave C: bottom-up deletes by depth (deepest children first).
        for ((_, wave) in deletesByDepth) {
            val remoteDeletes = mutableListOf<SyncPlanAction.DeleteRemote>()
            for (action in wave) {
                ensureActive()
                val path = action.path
                if (hasDescendantIn(path, unavailable)) {
                    unavailable += path
                    continue
                }
                when (action) {
                    is SyncPlanAction.DeleteLocal -> {
                        val local = localItems[path]
                        if (local == null || !validateLocalUnchanged(local)) {
                            unavailable += path
                            needsFollowUp.set(true)
                            continue
                        }
                        if (local.kind == SyncNodeKind.Folder) {
                            val remaining = local.file.listFiles().orEmpty()
                                .filterNot { isDisposableMirrorName(it.name) }
                            if (remaining.isNotEmpty()) {
                                unavailable += path
                                needsFollowUp.set(true)
                                continue
                            }
                            local.file.listFiles().orEmpty()
                                .filter { isDisposableMirrorName(it.name) }
                                .forEach { it.delete() }
                        }
                        if (!local.file.exists() || local.file.delete()) {
                            localItems.remove(path)
                            hashCache.remove(local.file.absolutePath)
                            offline.updateIndex(accountKey) { current ->
                                val nextPinned = if (path == normalizedFolder) {
                                    current.pinnedFolders - normalizedFolder
                                } else {
                                    current.pinnedFolders
                                }
                                current.copy(
                                    entries = current.entries - path,
                                    pinnedFolders = nextPinned,
                                    syncedFiles = current.syncedFiles - path,
                                    syncedFolders = current.syncedFolders - path,
                                )
                            }
                            deletedLocal.incrementAndGet()
                        } else {
                            skip(path, "This phone could not delete the local copy.")
                        }
                    }
                    is SyncPlanAction.DeleteRemote -> remoteDeletes += action
                    else -> {}
                }
            }

            if (remoteDeletes.isNotEmpty()) {
                coroutineScope {
                    remoteDeletes.map { action ->
                        async(Dispatchers.IO) {
                            coordinator.uploadPermits.withPermit {
                                ensureActive()
                                val path = action.path
                                if (hasDescendantIn(path, unavailable)) {
                                    unavailable += path
                                    return@withPermit
                                }
                                val planned = remoteItems[path]
                                val target = offline.resolveMirrorPath(mirrorRoot, path)
                                if (planned == null || target.exists()) {
                                    unavailable += path
                                    needsFollowUp.set(true)
                                    return@withPermit
                                }
                                try {
                                    val newQuota = try {
                                        repository.deleteUnchanged(planned)
                                    } catch (failure: DriveFailure) {
                                        when {
                                            failure.status == 404 || failure.code == "ERR_NOT_FOUND" -> null
                                            // Another device added to the folder or replaced this version.
                                            failure.status == 409 && failure.code == "ERR_NOT_EMPTY" ||
                                                failure.isLostRace -> {
                                                unavailable += path
                                                needsFollowUp.set(true)
                                                return@withPermit
                                            }
                                            else -> throw failure
                                        }
                                    }
                                    if (newQuota != null) quotaBox.update(newQuota)
                                    remoteItems.remove(path)
                                    offline.updateIndex(accountKey) { current ->
                                        current.copy(
                                            entries = current.entries - path,
                                            syncedFiles = current.syncedFiles - path,
                                            syncedFolders = current.syncedFolders - path,
                                        )
                                    }
                                    deletedRemote.incrementAndGet()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: DriveFailure) {
                                    if (failure.retryable || failure.status == 401) throw failure
                                    skip(path, failure)
                                } catch (failure: Exception) {
                                    skip(path, failure)
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        }

        OfflineSyncSummary(
            uploaded = uploaded.get(),
            downloaded = downloaded.get(),
            deletedRemote = deletedRemote.get(),
            deletedLocal = deletedLocal.get(),
            conflicts = conflicts.get(),
            skippedErrors = problems.size,
            problems = problems.take(OfflineSyncSummary.MAX_PROBLEMS),
        ) to needsFollowUp.get()
    }

    private suspend fun syncStandaloneFiles(
        accountKey: String,
        repository: TailDriveRepository,
        paths: List<String>,
        quotaBox: QuotaBox,
    ): OfflineSyncSummary = withContext(Dispatchers.IO) {
        val mirrorRoot = offline.activeMirrorRoot(accountKey)
        val remoteByPath = HashMap<String, DriveItem>()
        for (path in paths.distinctBy { it.substringBeforeLast('/', "") }) {
            ensureActive()
            for (item in repository.listSiblings(path)) remoteByPath[item.path] = item
        }

        var uploaded = 0
        var downloaded = 0
        var deletedLocal = 0
        var conflicts = 0
        val problems = mutableListOf<String>()

        suspend fun keepBoth(path: String, localFile: File, liveSha: String, remote: DriveItem) {
            val scanned = LocalScanned(path, SyncNodeKind.File, localFile, localFile.length(), liveSha)
            val siblingPath = preserveLocalConflict(mirrorRoot, scanned, remoteByPath.keys)
            downloadStandalone(accountKey, repository, mirrorRoot, remote)
            val siblingFile = offline.resolveMirrorPath(mirrorRoot, siblingPath)
            if (siblingFile.isFile) {
                val sibSha = hashFileCached(siblingFile)
                uploadStandalone(accountKey, repository, mirrorRoot, siblingPath, siblingFile, sibSha, null, quotaBox, pin = false)
            }
            conflicts++
            downloaded++
        }

        suspend fun uploadOrKeepBoth(path: String, localFile: File, liveSha: String, remote: DriveItem?) {
            try {
                uploadStandalone(accountKey, repository, mirrorRoot, path, localFile, liveSha, remote, quotaBox)
                uploaded++
            } catch (failure: DriveFailure) {
                if (!failure.isLostRace) throw failure
                val winner = repository.find(path)
                // Without a file to compare with, leave the local one for the next sync.
                if (winner?.sha256 == null) throw failure
                if (winner.sha256.equals(liveSha, ignoreCase = true)) {
                    recordSyncedFile(accountKey, mirrorRoot, winner, localFile, liveSha)
                } else {
                    keepBoth(path, localFile, liveSha, winner)
                }
            }
        }

        for (rawPath in paths) {
            ensureActive()
            val path = DrivePaths.normalize(rawPath)
            val index = offline.load(accountKey)
            val baseline = index.syncedFiles[path]
            val remote = remoteByPath[path]?.takeUnless { it.isFolder }
            val localFile = offline.resolveMirrorPath(mirrorRoot, path)
            val localExists = localFile.isFile

            try {
                when {
                    !localExists && remote != null -> {
                        // Safety guard for standalone pinned files: re-download instead of deleting remote.
                        downloadStandalone(accountKey, repository, mirrorRoot, remote)
                        downloaded++
                    }
                    !localExists && remote == null -> {
                        offline.updateIndex(accountKey) { current ->
                            current.copy(
                                entries = current.entries - path,
                                pinnedFiles = current.pinnedFiles - path,
                                syncedFiles = current.syncedFiles - path,
                            )
                        }
                    }
                    localExists && remote == null -> {
                        val liveSha = hashFileCached(localFile)
                        if (baseline != null && liveSha.equals(baseline.sha256, ignoreCase = true)) {
                            localFile.delete()
                            hashCache.remove(localFile.absolutePath)
                            offline.updateIndex(accountKey) { current ->
                                current.copy(
                                    entries = current.entries - path,
                                    pinnedFiles = current.pinnedFiles - path,
                                    syncedFiles = current.syncedFiles - path,
                                )
                            }
                            deletedLocal++
                        } else {
                            uploadOrKeepBoth(path, localFile, liveSha, remote = null)
                        }
                    }
                    localExists && remote != null -> {
                        val liveSha = hashFileCached(localFile)
                        val remoteSha = remote.sha256
                        if (remoteSha != null && liveSha.equals(remoteSha, ignoreCase = true)) {
                            recordSyncedFile(accountKey, mirrorRoot, remote, localFile, liveSha)
                        } else if (baseline != null && remoteSha != null && baseline.sha256.equals(remoteSha, ignoreCase = true)) {
                            uploadOrKeepBoth(path, localFile, liveSha, remote)
                        } else if (baseline != null && liveSha.equals(baseline.sha256, ignoreCase = true)) {
                            val expected = LocalScanned(path, SyncNodeKind.File, localFile, localFile.length(), liveSha)
                            downloadStandalone(accountKey, repository, mirrorRoot, remote, expected)
                            downloaded++
                        } else {
                            keepBoth(path, localFile, liveSha, remote)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: DriveFailure) {
                if (failure.retryable || failure.status == 401) throw failure
                problems += "$path: ${failure.syncReason()}"
            } catch (failure: Exception) {
                problems += "$path: ${failure.syncReason()}"
            }
        }

        OfflineSyncSummary(
            uploaded = uploaded,
            downloaded = downloaded,
            deletedLocal = deletedLocal,
            conflicts = conflicts,
            skippedErrors = problems.size,
            problems = problems.take(OfflineSyncSummary.MAX_PROBLEMS),
        )
    }

    private suspend fun downloadStandalone(
        accountKey: String,
        repository: TailDriveRepository,
        mirrorRoot: File,
        remote: DriveItem,
        expected: LocalScanned? = null,
    ) {
        cacheDir.mkdirs()
        val tmp = File.createTempFile("sync-pin-", ".part", cacheDir)
        try {
            repository.download(remote.path, tmp)
            val downloadedSha = tmp.digest().hex
            val target = offline.resolveMirrorPath(mirrorRoot, remote.path)
            installFileAtomically(tmp, target, replace = expected != null) {
                if (!validateTargetBeforeOverwrite(target, expected)) {
                    hashCache.remove(target.absolutePath)
                    throw java.io.IOException("Offline file changed during download. Retry sync.")
                }
            }
            cacheStamp(target, target.length(), downloadedSha)
            recordSyncedFile(accountKey, mirrorRoot, remote, target, downloadedSha)
        } finally {
            tmp.delete()
        }
    }

    private suspend fun uploadStandalone(
        accountKey: String,
        repository: TailDriveRepository,
        mirrorRoot: File,
        path: String,
        localFile: File,
        liveSha: String,
        existingRemote: DriveItem?,
        quotaBox: QuotaBox,
        pin: Boolean = true,
    ) {
        val growth = (localFile.length() - (existingRemote?.sizeBytes ?: 0L)).coerceAtLeast(0L)
        if (!quotaBox.tryReserve(growth)) {
            throw DriveFailure("ERR_QUOTA_EXCEEDED", "Storage limit reached.", 507)
        }
        try {
            if (existingRemote == null) ensureRemoteParents(repository, path)
            val mime = LocalMirrorAccess.inferMimeType(localFile.name, existingRemote?.mime).takeUnless { it == "*/*" }
            val result = repository.upload(
                path = path,
                source = UploadSource(localFile, Digest(localFile.length(), liveSha), mime),
                progress = {},
                ifMatch = existingRemote?.etag,
            )
            quotaBox.commit(growth, result.quota)
            if (pin) {
                recordSyncedFile(accountKey, mirrorRoot, result.item, localFile, liveSha)
            }
        } catch (failure: Throwable) {
            quotaBox.release(growth)
            throw failure
        }
    }

    private fun recordSyncedFile(
        accountKey: String,
        mirrorRoot: File,
        remote: DriveItem,
        localFile: File,
        localSha: String,
    ) {
        val now = clockMs()
        offline.updateIndex(accountKey) { current ->
            current.copy(
                entries = current.entries + (
                    remote.path to OfflineEntry(
                        item = remote,
                        localPath = localFile.absolutePath,
                        pinnedAt = current.entries[remote.path]?.pinnedAt ?: now,
                        localSha256 = localSha,
                    )
                ),
                syncedFiles = current.syncedFiles + (
                    remote.path to SyncBaselineFile(
                        sha256 = remote.sha256 ?: localSha,
                        etag = remote.etag,
                        sizeBytes = remote.sizeBytes,
                        updatedAt = remote.updatedAt,
                        localSha256 = localSha,
                    )
                ),
                mirrorRoot = mirrorRoot.absolutePath,
            )
        }
    }

    private suspend fun ensureRemoteParents(repository: TailDriveRepository, path: String) {
        for (ancestor in ancestorsOf(path)) {
            try {
                repository.createFolder(ancestor)
            } catch (failure: DriveFailure) {
                if (failure.code != "ERR_ALREADY_EXISTS") throw failure
            }
        }
    }

    private suspend fun fetchRemoteSubtree(
        repository: TailDriveRepository,
        folderPath: String,
    ): MutableMap<String, DriveItem> {
        val result = ConcurrentHashMap<String, DriveItem>()
        val parent = folderPath.substringBeforeLast('/', "")
        val parentItems = try {
            repository.listAll(parent)
        } catch (failure: DriveFailure) {
            if (failure.status == 404 || failure.code == "ERR_NOT_FOUND") emptyList() else throw failure
        }
        val rootItem = parentItems.firstOrNull { it.path == folderPath } ?: return LinkedHashMap()
        result[rootItem.path] = rootItem
        if (!rootItem.isFolder) return LinkedHashMap(result)

        val sem = Semaphore(4)
        suspend fun walk(dirPath: String) {
            val children = sem.withPermit {
                try {
                    repository.listAll(dirPath)
                } catch (failure: DriveFailure) {
                    if (failure.status == 404 || failure.code == "ERR_NOT_FOUND") emptyList() else throw failure
                }
            }
            val subfolders = mutableListOf<String>()
            for (child in children) {
                if (isIgnoredMirrorName(child.name)) continue
                result[child.path] = child
                if (child.isFolder) subfolders += child.path
            }
            if (subfolders.isNotEmpty()) {
                coroutineScope {
                    subfolders.map { sub -> async(Dispatchers.IO) { walk(sub) } }.awaitAll()
                }
            }
        }
        walk(folderPath)
        return LinkedHashMap(result)
    }

    private suspend fun scanLocalSubtree(
        rootDir: File,
        rootDrivePath: String,
        aliases: Map<String, String>,
    ): LocalScan = withContext(Dispatchers.IO) {
        val scan = LocalScan()
        val entries = scan.entries
        val filesToHash = mutableListOf<Pair<String, File>>()

        if (Files.isSymbolicLink(rootDir.toPath())) return@withContext scan
        if (rootDir.isFile) {
            val len = rootDir.length()
            val sha = hashFileCached(rootDir)
            entries[rootDrivePath] = LocalScanned(rootDrivePath, SyncNodeKind.File, rootDir, len, sha)
            return@withContext scan
        }
        if (!rootDir.isDirectory) return@withContext scan

        entries[rootDrivePath] = LocalScanned(rootDrivePath, SyncNodeKind.Folder, rootDir, 0L, null)
        val queue = ArrayDeque<Pair<String, File>>()
        queue.add(rootDrivePath to rootDir)

        while (queue.isNotEmpty()) {
            ensureActive()
            val (parentPath, dir) = queue.removeFirst()
            val children = dir.listFiles()
            if (children == null) {
                // Not the same as empty: treating it as empty would delete the server copy.
                entries.remove(parentPath)
                scan.unreadable[parentPath] = "This phone could not read the folder."
                continue
            }
            for (child in children) {
                if (isIgnoredMirrorName(child.name)) {
                    if (isAbandonedMirrorTemp(child)) child.delete()
                    continue
                }
                if (Files.isSymbolicLink(child.toPath())) continue
                val alias = aliases["$parentPath/${child.name}"]
                val childPath = alias ?: runCatching { DrivePaths.child(parentPath, child.name) }.getOrNull() ?: continue
                // Older versions created folders that Android then refused to fill. Once the safely
                // named folder exists, drop that empty shell so it is not taken for a second folder.
                if (!MirrorNames.isStorable(child.name) && File(dir, MirrorNames.safeName(child.name)).isDirectory &&
                    child.isDirectory && child.delete()
                ) continue
                if (child.isDirectory) {
                    entries[childPath] = LocalScanned(childPath, SyncNodeKind.Folder, child, 0L, null)
                    queue.add(childPath to child)
                } else if (child.isFile) {
                    val len = child.length()
                    val cached = cachedStampIfClean(child, len)
                    if (cached != null) {
                        entries[childPath] = LocalScanned(childPath, SyncNodeKind.File, child, len, cached)
                    } else {
                        filesToHash += childPath to child
                    }
                } else if (!Files.notExists(child.toPath())) {
                    scan.unreadable[childPath] = "This phone could not read the file."
                }
            }
        }

        // Reconciliation after a resumed pin can include every note in a vault.
        // Keep only four hash jobs alive, independent of the number of files.
        val next = AtomicInteger()
        coroutineScope {
            List(minOf(4, filesToHash.size)) {
                async {
                    while (true) {
                        ensureActive()
                        val (path, file) = filesToHash.getOrNull(next.getAndIncrement()) ?: break
                        val digest = try {
                            file.digest()
                        } catch (failure: IOException) {
                            if (!Files.notExists(file.toPath())) scan.unreadable[path] = failure.syncReason()
                            continue
                        }
                        cacheStamp(file, digest.bytes, digest.hex)
                        synchronized(entries) {
                            entries[path] = LocalScanned(path, SyncNodeKind.File, file, digest.bytes, digest.hex)
                        }
                    }
                }
            }.awaitAll()
        }
        scan
    }

    private fun cachedStampIfClean(file: File, currentLen: Long): String? {
        val mtime = file.lastModified()
        val now = clockMs()
        if (abs(now - mtime) < RACY_CLEAN_WINDOW_MS) return null
        val stamp = hashCache[file.absolutePath] ?: return null
        return if (stamp.size == currentLen && stamp.mtimeMs == mtime) stamp.sha256 else null
    }

    private fun hashFileCached(file: File): String {
        val len = file.length()
        cachedStampIfClean(file, len)?.let { return it }
        val sha = file.digest().hex
        cacheStamp(file, len, sha)
        return sha
    }

    private fun cacheStamp(file: File, size: Long, sha: String) {
        hashCache[file.absolutePath] = CachedStamp(size, file.lastModified(), sha)
    }

    private fun validateLocalUnchanged(entry: LocalScanned): Boolean {
        if (Files.isSymbolicLink(entry.file.toPath())) return false
        return when (entry.kind) {
            SyncNodeKind.Folder -> entry.file.isDirectory
            SyncNodeKind.File -> {
                if (!entry.file.isFile) return false
                val liveSha = runCatching { entry.file.digest().hex }.getOrNull() ?: return false
                liveSha.equals(entry.sha256, ignoreCase = true)
            }
        }
    }

    private fun validateTargetBeforeOverwrite(target: File, expected: LocalScanned?): Boolean {
        if (Files.isSymbolicLink(target.toPath())) return false
        if (expected == null) return !target.exists()
        return validateLocalUnchanged(expected)
    }

    private fun preserveLocalConflict(
        mirrorRoot: File,
        local: LocalScanned,
        occupiedRemotePaths: Set<String>,
    ): String {
        val ts = SYNC_CONFLICT_TIME.format(Instant.ofEpochMilli(clockMs()))
        for (attempt in 0 until 100) {
            val tag = if (attempt == 0) ts else "$ts-$attempt"
            val siblingPath = DrivePaths.conflict(local.path, "android", tag)
            if (siblingPath in occupiedRemotePaths) continue
            val siblingFile = offline.resolveMirrorPath(mirrorRoot, siblingPath)
            if (siblingFile.exists()) continue
            siblingFile.parentFile?.mkdirs()
            Files.move(local.file.toPath(), siblingFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            hashCache.remove(local.file.absolutePath)
            return siblingPath
        }
        throw DriveFailure("ERR_CONFLICT", "No available conflict filename for ${local.path}.")
    }

    private fun setState(accountKey: String, transform: (OfflineSyncState) -> OfflineSyncState) {
        val current = mutableState.value[accountKey] ?: OfflineSyncState()
        mutableState.value = mutableState.value + (accountKey to transform(current))
    }

    /**
     * Records finished downloads in groups, because every index update rewrites the whole manifest.
     * A crash before a flush is harmless: the next scan finds identical files on both sides.
     */
    private inner class DownloadCheckpoint(private val accountKey: String, private val mirrorRoot: File) {
        private val entries = LinkedHashMap<String, OfflineEntry>()
        private val baselines = LinkedHashMap<String, SyncBaselineFile>()
        private var lastFlush = clockMs()

        @Synchronized
        fun add(remote: DriveItem, target: File, localSha: String, remoteSha: String) {
            val now = clockMs()
            entries[remote.path] = OfflineEntry(remote, target.absolutePath, now, localSha)
            baselines[remote.path] = SyncBaselineFile(remoteSha, remote.etag, remote.sizeBytes, remote.updatedAt, localSha)
            if (entries.size >= CHECKPOINT_FILES || now - lastFlush >= CHECKPOINT_MS) flush()
        }

        @Synchronized
        fun flush() {
            lastFlush = clockMs()
            if (entries.isEmpty()) return
            offline.updateIndex(accountKey) { current ->
                val added = entries.mapValues { (path, entry) ->
                    entry.copy(pinnedAt = current.entries[path]?.pinnedAt ?: entry.pinnedAt)
                }
                current.copy(
                    entries = current.entries + added,
                    syncedFiles = current.syncedFiles + baselines,
                    mirrorRoot = mirrorRoot.absolutePath,
                )
            }
            entries.clear()
            baselines.clear()
        }
    }

    private class QuotaBox(initial: Quota) {
        private val lock = Any()
        private var quota: Quota = initial
        private var reserved: Long = 0L

        fun tryReserve(growth: Long): Boolean = synchronized(lock) {
            if (growth <= 0L) return true
            val available = (quota.remainingBytes - reserved).coerceAtLeast(0L)
            if (growth > available) return false
            reserved += growth
            true
        }

        fun commit(growth: Long, updated: Quota) = synchronized(lock) {
            reserved = (reserved - growth).coerceAtLeast(0L)
            quota = updated
        }

        fun release(growth: Long) = synchronized(lock) {
            reserved = (reserved - growth).coerceAtLeast(0L)
        }

        fun update(updated: Quota) = synchronized(lock) {
            quota = updated
        }
    }

    private companion object {
        const val RACY_CLEAN_WINDOW_MS = 2000L
        const val CHECKPOINT_FILES = 64
        const val CHECKPOINT_MS = 2000L
        val SYNC_CONFLICT_TIME: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    }
}

private fun Throwable.syncReason(): String = when (this) {
    is DriveFailure -> message
    is java.nio.file.FileSystemException -> reason
    else -> message?.substringAfterLast(": ")
}.orEmpty().ifBlank { javaClass.simpleName }

private fun hasAncestorIn(path: String, set: Set<String>): Boolean =
    ancestorsOf(path).any { it in set }

private fun hasDescendantIn(path: String, set: Set<String>): Boolean {
    val prefix = "$path/"
    return set.any { it.startsWith(prefix) }
}

internal fun DriveServices.scheduleOfflineSync(connection: Connection, runNow: Boolean = false) {
    val name = offlineSyncWorkName(connection.accountKey)
    val constraints = Constraints(requiredNetworkType = NetworkType.CONNECTED)
    val data = workDataOf("account" to connection.accountKey)
    work.enqueueUniquePeriodicWork(
        name,
        ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<OfflineSyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setInputData(data)
            .build(),
    )
    if (runNow) {
        val immediate = OneTimeWorkRequestBuilder<OfflineSyncWorker>()
            .setConstraints(constraints)
            .setInputData(data)
            .build()
        work.enqueueUniqueWork("$name-now", ExistingWorkPolicy.KEEP, immediate)
    }
}

internal fun DriveServices.stopOfflineSync(accountKey: String) {
    val name = offlineSyncWorkName(accountKey)
    work.cancelUniqueWork(name)
    work.cancelUniqueWork("$name-now")
}

private fun offlineSyncWorkName(accountKey: String) = "offline-sync-$accountKey"

internal class OfflineSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val drive = context.drive

    override suspend fun getForegroundInfo(): ForegroundInfo = BackgroundNotifications.foregroundInfo(
        context = applicationContext,
        notificationId = BackgroundNotifications.NOTIFICATION_ID_OFFLINE_SYNC,
        title = "Syncing offline folders",
        text = "Checking for local and remote changes…",
        indeterminate = true,
    )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val account = inputData.getString("account") ?: return@withContext Result.failure()
        val connection = drive.activeConnection()
        if (connection?.accountKey != account) return@withContext Result.success()
        val index = drive.offline.load(account)
        if (!index.hasPinnedTargets) {
            drive.stopOfflineSync(account)
            return@withContext Result.success()
        }
        if (drive.network.current() != NetworkState.Connected) return@withContext Result.retry()
        trySetForeground(getForegroundInfo())
        try {
            val repository = drive.repositories.open(connection)
            drive.offlineSync.syncAccount(account, repository)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val connected = drive.network.current() == NetworkState.Connected
            if (shouldRetryBackgroundFailure(failure, connected, runAttemptCount)) Result.retry() else Result.success()
        }
    }
}
