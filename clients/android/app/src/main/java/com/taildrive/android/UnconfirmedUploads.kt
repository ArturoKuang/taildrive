package com.taildrive.android

/*
 * An upload that was cancelled, or whose answer got lost, may have reached the server all the same. Until
 * the next look at the server, the index remembers what was sent. If exactly that content is there, this
 * phone saved it, and the file did not change anywhere else. Otherwise an edit made meanwhile would become
 * a conflict copy, and a file deleted meanwhile would come back.
 *
 * Another device can write the same content too. Taken for this phone's, its file would be deleted along
 * with the one here, and the server has no trash. So only an upload that has just ended counts, and the
 * worst that happens to an older one is a conflict copy or a file that comes back.
 */
private const val UNCONFIRMED_UPLOAD_MS = 15 * 60_000L

/** What this phone sent to [path] without learning the outcome, and when it last heard of each upload. */
internal fun OfflineIndex.recentUploads(path: String, now: Long): Map<String, Long> =
    unconfirmedUploads[path].orEmpty().filterValues { now - it in 0..UNCONFIRMED_UPLOAD_MS }

/** Whether [item] holds one of the [recentUploads]. */
internal fun OfflineIndex.isOwnUpload(item: DriveItem, now: Long): Boolean =
    item.sha256 != null && recentUploads(item.path, now).keys.any { it.equals(item.sha256, ignoreCase = true) }

/** The index as if the answers to the uploads that are on the [server] had arrived. */
internal fun OfflineIndex.withArrivedUploads(server: Map<String, DriveItem>, now: Long): OfflineIndex {
    val arrived = unconfirmedUploads.keys.mapNotNull { server[it] }.filter { isOwnUpload(it, now) }
    return if (arrived.isEmpty()) this else copy(syncedFiles = syncedFiles + arrived.associate { it.path to it.asBaseline() })
}

/**
 * Drops uploads that no longer matter, because the baseline of their path was recorded or removed since
 * [before]. Compares references on purpose: recording the same version again settles an upload as well.
 */
internal fun OfflineIndex.withoutSettledUploads(before: OfflineIndex): OfflineIndex {
    if (unconfirmedUploads.isEmpty()) return this
    val open = unconfirmedUploads.filterKeys { syncedFiles[it] === before.syncedFiles[it] }
    return if (open.size == unconfirmedUploads.size) this else copy(unconfirmedUploads = open)
}

internal fun DriveItem.asBaseline() = SyncBaselineFile(
    sha256 = checkNotNull(sha256),
    etag = etag,
    sizeBytes = sizeBytes,
    updatedAt = updatedAt,
    localSha256 = sha256,
)
