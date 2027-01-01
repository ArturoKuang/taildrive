package com.taildrive.android

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.text.Normalizer
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal val driveJson = Json { ignoreUnknownKeys = true }
internal const val MULTIPART_THRESHOLD = 8 * 1024 * 1024
internal const val CHECKSUM_HEADER = "X-Content-SHA256"
internal const val DEFAULT_SERVER = "http://100.97.87.111:8787"

internal data class Connection(val url: String, val token: String) {
    val accountKey = sha256("$url\n$token".byteInputStream()).hex

    override fun toString(): String = "Connection($url)"

    companion object {
        fun parse(host: String, token: String): Connection {
            val value = host.trim()
            val url = (if ("://" in value) value else "https://$value").toHttpUrlOrNull()
            require(url != null && url.encodedPath == "/" && url.query == null &&
                url.fragment == null && url.username.isEmpty() && url.password.isEmpty()) {
                "Enter a server origin, for example https://arturos-mac-mini.<tailnet>.ts.net."
            }
            require(url.scheme == "https" || url.host.isTailnetAddress()) {
                "Use HTTPS for hostnames. HTTP is available for Tailscale IPv4 addresses."
            }
            val secret = token.trim()
            require(secret.isNotEmpty() && secret.all { it in '\u0021'..'\u007e' }) {
                "Enter a valid scoped Bearer token."
            }
            return Connection(url.toString(), secret)
        }
    }
}

private fun String.isTailnetAddress(): Boolean {
    val octets = split('.').map { part ->
        val value = part.toIntOrNull() ?: return false
        if (value.toString() != part) return false
        value
    }
    return octets.size == 4 && octets[0] == 100 && octets[1] in 64..127 &&
        octets.all { it in 0..255 }
}

@Serializable
internal data class Quota(
    @SerialName("used_bytes") val usedBytes: Long,
    @SerialName("limit_bytes") val limitBytes: Long,
    @SerialName("remaining_bytes") val remainingBytes: Long,
    val status: String,
) {
    val fraction: Float get() = if (limitBytes > 0) {
        (usedBytes.toDouble() / limitBytes).toFloat().coerceIn(0f, 1f)
    } else 0f
}

@Serializable
internal data class Health(
    val node: String,
    val quota: Quota,
    @SerialName("latest_build_number") val latestBuildNumber: Long? = null,
)

@Serializable
internal data class DriveItem(
    val id: String,
    val name: String,
    val path: String,
    val type: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    val mime: String? = null,
    val sha256: String? = null,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("sync_mode") val syncMode: String = "offline",
    @SerialName("sync_mode_inherited") val syncModeInherited: Boolean = true,
    @SerialName("folder_bytes") val folderBytes: Long? = null,
    @SerialName("folder_file_count") val folderFileCount: Long? = null,
    val etag: String? = null,
) {
    val isFolder: Boolean get() = type == "folder"
    val isOnlineOnlyOnMac: Boolean get() = syncMode == "online_only"
}

@Serializable
internal data class FilePage(
    val items: List<DriveItem>,
    @SerialName("next_cursor") val nextCursor: String? = null,
)

@Serializable
internal data class UploadResult(val item: DriveItem, val quota: Quota)

@Serializable
internal data class ShareLink(val url: String, @SerialName("expires_at") val expiresAt: String) {
    fun absolute(base: HttpUrl): ShareLink =
        copy(url = base.resolve(url)?.toString() ?: throw DriveFailure("ERR_INVALID_SHARE", "Invalid share link."))
}

@Serializable
internal data class MediaTicket(
    val ticket: String,
    @SerialName("content_url") val contentUrl: String,
    @SerialName("preview_url") val previewUrl: String,
    @SerialName("expires_at") val expiresAt: String,
) {
    fun absolute(base: HttpUrl): MediaTicket = copy(
        contentUrl = base.resolve(contentUrl)?.toString()
            ?: throw DriveFailure("ERR_INVALID_RESPONSE", "Invalid media content URL."),
        previewUrl = base.resolve(previewUrl)?.toString()
            ?: throw DriveFailure("ERR_INVALID_RESPONSE", "Invalid media preview URL."),
    )
}

@Serializable
internal data class ErrorEnvelope(val error: ErrorBody)

@Serializable
internal data class ErrorBody(
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val details: JsonElement? = null,
)

internal class DriveFailure(
    val code: String,
    override val message: String,
    val status: Int? = null,
    val retryable: Boolean = false,
    val details: JsonElement? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    val isQuota: Boolean get() = status == 507 || status == 413 ||
        code == "ERR_QUOTA_EXCEEDED" || code == "ERR_DISK_FLOOR"

    /** Another device changed the path first, and the server kept its version. */
    val isLostRace: Boolean get() = status == 409 && code == "ERR_CONFLICT"

    /** An upload that lost the race. A large one gets a 404, because the winner ended its session. */
    val isLostUpload: Boolean get() = isLostRace || (status == 404 && code == "ERR_NOT_FOUND")

    /** The local file changed while it was being uploaded. Also a 409, but no other device is involved. */
    val isSourceChanged: Boolean get() = code == SOURCE_CHANGED

    companion object {
        const val SOURCE_CHANGED = "ERR_SOURCE_CHANGED"

        fun fromResponse(status: Int, body: String): DriveFailure {
            val error = runCatching { driveJson.decodeFromString<ErrorEnvelope>(body).error }.getOrNull()
            return DriveFailure(
                error?.code ?: "HTTP_$status",
                error?.message ?: "TailDrive returned HTTP $status.",
                status,
                retryable = status != 507 && (status == 429 || status in 500..599 ||
                    (status == 408 && error?.retryable == true)),
                details = error?.details,
            )
        }
    }
}

internal data class Digest(val bytes: Long, val hex: String)
internal data class UploadSource(val file: File, val digest: Digest, val mime: String?)

internal sealed interface TransferProgress {
    data class Bytes(val sent: Long, val total: Long) : TransferProgress
    data class Backoff(val attempt: Int) : TransferProgress
}

internal interface TailDriveRepository {
    suspend fun health(): Health
    suspend fun list(path: String, cursor: String? = null): FilePage
    suspend fun createFolder(path: String): DriveItem
    suspend fun delete(path: String, recursive: Boolean): Quota
    /**
     * Deletes a file or empty folder only if it is still the listed [item]. Sync uses this so it
     * never removes a version it has not seen. Fails with [DriveFailure.isLostRace] otherwise.
     */
    suspend fun deleteUnchanged(item: DriveItem): Quota
    suspend fun share(path: String): ShareLink
    /**
     * Replaces the version with ETag [ifMatch], or creates the file when it is null. Never
     * overwrites any other version. That fails with [DriveFailure.isLostUpload].
     *
     * If the file changes meanwhile, this either fails with [DriveFailure.isSourceChanged] or returns
     * the item for the newer content that was stored. It never tries again with the old [source].
     *
     * An upload cancelled at the last moment may still succeed and return, so record the result
     * without suspending first. After any other end without an answer, the file may be there or not.
     */
    suspend fun upload(
        path: String,
        source: UploadSource,
        progress: (TransferProgress) -> Unit,
        ifMatch: String? = null,
    ): UploadResult
    suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit = {})
    suspend fun fetchThumbnail(path: String, size: Int): ByteArray =
        throw DriveFailure("ERR_UNSUPPORTED", "Thumbnails are unavailable.")
    suspend fun createMediaTicket(path: String, ttlSeconds: Long = 900L): MediaTicket =
        throw DriveFailure("ERR_UNSUPPORTED", "Media tickets are unavailable.")
    suspend fun setSyncMode(path: String, onlineOnly: Boolean): DriveItem =
        throw DriveFailure("ERR_UNSUPPORTED", "Sync mode updates are unavailable.")
}

internal suspend fun TailDriveRepository.listAll(path: String): List<DriveItem> = buildList {
    var cursor: String? = null
    val seen = mutableSetOf<String>()
    do {
        val page = list(path, cursor)
        addAll(page.items)
        cursor = page.nextCursor
        if (cursor != null && !seen.add(cursor)) {
            throw DriveFailure("ERR_INVALID_RESPONSE", "The server repeated a file listing cursor.")
        }
    } while (cursor != null)
}

/** The item at [path] now, or null when nothing is there. */
internal suspend fun TailDriveRepository.find(path: String): DriveItem? =
    listSiblings(path).firstOrNull { it.path == path }

/** Everything in the folder of [path]. A folder that does not exist yet is empty. */
internal suspend fun TailDriveRepository.listSiblings(path: String): List<DriveItem> = try {
    listAll(path.substringBeforeLast('/', ""))
} catch (failure: DriveFailure) {
    if (failure.status == 404 || failure.code == "ERR_NOT_FOUND") emptyList() else throw failure
}

internal object DrivePaths {
    fun normalize(raw: String, allowRoot: Boolean = false): String {
        if (raw.isEmpty() && allowRoot) return raw
        val path = Normalizer.normalize(raw, Normalizer.Form.NFC)
        require(path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            path.none { it == '\\' || it.isISOControl() } && path.utf8Size() <= 1024 &&
            Charsets.UTF_8.newEncoder().canEncode(path)) { "Enter a valid relative drive path." }
        return path
    }

    fun child(parent: String, name: String): String {
        require('/' !in name) { "A name cannot contain a slash." }
        return normalize(if (parent.isEmpty()) name else "$parent/$name")
    }

    fun conflict(raw: String, host: String, timestamp: String): String {
        val path = normalize(raw)
        val parent = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val tag = Normalizer.normalize("$host-$timestamp".filterNot {
            it == '/' || it == '\\' || it.isISOControl()
        }, Normalizer.Form.NFC)
        val suffix = " (conflict $tag)${name.substring(dot)}"
        val budget = minOf(255, 1024 - parent.utf8Size() - if (parent.isEmpty()) 0 else 1)
        var renamed = if (suffix.utf8Size() <= budget) {
            name.substring(0, dot).takeUtf8(budget - suffix.utf8Size()) + suffix
        } else {
            "${sha256((name + suffix).byteInputStream()).hex}.conflict".take(budget)
        }
        if (renamed == name) {
            renamed = (if (renamed.first() == 'c') "d" else "c") +
                renamed.substring(Character.charCount(renamed.codePointAt(0)))
        }
        return child(parent, renamed)
    }

    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

    private fun String.takeUtf8(budget: Int): String {
        var end = 0
        var remaining = budget
        while (end < length) {
            val point = codePointAt(end)
            val count = Character.charCount(point)
            remaining -= substring(end, end + count).utf8Size()
            if (remaining < 0) break
            end += count
        }
        return substring(0, end)
    }
}

internal fun File.digest(): Digest = inputStream().use { sha256(it) }

internal fun sha256(input: InputStream, onBytes: (Long) -> Unit = {}): Digest =
    digestStream(input, onBytes = onBytes)

internal fun digestStream(
    input: InputStream,
    write: (ByteArray, Int) -> Unit = { _, _ -> },
    onBytes: (Long) -> Unit = {},
): Digest {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        hash.update(buffer, 0, count)
        write(buffer, count)
        total += count
        onBytes(total)
    }
    return Digest(total, hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) })
}

internal fun Digest.verify(expected: String?, length: Long) {
    if (!hex.equals(expected, ignoreCase = true) || (length >= 0 && bytes != length)) {
        throw DriveFailure("ERR_DOWNLOAD_INTEGRITY", "The downloaded data failed SHA-256 verification.")
    }
}

internal suspend fun <T> retryTransfer(
    progress: (TransferProgress) -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
    action: suspend () -> T,
): T {
    val backoff = listOf(1000L, 2000L, 4000L)
    for ((index, wait) in backoff.withIndex()) {
        try {
            return action()
        } catch (failure: DriveFailure) {
            if (!failure.retryable || failure.isSourceChanged) throw failure
            progress(TransferProgress.Backoff(index + 1))
            pause(wait)
        }
    }
    return action()
}

/** Repeats [send] after network failures, unless an earlier attempt arrived or the file has changed. */
internal suspend fun TailDriveRepository.uploadWithRetries(
    path: String,
    source: UploadSource,
    progress: (TransferProgress) -> Unit,
    pause: suspend (Long) -> Unit = { delay(it) },
    send: suspend () -> UploadResult,
): UploadResult {
    var replay = false
    return retryTransfer(progress, pause) {
        if (replay) {
            val stored = find(path)?.takeIf { it.sha256.equals(source.digest.hex, ignoreCase = true) }
            if (stored != null) return@retryTransfer UploadResult(stored, health().quota)
            source.requireUnchanged()
        }
        replay = true
        val result = send()
        if (!source.digest.hex.equals(result.item.sha256, ignoreCase = true) && !source.hasChanged()) {
            throw DriveFailure("ERR_INVALID_RESPONSE", "The server did not confirm the uploaded SHA-256.")
        }
        result
    }
}

private fun UploadSource.hasChanged(): Boolean =
    runCatching { !file.digest().hex.equals(digest.hex, ignoreCase = true) }.getOrDefault(true)

private fun UploadSource.requireUnchanged() {
    if (hasChanged()) {
        throw DriveFailure(DriveFailure.SOURCE_CHANGED, "The file changed while it was being uploaded.", 409, retryable = true)
    }
}
