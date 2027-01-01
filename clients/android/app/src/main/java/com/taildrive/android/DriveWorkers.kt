package com.taildrive.android

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.work.BackoffPolicy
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
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal const val MAX_CONCURRENT_UPLOADS = 4
internal const val MAX_CONCURRENT_DOWNLOADS = 4

internal sealed interface TargetReservation {
    data class AlreadyPresent(val item: DriveItem) : TargetReservation
    data class Reserved(val targetPath: String) : TargetReservation
}

/**
 * Coordinates full-duplex parallel uploads and downloads across WorkManager transfers,
 * camera auto-backup, and offline folder pinning.
 *
 * Unlike a global upload mutex, [pathLock] is held ONLY while selecting a non-colliding
 * remote target path and never across network I/O, so distinct files (and conflict-renamed
 * duplicates) transfer concurrently without blocking each other.
 */
internal class TransferCoordinator(
    maxUploads: Int = MAX_CONCURRENT_UPLOADS,
    maxDownloads: Int = MAX_CONCURRENT_DOWNLOADS,
) {
    val uploadPermits = Semaphore(maxUploads.coerceAtLeast(1))
    val downloadConcurrency = maxDownloads.coerceAtLeast(1)
    val downloadPermits = Semaphore(downloadConcurrency)
    val treeDirLock = Mutex()
    private val pathLock = Mutex()
    private val inFlightTargets = mutableSetOf<String>()

    suspend fun reserveTarget(
        path: String,
        sha256: String,
        conflictTag: String,
        siblings: List<DriveItem>,
    ): TargetReservation = pathLock.withLock {
        val existing = siblings.firstOrNull { it.path == path }
        if (existing != null && existing.sha256.equals(sha256, ignoreCase = true)) {
            return@withLock TargetReservation.AlreadyPresent(existing)
        }
        var target = path
        var suffix = conflictTag
        var index = 1
        while (siblings.any { it.path == target } || target in inFlightTargets) {
            if (index > 32) throw DriveFailure("ERR_CONFLICT", "No available conflict filename.")
            target = DrivePaths.conflict(path, "android", suffix)
            val conflict = siblings.firstOrNull { it.path == target }
            if (conflict != null && conflict.sha256.equals(sha256, ignoreCase = true)) {
                return@withLock TargetReservation.AlreadyPresent(conflict)
            }
            suffix = "$conflictTag-${index++}"
        }
        inFlightTargets += target
        TargetReservation.Reserved(target)
    }

    /** Also for a cancelled transfer: nothing else would free the name, and a finished upload would look cancelled. */
    suspend fun releaseTarget(target: String) = withContext(NonCancellable) {
        pathLock.withLock { inFlightTargets.remove(target) }
    }
}

internal fun DriveServices.schedule(transfer: Transfer, replace: Boolean = false) {
    val request = OneTimeWorkRequestBuilder<DocumentTransferWorker>()
        .setInputData(workDataOf("id" to transfer.id))
        .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
        .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
        .build()
    val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
    work.enqueueUniqueWork("transfer-${transfer.id}", policy, request)
}

internal fun DriveServices.cancelTransferWork(id: String) {
    work.cancelUniqueWork("transfer-$id")
}

internal class DocumentTransferWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val drive = context.drive

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val id = inputData.getString("id")
        val entry = id?.let { targetId -> drive.transfers.entries.value.firstOrNull { it.id == targetId } }
        val verb = if (entry?.kind == TransferKind.Download) "Downloading" else "Uploading"
        val name = entry?.path?.substringAfterLast('/') ?: "file"
        return BackgroundNotifications.foregroundInfo(
            context = applicationContext,
            notificationId = BackgroundNotifications.NOTIFICATION_ID_TRANSFER,
            title = "$verb $name",
            text = "Preparing transfer…",
            indeterminate = true,
        )
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString("id") ?: return@withContext Result.failure()
        val entry = drive.transfers.entries.value.firstOrNull { it.id == id && it.pending }
            ?: return@withContext Result.success()
        val verb = if (entry.kind == TransferKind.Upload) "Uploading" else "Downloading"
        val fileName = entry.path.substringAfterLast('/')
        val title = "$verb $fileName"
        val throttler = NotificationThrottler()
        try {
            val connection = drive.activeConnection()
            if (connection?.accountKey != entry.account) {
                throw DriveFailure("ERR_CONNECTION_CHANGED", "Reconnect to the original drive to retry.")
            }
            trySetForeground(
                BackgroundNotifications.foregroundInfo(
                    context = applicationContext,
                    notificationId = BackgroundNotifications.NOTIFICATION_ID_TRANSFER,
                    title = title,
                    text = if (entry.kind == TransferKind.Upload) "Preparing upload…" else "Starting download…",
                    indeterminate = true,
                ),
            )
            if (drive.network.current() != NetworkState.Connected) {
                drive.transfers.update(id, TransferEvent.WaitForNetwork)
                return@withContext Result.retry()
            }
            val repository = drive.repositories.open(connection)
            var lastProgressNanos = 0L
            val progress: (TransferProgress) -> Unit = { value ->
                val shouldEmit = when (value) {
                    is TransferProgress.Backoff -> true
                    is TransferProgress.Bytes -> {
                        val now = System.nanoTime()
                        val done = value.total > 0 && value.sent >= value.total
                        if (done || lastProgressNanos == 0L || now - lastProgressNanos >= PROGRESS_THROTTLE_NANOS) {
                            lastProgressNanos = now
                            true
                        } else {
                            false
                        }
                    }
                }
                if (shouldEmit) drive.transfers.update(id, TransferEvent.Update(value))
                when (value) {
                    is TransferProgress.Bytes -> if (throttler.shouldPost()) {
                        val total = value.total.takeIf { it > 0L } ?: entry.size
                        val pct = if (total > 0L) ((value.sent * 100L) / total).toInt().coerceIn(0, 100) else 0
                        val subtitle = if (total > 0L) {
                            "${formatSize(value.sent)} / ${formatSize(total)}"
                        } else {
                            formatSize(value.sent)
                        }
                        BackgroundNotifications.updateIfPermitted(
                            context = applicationContext,
                            notificationId = BackgroundNotifications.NOTIFICATION_ID_TRANSFER,
                            title = title,
                            text = subtitle,
                            progress = pct,
                            max = if (total > 0L) 100 else 0,
                            indeterminate = total <= 0L,
                        )
                    }
                    is TransferProgress.Backoff -> if (throttler.shouldPost(force = true)) {
                        BackgroundNotifications.updateIfPermitted(
                            context = applicationContext,
                            notificationId = BackgroundNotifications.NOTIFICATION_ID_TRANSFER,
                            title = title,
                            text = "Retrying (${value.attempt}/3)…",
                            indeterminate = true,
                        )
                    }
                }
            }

            if (entry.kind == TransferKind.Upload) {
                val result = drive.transfersCoordinator.uploadPermits.withPermit {
                    ensureActive()
                    val activeEntry = drive.transfers.entries.value.firstOrNull { it.id == id && it.pending }
                        ?: return@withPermit Result.success()
                    if (drive.network.current() != NetworkState.Connected) {
                        drive.transfers.update(id, TransferEvent.WaitForNetwork)
                        return@withPermit Result.retry()
                    }
                    drive.transfers.update(id, TransferEvent.Start)
                    val uri = Uri.parse(activeEntry.uri)
                    applicationContext.withStagedUpload(uri, activeEntry.mime) { source ->
                        val time = CONFLICT_TIME.format(Instant.ofEpochMilli(activeEntry.createdAt))
                        uploadToDrive(
                            repository = repository,
                            path = activeEntry.path,
                            source = source,
                            conflictTag = "$time-${id.take(8)}",
                            progress = progress,
                            coordinator = drive.transfersCoordinator,
                        )
                        // Not after this block: leaving it with a cancelled job throws, and the finished
                        // upload would start again.
                        drive.transfers.update(id, TransferEvent.Finish)
                    }
                    Result.success()
                }
                return@withContext result
            } else {
                val result = drive.transfersCoordinator.downloadPermits.withPermit {
                    ensureActive()
                    val activeEntry = drive.transfers.entries.value.firstOrNull { it.id == id && it.pending }
                        ?: return@withPermit Result.success()
                    if (drive.network.current() != NetworkState.Connected) {
                        drive.transfers.update(id, TransferEvent.WaitForNetwork)
                        return@withPermit Result.retry()
                    }
                    drive.transfers.update(id, TransferEvent.Start)
                    val staged = File.createTempFile("export-", ".stage", applicationContext.cacheDir)
                    try {
                        repository.download(activeEntry.path, staged, progress)
                        ensureActive()
                        exportDownloadedFile(activeEntry, staged)
                    } finally {
                        staged.delete()
                    }
                    drive.transfers.update(id, TransferEvent.Finish)
                    Result.success()
                }
                return@withContext result
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                drive.transfers.update(id, TransferEvent.WaitForNetwork)
            }
            throw cancelled
        } catch (failure: Exception) {
            val connected = drive.network.current() == NetworkState.Connected
            if (shouldRetryBackgroundFailure(failure, connected, runAttemptCount)) {
                drive.transfers.update(id, TransferEvent.WaitForNetwork)
                return@withContext Result.retry()
            }
            val code = (failure as? DriveFailure)?.code ?: "ERR_LOCAL_FILE"
            val message = when (code) {
                "ERR_CHECKSUM_MISMATCH" -> "Integrity mismatch. The server discarded the upload."
                else -> failure.message ?: "Transfer failed."
            }
            drive.transfers.update(id, TransferEvent.Fail(code, message))
            Result.success()
        }
    }

    private suspend fun exportDownloadedFile(entry: Transfer, staged: File) {
        when (entry.downloadTarget) {
            DownloadTargetKind.DocumentUri -> {
                val uri = Uri.parse(entry.uri)
                copyToOutputUri(uri, staged, "rwt")
            }
            DownloadTargetKind.PublicDownloads -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    throw IOException("Direct Downloads saving requires Android 10 or newer. Use Choose folder instead.")
                }
                exportToPublicDownloads(entry, staged)
            }
            DownloadTargetKind.DocumentTree -> {
                exportToDocumentTree(entry, staged)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun exportToPublicDownloads(entry: Transfer, staged: File) {
        val resolver = applicationContext.contentResolver
        val (dirSegments, fileName) = sanitizeDownloadSegments(
            entry.relativeDestination ?: entry.displayName,
            entry.displayName,
        )
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, entry.mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, publicDownloadsDirectory(dirSegments, Environment.DIRECTORY_DOWNLOADS))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val targetUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create destination in Downloads.")
        try {
            copyToOutputUri(targetUri, staged, "w")
            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(targetUri, publish, null, null)
        } catch (failure: Throwable) {
            runCatching { resolver.delete(targetUri, null, null) }
            throw failure
        }
    }

    private suspend fun exportToDocumentTree(entry: Transfer, staged: File) {
        val resolver = applicationContext.contentResolver
        val treeUri = Uri.parse(entry.uri)
        val (dirSegments, fileName) = sanitizeDownloadSegments(
            entry.relativeDestination ?: entry.displayName,
            entry.displayName,
        )
        val mime = entry.mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
        val createdUri = drive.transfersCoordinator.treeDirLock.withLock {
            var parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
            for (segment in dirSegments) {
                currentCoroutineContext().ensureActive()
                parentDocId = findOrCreateTreeDirectory(treeUri, parentDocId, segment)
            }
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            DocumentsContract.createDocument(resolver, parentDocUri, mime, fileName)
                ?: throw IOException("Could not create $fileName in the chosen folder.")
        }
        try {
            copyToOutputUri(createdUri, staged, "w")
        } catch (failure: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, createdUri) }
            throw failure
        }
    }

    private fun findOrCreateTreeDirectory(treeUri: Uri, parentDocId: String, name: String): String {
        val resolver = applicationContext.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val docId = cursor.getString(0) ?: continue
                val displayName = cursor.getString(1) ?: continue
                val mime = cursor.getString(2)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR && displayName == name) {
                    return docId
                }
            }
        }
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val created = DocumentsContract.createDocument(resolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name)
            ?: throw IOException("Could not create subfolder $name.")
        return DocumentsContract.getDocumentId(created)
    }

    private suspend fun copyToOutputUri(uri: Uri, source: File, mode: String) {
        val output = applicationContext.contentResolver.openOutputStream(uri, mode)
            ?: throw IOException("Cannot open the destination.")
        output.use { out ->
            source.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
            }
        }
    }

    private companion object {
        const val PROGRESS_THROTTLE_NANOS = 80_000_000L
    }
}

internal fun Quota.checkUpload(bytes: Long) {
    if (bytes > remainingBytes) {
        throw DriveFailure("ERR_QUOTA_EXCEEDED",
            "Storage limit reached. ${formatSize(remainingBytes)} available.", 507)
    }
}

internal suspend fun uploadToDrive(
    repository: TailDriveRepository,
    path: String,
    source: UploadSource,
    conflictTag: String,
    progress: (TransferProgress) -> Unit,
    siblingItems: List<DriveItem>? = null,
    coordinator: TransferCoordinator? = null,
): DriveItem {
    var siblings = siblingItems ?: repository.listSiblings(path)
    repeat(2) {
        try {
            return uploadToFreeName(repository, path, source, conflictTag, progress, siblings, coordinator)
        } catch (failure: DriveFailure) {
            if (!failure.isLostUpload) throw failure
        }
        // Another device took the name during the upload, so pick one from a fresh listing.
        siblings = repository.listSiblings(path)
    }
    return uploadToFreeName(repository, path, source, conflictTag, progress, siblings, coordinator)
}

private suspend fun uploadToFreeName(
    repository: TailDriveRepository,
    path: String,
    source: UploadSource,
    conflictTag: String,
    progress: (TransferProgress) -> Unit,
    siblings: List<DriveItem>,
    coordinator: TransferCoordinator?,
): DriveItem {
    val target = if (coordinator != null) {
        when (val reservation = coordinator.reserveTarget(path, source.digest.hex, conflictTag, siblings)) {
            is TargetReservation.AlreadyPresent -> return reservation.item
            is TargetReservation.Reserved -> reservation.targetPath
        }
    } else {
        val existing = siblings.firstOrNull { it.path == path }
        if (existing?.sha256.equals(source.digest.hex, ignoreCase = true)) return checkNotNull(existing)
        var candidate = path
        var suffix = conflictTag
        var index = 1
        while (siblings.any { it.path == candidate }) {
            if (index > 32) throw DriveFailure("ERR_CONFLICT", "No available conflict filename.")
            candidate = DrivePaths.conflict(path, "android", suffix)
            val conflict = siblings.firstOrNull { it.path == candidate }
            if (conflict?.sha256.equals(source.digest.hex, ignoreCase = true)) return checkNotNull(conflict)
            suffix = "$conflictTag-${index++}"
        }
        candidate
    }
    try {
        repository.health().quota.checkUpload(source.digest.bytes)
        return repository.upload(target, source, progress).item
    } finally {
        coordinator?.releaseTarget(target)
    }
}

internal fun cameraPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 33) {
    arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
} else {
    arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

internal fun cameraPermissionRequest(): Array<String> = if (Build.VERSION.SDK_INT >= 34) {
    cameraPermissions() + Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
} else cameraPermissions()

internal fun Context.hasCameraPermissions(): Boolean =
    cameraPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

internal fun DriveServices.scheduleBackup(connection: Connection, runNow: Boolean) {
    val name = backupWorkName(connection.accountKey)
    val constraints = Constraints(requiredNetworkType = NetworkType.UNMETERED)
    val data = workDataOf("account" to connection.accountKey)
    work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<CameraBackupWorker>(6, TimeUnit.HOURS)
            .setInitialDelay(6, TimeUnit.HOURS).setConstraints(constraints).setInputData(data).build())
    scheduleBackupWatcher(connection, replace = false)
    if (runNow) {
        val immediate = OneTimeWorkRequestBuilder<CameraBackupWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .setInputData(data)
            .build()
        work.enqueueUniqueWork("$name-now", ExistingWorkPolicy.REPLACE, immediate)
    }
}

internal fun DriveServices.scheduleBackupWatcher(connection: Connection, replace: Boolean = true) {
    val name = backupWorkName(connection.accountKey)
    val watchConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.UNMETERED)
        .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
        .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
        .setTriggerContentUpdateDelay(15, TimeUnit.SECONDS)
        .setTriggerContentMaxDelay(5, TimeUnit.MINUTES)
        .build()
    val request = OneTimeWorkRequestBuilder<CameraBackupWorker>()
        .setConstraints(watchConstraints)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .setInputData(workDataOf("account" to connection.accountKey))
        .build()
    val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
    work.enqueueUniqueWork("$name-watch", policy, request)
}

internal fun DriveServices.stopBackup(account: String) {
    val name = backupWorkName(account)
    work.cancelUniqueWork(name)
    work.cancelUniqueWork("$name-now")
    work.cancelUniqueWork("$name-watch")
}

private fun backupWorkName(account: String) = "camera-backup-$account"

@Serializable
internal data class BackupStatus(
    val enabled: Boolean = false,
    val message: String? = null,
)

internal class BackupStore(context: Context) {
    private val prefs = context.getSharedPreferences("camera-backup", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(
        prefs.all.filterKeys { it.startsWith("status:") }.mapNotNull { (key, value) ->
            (value as? String)?.let { key.removePrefix("status:") to driveJson.decodeFromString<BackupStatus>(it) }
        }.toMap(),
    )
    val states = mutable.asStateFlow()
    val scanLock = kotlinx.coroutines.sync.Mutex()

    @Synchronized
    fun update(account: String, transform: (BackupStatus) -> BackupStatus) {
        val status = transform(mutable.value[account] ?: BackupStatus())
        if (!prefs.edit().putString("status:$account", driveJson.encodeToString(status)).commit()) {
            throw IOException("Camera backup settings could not be saved.")
        }
        mutable.value = mutable.value + (account to status)
    }

    @Synchronized
    fun uploaded(account: String, hash: String): Boolean = prefs.contains("hash:$account:$hash")

    @Synchronized
    fun uploadedMedia(account: String, uri: Uri, size: Long, modified: Long): Boolean {
        if (size < 0L || modified <= 0L) return false
        val cached = prefs.getString("media:$account:$uri", null) ?: return false
        val prefix = "$size:$modified:"
        if (!cached.startsWith(prefix)) return false
        val hash = cached.removePrefix(prefix)
        return hash.isNotEmpty() && uploaded(account, hash)
    }

    @Synchronized
    fun record(account: String, hash: String) {
        if (!prefs.edit().putBoolean("hash:$account:$hash", true).commit()) {
            throw IOException("Camera backup history could not be saved.")
        }
    }

    @Synchronized
    fun recordMedia(account: String, uri: Uri, size: Long, modified: Long, hash: String) {
        val editor = prefs.edit().putBoolean("hash:$account:$hash", true)
        if (size >= 0L && modified > 0L) {
            editor.putString("media:$account:$uri", "$size:$modified:$hash")
        }
        if (!editor.commit()) {
            throw IOException("Camera backup history could not be saved.")
        }
    }
}

internal class CameraBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val drive = context.drive

    override suspend fun getForegroundInfo(): ForegroundInfo = BackgroundNotifications.foregroundInfo(
        context = applicationContext,
        notificationId = BackgroundNotifications.NOTIFICATION_ID_CAMERA_BACKUP,
        title = "Camera backup",
        text = "Checking for new photos and videos…",
        indeterminate = true,
    )

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val account = inputData.getString("account") ?: return@withContext Result.failure()
        val connection = drive.activeConnection()
        if (connection?.accountKey != account || drive.backup.states.value[account]?.enabled != true) {
            return@withContext Result.success()
        }
        if (!applicationContext.hasCameraPermissions()) {
            drive.backup.update(account) { it.copy(message = "Allow access to photos and videos to resume backup.") }
            return@withContext Result.success()
        }
        if (drive.network.current() != NetworkState.Connected) return@withContext Result.retry()
        val throttler = NotificationThrottler()
        drive.backup.scanLock.withLock {
            try {
                val repository = drive.repositories.open(connection)
                val allMedia = applicationContext.queryCameraMedia()
                val pending = allMedia.filterNot { item ->
                    drive.backup.uploadedMedia(account, item.uri, item.size, item.modified)
                }
                if (pending.isEmpty()) {
                    drive.backup.update(account) { it.copy(message = "Up to date") }
                    if (drive.backup.states.value[account]?.enabled == true) {
                        drive.scheduleBackupWatcher(connection, replace = true)
                    }
                    return@withLock Result.success()
                }
                val totalPending = pending.size
                trySetForeground(
                    BackgroundNotifications.foregroundInfo(
                        context = applicationContext,
                        notificationId = BackgroundNotifications.NOTIFICATION_ID_CAMERA_BACKUP,
                        title = "Backing up camera",
                        text = "0 of $totalPending items",
                        progress = 0,
                        max = totalPending,
                    ),
                )
                val siblingsLock = Mutex()
                var siblings: MutableList<DriveItem>? = null
                val processed = AtomicInteger(0)
                val uploaded = AtomicInteger(0)
                val unreadable = AtomicInteger(0)
                val disconnected = AtomicBoolean(false)

                coroutineScope {
                    pending.map { item ->
                        async(Dispatchers.IO) {
                            drive.transfersCoordinator.uploadPermits.withPermit {
                                ensureActive()
                                if (disconnected.get() || drive.network.current() != NetworkState.Connected) {
                                    disconnected.set(true)
                                    return@withPermit
                                }
                                try {
                                    applicationContext.withStagedUpload(item.uri, item.mime) { source ->
                                        val hash = source.digest.hex
                                        if (drive.backup.uploaded(account, hash)) {
                                            drive.backup.recordMedia(account, item.uri, item.size, item.modified, hash)
                                            return@withStagedUpload
                                        }
                                        val snapshot = siblingsLock.withLock {
                                            val entries = siblings ?: cameraFolder(repository).toMutableList()
                                                .also { siblings = it }
                                            if (entries.any { it.sha256.equals(hash, ignoreCase = true) }) {
                                                drive.backup.recordMedia(account, item.uri, item.size, item.modified, hash)
                                                return@withLock null
                                            }
                                            entries.toList()
                                        } ?: return@withStagedUpload

                                        val path = DrivePaths.child(CAMERA_BACKUP_FOLDER, item.name)
                                        val date = item.modified.takeIf { it > 0 }?.let(Instant::ofEpochSecond)
                                            ?: Instant.EPOCH
                                        val tag = "${CONFLICT_TIME.format(date)}-${hash.take(8)}"
                                        val itemUploaded = uploadToDrive(
                                            repository = repository,
                                            path = path,
                                            source = source,
                                            conflictTag = tag,
                                            progress = {},
                                            siblingItems = snapshot,
                                            coordinator = drive.transfersCoordinator,
                                        )
                                        drive.backup.recordMedia(account, item.uri, item.size, item.modified, hash)
                                        siblingsLock.withLock {
                                            siblings?.add(itemUploaded)
                                        }
                                        uploaded.incrementAndGet()
                                    }
                                } catch (_: IOException) {
                                    unreadable.incrementAndGet()
                                } catch (_: IllegalArgumentException) {
                                    unreadable.incrementAndGet()
                                } finally {
                                    val done = processed.incrementAndGet()
                                    if (throttler.shouldPost()) {
                                        BackgroundNotifications.updateIfPermitted(
                                            context = applicationContext,
                                            notificationId = BackgroundNotifications.NOTIFICATION_ID_CAMERA_BACKUP,
                                            title = "Backing up camera",
                                            text = "$done of $totalPending items (${uploaded.get()} uploaded)",
                                            progress = done,
                                            max = totalPending,
                                        )
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }
                if (disconnected.get()) return@withLock Result.retry()
                val upCount = uploaded.get()
                val unreadCount = unreadable.get()
                val result = "$upCount new uploads" + if (unreadCount > 0) " · $unreadCount unreadable files" else ""
                drive.backup.update(account) { it.copy(message = result) }
                if (drive.backup.states.value[account]?.enabled == true) {
                    drive.scheduleBackupWatcher(connection, replace = true)
                }
                Result.success()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val connected = drive.network.current() == NetworkState.Connected
                val willRetry = shouldRetryBackgroundFailure(failure, connected, runAttemptCount)
                val msg = if (willRetry) {
                    if (connected) "Interrupted — retrying in background…" else "Waiting for Tailscale"
                } else {
                    failure.message ?: "Camera backup failed."
                }
                drive.backup.update(account) { it.copy(message = msg) }
                if (willRetry) Result.retry() else Result.success()
            }
        }
    }

    private suspend fun cameraFolder(repository: TailDriveRepository): List<DriveItem> {
        try {
            repository.createFolder(CAMERA_BACKUP_FOLDER)
        } catch (failure: DriveFailure) {
            if (failure.code != "ERR_ALREADY_EXISTS") throw failure
        }
        return repository.listAll(CAMERA_BACKUP_FOLDER)
    }
}

internal const val CAMERA_BACKUP_FOLDER = "Camera Uploads"
internal const val FREE_UP_DELETE_BATCH_SIZE = 200

internal data class CameraMedia(
    val uri: Uri,
    val name: String,
    val mime: String?,
    val modified: Long,
    val size: Long = -1L,
)

internal data class VerifiedMediaCandidate(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
)

internal data class FreeUpPlan(
    val items: List<VerifiedMediaCandidate>,
    val skippedUnreadable: Int = 0,
    val priorFreedCount: Int = 0,
    val priorFreedBytes: Long = 0L,
) {
    val totalBytes: Long get() = items.sumOf { it.sizeBytes }
}

internal data class MediaDigestMatch<T>(val item: T, val digest: Digest)

internal fun remoteBackedUpDigests(remoteItems: List<DriveItem>): Set<Pair<String, Long>> =
    remoteItems.asSequence()
        .filter { !it.isFolder && !it.sha256.isNullOrBlank() && it.sizeBytes >= 0 }
        .map { it.sha256!!.lowercase() to it.sizeBytes }
        .toSet()

internal fun isVerifiedBackedUp(digest: Digest, remoteDigests: Set<Pair<String, Long>>): Boolean =
    (digest.hex.lowercase() to digest.bytes) in remoteDigests

internal fun <T> selectBackedUpMedia(
    local: List<MediaDigestMatch<T>>,
    remoteItems: List<DriveItem>,
): List<MediaDigestMatch<T>> {
    val remoteDigests = remoteBackedUpDigests(remoteItems)
    if (remoteDigests.isEmpty()) return emptyList()
    return local.filter { isVerifiedBackedUp(it.digest, remoteDigests) }
}

internal fun Context.queryCameraMedia(): List<CameraMedia> = buildList {
    val resolver = contentResolver
    val path = if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.RELATIVE_PATH else "_data"
    val selection = if (Build.VERSION.SDK_INT >= 29) "$path = ?" else "$path LIKE ?"
    val arguments = arrayOf(if (Build.VERSION.SDK_INT >= 29) "DCIM/Camera/" else "%/DCIM/Camera/%")
    val columns = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.SIZE,
    )
    val collections = listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
    for (collection in collections) {
        resolver.query(collection, columns, selection, arguments, "${MediaStore.MediaColumns._ID} ASC")?.use { rows ->
            while (rows.moveToNext()) {
                val name = rows.getString(1) ?: continue
                add(
                    CameraMedia(
                        uri = ContentUris.withAppendedId(collection, rows.getLong(0)),
                        name = name,
                        mime = rows.getString(2),
                        modified = rows.getLong(3),
                        size = if (rows.isNull(4)) -1L else rows.getLong(4),
                    ),
                )
            }
        }
    }
}

internal suspend fun findBackedUpCameraMedia(
    context: Context,
    repository: TailDriveRepository,
): FreeUpPlan = withContext(Dispatchers.IO) {
    val remoteItems = try {
        repository.listAll(CAMERA_BACKUP_FOLDER)
    } catch (failure: DriveFailure) {
        if (failure.status == 404 || failure.code == "ERR_NOT_FOUND") emptyList() else throw failure
    }
    val remoteDigests = remoteBackedUpDigests(remoteItems)
    if (remoteDigests.isEmpty()) return@withContext FreeUpPlan(emptyList())

    val candidates = mutableListOf<VerifiedMediaCandidate>()
    var skipped = 0
    for (item in context.queryCameraMedia()) {
        ensureActive()
        try {
            val digest = context.contentResolver.openInputStream(item.uri)?.use { input ->
                sha256(input) { ensureActive() }
            }
            if (digest == null) {
                skipped++
            } else if (isVerifiedBackedUp(digest, remoteDigests)) {
                candidates += VerifiedMediaCandidate(item.uri, item.name, digest.bytes, digest.hex)
            }
        } catch (_: IOException) {
            skipped++
        } catch (_: SecurityException) {
            skipped++
        } catch (_: IllegalArgumentException) {
            skipped++
        }
    }
    FreeUpPlan(candidates, skipped)
}

private val CONFLICT_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
    .withZone(ZoneOffset.UTC)
