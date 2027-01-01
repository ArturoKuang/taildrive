package com.taildrive.android

import kotlinx.serialization.Serializable

/*
 * An upload that was cancelled, or whose answer got lost, may have reached the server all the same, or
 * reach it later. So the index remembers what was sent. If the server has exactly that content at the next
 * look, this phone saved it, and the file did not change anywhere else. Otherwise an edit made meanwhile
 * would become a conflict copy, and a file deleted meanwhile would come back.
 *
 * Another device can write the same content too. Taken for this phone's, its file would be deleted along
 * with the one here, and the server has no trash. So only an upload that has just ended counts, and the
 * worst that happens to an older one is a conflict copy or a file that comes back.
 *
 * After that look the upload is [SentUpload.reverted]. The server can still save it: ETags are content
 * hashes, so its condition holds again as soon as the file has its old content back. Nobody can tell that
 * from another device's version, so both versions are kept.
 */
private const val UNCONFIRMED_UPLOAD_MS = 15 * 60_000L

/** An upload without an answer. [at] is when this phone last heard of it. */
@Serializable
internal data class SentUpload(val at: Long, val reverted: Boolean = false)

/** What this phone sent to [path] without learning the outcome, by SHA-256. */
internal fun OfflineIndex.recentUploads(path: String, now: Long): Map<String, SentUpload> =
    unconfirmedUploads[path].orEmpty().filterValues { now - it.at in 0..UNCONFIRMED_UPLOAD_MS }

private fun OfflineIndex.recentUploadOf(item: DriveItem, now: Long): SentUpload? =
    recentUploads(item.path, now).entries.firstOrNull { (sha, _) -> sha.equals(item.sha256, ignoreCase = true) }?.value

/** Whether [item] can only be one of the [recentUploads]. */
internal fun OfflineIndex.isOwnUpload(item: DriveItem, now: Long): Boolean =
    recentUploadOf(item, now)?.reverted == false

/**
 * The index as if the answers to the uploads that are on the [server] had arrived. Without a baseline,
 * the planner keeps both versions of a file, or brings it back if it is missing here.
 */
internal fun OfflineIndex.withArrivedUploads(server: Map<String, DriveItem>, now: Long): OfflineIndex {
    val arrived = unconfirmedUploads.keys.mapNotNull { server[it] }
        .filter { !it.sha256.equals(syncedFiles[it.path]?.sha256, ignoreCase = true) && recentUploadOf(it, now) != null }
    if (arrived.isEmpty()) return this
    val (own, unclear) = arrived.partition { isOwnUpload(it, now) }
    return copy(syncedFiles = syncedFiles + own.associate { it.path to it.asBaseline() } - unclear.map { it.path }.toSet())
}

/** The index without the last upload of [sha] to [path]. An [earlier] one with the same content may still be open. */
internal fun OfflineIndex.withoutUpload(path: String, sha: String, earlier: OfflineIndex): OfflineIndex {
    val open = unconfirmedUploads[path].orEmpty() - sha + earlier.unconfirmedUploads[path].orEmpty().filterKeys { it == sha }
    return copy(unconfirmedUploads = if (open.isEmpty()) unconfirmedUploads - path else unconfirmedUploads + (path to open))
}

/** [OfflineIndex.unconfirmedUploads] once this phone has moved on at the paths that match [isSettled]. */
internal fun OfflineIndex.revertedUploads(isSettled: (String) -> Boolean): Map<String, Map<String, SentUpload>> =
    unconfirmedUploads.mapValues { (path, sent) ->
        if (isSettled(path)) sent.mapValues { (_, upload) -> upload.copy(reverted = true) } else sent
    }

/** Compares references on purpose: recording the same version again settles an upload as well. */
internal fun OfflineIndex.withSettledUploads(before: OfflineIndex): OfflineIndex =
    if (unconfirmedUploads.isEmpty()) this
    else copy(unconfirmedUploads = revertedUploads { syncedFiles[it] !== before.syncedFiles[it] })

internal fun OfflineIndex.withoutExpiredUploads(now: Long): OfflineIndex = copy(
    unconfirmedUploads = unconfirmedUploads.mapValues { (path, _) -> recentUploads(path, now) }.filterValues { it.isNotEmpty() },
)

internal fun DriveItem.asBaseline() = SyncBaselineFile(
    sha256 = checkNotNull(sha256),
    etag = etag,
    sizeBytes = sizeBytes,
    updatedAt = updatedAt,
    localSha256 = sha256,
)
