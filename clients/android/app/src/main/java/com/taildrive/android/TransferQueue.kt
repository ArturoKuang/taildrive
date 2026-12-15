package com.taildrive.android

import kotlinx.serialization.Serializable

@Serializable internal enum class TransferKind { Upload, Download }
@Serializable internal enum class TransferPhase { Queued, Preparing, Transferring, Backoff, Failed, Done }

@Serializable
internal enum class DownloadTargetKind {
    /** Single-file SAF document URI created via CreateDocument. */
    DocumentUri,
    /** Public Downloads/TailDrive via MediaStore.Downloads (API 29+). */
    PublicDownloads,
    /** SAF folder tree URI chosen via OpenDocumentTree. */
    DocumentTree,
}

internal const val PUBLIC_DOWNLOADS_ROOT = "TailDrive"

@Serializable
internal data class Transfer(
    val id: String,
    val account: String,
    val uri: String,
    val path: String,
    val mime: String?,
    val kind: TransferKind,
    val size: Long = -1,
    val createdAt: Long = 0,
    val phase: TransferPhase = TransferPhase.Queued,
    val bytes: Long = 0,
    val attempt: Int = 0,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val downloadTarget: DownloadTargetKind = DownloadTargetKind.DocumentUri,
    val relativeDestination: String? = null,
    val stagedSource: Boolean = false,
    val permissionUri: String? = null,
) {
    val pending: Boolean get() = phase != TransferPhase.Failed && phase != TransferPhase.Done
    val active: Boolean get() = phase == TransferPhase.Preparing || phase == TransferPhase.Transferring || phase == TransferPhase.Backoff
    val needsRehash: Boolean get() = errorCode == "ERR_CHECKSUM_MISMATCH"
    val displayName: String get() = path.substringAfterLast('/')
    val effectivePermissionUri: String?
        get() = permissionUri ?: if (
            stagedSource ||
            (kind == TransferKind.Download && downloadTarget == DownloadTargetKind.PublicDownloads) ||
            uri.isBlank()
        ) {
            null
        } else {
            uri
        }
}

internal data class TransferSummary(
    val activeUploads: Int = 0,
    val activeDownloads: Int = 0,
    val queuedUploads: Int = 0,
    val queuedDownloads: Int = 0,
    val failed: Int = 0,
    val done: Int = 0,
) {
    val activeTotal: Int get() = activeUploads + activeDownloads
    val queuedTotal: Int get() = queuedUploads + queuedDownloads
    val pendingTotal: Int get() = activeTotal + queuedTotal
}

internal fun List<Transfer>.summarize(): TransferSummary {
    var activeUploads = 0
    var activeDownloads = 0
    var queuedUploads = 0
    var queuedDownloads = 0
    var failed = 0
    var done = 0
    for (entry in this) {
        when (entry.phase) {
            TransferPhase.Preparing, TransferPhase.Transferring, TransferPhase.Backoff -> {
                if (entry.kind == TransferKind.Upload) activeUploads++ else activeDownloads++
            }
            TransferPhase.Queued -> {
                if (entry.kind == TransferKind.Upload) queuedUploads++ else queuedDownloads++
            }
            TransferPhase.Failed -> failed++
            TransferPhase.Done -> done++
        }
    }
    return TransferSummary(
        activeUploads = activeUploads,
        activeDownloads = activeDownloads,
        queuedUploads = queuedUploads,
        queuedDownloads = queuedDownloads,
        failed = failed,
        done = done,
    )
}

internal fun List<Transfer>.orderedForDisplay(): List<Transfer> = sortedWith(
    compareBy<Transfer> { entry ->
        when (entry.phase) {
            TransferPhase.Transferring, TransferPhase.Preparing, TransferPhase.Backoff -> 0
            TransferPhase.Queued -> 1
            TransferPhase.Failed -> 2
            TransferPhase.Done -> 3
        }
    }.thenByDescending { it.createdAt }.thenBy { it.id },
)

internal fun sanitizeFileSegment(raw: String): String {
    val cleaned = raw.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "" else cleaned
}

internal fun sanitizeDownloadSegments(relativePath: String, fallbackName: String): Pair<List<String>, String> {
    val segments = relativePath.split('/').map(::sanitizeFileSegment).filter { it.isNotEmpty() }
    if (segments.isEmpty()) {
        return emptyList<String>() to sanitizeFileSegment(fallbackName).ifEmpty { "file" }
    }
    return segments.dropLast(1) to segments.last()
}

internal fun publicDownloadsDirectory(directorySegments: List<String>, downloadsRoot: String = "Download"): String {
    val parts = listOf(downloadsRoot.trim('/'), PUBLIC_DOWNLOADS_ROOT) + directorySegments
    return parts.filter { it.isNotEmpty() }.joinToString("/") + "/"
}

internal fun relativeDownloadPath(filePath: String, selectedRootPath: String, selectedIsFolder: Boolean): String {
    if (!selectedIsFolder) return filePath.substringAfterLast('/')
    val rootName = selectedRootPath.substringAfterLast('/')
    val prefix = "$selectedRootPath/"
    val suffix = if (filePath.startsWith(prefix)) filePath.removePrefix(prefix).trimStart('/') else ""
    return if (suffix.isEmpty()) {
        "$rootName/${filePath.substringAfterLast('/')}"
    } else {
        "$rootName/$suffix"
    }
}

internal sealed interface TransferEvent {
    data object Start : TransferEvent
    data object WaitForNetwork : TransferEvent
    data object Retry : TransferEvent
    data object Finish : TransferEvent
    data class Update(val progress: TransferProgress) : TransferEvent
    data class Fail(val code: String, val message: String) : TransferEvent
}

internal fun Transfer.advance(event: TransferEvent): Transfer = when (event) {
    TransferEvent.Start -> if (pending) {
        copy(phase = TransferPhase.Preparing, bytes = 0, attempt = 0)
    } else this
    TransferEvent.WaitForNetwork -> if (pending) {
        copy(phase = TransferPhase.Queued, bytes = 0, attempt = 0)
    } else this
    TransferEvent.Retry -> if (phase == TransferPhase.Failed) {
        copy(phase = TransferPhase.Queued, bytes = 0, attempt = 0, errorCode = null, errorMessage = null)
    } else this
    TransferEvent.Finish -> if (pending) {
        copy(phase = TransferPhase.Done, bytes = size.coerceAtLeast(0), attempt = 0)
    } else this
    is TransferEvent.Fail -> if (pending) {
        copy(phase = TransferPhase.Failed, errorCode = event.code, errorMessage = event.message)
    } else this
    is TransferEvent.Update -> if (pending && phase != TransferPhase.Queued) {
        when (val progress = event.progress) {
            is TransferProgress.Bytes -> copy(
                phase = TransferPhase.Transferring, bytes = progress.sent,
                size = progress.total.takeIf { it >= 0 } ?: size,
            )
            is TransferProgress.Backoff -> copy(phase = TransferPhase.Backoff, attempt = progress.attempt)
        }
    } else this
}
