package com.taildrive.android

/*
 * An upload that was cancelled, or whose answer got lost, may have reached the server all the same. Until
 * the next look at the server, the index remembers what was sent. If exactly that content is there, this
 * phone saved it, and the file did not change anywhere else. Otherwise an edit made meanwhile would become
 * a conflict copy, and a file deleted meanwhile would come back.
 */

/** Whether [item] holds what this phone sent to its path without learning the outcome. */
internal fun OfflineIndex.isOwnUpload(item: DriveItem): Boolean =
    item.sha256 != null && unconfirmedUploads[item.path].orEmpty().any { it.equals(item.sha256, ignoreCase = true) }

/** The index as if the answers to the uploads that are on the [server] had arrived. */
internal fun OfflineIndex.withArrivedUploads(server: Map<String, DriveItem>): OfflineIndex {
    val arrived = unconfirmedUploads.keys.mapNotNull { server[it] }.filter(::isOwnUpload)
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
