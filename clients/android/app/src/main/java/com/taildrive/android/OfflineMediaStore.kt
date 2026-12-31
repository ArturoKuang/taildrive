package com.taildrive.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal enum class MediaKind { Image, Video, Audio, Pdf, Text, Other }

private val IMAGE_EXTS = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "tif", "tiff",
    "heic", "heif", "avif", "dng", "cr2", "nef", "arw",
)
private val VIDEO_EXTS = setOf("mp4", "mov", "m4v", "webm", "mkv", "avi", "3gp", "mts")
private val AUDIO_EXTS = setOf("mp3", "m4a", "m4b", "wav", "aac", "flac", "ogg", "opus", "aiff")
private val TEXT_EXTS = setOf(
    "txt", "md", "markdown", "json", "canvas", "yaml", "yml", "toml", "xml", "csv", "tsv",
    "log", "ini", "cfg", "conf", "rs", "ts", "tsx", "js", "jsx", "py", "go",
    "java", "kt", "swift", "c", "h", "cpp", "hpp", "rb", "php", "sh", "sql",
    "html", "htm", "css", "scss", "svg",
)

internal fun DriveItem.mediaKind(): MediaKind {
    if (isFolder) return MediaKind.Other
    val m = mime?.lowercase().orEmpty()
    val ext = name.substringAfterLast('.', "").lowercase()
    return when {
        m == "image/svg+xml" || ext == "svg" -> MediaKind.Text
        m.startsWith("image/") || ext in IMAGE_EXTS -> MediaKind.Image
        m.startsWith("video/") || ext in VIDEO_EXTS -> MediaKind.Video
        m.startsWith("audio/") || ext in AUDIO_EXTS -> MediaKind.Audio
        m == "application/pdf" || ext == "pdf" -> MediaKind.Pdf
        m.startsWith("text/") || m in setOf("application/json", "application/xml", "application/javascript") ||
            ext in TEXT_EXTS -> MediaKind.Text
        else -> MediaKind.Other
    }
}

internal fun DriveItem.isThumbnailable(): Boolean {
    if (isFolder || sizeBytes <= 0L) return false
    return when (mediaKind()) {
        MediaKind.Image, MediaKind.Video, MediaKind.Pdf -> true
        MediaKind.Audio, MediaKind.Text, MediaKind.Other -> false
    }
}

@Serializable
internal data class SyncBaselineFile(
    val sha256: String,
    val etag: String? = null,
    val sizeBytes: Long = 0L,
    val updatedAt: String = "",
    val localSha256: String? = null,
)

@Serializable
internal data class OfflineEntry(
    val item: DriveItem,
    val localPath: String,
    val pinnedAt: Long,
    val localSha256: String? = null,
)

@Serializable
internal data class OfflineIndex(
    val entries: Map<String, OfflineEntry> = emptyMap(),
    val pinnedFolders: Set<String> = emptySet(),
    val pinnedFiles: Set<String> = emptySet(),
    val syncedFiles: Map<String, SyncBaselineFile> = emptyMap(),
    val syncedFolders: Set<String> = emptySet(),
    val mirrorRoot: String? = null,
    val lastSyncedAt: Long? = null,
    /** What [MirrorMark] recorded for each folder when the baseline below it was last known to be true. */
    val mirrorMarks: Map<String, String> = emptyMap(),
    /** Items under an offline folder that could not be synced at the last look, as "path@modified". */
    val unsyncable: Set<String> = emptySet(),
) {
    val totalBytes: Long get() = entries.values.sumOf { it.item.sizeBytes.coerceAtLeast(0L) }
    val hasPinnedTargets: Boolean get() = pinnedFolders.isNotEmpty() || pinnedFiles.isNotEmpty()

    fun pinnedAncestorOf(path: String): String? {
        if (pinnedFolders.isEmpty() || '/' !in path) return null
        var idx = path.indexOf('/')
        while (idx > 0) {
            val candidate = path.substring(0, idx)
            if (candidate in pinnedFolders) return candidate
            idx = path.indexOf('/', idx + 1)
        }
        return null
    }

    fun isInsidePinnedFolder(path: String): Boolean =
        path.isNotEmpty() && (path in pinnedFolders || pinnedAncestorOf(path) != null)

    fun isExplicitlyPinned(item: DriveItem): Boolean =
        if (item.isFolder) item.path in pinnedFolders else item.path in pinnedFiles

    fun isPinned(item: DriveItem): Boolean =
        if (item.isFolder) isInsidePinnedFolder(item.path)
        else item.path in entries || item.id.startsWith("local:")

    fun topLevelPinnedFolders(): List<String> =
        pinnedFolders.filter { pinnedAncestorOf(it) == null }.sorted()

    fun standalonePinnedEntries(): List<OfflineEntry> =
        pinnedFiles.mapNotNull { if (pinnedAncestorOf(it) == null) entries[it] else null }
}

internal data class UnpinResult(
    val removedFiles: Int = 0,
    val keptModifiedFiles: Int = 0,
)

internal fun isIgnoredMirrorName(name: String): Boolean =
    name.startsWith(".trashed-") || name.startsWith(".pending-") || name == ".nomedia" || name == ".thumbnails" ||
        isDisposableMirrorName(name)

// Android owns its trash and media metadata. Ignoring them must not purge them.
internal fun isDisposableMirrorName(name: String): Boolean =
    name == ".DS_Store" ||
        name == "Icon\r" ||
        name == "Thumbs.db" ||
        name == "desktop.ini" ||
        name == MIRROR_MARK_NAME ||
        name.endsWith(MIRROR_TEMP_SUFFIX)

internal const val MIRROR_TEMP_SUFFIX = ".taildrive.tmp"
private val MIRROR_TEMP_NAME = Regex("\\.[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}" + Regex.escape(MIRROR_TEMP_SUFFIX))
private const val ABANDONED_TEMP_MILLIS = 60 * 60 * 1000L
private const val MIN_FREE_BYTES = 1024L * 1024

/** A half-installed file TailDrive left behind when it was killed, old enough that nothing is still writing it. */
internal fun isAbandonedMirrorTemp(file: File, now: Long = System.currentTimeMillis()): Boolean {
    if (!MIRROR_TEMP_NAME.matches(file.name)) return false
    val modified = file.lastModified()
    return modified > 0 && now - modified > ABANDONED_TEMP_MILLIS && file.isFile
}

/**
 * Dropbox-style per-device offline mirror storage for Android.
 *
 * When Android "All files access" is granted, offline folders and files are mirrored using their
 * exact relative hierarchy under `/storage/emulated/0/Documents/TailDrive/` so external apps
 * (device file managers, Obsidian vaults including `.obsidian/`, PDF readers, etc.) can open and
 * edit them directly while two-way sync reconciles changes with TailDrive.
 *
 * When shared storage access has not been granted yet, files are mirrored cleanly inside app
 * private storage (`filesDir/offline/<account>/mirror/`) and automatically migrated to
 * `Documents/TailDrive/` once permission is granted.
 */
internal class OfflineStore(
    private val metadataRoot: File,
    private val mirrorRootProvider: () -> File? = { null },
) {
    constructor(context: Context) : this(
        metadataRoot = File(context.filesDir, "offline"),
        mirrorRootProvider = {
            if (LocalMirrorAccess.hasSharedStorageAccess(context)) {
                LocalMirrorAccess.sharedMirrorRoot()
            } else {
                null
            }
        },
    )

    private val lock = Any()
    private val mutable = MutableStateFlow<Map<String, OfflineIndex>>(emptyMap())
    val indices = mutable.asStateFlow()

    fun isUsingSharedMirror(): Boolean = mirrorRootProvider() != null

    fun activeMirrorRoot(accountKey: String): File {
        val dir = mirrorRootProvider() ?: privateMirrorRoot(accountKey)
        dir.mkdirs()
        return dir
    }

    fun mirrorTarget(accountKey: String, drivePath: String): File =
        resolveMirrorPath(activeMirrorRoot(accountKey), drivePath)

    fun resolveMirrorPath(root: File, drivePath: String): File {
        val normalized = DrivePaths.normalize(drivePath)
        root.mkdirs()
        var current = root
        for (segment in normalized.split('/')) {
            current = MirrorNames.resolve(current, segment)
            if (Files.isSymbolicLink(current.toPath())) {
                throw IllegalArgumentException("Refusing to follow symbolic link at ${current.path}")
            }
        }
        val canonicalRoot = root.canonicalFile
        val canonicalParent = (current.parentFile ?: root).canonicalFile
        if (!LocalMirrorAccess.isInsideDirectory(canonicalRoot, canonicalParent)) {
            throw IllegalArgumentException("Mirror path escapes root: $drivePath")
        }
        return current
    }

    fun load(accountKey: String): OfflineIndex {
        // Published snapshots are immutable. UI reads need not wait for a manifest write.
        mutable.value[accountKey]?.let { return it }
        synchronized(lock) {
            mutable.value[accountKey]?.let { return it }
            val parsed = upgradeLegacyIndex(readManifest(accountKey))
            val cleaned = pruneMissingFiles(parsed)
            if (cleaned != parsed) writeManifest(accountKey, cleaned)
            mutable.value = mutable.value + (accountKey to cleaned)
            return cleaned
        }
    }

    fun updateIndex(accountKey: String, transform: (OfflineIndex) -> OfflineIndex): OfflineIndex {
        synchronized(lock) {
            val current = load(accountKey)
            val next = transform(current)
            if (next != current) {
                writeManifest(accountKey, next)
                mutable.value = mutable.value + (accountKey to next)
            }
            return next
        }
    }

    fun localFolder(accountKey: String, folderPath: String): File? {
        if (folderPath.isEmpty()) {
            return activeMirrorRoot(accountKey)
        }
        // Never recreate a pinned folder here. An empty folder with a sync baseline reads as
        // "everything was deleted on the phone", and the next sync would delete the server copy.
        return runCatching { mirrorTarget(accountKey, folderPath) }.getOrNull()?.takeIf { it.isDirectory }
    }

    fun localFile(accountKey: String, item: DriveItem): File? {
        val index = load(accountKey)
        val entry = index.entries[item.path]
        if (entry != null) {
            val file = File(entry.localPath)
            if (file.isFile) {
                val expectedSha = item.sha256
                val storedSha = entry.item.sha256
                if (expectedSha != null && storedSha != null && !expectedSha.equals(storedSha, ignoreCase = true)) {
                    return null
                }
                return file
            }
        }
        if (index.isInsidePinnedFolder(item.path)) {
            val live = runCatching { mirrorTarget(accountKey, item.path) }.getOrNull()
            if (live != null && live.isFile) {
                if (item.sha256 == null) return live
                val liveHash = runCatching { live.digest().hex }.getOrNull()
                if (liveHash != null && liveHash.equals(item.sha256, ignoreCase = true)) {
                    return live
                }
            }
        }
        return null
    }

    fun localFileAnyVersion(accountKey: String, path: String): File? {
        val index = load(accountKey)
        index.entries[path]?.let { entry ->
            val file = File(entry.localPath)
            if (file.isFile) return file
        }
        if (index.isInsidePinnedFolder(path)) {
            val live = runCatching { mirrorTarget(accountKey, path) }.getOrNull()
            if (live != null && live.isFile) return live
        }
        return null
    }

    fun installPinnedFile(
        accountKey: String,
        item: DriveItem,
        tempFile: File,
        explicitPin: Boolean = true,
    ): File {
        val download = StagedPin(item, tempFile, tempFile.digest().hex)
        return installPinnedFiles(accountKey, listOf(download), explicitPin).single()
    }

    // Folder downloads are checkpointed together. Copy the maps, persist the manifest
    // and publish a new UI snapshot only once per batch, never once per note.
    fun installPinnedFiles(
        accountKey: String,
        downloads: List<StagedPin>,
        explicitPin: Boolean = false,
    ): List<File> = synchronized(lock) {
        val root = activeMirrorRoot(accountKey)
        val current = load(accountKey)
        val entries = LinkedHashMap(current.entries)
        val syncedFiles = LinkedHashMap(current.syncedFiles)
        val pinnedFiles = LinkedHashSet(current.pinnedFiles)
        val syncedFolders = LinkedHashSet(current.syncedFolders)
        val replaced = mutableListOf<String>()
        val now = System.currentTimeMillis()
        val installed = mutableListOf<File>()
        try {
            for ((item, tempFile, sha) in downloads) {
                val path = DrivePaths.normalize(item.path)
                val target = resolveMirrorPath(root, path)
                // A local editor may have created this file during the download.
                if (!explicitPin && target.isFile) continue
                try {
                    if (explicitPin) keepUnsyncedFile(root, path, target, setOf(sha, entries[path]?.localSha256))
                    installFileAtomically(tempFile, target, replace = explicitPin)
                } catch (exists: java.nio.file.FileAlreadyExistsException) {
                    if (!explicitPin && target.isFile) continue
                    throw exists
                } catch (failure: IOException) {
                    if (root.usableSpace < tempFile.length() + MIN_FREE_BYTES) {
                        throw IOException("This phone is out of storage space.", failure)
                    }
                    // One file the phone refuses must not stop the rest of the folder. The caller
                    // reconciles missing files afterwards, and that pass reports the reason.
                    if (!explicitPin) continue
                    throw IOException("Could not save $path offline. ${failure.message.orEmpty()}", failure)
                }
                val previous = entries.put(path, OfflineEntry(item.copy(path = path), target.absolutePath, now, sha))
                if (previous != null && previous.localPath != target.absolutePath) replaced += previous.localPath
                if (explicitPin && current.pinnedAncestorOf(path) == null) pinnedFiles += path
                syncedFiles[path] = SyncBaselineFile(
                    sha256 = item.sha256 ?: sha,
                    etag = item.etag,
                    sizeBytes = item.sizeBytes,
                    updatedAt = item.updatedAt,
                    localSha256 = sha,
                )
                syncedFolders += ancestorFoldersWithinPinned(path, current.pinnedFolders)
                installed += target
            }
        } finally {
            // Keep successfully installed files resumable even if a later move fails.
            if (installed.isNotEmpty()) {
                updateIndex(accountKey) {
                    current.copy(
                        entries = entries,
                        pinnedFiles = pinnedFiles,
                        syncedFiles = syncedFiles,
                        syncedFolders = syncedFolders,
                        mirrorRoot = root.absolutePath,
                    )
                }
                for (path in replaced) deletePrivateFileIfUnreferenced(path, entries)
            }
        }
        installed
    }

    /** Unpinning leaves edited files behind. Pinning again must not replace the only copy of an edit. */
    private fun keepUnsyncedFile(root: File, path: String, target: File, known: Set<String?>) {
        if (!target.isFile || target.digest().hex in known) return
        for (attempt in 1..100) {
            val copy = resolveMirrorPath(root, DrivePaths.conflict(path, "android", "local-$attempt"))
            if (copy.exists()) continue
            Files.move(target.toPath(), copy.toPath())
            return
        }
        throw IOException("No free name for the edited copy of $path.")
    }

    fun markFolderPinned(
        accountKey: String,
        folderPath: String,
        extraSyncedFolders: Collection<String> = emptyList(),
    ) {
        synchronized(lock) {
            val normalized = DrivePaths.normalize(folderPath)
            val root = activeMirrorRoot(accountKey)
            val dir = resolveMirrorPath(root, normalized)
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create offline folder: $normalized")
            val current = load(accountKey)
            val prefix = "$normalized/"
            val extraFolders = current.entries.keys
                .filter { it.startsWith(prefix) }
                .flatMap { ancestorFolders(it, minPrefix = normalized) }
            val normalizedExtras = extraSyncedFolders.map { DrivePaths.normalize(it) }
            val next = current.copy(
                pinnedFolders = current.pinnedFolders + normalized,
                syncedFolders = current.syncedFolders + normalized + extraFolders + normalizedExtras,
                mirrorRoot = root.absolutePath,
            )
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)
        }
    }

    /**
     * Carries offline folders over to a new token for the same server. Accounts are keyed by address
     * and token, so without this a rotated token would silently unpin everything.
     */
    fun adoptAccount(from: String, to: String) {
        synchronized(lock) {
            val index = load(from)
            if (from == to || !index.hasPinnedTargets || load(to).hasPinnedTargets) return
            val source = File(metadataRoot, sanitizeKey(from))
            val target = File(metadataRoot, sanitizeKey(to))
            // Files here may be the only copy of an edit, even when the index does not list them.
            if (privateMirrorRoot(to).walk().any { it.isFile }) return
            target.deleteRecursively()
            if (!source.renameTo(target)) return
            fun moved(path: String) =
                if (path.startsWith("${source.path}/")) target.path + path.removePrefix(source.path) else path
            val next = index.copy(
                entries = index.entries.mapValues { (_, entry) -> entry.copy(localPath = moved(entry.localPath)) },
                mirrorRoot = index.mirrorRoot?.let(::moved),
            )
            writeManifest(to, next)
            mutable.value = mutable.value - from + (to to next)
        }
    }

    /** Pinning asks for local copies, so files that are not there are missing, not deleted. */
    fun forgetMissingFiles(accountKey: String, folderPath: String) {
        val normalized = DrivePaths.normalize(folderPath)
        val prefix = "$normalized/"
        updateIndex(accountKey) { current ->
            val root = activeMirrorRoot(accountKey)
            val replaced = identifyFolder(accountKey, normalized, root) == MirrorIdentity.Replaced
            current.copy(
                syncedFiles = current.syncedFiles.filterKeys {
                    !it.startsWith(prefix) ||
                        !replaced && runCatching { resolveMirrorPath(root, it).isFile }.getOrDefault(false)
                },
            )
        }
    }

    /**
     * Follows server renames that only change the case of a name, as from Note.md to note.md. Storage
     * that ignores case already has the file under both names. Deleting one would delete the other.
     */
    fun followCaseChanges(accountKey: String, folderPath: String, root: File, serverPaths: Set<String>) {
        val index = load(accountKey)
        val known = index.syncedFiles.keys + index.syncedFolders
        val added = serverPaths.filter { it !in known }.associateBy { it.lowercase(Locale.ROOT) }
        if (added.isEmpty()) return
        val renamed = known.filter { it.startsWith("$folderPath/") && it !in serverPaths }.mapNotNull { old ->
            val new = added[old.lowercase(Locale.ROOT)] ?: return@mapNotNull null
            val same = runCatching {
                Files.isSameFile(resolveMirrorPath(root, old).toPath(), resolveMirrorPath(root, new).toPath())
            }
            (old to new).takeIf { same.getOrDefault(false) }
        }.toMap()
        if (renamed.isEmpty()) return
        updateIndex(accountKey) { current ->
            current.copy(
                entries = current.entries - renamed.keys,
                syncedFiles = current.syncedFiles.mapKeys { (path, _) -> renamed[path] ?: path },
                syncedFolders = current.syncedFolders.mapTo(LinkedHashSet()) { renamed[it] ?: it },
            )
        }
    }

    /** Whether the folder below [root] is still the one the index describes, and the app can see all of it. */
    fun identifyFolder(accountKey: String, folderPath: String, root: File): MirrorIdentity {
        if (activeMirrorRoot(accountKey) != root) return MirrorIdentity.Unproven
        return MirrorMark.identify(resolveMirrorPath(root, folderPath), load(accountKey).mirrorMarks[folderPath])
    }

    /** From now on, files missing from this folder were removed by the user. */
    fun markFolder(accountKey: String, folderPath: String, root: File) {
        val dir = resolveMirrorPath(root, folderPath)
        if (!dir.isDirectory) return
        val mark = MirrorMark.write(dir)
        updateIndex(accountKey) { current ->
            val others = current.mirrorMarks - folderPath
            current.copy(mirrorMarks = if (mark == null) others else others + (folderPath to mark))
        }
    }

    fun migrateToActiveMirrorIfNeeded(accountKey: String): Int {
        synchronized(lock) {
            val current = load(accountKey)
            val targetRoot = activeMirrorRoot(accountKey)
            val targetRootPath = targetRoot.absolutePath
            val needsMove = current.mirrorRoot != targetRootPath ||
                current.entries.values.any { !LocalMirrorAccess.isInsideDirectory(targetRoot, File(it.localPath)) }
            if (!needsMove) return 0

            for (folder in current.pinnedFolders) {
                runCatching { resolveMirrorPath(targetRoot, folder).mkdirs() }
            }

            var migrated = 0
            val nextEntries = LinkedHashMap<String, OfflineEntry>()
            // A baseline without a file means "deleted on this phone". In a new location it only
            // means the file was never brought over, so keep baselines of files that are there and
            // recreate every synced folder. Anything else downloads again instead of being deleted.
            val nextSyncedFiles = LinkedHashMap(current.syncedFiles.filterKeys { it in current.entries })
            val nextSyncedFolders = current.syncedFolders.filterTo(LinkedHashSet()) { folder ->
                runCatching { resolveMirrorPath(targetRoot, folder).run { isDirectory || mkdirs() } }.getOrDefault(false)
            }
            val oldPrivateFiles = mutableListOf<File>()

            for ((path, entry) in current.entries) {
                val target = runCatching { resolveMirrorPath(targetRoot, path) }.getOrNull()
                if (target == null) {
                    nextSyncedFiles.remove(path)
                    continue
                }
                val oldFile = File(entry.localPath)
                if (target.absolutePath == oldFile.absolutePath && target.isFile) {
                    nextEntries[path] = entry
                    continue
                }
                if (target.isFile) {
                    val liveSha = runCatching { target.digest().hex }.getOrNull()
                    val expectedSha = entry.localSha256 ?: entry.item.sha256
                    if (liveSha != null && expectedSha != null && !liveSha.equals(expectedSha, ignoreCase = true)) {
                        nextSyncedFiles.remove(path)
                    }
                    nextEntries[path] = entry.copy(
                        localPath = target.absolutePath,
                        localSha256 = liveSha ?: entry.localSha256,
                    )
                    if (oldFile.isFile && LocalMirrorAccess.isInsideDirectory(metadataRoot, oldFile)) {
                        oldPrivateFiles += oldFile
                    }
                    migrated++
                    continue
                }
                if (oldFile.isFile) {
                    runCatching {
                        target.parentFile?.mkdirs()
                        copyFileAtomically(oldFile, target)
                        val copiedSha = target.digest().hex
                        nextEntries[path] = entry.copy(
                            localPath = target.absolutePath,
                            localSha256 = entry.localSha256 ?: copiedSha,
                        )
                        if (LocalMirrorAccess.isInsideDirectory(metadataRoot, oldFile)) {
                            oldPrivateFiles += oldFile
                        }
                        migrated++
                    }.onFailure {
                        nextEntries[path] = entry
                        nextSyncedFiles.remove(path)
                    }
                } else {
                    nextSyncedFiles.remove(path)
                }
            }

            val next = current.copy(
                entries = nextEntries,
                syncedFiles = nextSyncedFiles,
                syncedFolders = nextSyncedFolders,
                mirrorRoot = targetRootPath,
                mirrorMarks = emptyMap(),
            )
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)

            val privateMirror = privateMirrorRoot(accountKey)
            for (oldFile in oldPrivateFiles) {
                if (oldFile.delete()) {
                    pruneEmptyParents(oldFile.parentFile, stopAt = File(metadataRoot, sanitizeKey(accountKey)))
                }
            }
            if (targetRoot.canonicalFile != privateMirror.canonicalFile && privateMirror.isDirectory) {
                pruneEmptySubtree(privateMirror, deleteRoot = true)
            }
            return migrated
        }
    }

    fun unpinFile(accountKey: String, path: String): UnpinResult {
        synchronized(lock) {
            val current = load(accountKey)
            val removed = current.entries[path]
            val baseline = current.syncedFiles[path]
            val remaining = current.entries - path
            val next = current.copy(
                entries = remaining,
                pinnedFiles = current.pinnedFiles - path,
                syncedFiles = current.syncedFiles - path,
            )
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)

            if (removed == null) return UnpinResult()
            val file = File(removed.localPath)
            if (!file.isFile) return UnpinResult()
            if (shouldPreserveModifiedFile(file, removed, baseline)) {
                return UnpinResult(removedFiles = 0, keptModifiedFiles = 1)
            }
            val deleted = deleteFileIfUnreferenced(file, remaining, accountKey)
            return UnpinResult(removedFiles = if (deleted) 1 else 0, keptModifiedFiles = 0)
        }
    }

    fun unpinFolder(accountKey: String, folderPath: String): UnpinResult {
        synchronized(lock) {
            val current = load(accountKey)
            val prefix = "$folderPath/"
            val removedEntries = current.entries.filterKeys { it == folderPath || it.startsWith(prefix) }
            val removedBaselines = current.syncedFiles.filterKeys { it == folderPath || it.startsWith(prefix) }
            val remainingEntries = current.entries.filterKeys { it != folderPath && !it.startsWith(prefix) }
            val remainingPinnedFolders = current.pinnedFolders.filterNot { it == folderPath || it.startsWith(prefix) }.toSet()
            val remainingPinnedFiles = current.pinnedFiles.filterNot { it == folderPath || it.startsWith(prefix) }.toSet()
            val remainingSyncedFiles = current.syncedFiles.filterKeys { it != folderPath && !it.startsWith(prefix) }
            val remainingSyncedFolders = current.syncedFolders.filterNot { it == folderPath || it.startsWith(prefix) }.toSet()

            val next = current.copy(
                entries = remainingEntries,
                pinnedFolders = remainingPinnedFolders,
                pinnedFiles = remainingPinnedFiles,
                syncedFiles = remainingSyncedFiles,
                syncedFolders = remainingSyncedFolders,
                mirrorMarks = current.mirrorMarks.filterKeys { it != folderPath && !it.startsWith(prefix) },
                unsyncable = current.unsyncable.filterNot { it.startsWith(prefix) }.toSet(),
            )
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)

            var removedCount = 0
            var keptCount = 0
            val handledPaths = HashSet<String>()
            for ((path, entry) in removedEntries) {
                val file = File(entry.localPath)
                handledPaths += runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
                if (!file.isFile) continue
                if (shouldPreserveModifiedFile(file, entry, removedBaselines[path])) {
                    keptCount++
                } else if (deleteFileIfUnreferenced(file, remainingEntries, accountKey)) {
                    removedCount++
                }
            }

            // Clean up any empty directories under the mirrored folder, keeping untracked user edits safe.
            val mirroredDir = runCatching { mirrorTarget(accountKey, folderPath) }.getOrNull()
            if (mirroredDir != null && mirroredDir.isDirectory) {
                if (isUsingSharedMirror()) {
                    mirroredDir.walkBottomUp().forEach { node ->
                        if (node.isFile && !isIgnoredMirrorName(node.name)) {
                            val canon = runCatching { node.canonicalPath }.getOrElse { node.absolutePath }
                            if (canon !in handledPaths) keptCount++
                        }
                    }
                }
                pruneEmptySubtree(mirroredDir, deleteRoot = true)
                pruneEmptyParents(mirroredDir.parentFile, stopAt = activeMirrorRoot(accountKey))
            }
            return UnpinResult(removedFiles = removedCount, keptModifiedFiles = keptCount)
        }
    }

    fun clearAccount(accountKey: String): UnpinResult {
        synchronized(lock) {
            val current = load(accountKey)
            var removed = 0
            var kept = 0
            for (folder in current.topLevelPinnedFolders()) {
                val res = unpinFolder(accountKey, folder)
                removed += res.removedFiles
                kept += res.keptModifiedFiles
            }
            for (entry in load(accountKey).entries.keys.toList()) {
                val res = unpinFile(accountKey, entry)
                removed += res.removedFiles
                kept += res.keptModifiedFiles
            }
            val accountDir = File(metadataRoot, sanitizeKey(accountKey))
            accountDir.deleteRecursively()
            mutable.value = mutable.value + (accountKey to OfflineIndex())
            return UnpinResult(removedFiles = removed, keptModifiedFiles = kept)
        }
    }

    /**
     * Lists offline items for in-app browsing without network access.
     *
     * At `folderPath == ""`, returns top-level pinned folders and individually pinned files.
     * Inside a pinned folder, reads the live local mirror directory merged with stored metadata so
     * subfolders and newly created local files (e.g. Obsidian notes) appear immediately offline.
     */
    fun listOfflineItems(accountKey: String, folderPath: String): List<DriveItem> {
        val index = load(accountKey)
        if (folderPath.isEmpty()) {
            val items = LinkedHashMap<String, DriveItem>()
            for (folder in index.topLevelPinnedFolders()) {
                items[folder] = summarizeLocalFolder(accountKey, index, folder)
            }
            for (entry in index.standalonePinnedEntries()) {
                val file = File(entry.localPath)
                if (file.isFile) {
                    items[entry.item.path] = entry.item.copy(sizeBytes = file.length())
                }
            }
            return items.values.toList()
        }

        val normalized = runCatching { DrivePaths.normalize(folderPath) }.getOrNull() ?: return emptyList()
        val prefix = "$normalized/"
        val children = LinkedHashMap<String, DriveItem>()

        // 1. Live directory scan when the mirrored folder exists on disk.
        val localDir = runCatching { mirrorTarget(accountKey, normalized) }.getOrNull()
        if (localDir != null && localDir.isDirectory) {
            val listed = localDir.listFiles().orEmpty()
            val names = listed.mapTo(HashSet()) { it.name }
            val paths = MirrorPaths(index.entries.keys + index.syncedFolders)
            for (child in listed) {
                if (isIgnoredMirrorName(child.name)) continue
                if (Files.isSymbolicLink(child.toPath())) continue
                val childPath = paths.of(normalized, child, names) ?: continue
                if (child.isDirectory) {
                    children[childPath] = summarizeLocalFolder(accountKey, index, childPath)
                } else if (child.isFile) {
                    val stored = index.entries[childPath]?.item
                    val size = child.length()
                    val mtime = Instant.ofEpochMilli(child.lastModified().coerceAtLeast(0L)).toString()
                    children[childPath] = stored?.copy(sizeBytes = size) ?: DriveItem(
                        id = "local:$childPath",
                        name = child.name,
                        path = childPath,
                        type = "file",
                        sizeBytes = size,
                        mime = LocalMirrorAccess.inferMimeType(child.name, null).takeUnless { it == "*/*" },
                        sha256 = null,
                        updatedAt = mtime,
                    )
                }
            }
        }

        // 2. Fallback for any indexed offline entries not yet migrated into mirrorTarget.
        val directSubfolders = LinkedHashSet<String>()
        for ((entryPath, entry) in index.entries) {
            if (!entryPath.startsWith(prefix)) continue
            val remainder = entryPath.removePrefix(prefix)
            if ('/' !in remainder) {
                if (entryPath !in children && File(entry.localPath).isFile) {
                    children[entryPath] = entry.item
                }
            } else {
                val subName = remainder.substringBefore('/')
                directSubfolders += "$normalized/$subName"
            }
        }
        for (sub in directSubfolders) {
            if (sub !in children) {
                children[sub] = summarizeLocalFolder(accountKey, index, sub)
            }
        }
        return children.values.toList()
    }

    private fun summarizeLocalFolder(accountKey: String, index: OfflineIndex, folderPath: String): DriveItem {
        val prefix = "$folderPath/"
        var bytes = 0L
        var fileCount = 0L
        var latestUpdated = ""

        val localDir = runCatching { mirrorTarget(accountKey, folderPath) }.getOrNull()
        if (localDir != null && localDir.isDirectory) {
            localDir.walkTopDown()
                .onEnter { dir -> !Files.isSymbolicLink(dir.toPath()) && !isIgnoredMirrorName(dir.name) }
                .forEach { node ->
                    if (node.isFile && !isIgnoredMirrorName(node.name) && !Files.isSymbolicLink(node.toPath())) {
                        bytes += node.length()
                        fileCount++
                    }
                }
            val dirMod = localDir.lastModified()
            if (dirMod > 0L) latestUpdated = Instant.ofEpochMilli(dirMod).toString()
        }
        if (fileCount == 0L) {
            for ((path, entry) in index.entries) {
                if (path.startsWith(prefix)) {
                    bytes += entry.item.sizeBytes.coerceAtLeast(0L)
                    fileCount++
                    if (entry.item.updatedAt > latestUpdated) latestUpdated = entry.item.updatedAt
                }
            }
        }
        if (latestUpdated.isEmpty()) {
            latestUpdated = Instant.ofEpochMilli(index.lastSyncedAt ?: System.currentTimeMillis()).toString()
        }
        return DriveItem(
            id = "offline-folder:$folderPath",
            name = folderPath.substringAfterLast('/'),
            path = folderPath,
            type = "folder",
            sizeBytes = 0L,
            mime = null,
            sha256 = null,
            updatedAt = latestUpdated,
            folderBytes = bytes,
            folderFileCount = fileCount,
        )
    }

    private fun shouldPreserveModifiedFile(
        file: File,
        entry: OfflineEntry,
        baseline: SyncBaselineFile?,
    ): Boolean {
        if (!isUsingSharedMirror()) return false
        val expected = entry.localSha256 ?: baseline?.localSha256 ?: entry.item.sha256 ?: baseline?.sha256 ?: return true
        val actual = runCatching { file.digest().hex }.getOrNull() ?: return true
        return !actual.equals(expected, ignoreCase = true)
    }

    private fun deleteFileIfUnreferenced(
        file: File,
        remaining: Map<String, OfflineEntry>,
        accountKey: String,
    ): Boolean {
        if (remaining.values.any { it.localPath == file.absolutePath }) return false
        val deleted = file.delete()
        if (deleted) {
            val stopAt = if (LocalMirrorAccess.isInsideDirectory(metadataRoot, file)) {
                File(metadataRoot, sanitizeKey(accountKey))
            } else {
                activeMirrorRoot(accountKey)
            }
            pruneEmptyParents(file.parentFile, stopAt)
        }
        return deleted
    }

    private fun deletePrivateFileIfUnreferenced(localPath: String, remaining: Map<String, OfflineEntry>) {
        if (remaining.values.any { it.localPath == localPath }) return
        val f = File(localPath)
        if (!LocalMirrorAccess.isInsideDirectory(metadataRoot, f)) return
        if (f.delete()) {
            f.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
        }
    }

    private fun pruneEmptyParents(start: File?, stopAt: File) {
        val stopCanonical = runCatching { stopAt.canonicalFile }.getOrElse { stopAt.absoluteFile }
        var cur = start
        while (cur != null) {
            val curCanonical = runCatching { cur.canonicalFile }.getOrElse { cur.absoluteFile }
            if (curCanonical == stopCanonical || !LocalMirrorAccess.isInsideDirectory(stopCanonical, curCanonical)) break
            val children = cur.listFiles()
            if (children == null || children.isNotEmpty()) break
            if (!cur.delete()) break
            cur = cur.parentFile
        }
    }

    private fun pruneEmptySubtree(dir: File, deleteRoot: Boolean) {
        if (!dir.isDirectory) return
        val children = dir.listFiles().orEmpty()
        for (child in children) {
            if (child.isDirectory && !isIgnoredMirrorName(child.name) && !Files.isSymbolicLink(child.toPath())) {
                pruneEmptySubtree(child, deleteRoot = true)
            } else if (child.isFile && isDisposableMirrorName(child.name)) {
                child.delete()
            }
        }
        if (deleteRoot && dir.listFiles()?.isEmpty() == true) {
            dir.delete()
        }
    }

    private fun upgradeLegacyIndex(index: OfflineIndex): OfflineIndex {
        var next = index
        // A checkpoint from an interrupted folder download is not a standalone pin.
        if (next.mirrorRoot == null && next.pinnedFiles.isEmpty() && next.entries.isNotEmpty()) {
            val inferredFiles = next.entries.keys.filter { next.pinnedAncestorOf(it) == null }.toSet()
            if (inferredFiles.isNotEmpty()) {
                next = next.copy(pinnedFiles = inferredFiles)
            }
        }
        if (next.syncedFiles.isEmpty() && next.entries.isNotEmpty()) {
            val inferredSynced = next.entries.mapNotNull { (path, entry) ->
                val sha = entry.item.sha256 ?: entry.localSha256 ?: return@mapNotNull null
                path to SyncBaselineFile(
                    sha256 = sha,
                    etag = entry.item.etag,
                    sizeBytes = entry.item.sizeBytes,
                    updatedAt = entry.item.updatedAt,
                    localSha256 = entry.localSha256,
                )
            }.toMap()
            if (inferredSynced.isNotEmpty()) {
                next = next.copy(syncedFiles = inferredSynced)
            }
        }
        if (next.syncedFolders.isEmpty() && next.pinnedFolders.isNotEmpty()) {
            val inferredFolders = LinkedHashSet(next.pinnedFolders)
            for (path in next.entries.keys) {
                inferredFolders += ancestorFoldersWithinPinned(path, next.pinnedFolders)
            }
            next = next.copy(syncedFolders = inferredFolders)
        }
        return next
    }

    private fun pruneMissingFiles(index: OfflineIndex): OfflineIndex {
        val valid = index.entries.filterValues { File(it.localPath).isFile }
        return if (valid.size == index.entries.size) index else index.copy(entries = valid)
    }

    private fun ancestorFoldersWithinPinned(filePath: String, pinnedFolders: Set<String>): Set<String> {
        val root = OfflineIndex(pinnedFolders = pinnedFolders).pinnedAncestorOf(filePath) ?: return emptySet()
        return ancestorFolders(filePath, minPrefix = root)
    }

    private fun ancestorFolders(path: String, minPrefix: String): Set<String> {
        val out = LinkedHashSet<String>()
        var cur = path.substringBeforeLast('/', "")
        while (cur.isNotEmpty() && (cur == minPrefix || cur.startsWith("$minPrefix/"))) {
            out += cur
            if (cur == minPrefix) break
            cur = cur.substringBeforeLast('/', "")
        }
        return out
    }

    private fun privateMirrorRoot(accountKey: String): File =
        File(File(metadataRoot, sanitizeKey(accountKey)), "mirror")

    private fun manifestFile(accountKey: String): File {
        val dir = File(metadataRoot, sanitizeKey(accountKey))
        dir.mkdirs()
        return File(dir, "pins.json")
    }

    private fun readManifest(accountKey: String): OfflineIndex {
        val file = manifestFile(accountKey)
        if (!file.isFile) return OfflineIndex()
        return runCatching { driveJson.decodeFromString<OfflineIndex>(file.readText()) }
            .getOrDefault(OfflineIndex())
    }

    private fun writeManifest(accountKey: String, index: OfflineIndex) {
        val file = manifestFile(accountKey)
        val tmp = File(file.parentFile, "pins.json.tmp")
        tmp.writeText(driveJson.encodeToString(index))
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun sanitizeKey(raw: String): String =
        raw.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.ifEmpty { "default" }
}

internal fun installFileAtomically(
    source: File,
    target: File,
    replace: Boolean = true,
    beforeInstall: () -> Unit = {},
) {
    val parent = target.absoluteFile.parentFile
        ?: throw IllegalArgumentException("Target has no parent: ${target.path}")
    parent.mkdirs()
    val staged = File(parent, ".${UUID.randomUUID()}$MIRROR_TEMP_SUFFIX")
    try {
        try {
            Files.move(source.toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            copyFileContents(source, staged)
            source.delete()
        }
        beforeInstall()
        if (replace) {
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } else {
            Files.move(staged.toPath(), target.toPath())
        }
    } finally {
        if (staged.exists()) staged.delete()
    }
}

internal fun copyFileAtomically(source: File, target: File) {
    val parent = target.absoluteFile.parentFile
        ?: throw IllegalArgumentException("Target has no parent: ${target.path}")
    parent.mkdirs()
    val staged = File(parent, ".${UUID.randomUUID()}$MIRROR_TEMP_SUFFIX")
    try {
        copyFileContents(source, staged)
        Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } finally {
        if (staged.exists()) staged.delete()
    }
}

private fun copyFileContents(source: File, destination: File) {
    source.inputStream().use { input ->
        destination.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            output.flush()
        }
    }
}

/**
 * Bounded LRU thumbnail & temporary viewer cache for Android (`cacheDir/thumbs` + `cacheDir/viewer`).
 */
internal class MediaCache(context: Context) {
    private val thumbDir = File(context.cacheDir, "thumbs").apply { mkdirs() }
    private val viewerDir = File(context.cacheDir, "viewer").apply { mkdirs() }
    private val memory = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    fun getMemoryBitmap(shaOrPath: String, size: Int): Bitmap? = memory.get(cacheKey(shaOrPath, size))

    suspend fun loadOrFetchBitmap(
        item: DriveItem,
        size: Int,
        offlineFile: File?,
        fetchBytes: suspend () -> ByteArray,
    ): Bitmap? {
        val keyToken = item.sha256 ?: item.path
        val key = cacheKey(keyToken, size)
        memory.get(key)?.let { return it }

        return withContext(Dispatchers.IO) {
            val diskFile = File(thumbDir, "$key.jpg")
            if (diskFile.isFile && diskFile.length() > 0L) {
                diskFile.setLastModified(System.currentTimeMillis())
                val decoded = decodeSampled(diskFile, size)
                if (decoded != null) {
                    memory.put(key, decoded)
                    return@withContext decoded
                }
            }
            if (offlineFile != null && offlineFile.isFile && item.mediaKind() == MediaKind.Image) {
                val decoded = decodeSampled(offlineFile, size)
                if (decoded != null) {
                    memory.put(key, decoded)
                    return@withContext decoded
                }
            }
            val bytes = runCatching { fetchBytes() }.getOrNull() ?: return@withContext null
            if (bytes.isEmpty()) return@withContext null
            runCatching {
                val tmp = File.createTempFile("th-", ".tmp", thumbDir)
                tmp.writeBytes(bytes)
                Files.move(tmp.toPath(), diskFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                pruneDir(thumbDir, MAX_THUMB_DISK_BYTES)
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
            memory.put(key, decoded)
            decoded
        }
    }

    suspend fun getOrDownloadViewerFile(
        item: DriveItem,
        offlineFile: File?,
        download: suspend (File) -> Unit,
    ): File {
        if (offlineFile != null && offlineFile.isFile) return offlineFile
        return withContext(Dispatchers.IO) {
            val sha = (item.sha256 ?: sha256(item.path.byteInputStream()).hex)
                .lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.ifEmpty { "item" }
            val safeName = item.name.substringAfterLast('/').replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
                .ifBlank { "file" }
            val bucket = File(viewerDir, sha).apply { mkdirs() }
            val cached = File(bucket, safeName)
            if (cached.isFile && (item.sizeBytes <= 0L || cached.length() == item.sizeBytes)) {
                cached.setLastModified(System.currentTimeMillis())
                return@withContext cached
            }
            val tmp = File.createTempFile("view-", ".part", viewerDir)
            try {
                download(tmp)
                Files.move(tmp.toPath(), cached.toPath(), StandardCopyOption.REPLACE_EXISTING)
                cached.setLastModified(System.currentTimeMillis())
                pruneDir(viewerDir, MAX_VIEWER_DISK_BYTES)
                cached
            } finally {
                tmp.delete()
            }
        }
    }

    private fun cacheKey(token: String, size: Int): String {
        val hex = token.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        val base = if (hex.length >= 16) hex.take(32) else sha256(token.byteInputStream()).hex.take(32)
        return "${base}_$size"
    }

    private fun decodeSampled(file: File, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > maxDim * 2) {
                inSampleSize *= 2
            }
        }
        return BitmapFactory.decodeFile(file.path, opts)
    }

    private fun pruneDir(dir: File, maxBytes: Long) {
        val files = dir.walkBottomUp().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) return
        val target = maxBytes * 3 / 4
        for (file in files.sortedBy { it.lastModified() }) {
            if (total <= target) break
            val len = file.length()
            if (file.delete()) {
                total = (total - len).coerceAtLeast(0L)
                file.parentFile?.takeIf { it != dir && it.list()?.isEmpty() == true }?.delete()
            }
        }
    }

    private companion object {
        const val MAX_THUMB_DISK_BYTES = 64L * 1024 * 1024
        const val MAX_VIEWER_DISK_BYTES = 192L * 1024 * 1024
    }
}
