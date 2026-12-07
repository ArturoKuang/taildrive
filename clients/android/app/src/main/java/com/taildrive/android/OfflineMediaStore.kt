package com.taildrive.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
private val AUDIO_EXTS = setOf("mp3", "m4a", "wav", "aac", "flac", "ogg", "opus", "aiff")
private val TEXT_EXTS = setOf(
    "txt", "md", "markdown", "json", "yaml", "yml", "toml", "xml", "csv", "tsv",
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
internal data class OfflineEntry(
    val item: DriveItem,
    val localPath: String,
    val pinnedAt: Long,
)

@Serializable
internal data class OfflineIndex(
    val entries: Map<String, OfflineEntry> = emptyMap(),
    val pinnedFolders: Set<String> = emptySet(),
) {
    val totalBytes: Long get() = entries.values.sumOf { it.item.sizeBytes.coerceAtLeast(0L) }
    fun isPinned(item: DriveItem): Boolean =
        if (item.isFolder) item.path in pinnedFolders else item.path in entries
}

/**
 * Dropbox-style per-device offline storage for Android.
 *
 * All files are online-only by default on mobile; users toggle "Available offline" on
 * any file or folder to cache a SHA-256-verified local copy inside `filesDir/offline/`.
 */
internal class OfflineStore(private val rootDir: File) {
    constructor(context: Context) : this(File(context.filesDir, "offline"))

    private val lock = Any()
    private val mutable = MutableStateFlow<Map<String, OfflineIndex>>(emptyMap())
    val indices = mutable.asStateFlow()

    fun load(accountKey: String): OfflineIndex {
        synchronized(lock) {
            mutable.value[accountKey]?.let { return it }
            val parsed = readManifest(accountKey)
            val cleaned = pruneMissingFiles(parsed)
            if (cleaned != parsed) writeManifest(accountKey, cleaned)
            mutable.value = mutable.value + (accountKey to cleaned)
            return cleaned
        }
    }

    fun localFile(accountKey: String, item: DriveItem): File? {
        val entry = load(accountKey).entries[item.path] ?: return null
        val file = File(entry.localPath)
        if (!file.isFile) return null
        val expectedSha = item.sha256
        val storedSha = entry.item.sha256
        if (expectedSha != null && storedSha != null && !expectedSha.equals(storedSha, ignoreCase = true)) {
            return null
        }
        return file
    }

    fun localFileAnyVersion(accountKey: String, path: String): File? {
        val entry = load(accountKey).entries[path] ?: return null
        val file = File(entry.localPath)
        return file.takeIf { it.isFile }
    }

    fun installPinnedFile(accountKey: String, item: DriveItem, tempFile: File): File {
        synchronized(lock) {
            val safeAccount = sanitizeKey(accountKey)
            val safeHash = sanitizeKey(item.sha256 ?: sha256(item.path.byteInputStream()).hex)
            val safeName = sanitizeFilename(item.name)
            val targetDir = File(File(rootDir, safeAccount), safeHash)
            targetDir.mkdirs()
            val target = File(targetDir, safeName)
            Files.move(tempFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)

            val current = load(accountKey)
            val previous = current.entries[item.path]
            val updatedEntries = current.entries + (item.path to OfflineEntry(item, target.absolutePath, System.currentTimeMillis()))
            val next = current.copy(entries = updatedEntries)
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)

            if (previous != null && previous.localPath != target.absolutePath) {
                deleteIfUnreferenced(previous.localPath, updatedEntries)
            }
            return target
        }
    }

    fun markFolderPinned(accountKey: String, folderPath: String) {
        synchronized(lock) {
            val current = load(accountKey)
            val next = current.copy(pinnedFolders = current.pinnedFolders + folderPath)
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)
        }
    }

    fun unpinFile(accountKey: String, path: String) {
        synchronized(lock) {
            val current = load(accountKey)
            val removed = current.entries[path] ?: return
            val remaining = current.entries - path
            val next = current.copy(entries = remaining)
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)
            deleteIfUnreferenced(removed.localPath, remaining)
        }
    }

    fun unpinFolder(accountKey: String, folderPath: String) {
        synchronized(lock) {
            val current = load(accountKey)
            val prefix = "$folderPath/"
            val removed = current.entries.filterKeys { it == folderPath || it.startsWith(prefix) }
            val remaining = current.entries.filterKeys { it != folderPath && !it.startsWith(prefix) }
            val remainingFolders = current.pinnedFolders.filterNot { it == folderPath || it.startsWith(prefix) }.toSet()
            val next = OfflineIndex(entries = remaining, pinnedFolders = remainingFolders)
            writeManifest(accountKey, next)
            mutable.value = mutable.value + (accountKey to next)
            removed.values.forEach { deleteIfUnreferenced(it.localPath, remaining) }
        }
    }

    fun clearAccount(accountKey: String) {
        synchronized(lock) {
            val accountDir = File(rootDir, sanitizeKey(accountKey))
            accountDir.deleteRecursively()
            mutable.value = mutable.value + (accountKey to OfflineIndex())
        }
    }

    private fun deleteIfUnreferenced(localPath: String, remaining: Map<String, OfflineEntry>) {
        if (remaining.values.none { it.localPath == localPath }) {
            val f = File(localPath)
            f.delete()
            f.parentFile?.takeIf { it.list()?.isEmpty() == true }?.delete()
        }
    }

    private fun pruneMissingFiles(index: OfflineIndex): OfflineIndex {
        val valid = index.entries.filterValues { File(it.localPath).isFile }
        return if (valid.size == index.entries.size) index else index.copy(entries = valid)
    }

    private fun manifestFile(accountKey: String): File {
        val dir = File(rootDir, sanitizeKey(accountKey))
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

    private fun sanitizeFilename(raw: String): String {
        val leaf = raw.substringAfterLast('/').replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        return leaf.takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "file"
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
