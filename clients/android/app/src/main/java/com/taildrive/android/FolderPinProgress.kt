package com.taildrive.android

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Native callbacks can arrive concurrently, including from different stripes
// of the same file. Count each path once, even across transport retries.
internal class FolderPinProgress(
    files: List<DriveItem>,
    private val report: (OfflinePinEvent.Progress) -> Unit,
) {
    private val total = files.size
    private val totalBytes = files.sumOf { it.sizeBytes }
    private val running = mutableMapOf<String, TransferProgress>()
    private var completed = 0
    private var completedBytes = 0L

    init {
        publish()
    }

    @Synchronized
    fun transferring(item: DriveItem, event: TransferProgress) {
        // Native retries begin with a zero-byte callback. Keep the retry
        // visible until data actually flows, and ignore out-of-order stripes.
        if (event is TransferProgress.Bytes) {
            val previous = running[item.path] as? TransferProgress.Bytes
            if (event.sent <= (previous?.sent ?: 0L)) return
        }
        running[item.path] = event
        publish()
    }

    @Synchronized
    fun completed(item: DriveItem) {
        running.remove(item.path)
        completed++
        completedBytes += item.sizeBytes
        publish()
    }

    private fun publish() {
        val partial = running.values.sumOf { (it as? TransferProgress.Bytes)?.sent ?: 0L }
        report(
            OfflinePinEvent.Progress(
                completed, total, (completedBytes + partial).coerceAtMost(totalBytes), totalBytes,
                retrying = running.values.any { it is TransferProgress.Backoff },
            ),
        )
    }
}

// Keep the latest update during each interval, even if no more files finish.
// Preferences and WorkManager must never block native callbacks or the batch lock.
internal suspend fun <T> withFolderPinProgress(
    publish: suspend (OfflinePinEvent.Progress) -> Unit,
    pin: suspend ((OfflinePinEvent.Progress) -> Unit) -> T,
): T = coroutineScope {
    val updates = Channel<OfflinePinEvent.Progress>(Channel.CONFLATED)
    launch {
        for (update in updates) {
            publish(update)
            if (update.completed < update.total) delay(500L)
        }
    }
    try {
        pin { updates.trySend(it) }
    } finally {
        updates.close()
    }
}

internal fun OfflinePinJob.downloadLabel(): String {
    if (!isFolder) return "Downloading…"
    val count = "$completedFiles / $totalFiles files"
    return when {
        retrying -> "$count · Retrying…"
        completedFiles == totalFiles -> "Finishing sync…"
        completedBytes > 0 -> "$count · ${formatSize(completedBytes)}"
        completedFiles == 0 -> "Starting $totalFiles files…"
        else -> count
    }
}

internal fun OfflinePinJob.downloadFraction(): Float? = when {
    completedBytes == 0L && completedFiles == 0 -> null
    totalBytes > 0 -> completedBytes.toFloat() / totalBytes
    totalFiles > 0 -> completedFiles.toFloat() / totalFiles
    else -> null
}?.coerceIn(0f, 1f)
