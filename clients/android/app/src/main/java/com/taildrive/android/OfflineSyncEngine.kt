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
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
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
    /** A few failures as "path: reason". Keep notices separate even across folders and passes. */
    val problems: List<String> = emptyList(),
    val pendingSaveNotices: List<String> = emptyList(),
    /** Folders that had lost their files on the phone and got them back from the server. */
    val restoredFolders: Set<String> = emptySet(),
) {
    val totalChanges: Int get() = uploaded + downloaded + deletedRemote + deletedLocal + conflicts

    operator fun plus(other: OfflineSyncSummary): OfflineSyncSummary = OfflineSyncSummary(
        uploaded = uploaded + other.uploaded,
        downloaded = downloaded + other.downloaded,
        deletedRemote = deletedRemote + other.deletedRemote,
        deletedLocal = deletedLocal + other.deletedLocal,
        conflicts = conflicts + other.conflicts,
        skippedErrors = skippedErrors + other.skippedErrors,
        problems = (problems + other.problems).examples(),
        pendingSaveNotices = (pendingSaveNotices + other.pendingSaveNotices).examples(),
        restoredFolders = restoredFolders + other.restoredFolders,
    )

    fun withoutProblems() = copy(skippedErrors = 0, problems = emptyList(), pendingSaveNotices = emptyList())

    /** Shown wherever the user looks for sync status. Null when everything is in sync. */
    fun problemMessage(): String? {
        if (skippedErrors == 0) return null
        val count = "$skippedErrors ${if (skippedErrors == 1) "item" else "items"} could not be synced"
        val detail = problems.firstOrNull() ?: pendingSaveNotices.firstOrNull()
        return detail?.let { "$count. $it" } ?: "$count."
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

// Scans and parallel transfers can report the same failures in different orders.
private fun Collection<String>.examples() = distinct().sorted().take(OfflineSyncSummary.MAX_PROBLEMS)

/** The server has no trash, so an emptied folder comes back. The user has to know why, and how to empty it. */
internal fun restoredMessage(folders: Set<String>): String? {
    if (folders.isEmpty()) return null
    val names = folders.sorted().map { it.substringAfterLast('/') }
    val list = if (names.size == 1) names.single() else "${names.dropLast(1).joinToString(", ")} and ${names.last()}"
    return "Files of $list were missing on this phone, so TailDrive restored them from the server. " +
        "To delete files for good, delete them in the TailDrive app."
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
    private class LocalScan {
        val entries = LinkedHashMap<String, LocalScanned>()

        /** Paths that exist on the phone in an unknown state, so nothing may be concluded from them. */
        val uncertain: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Missing paths that might still be saved under an Android .pending name. */
        val pendingSaves = mutableSetOf<String>()

        /** Why an item cannot be synced, by path. */
        val problems = ConcurrentHashMap<String, String>()

        /** Those items as "path@modified". One that was not there before may be a file missing elsewhere. */
        val unsyncable: MutableSet<String> = ConcurrentHashMap.newKeySet()

        fun isUncertain(path: String): Boolean =
            uncertain.isNotEmpty() && (path in uncertain || ancestorsOf(path).any { it in uncertain })

        fun addUnreadable(path: String, file: File, reason: String) {
            uncertain += path
            addUnsyncable(path, file, reason)
        }

        fun addUnsyncable(path: String, file: File, reason: String) {
            problems[path] = reason
            unsyncable += "$path@${file.lastModified()}"
        }
    }

    /** [missing] files and folders are gone on the phone, but the server copy waits for another look. */
    private class FolderPass(
        val summary: OfflineSyncSummary,
        val needsFollowUp: Boolean,
        val missing: Set<String> = emptySet(),
        val unsyncable: Set<String> = emptySet(),
    )

    private class LocalFileChanged : IOException("The file changed during the download.")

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
            val total = syncMirror(accountKey, repository, onlyFolder)
            val now = clockMs()
            if (total != null) {
                withContext(Dispatchers.IO) {
                    offline.updateIndex(accountKey) { it.copy(lastSyncedAt = now).withoutExpiredUploads(now) }
                }
            }
            setState(accountKey) {
                it.copy(
                    syncing = false,
                    lastSyncedAt = now,
                    lastMessage = total?.formatMessage() ?: "No offline folders to sync",
                    lastError = total?.problemMessage(),
                )
            }
            total ?: OfflineSyncSummary()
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

    /**
     * Syncs everything below one mirror root. If the user allows or revokes file access meanwhile, it
     * starts over with the files that count from then on. Returns null when nothing is offline.
     */
    private suspend fun syncMirror(
        accountKey: String,
        repository: TailDriveRepository,
        onlyFolder: String?,
    ): OfflineSyncSummary? {
        var total = OfflineSyncSummary()
        var moves = 0
        while (true) {
            val mirrorRoot = withContext(Dispatchers.IO) { offline.openMirror(accountKey) }
            val index = offline.load(accountKey)
            val clashes = MirrorNames.clashes(index.pinnedFolders + index.pinnedFiles, MirrorNames.ignoresCase(mirrorRoot))
            val foldersToSync = if (onlyFolder != null) {
                val normalized = DrivePaths.normalize(onlyFolder)
                val root = index.pinnedAncestorOf(normalized) ?: normalized
                if (root in index.pinnedFolders) listOf(root) else listOf(normalized)
            } else {
                index.topLevelPinnedFolders()
            }.filter { it !in clashes }
            val standaloneFiles = if (onlyFolder != null) {
                emptyList()
            } else {
                index.pinnedFiles.filter { index.pinnedAncestorOf(it) == null }.sorted()
            }.filter { it !in clashes }
            val blocked = clashes.filterKeys { index.pinnedAncestorOf(it) == null && (onlyFolder == null || it == onlyFolder) }
            total += OfflineSyncSummary(
                skippedErrors = blocked.size,
                problems = blocked.map { (path, owner) -> "$path: ${sameNameHere(owner)}" }.examples(),
            )
            offline.forgetItems(accountKey, blocked.keys)
            if (foldersToSync.isEmpty() && standaloneFiles.isEmpty() && blocked.isEmpty()) return null

            val quotaBox = QuotaBox(repository.health().quota)
            try {
                for (folder in foldersToSync) {
                    currentCoroutineContext().ensureActive()
                    total += syncPinnedFolder(accountKey, repository, folder, quotaBox, mirrorRoot)
                }
                if (standaloneFiles.isNotEmpty()) {
                    total += syncStandaloneFiles(accountKey, repository, standaloneFiles, quotaBox, mirrorRoot)
                }
                return total
            } catch (moved: MirrorMoved) {
                if (++moves == MAX_MOVES) throw moved
                total = total.withoutProblems()
            }
        }
    }

    private suspend fun syncPinnedFolder(
        accountKey: String,
        repository: TailDriveRepository,
        folderPath: String,
        quotaBox: QuotaBox,
        mirrorRoot: File,
    ): OfflineSyncSummary {
        var combined = OfflineSyncSummary()
        var previous: FolderPass? = null
        // Enough to notice a missing file, delete its server copy, and settle a lost race over it.
        repeat(3) {
            val pass = runFolderSyncPass(accountKey, repository, folderPath, quotaBox, mirrorRoot, previous)
            // The follow-up pass meets the same broken items again. Report only what is left.
            combined = combined.withoutProblems() + pass.summary
            if (!pass.needsFollowUp) return combined
            previous = pass
        }
        return combined
    }

    private suspend fun runFolderSyncPass(
        accountKey: String,
        repository: TailDriveRepository,
        folderPath: String,
        quotaBox: QuotaBox,
        mirrorRoot: File,
        previous: FolderPass?,
    ): FolderPass = withContext(Dispatchers.IO) {
        val normalizedFolder = DrivePaths.normalize(folderPath)
        val prefix = "$normalizedFolder/"
        val lookedAt = clockMs()
        val remoteItems = ConcurrentHashMap(fetchRemoteSubtree(repository, normalizedFolder))
        offline.requireMirror(accountKey, mirrorRoot)
        val localRootDir = offline.resolveMirrorPath(mirrorRoot, normalizedFolder)
        offline.followCaseChanges(accountKey, normalizedFolder, mirrorRoot, remoteItems.keys.toSet())
        val known = offline.load(accountKey)
        val identity = offline.identifyFolder(accountKey, normalizedFolder, mirrorRoot)
        val paths = offline.mirrorPaths(accountKey, mirrorRoot, normalizedFolder, remoteItems.keys.toSet())
        val scan = if (Files.notExists(localRootDir.toPath())) {
            LocalScan()
        } else {
            scanLocalSubtree(localRootDir, normalizedFolder, paths)
        }
        for ((path, owner) in paths.homeless) {
            scan.uncertain += path
            scan.problems[path] = sameNameHere(owner)
        }
        // Unmounted, replaced or hidden from the app halfway. The scan may have seen only a part.
        fun folderChanged(): Boolean {
            offline.requireMirror(accountKey, mirrorRoot)
            return offline.identifyFolder(accountKey, normalizedFolder, mirrorRoot) != identity
        }
        val scanAgain = FolderPass(
            OfflineSyncSummary(
                skippedErrors = 1,
                problems = listOf("$normalizedFolder: The folder changed while TailDrive was reading it."),
            ),
            needsFollowUp = true,
        )
        if (folderChanged()) return@withContext scanAgain
        if (normalizedFolder in scan.uncertain) {
            val problem = "$normalizedFolder: ${scan.problems[normalizedFolder]}"
            return@withContext FolderPass(OfflineSyncSummary(skippedErrors = 1, problems = listOf(problem)), false)
        }
        val localItems = ConcurrentHashMap(scan.entries.filterKeys { !scan.isUncertain(it) })
        val pendingNotices = scan.pendingSaves.mapNotNull { path ->
            if (scan.problems.containsKey(path)) return@mapNotNull null
            // Only the version we last synced could be a candidate for deletion.
            val base = known.syncedFiles[path] ?: return@mapNotNull null
            val remote = remoteItems[path]?.takeUnless { it.isFolder } ?: return@mapNotNull null
            val status = when {
                remote.sha256.isNullOrBlank() -> "Sync paused."
                base.sha256.equals(remote.sha256, ignoreCase = true) -> "Delete held."
                else -> "Server copy changed."
            }
            "$path: $status Finish the pending save, then retry sync."
        }
        remoteItems.keys.removeAll(scan::isUncertain)
        val index = known.withArrivedUploads(remoteItems, lookedAt)

        // A remote delete needs evidence that the user removed the item. Without it, forget the item
        // was ever synced, so it is restored from the server. That is the case when
        //  - this is not the folder the baseline describes, see [MirrorIdentity];
        //  - it lost every file (cleared storage, a cleaner app), or the only one it had. The server has no
        //    trash. Hidden files do not count as "something is left": file managers skip them, so an
        //    emptied Obsidian vault still has .obsidian. Deleting some of the files still syncs as a delete;
        //  - two names shared one file, so nobody knows which of them it was, see [MirrorPaths];
        //  - something here cannot be synced and was not here before the file went missing. It may be
        //    that file under another name.
        fun isBelow(path: String) = path == normalizedFolder || path.startsWith(prefix)
        fun lostEvery(counts: (String) -> Boolean) =
            localItems.values.none { it.kind == SyncNodeKind.File && counts(it.path) } &&
                index.syncedFiles.keys.any { it.startsWith(prefix) && !scan.isUncertain(it) && counts(it) }
        val hasNewUnsyncable = !index.unsyncable.containsAll(scan.unsyncable)
        val lostFolder = identity != MirrorIdentity.Same || localItems.isEmpty() ||
            lostEvery { true } || lostEvery { "/." !in it.removePrefix(normalizedFolder) }
        fun isGoneFromPhone(path: String) =
            runCatching { Files.notExists(offline.resolveMirrorPath(mirrorRoot, path).toPath()) }.getOrDefault(false)
        val forgotten = (index.syncedFiles.keys + index.syncedFolders).filterTo(HashSet()) { path ->
            isBelow(path) && when {
                identity == MirrorIdentity.Replaced || path in paths.mixedUp || paths.isHomeless(path) -> true
                scan.isUncertain(path) -> identity != MirrorIdentity.Same
                else -> !localItems.containsKey(path) && (lostFolder || hasNewUnsyncable || !isGoneFromPhone(path))
            }
        }
        val restored = lostFolder && forgotten.any {
            it in index.syncedFiles && !localItems.containsKey(it) && remoteItems[it]?.isFolder == false
        }

        val baselineNodes = buildList {
            val filePaths = HashSet<String>()
            for ((path, base) in index.syncedFiles) {
                if (isBelow(path)) {
                    add(SyncNode(path, SyncNodeKind.File, base.sha256))
                    filePaths += path
                }
            }
            for (dir in index.syncedFolders) {
                if (isBelow(dir) && dir !in filePaths) add(SyncNode(dir, SyncNodeKind.Folder, null))
            }
        }.filterNot { scan.isUncertain(it.path) || it.path in forgotten }

        val localNodes = localItems.values.map { SyncNode(it.path, it.kind, it.sha256) }
        val remoteNodes = remoteItems.values.mapNotNull { item ->
            if (item.isFolder) SyncNode(item.path, SyncNodeKind.Folder, null)
            else item.sha256?.let { SyncNode(item.path, SyncNodeKind.File, it) }
        }

        // A file moved during the scan may be in neither place. Only two looks in a row prove it is gone.
        val (unproven, actions) = ThreeWaySyncPlanner.plan(localNodes, remoteNodes, baselineNodes)
            .partition { it is SyncPlanAction.DeleteRemote && it.path !in previous?.missing.orEmpty() }
        val missing = unproven.mapTo(HashSet()) { it.path }

        // Immediately record items already matching on both sides and prune absent baseline entries.
        val presentPaths = localItems.keys + remoteItems.keys
        fun isGone(path: String) = isBelow(path) && path !in presentPaths && !scan.isUncertain(path)
        val uploading = actions.filterIsInstance<SyncPlanAction.Upload>().mapTo(HashSet()) { it.path }
        val updated = offline.updateIndex(accountKey, mirrorRoot) { current ->
            val nextEntries = LinkedHashMap(current.entries)
            val nextSyncedFiles = LinkedHashMap(current.withArrivedUploads(remoteItems, lookedAt).syncedFiles)
            val nextSyncedFolders = LinkedHashSet(current.syncedFolders)

            // Prune stale baseline entries under this folder that exist nowhere.
            nextSyncedFiles.keys.removeAll(::isGone)
            nextSyncedFolders.removeAll(::isGone)
            nextEntries.keys.removeAll {
                isBelow(it) && !localItems.containsKey(it) && (!scan.isUncertain(it) || paths.isHomeless(it))
            }

            nextSyncedFiles.keys.removeAll(forgotten)
            nextSyncedFolders.removeAll(forgotten)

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
                localNames = current.localNames.filter { !isBelow(it) || scan.isUncertain(it) }.toSet() +
                    localItems.keys.filter { it !in remoteItems.keys && !MirrorNames.isStorable(it.substringAfterLast('/')) },
                restoredFolders = if (restored) current.restoredFolders + normalizedFolder else current.restoredFolders,
                // A file may have moved here after the scan saw it in its old place. The next pass tells.
                unsyncable = current.unsyncable.filterNot { it.startsWith(prefix) }.toSet() +
                    scan.unsyncable.filter { it in current.unsyncable || it in previous?.unsyncable.orEmpty() },
                // They did not arrive before this listing. While a file is sent again, they still can.
                unconfirmedUploads = current.revertedUploads { isBelow(it) && !scan.isUncertain(it) && it !in uploading },
            )
        }
        // Only now, because a mark vouches for the baseline that was just saved. Before the baseline
        // changes further, mark the folder again, so a copy made until now counts as an older one.
        if (identity != MirrorIdentity.Same || actions.isNotEmpty() || updated.syncedFiles != known.syncedFiles) {
            if (folderChanged()) return@withContext scanAgain
            offline.markFolder(accountKey, normalizedFolder, mirrorRoot)
        }

        val problems = ConcurrentLinkedQueue(scan.problems.map { (path, reason) -> "$path: $reason" })
        val restoredFolders = if (restored) setOf(normalizedFolder) else emptySet()
        if (actions.isEmpty()) {
            val summary = OfflineSyncSummary(
                skippedErrors = problems.size + pendingNotices.size,
                problems = problems.examples(),
                pendingSaveNotices = pendingNotices.examples(),
                restoredFolders = restoredFolders,
            )
            return@withContext FolderPass(summary, missing.isNotEmpty() || hasNewUnsyncable, missing, scan.unsyncable)
        }

        val unavailable = ConcurrentHashMap.newKeySet<String>().apply { addAll(scan.uncertain + missing) }
        val needsFollowUp = AtomicBoolean(missing.isNotEmpty() || hasNewUnsyncable)
        val uploaded = AtomicInteger(0)
        val downloaded = AtomicInteger(0)
        val deletedRemote = AtomicInteger(0)
        val deletedLocal = AtomicInteger(0)
        val conflicts = AtomicInteger(0)
        fun skip(path: String, reason: String) {
            unavailable += path
            problems += "$path: $reason"
        }
        fun skip(path: String, failure: Throwable) {
            if (failure is MirrorMoved) throw failure
            skip(path, failure.syncReason())
        }
        // The next pass reads the file again. Only the last pass reports it, if it changed once more.
        fun retryChanged(path: String, file: File) {
            if (file.isFile) skip(path, STILL_CHANGING) else unavailable += path
            needsFollowUp.set(true)
        }

        // The phone has room for one spelling of a name. The new one waits until the old one is gone.
        val leaving = (missing + actions.filter { it is SyncPlanAction.DeleteLocal || it is SyncPlanAction.DeleteRemote }
            .map { it.path }).mapTo(HashSet(), paths::key)
        fun twinOf(path: String): String? {
            val key = paths.key(path)
            return localItems.keys.firstOrNull { it != path && paths.key(it) == key }
        }
        fun waitsForOldSpelling(path: String): Boolean {
            if (paths.key(path) !in leaving) return false
            unavailable += path
            needsFollowUp.set(true)
            return true
        }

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
                    if (waitsForOldSpelling(path)) continue
                    val target = offline.resolveMirrorPath(mirrorRoot, path)
                    if (target.exists() && !target.isDirectory) {
                        unavailable += path
                        needsFollowUp.set(true)
                        continue
                    }
                    val twin = if (target.exists()) twinOf(path) else null
                    if (twin != null) {
                        skip(path, sameNameHere(twin))
                        continue
                    }
                    if (!target.exists() && !target.mkdirs()) {
                        skip(path, "This phone could not create the folder.")
                        continue
                    }
                    localItems[path] = LocalScanned(path, SyncNodeKind.Folder, target, 0L, null)
                    offline.updateIndex(accountKey, mirrorRoot) { it.copy(syncedFolders = it.syncedFolders + path) }
                    if (path == normalizedFolder) offline.markFolder(accountKey, path, mirrorRoot)
                }
                is SyncPlanAction.Conflict -> {
                    val local = localItems[path]
                    if (local == null || !validateLocalUnchanged(local)) {
                        unavailable += path
                        needsFollowUp.set(true)
                        continue
                    }
                    try {
                        preserveLocalConflict(accountKey, mirrorRoot, local, remoteItems.keys)
                        localItems.remove(path)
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
                                offline.updateIndex(accountKey, mirrorRoot) { it.copy(syncedFolders = it.syncedFolders + path) }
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
        val planned = uploadActions.mapNotNull { localItems[it.path] }
            .mapNotNull { local -> local.sha256?.let { local.path to it } }.toMap()
        val startedAt = clockMs()
        val earlier = offline.load(accountKey).withoutExpiredUploads(startedAt)
        val sent = planned.mapValues { (path, sha) ->
            earlier.unconfirmedUploads[path].orEmpty() + (sha to SentUpload(startedAt))
        }
        offline.updateIndex(accountKey, mirrorRoot) { it.copy(unconfirmedUploads = it.unconfirmedUploads + sent) }
        val unanswered = ConcurrentHashMap<String, Long>()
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
                        if (local == null || local.kind != SyncNodeKind.File) {
                            unavailable += path
                            needsFollowUp.set(true)
                            return@withPermit
                        }
                        if (!validateLocalUnchanged(local)) {
                            retryChanged(path, local.file)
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
                            val result = try {
                                repository.upload(
                                    path = path,
                                    source = UploadSource(local.file, digest, mime),
                                    progress = {},
                                    ifMatch = existingRemote?.etag,
                                )
                            } finally {
                                unanswered[path] = clockMs()
                            }
                            quotaBox.commit(growth, result.quota)
                            remoteItems[path] = result.item
                            val now = clockMs()
                            // Differs from the scan if the file changed just before the upload started.
                            val remoteSha = result.item.sha256 ?: digest.hex
                            if (!remoteSha.equals(digest.hex, ignoreCase = true)) needsFollowUp.set(true)
                            offline.updateIndex(accountKey, mirrorRoot) { current ->
                                current.copy(
                                    entries = current.entries + (
                                        path to OfflineEntry(
                                            item = result.item,
                                            localPath = local.file.absolutePath,
                                            pinnedAt = current.entries[path]?.pinnedAt ?: now,
                                            localSha256 = remoteSha,
                                        )
                                    ),
                                    syncedFiles = current.syncedFiles + (
                                        path to SyncBaselineFile(
                                            sha256 = remoteSha,
                                            etag = result.item.etag,
                                            sizeBytes = result.item.sizeBytes,
                                            updatedAt = result.item.updatedAt,
                                            localSha256 = remoteSha,
                                        )
                                    ),
                                ).withoutUpload(path, digest.hex, earlier)
                            }
                            unanswered -= path
                            uploaded.incrementAndGet()
                        } catch (cancelled: CancellationException) {
                            quotaBox.release(growth)
                            throw cancelled
                        } catch (failure: DriveFailure) {
                            quotaBox.release(growth)
                            if (!failure.retryable) {
                                unanswered -= path
                                offline.updateIndex(accountKey, mirrorRoot) {
                                    it.withoutUpload(path, checkNotNull(local.sha256), earlier)
                                }
                            }
                            if (failure.isLostUpload) {
                                runCatching {
                                    val winner = repository.find(path)
                                    if (existingRemote == null && winner == null ||
                                        existingRemote != null && winner?.etag == existingRemote.etag
                                    ) {
                                        skip(
                                            path,
                                            if (failure.isLostRace) "Another device is still uploading this file."
                                            else "The upload was interrupted. The next sync repeats it.",
                                        )
                                    } else if (winner == null || winner.sha256.equals(local.sha256, ignoreCase = true)) {
                                        // Deleted, or the same content. The next pass uploads or records it.
                                        unavailable += path
                                        needsFollowUp.set(true)
                                    } else if (earlier.isOwnUpload(winner, clockMs())) {
                                        // An earlier upload arrived only now. The next pass replaces it.
                                        offline.updateIndex(accountKey, mirrorRoot) { current ->
                                            current.copy(syncedFiles = current.syncedFiles + (path to winner.asBaseline()))
                                        }
                                        unavailable += path
                                        needsFollowUp.set(true)
                                    } else if (validateLocalUnchanged(local)) {
                                        preserveLocalConflict(accountKey, mirrorRoot, local, remoteItems.keys)
                                        localItems.remove(path)
                                        conflicts.incrementAndGet()
                                        needsFollowUp.set(true)
                                    } else {
                                        retryChanged(path, local.file)
                                    }
                                }.onFailure {
                                    if (it is CancellationException) throw it
                                    skip(path, it)
                                }
                            } else if (failure.isSourceChanged) {
                                retryChanged(path, local.file)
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
                        if (waitsForOldSpelling(path)) return@withPermit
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
                            // Checked last, because copying to shared storage takes time: never replace a file
                            // the user edited or created while it was downloading.
                            try {
                                installFileAtomically(tmp, target, replace = expectedLocal != null) {
                                    offline.requireMirror(accountKey, mirrorRoot)
                                    if (!validateTargetBeforeOverwrite(target, expectedLocal)) throw LocalFileChanged()
                                }
                            } catch (moved: MirrorMoved) {
                                throw moved
                            } catch (changed: IOException) {
                                if (changed !is LocalFileChanged && changed !is FileAlreadyExistsException) throw changed
                                val twin = if (expectedLocal == null) twinOf(path) else null
                                if (twin != null) {
                                    skip(path, sameNameHere(twin))
                                    return@withPermit
                                }
                                unavailable += path
                                needsFollowUp.set(true)
                                return@withPermit
                            }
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
            offline.updateIndex(accountKey, mirrorRoot) { current ->
                current.copy(
                    unconfirmedUploads = current.unconfirmedUploads.mapValues { (path, sent) ->
                        val sha = planned[path]
                        // Otherwise it succeeded or was refused, and is settled already.
                        if (sha == null || sent[sha] != SentUpload(startedAt)) return@mapValues sent
                        unanswered[path]?.let { endedAt -> sent + (sha to SentUpload(endedAt)) }
                            // It never started.
                            ?: (sent - sha + earlier.unconfirmedUploads[path].orEmpty().filterKeys { it == sha })
                    }.filterValues { it.isNotEmpty() },
                )
            }
        }

        // A renamed file whose new name did not reach the server yet. Until it does, the old one is the
        // only copy there.
        val notUploaded = localItems.values.mapNotNullTo(HashSet()) { local ->
            local.sha256?.lowercase()?.takeUnless { it.equals(remoteItems[local.path]?.sha256, ignoreCase = true) }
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
                        var keptByAndroid = false
                        if (local.kind == SyncNodeKind.Folder) {
                            val children = listStrictly(local.file)
                            val (disposable, remaining) = children.orEmpty().partition { isDisposableMirrorName(it.name) }
                            if (children == null || remaining.any { !isIgnoredMirrorName(it.name) }) {
                                unavailable += path
                                needsFollowUp.set(true)
                                continue
                            }
                            // Only Android's own files are left, such as its trash. They go when Android
                            // removes them. Until then the baseline keeps the folder from being uploaded.
                            keptByAndroid = remaining.isNotEmpty()
                            if (keptByAndroid && path != normalizedFolder) {
                                unavailable += path
                                continue
                            }
                            disposable.forEach { it.delete() }
                        }
                        if (keptByAndroid || !local.file.exists() || local.file.delete()) {
                            localItems.remove(path)
                            hashCache.remove(local.file.absolutePath)
                            offline.updateIndex(accountKey, mirrorRoot) { current ->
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
                                    mirrorMarks = current.mirrorMarks - path,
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
                                if (planned?.sha256?.lowercase() in notUploaded) {
                                    unavailable += path
                                    return@withPermit
                                }
                                if (planned == null || !isGoneFromPhone(path) ||
                                    offline.identifyFolder(accountKey, normalizedFolder, mirrorRoot) != MirrorIdentity.Same
                                ) {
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
                                    offline.updateIndex(accountKey, mirrorRoot) { current ->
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

        // The place of a deleted item is free now for the one that could not be told apart from it.
        if (paths.homeless.values.any { !localItems.containsKey(it) && !remoteItems.containsKey(it) }) {
            needsFollowUp.set(true)
        }

        val summary = OfflineSyncSummary(
            uploaded = uploaded.get(),
            downloaded = downloaded.get(),
            deletedRemote = deletedRemote.get(),
            deletedLocal = deletedLocal.get(),
            conflicts = conflicts.get(),
            skippedErrors = problems.size + pendingNotices.size,
            problems = problems.examples(),
            pendingSaveNotices = pendingNotices.examples(),
            restoredFolders = restoredFolders,
        )
        FolderPass(summary, needsFollowUp.get(), missing, scan.unsyncable)
    }

    private suspend fun syncStandaloneFiles(
        accountKey: String,
        repository: TailDriveRepository,
        pinned: List<String>,
        quotaBox: QuotaBox,
        mirrorRoot: File,
    ): OfflineSyncSummary = withContext(Dispatchers.IO) {
        val remoteByPath = HashMap<String, DriveItem>()
        for (path in pinned.distinctBy { it.substringBeforeLast('/', "") }) {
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
            val siblingPath = preserveLocalConflict(accountKey, mirrorRoot, scanned, remoteByPath.keys, pinCopy = true)
            downloadStandalone(accountKey, repository, mirrorRoot, remote)
            val siblingFile = offline.resolveMirrorPath(mirrorRoot, siblingPath)
            if (siblingFile.isFile) {
                val sibSha = hashFileCached(siblingFile)
                uploadStandalone(accountKey, repository, mirrorRoot, siblingPath, siblingFile, sibSha, null, quotaBox)
            }
            conflicts++
            downloaded++
        }

        suspend fun uploadOrKeepBoth(path: String, localFile: File, liveSha: String, remote: DriveItem?) {
            val known = offline.load(accountKey)
            try {
                uploadStandalone(accountKey, repository, mirrorRoot, path, localFile, liveSha, remote, quotaBox)
                uploaded++
            } catch (failure: DriveFailure) {
                if (!failure.isLostUpload) throw failure
                val winner = repository.find(path)
                // Nothing to compare with, or another upload is in progress. Try again next sync.
                if (winner?.sha256 == null || winner.etag == remote?.etag) throw failure
                if (winner.sha256.equals(liveSha, ignoreCase = true)) {
                    recordSyncedFile(accountKey, mirrorRoot, winner, localFile, liveSha)
                } else if (known.isOwnUpload(winner, clockMs())) {
                    // An earlier upload arrived only now.
                    uploadStandalone(accountKey, repository, mirrorRoot, path, localFile, liveSha, winner, quotaBox)
                    uploaded++
                } else {
                    keepBoth(path, localFile, liveSha, winner)
                }
            }
        }

        val known = offline.load(accountKey).syncedFiles.keys
        val paths = MirrorPaths(
            root = mirrorRoot,
            synced = pinned.filterTo(HashSet()) { it in known },
            server = pinned.filterTo(HashSet()) { it in remoteByPath },
        ) { runCatching { offline.resolveMirrorPath(mirrorRoot, it) }.getOrNull() }
        if (paths.homeless.isNotEmpty() || paths.mixedUp.isNotEmpty()) {
            offline.updateIndex(accountKey, mirrorRoot) {
                it.copy(
                    entries = it.entries - paths.homeless.keys,
                    syncedFiles = it.syncedFiles - paths.homeless.keys - paths.mixedUp,
                )
            }
        }
        for ((path, owner) in paths.homeless) problems += "$path: ${sameNameHere(owner)}"

        val changed = mutableListOf<String>()
        suspend fun syncFile(path: String, lastTry: Boolean) {
            offline.requireMirror(accountKey, mirrorRoot)
            val index = offline.load(accountKey).withArrivedUploads(remoteByPath, clockMs())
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
                        offline.updateIndex(accountKey, mirrorRoot) { current ->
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
                            offline.updateIndex(accountKey, mirrorRoot) { current ->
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
                when {
                    failure.isSourceChanged -> if (lastTry) problems += "$path: $STILL_CHANGING" else changed += path
                    failure.retryable || failure.status == 401 -> throw failure
                    else -> problems += "$path: ${failure.syncReason()}"
                }
            } catch (moved: MirrorMoved) {
                throw moved
            } catch (failure: Exception) {
                problems += "$path: ${failure.syncReason()}"
            }
        }

        for (path in pinned) {
            ensureActive()
            if (!paths.isHomeless(path)) syncFile(DrivePaths.normalize(path), lastTry = false)
        }
        // Read files again that changed during their upload, after all others are done.
        for (path in changed.toList()) {
            ensureActive()
            syncFile(path, lastTry = true)
        }

        OfflineSyncSummary(
            uploaded = uploaded,
            downloaded = downloaded,
            deletedLocal = deletedLocal,
            conflicts = conflicts,
            skippedErrors = problems.size,
            problems = problems.examples(),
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
                offline.requireMirror(accountKey, mirrorRoot)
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
    ) {
        val growth = (localFile.length() - (existingRemote?.sizeBytes ?: 0L)).coerceAtLeast(0L)
        if (!quotaBox.tryReserve(growth)) {
            throw DriveFailure("ERR_QUOTA_EXCEEDED", "Storage limit reached.", 507)
        }
        val earlier = offline.load(accountKey)
        fun remember() {
            val now = clockMs()
            offline.updateIndex(accountKey, mirrorRoot) {
                val sent = it.recentUploads(path, now) + (liveSha to SentUpload(now))
                it.copy(unconfirmedUploads = it.unconfirmedUploads + (path to sent))
            }
        }
        fun forget() = offline.updateIndex(accountKey, mirrorRoot) { it.withoutUpload(path, liveSha, earlier) }
        var isSending = false
        try {
            if (existingRemote == null) ensureRemoteParents(repository, path)
            val mime = LocalMirrorAccess.inferMimeType(localFile.name, existingRemote?.mime).takeUnless { it == "*/*" }
            remember()
            isSending = true
            val result = repository.upload(
                path = path,
                source = UploadSource(localFile, Digest(localFile.length(), liveSha), mime),
                progress = {},
                ifMatch = existingRemote?.etag,
            )
            isSending = false
            quotaBox.commit(growth, result.quota)
            forget()
            recordSyncedFile(accountKey, mirrorRoot, result.item, localFile, result.item.sha256 ?: liveSha)
        } catch (failure: Throwable) {
            quotaBox.release(growth)
            if (failure is DriveFailure && !failure.retryable) {
                forget()
            } else if (isSending) {
                remember()
            }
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
        offline.updateIndex(accountKey, mirrorRoot) { current ->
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
        paths: MirrorPaths,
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
        if (!rootDir.isDirectory) {
            // A folder that is not there was handled before. This one exists in some form.
            scan.addUnreadable(rootDrivePath, rootDir, UNREADABLE_FOLDER)
            return@withContext scan
        }

        entries[rootDrivePath] = LocalScanned(rootDrivePath, SyncNodeKind.Folder, rootDir, 0L, null)
        val queue = ArrayDeque<Pair<String, File>>()
        queue.add(rootDrivePath to rootDir)

        while (queue.isNotEmpty()) {
            ensureActive()
            val (parentPath, dir) = queue.removeFirst()
            val children = listStrictly(dir)
            if (children == null) {
                // Not the same as empty: treating it as empty would delete the server copy.
                entries.remove(parentPath)
                scan.addUnreadable(parentPath, dir, UNREADABLE_FOLDER)
                continue
            }
            for (child in children) {
                if (isIgnoredMirrorName(child.name)) {
                    if (isAbandonedMirrorTemp(child)) child.delete()
                    val pending = paths.awaiting(parentPath, child.name)
                    scan.uncertain += pending
                    scan.pendingSaves += pending
                    continue
                }
                if (Files.isSymbolicLink(child.toPath())) continue
                val childPath = paths.of(parentPath, child)
                if (childPath == null) {
                    // Nothing below can be synced either. Note each file, so that one moved in here later
                    // is not taken for a deleted one.
                    for (item in child.walkTopDown()) {
                        val itemPath = "$parentPath/${child.name}${item.path.removePrefix(child.path)}"
                        if (item == child) scan.addUnsyncable(itemPath, item, REFUSED_NAME)
                        else scan.unsyncable += "$itemPath@${item.lastModified()}"
                    }
                    continue
                }
                val place = MirrorNames.resolve(dir, childPath.substringAfterLast('/'))
                if (place.name != child.name && Files.exists(place.toPath()) &&
                    !runCatching { Files.isSameFile(place.toPath(), child.toPath()) }.getOrDefault(false)
                ) {
                    // The item is on the phone twice, under its real and its safe name. Older versions
                    // created folders that Android then refused to fill. Those only have to go.
                    if (!child.isDirectory || MirrorNames.holdsFiles(child) || !MirrorNames.moveFolders(child, place)) {
                        scan.addUnreadable(childPath, child, "This phone has it twice, also as ${child.name}. Remove one of them.")
                    }
                    continue
                }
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
                    scan.addUnreadable(childPath, child, "This phone could not read the file.")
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
                            if (!Files.notExists(file.toPath())) scan.addUnreadable(path, file, failure.syncReason())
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

    /**
     * Moves [local] to a free conflict name. The index forgets its path first, because after a crash
     * a path that is indexed but missing looks like one the user deleted. A folder takes everything
     * in it along. Below a file that took the place of a folder, the user did delete it. [pinCopy] syncs a copy
     * outside pinned folders like any offline file, so a failed upload is retried.
     */
    private fun preserveLocalConflict(
        accountKey: String,
        mirrorRoot: File,
        local: LocalScanned,
        occupiedRemotePaths: Set<String>,
        pinCopy: Boolean = false,
    ): String {
        val contents = "${local.path}/"
        fun isMoved(path: String) =
            path == local.path || (local.kind == SyncNodeKind.Folder && path.startsWith(contents))
        val ts = SYNC_CONFLICT_TIME.format(Instant.ofEpochMilli(clockMs()))
        for (attempt in 0 until 100) {
            val tag = if (attempt == 0) ts else "$ts-$attempt"
            val siblingPath = DrivePaths.conflict(local.path, "android", tag)
            if (siblingPath in occupiedRemotePaths) continue
            val siblingFile = offline.resolveMirrorPath(mirrorRoot, siblingPath)
            if (siblingFile.exists()) continue
            siblingFile.parentFile?.mkdirs()
            offline.updateIndex(accountKey, mirrorRoot) { current ->
                current.copy(
                    entries = current.entries.filterKeys { !isMoved(it) },
                    pinnedFiles = if (pinCopy) current.pinnedFiles + siblingPath else current.pinnedFiles,
                    syncedFiles = current.syncedFiles.filterKeys { !isMoved(it) },
                    syncedFolders = current.syncedFolders.filterNot(::isMoved).toSet(),
                    // The next scan has to recognise the copy and what is in it by their real names, even if
                    // this phone stores them under safe ones.
                    localNames = current.localNames.filterNot(::isMoved).toSet() +
                        (current.localNames + current.syncedFiles.keys + current.syncedFolders)
                            .filter(::isMoved).map { siblingPath + it.removePrefix(local.path) } + siblingPath,
                    unconfirmedUploads = current.revertedUploads(::isMoved),
                )
            }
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
            offline.updateIndex(accountKey, mirrorRoot) { current ->
                val added = entries.mapValues { (path, entry) ->
                    entry.copy(pinnedAt = current.entries[path]?.pinnedAt ?: entry.pinnedAt)
                }
                current.copy(
                    entries = current.entries + added,
                    syncedFiles = current.syncedFiles + baselines,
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
        const val MAX_MOVES = 3
        const val CHECKPOINT_MS = 2000L
        const val UNREADABLE_FOLDER = "This phone could not read the folder."
        const val REFUSED_NAME = "TailDrive cannot use this name. Rename it to sync it."
        const val STILL_CHANGING = "The file keeps changing. TailDrive uploads it once that stops."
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
