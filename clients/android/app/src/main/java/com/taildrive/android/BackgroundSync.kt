package com.taildrive.android

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal const val MAX_CONNECTED_BACKGROUND_RETRIES = 8

internal object BackgroundNotifications {
    const val CHANNEL_ID = "taildrive_background_sync"
    const val NOTIFICATION_ID_TRANSFER = 4101
    const val NOTIFICATION_ID_OFFLINE_PIN = 4102
    const val NOTIFICATION_ID_CAMERA_BACKUP = 4103
    const val NOTIFICATION_ID_OFFLINE_SYNC = 4104

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Background sync & transfers",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows progress for background uploads, downloads, offline files, and camera backup."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun buildNotification(
        context: Context,
        notificationId: Int,
        title: String,
        text: String,
        progress: Int = 0,
        max: Int = 0,
        indeterminate: Boolean = max <= 0,
    ): android.app.Notification {
        ensureChannel(context)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_taildrive)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(max.coerceAtLeast(0), progress.coerceIn(0, max.coerceAtLeast(0)), indeterminate)
            .setContentIntent(pendingIntent)
            .build()
    }

    fun foregroundInfo(
        context: Context,
        notificationId: Int,
        title: String,
        text: String,
        progress: Int = 0,
        max: Int = 0,
        indeterminate: Boolean = max <= 0,
    ): ForegroundInfo {
        val notification = buildNotification(context, notificationId, title, text, progress, max, indeterminate)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    fun updateIfPermitted(
        context: Context,
        notificationId: Int,
        title: String,
        text: String,
        progress: Int = 0,
        max: Int = 0,
        indeterminate: Boolean = max <= 0,
    ) {
        if (!context.hasNotificationPermission()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching {
            manager.notify(
                notificationId,
                buildNotification(context, notificationId, title, text, progress, max, indeterminate),
            )
        }
    }
}

internal suspend fun CoroutineWorker.trySetForeground(info: ForegroundInfo): Boolean = try {
    setForeground(info)
    true
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: IllegalStateException) {
    // Android 12-15 may disallow promoting a dataSync foreground service when WorkManager
    // wakes a worker strictly from the background without battery exemption. Continue running
    // cleanly as a background worker instead of crashing.
    false
} catch (_: SecurityException) {
    false
}

internal class NotificationThrottler(private val minIntervalMs: Long = 500L) {
    @Volatile private var lastPostedAt: Long = 0L

    fun shouldPost(force: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (force || lastPostedAt == 0L || now - lastPostedAt >= minIntervalMs) {
            lastPostedAt = now
            return true
        }
        return false
    }
}

internal fun Context.hasNotificationPermission(): Boolean =
    Build.VERSION.SDK_INT < 33 ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

internal fun Context.isIgnoringBatteryOptimizations(): Boolean {
    val power = getSystemService(PowerManager::class.java) ?: return false
    return power.isIgnoringBatteryOptimizations(packageName)
}

internal fun shouldRetryBackgroundFailure(
    failure: Throwable,
    networkConnected: Boolean,
    runAttemptCount: Int,
    maxConnectedRetries: Int = MAX_CONNECTED_BACKGROUND_RETRIES,
): Boolean {
    if (failure !is DriveFailure || !failure.retryable) return false
    return !networkConnected || runAttemptCount < maxConnectedRetries
}

@Serializable
internal enum class OfflinePinPhase { Queued, Scanning, Downloading, Failed, Done }

@Serializable
internal data class OfflinePinJob(
    val id: String,
    val account: String,
    val path: String,
    val name: String,
    val isFolder: Boolean,
    val item: DriveItem,
    val createdAt: Long = 0L,
    val phase: OfflinePinPhase = OfflinePinPhase.Queued,
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val errorMessage: String? = null,
) {
    val active: Boolean get() = phase != OfflinePinPhase.Failed && phase != OfflinePinPhase.Done
}

internal sealed interface OfflinePinEvent {
    data object StartScan : OfflinePinEvent
    data class Progress(val completed: Int, val total: Int) : OfflinePinEvent
    data object WaitForNetwork : OfflinePinEvent
    data object Retry : OfflinePinEvent
    data class Finish(val total: Int) : OfflinePinEvent
    data class Fail(val message: String) : OfflinePinEvent
}

internal fun OfflinePinJob.advance(event: OfflinePinEvent): OfflinePinJob = when (event) {
    OfflinePinEvent.StartScan -> if (active) {
        copy(phase = OfflinePinPhase.Scanning, errorMessage = null)
    } else this
    is OfflinePinEvent.Progress -> if (active) {
        copy(
            phase = OfflinePinPhase.Downloading,
            completedFiles = event.completed.coerceAtLeast(0),
            totalFiles = event.total.coerceAtLeast(event.completed.coerceAtLeast(0)),
            errorMessage = null,
        )
    } else this
    OfflinePinEvent.WaitForNetwork -> if (active) {
        copy(phase = OfflinePinPhase.Queued, errorMessage = null)
    } else this
    OfflinePinEvent.Retry -> if (phase == OfflinePinPhase.Failed) {
        copy(phase = OfflinePinPhase.Queued, errorMessage = null)
    } else this
    is OfflinePinEvent.Finish -> if (active) {
        val count = event.total.coerceAtLeast(completedFiles)
        copy(phase = OfflinePinPhase.Done, completedFiles = count, totalFiles = count, errorMessage = null)
    } else this
    is OfflinePinEvent.Fail -> if (active) {
        copy(phase = OfflinePinPhase.Failed, errorMessage = event.message)
    } else this
}

internal class OfflinePinStore(context: Context) {
    private val prefs = context.getSharedPreferences("offline-pins", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(
        prefs.getString("jobs", null)?.let {
            runCatching { driveJson.decodeFromString<List<OfflinePinJob>>(it) }.getOrNull()
        }.orEmpty(),
    )
    val jobs = mutable.asStateFlow()

    @Synchronized
    fun get(id: String): OfflinePinJob? = mutable.value.firstOrNull { it.id == id }

    @Synchronized
    fun enqueue(account: String, item: DriveItem): OfflinePinJob {
        mutable.value.firstOrNull { it.account == account && it.path == item.path && it.active }?.let { return it }
        val job = OfflinePinJob(
            id = UUID.randomUUID().toString(),
            account = account,
            path = item.path,
            name = item.name,
            isFolder = item.isFolder,
            item = item,
            createdAt = System.currentTimeMillis(),
        )
        val filtered = mutable.value.filterNot { it.account == account && it.path == item.path }
        save(listOf(job) + filtered)
        return job
    }

    @Synchronized
    fun update(id: String, event: OfflinePinEvent): OfflinePinJob? {
        val previous = mutable.value.firstOrNull { it.id == id } ?: return null
        val next = previous.advance(event)
        if (next == previous) return next
        val updated = mutable.value.map { if (it.id == id) next else it }
        save(updated)
        return next
    }

    @Synchronized
    fun dismiss(id: String) {
        val entry = mutable.value.firstOrNull { it.id == id && !it.active } ?: return
        save(mutable.value.filterNot { it.id == entry.id })
    }

    @Synchronized
    fun cancelForPath(account: String, path: String, isFolder: Boolean): List<OfflinePinJob> {
        val prefix = "$path/"
        val matching = mutable.value.filter {
            it.account == account && (it.path == path || (isFolder && it.path.startsWith(prefix)))
        }
        if (matching.isNotEmpty()) {
            save(mutable.value.filterNot { it in matching })
        }
        return matching
    }

    @Synchronized
    fun clearAccount(account: String): List<OfflinePinJob> {
        val matching = mutable.value.filter { it.account == account }
        if (matching.isNotEmpty()) {
            save(mutable.value.filterNot { it.account == account })
        }
        return matching
    }

    private fun save(entries: List<OfflinePinJob>) {
        if (!prefs.edit().putString("jobs", driveJson.encodeToString(entries)).commit()) {
            throw IOException("Offline sync queue could not be saved.")
        }
        mutable.value = entries
    }
}

internal fun offlinePinWorkName(id: String) = "offline-pin-$id"

internal fun DriveServices.scheduleOfflinePin(job: OfflinePinJob, replace: Boolean = false) {
    val request = OneTimeWorkRequestBuilder<OfflinePinWorker>()
        .setInputData(workDataOf("id" to job.id))
        .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        .build()
    val policy = if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
    work.enqueueUniqueWork(offlinePinWorkName(job.id), policy, request)
}

internal fun DriveServices.cancelOfflinePinJobs(jobs: List<OfflinePinJob>) {
    jobs.forEach { work.cancelUniqueWork(offlinePinWorkName(it.id)) }
}

internal class OfflinePinWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val drive = context.drive

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val id = inputData.getString("id")
        val name = id?.let { drive.offlinePins.get(it)?.name } ?: "files"
        return BackgroundNotifications.foregroundInfo(
            context = applicationContext,
            notificationId = BackgroundNotifications.NOTIFICATION_ID_OFFLINE_PIN,
            title = "Making $name available offline",
            text = "Preparing offline download…",
            indeterminate = true,
        )
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString("id") ?: return@withContext Result.failure()
        val job = drive.offlinePins.get(id)?.takeIf { it.active } ?: return@withContext Result.success()
        val throttler = NotificationThrottler()

        suspend fun postNotification(text: String, progress: Int = 0, max: Int = 0, force: Boolean = false) {
            if (!throttler.shouldPost(force)) return
            trySetForeground(
                BackgroundNotifications.foregroundInfo(
                    context = applicationContext,
                    notificationId = BackgroundNotifications.NOTIFICATION_ID_OFFLINE_PIN,
                    title = "Making ${job.name} available offline",
                    text = text,
                    progress = progress,
                    max = max,
                    indeterminate = max <= 0,
                ),
            )
        }

        try {
            val connection = drive.activeConnection()
            if (connection?.accountKey != job.account) {
                drive.offlinePins.update(id, OfflinePinEvent.Fail("Reconnect to the original drive to retry."))
                return@withContext Result.success()
            }
            postNotification("Preparing offline download…", force = true)
            if (drive.network.current() != NetworkState.Connected) {
                drive.offlinePins.update(id, OfflinePinEvent.WaitForNetwork)
                return@withContext Result.retry()
            }
            drive.offline.migrateToActiveMirrorIfNeeded(job.account)
            val repository = drive.repositories.open(connection)
            if (job.isFolder) {
                drive.offlinePins.update(id, OfflinePinEvent.StartScan)
                postNotification("Scanning ${job.name}…", force = true)
                val mirrorRoot = drive.offline.activeMirrorRoot(job.account)
                val localRootDir = drive.offline.resolveMirrorPath(mirrorRoot, job.path)
                val hadExistingLocalContent = localRootDir.isDirectory &&
                    localRootDir.listFiles().orEmpty().any { !isIgnoredMirrorName(it.name) }
                val (filesToPin, foldersToCreate) = retryTransfer({}) { collectFolderTree(repository, job.path) }
                for (dirPath in foldersToCreate) {
                    runCatching { drive.offline.resolveMirrorPath(mirrorRoot, dirPath).mkdirs() }
                }
                val total = filesToPin.size
                val remaining = filesToPin.filter { child ->
                    drive.offline.localFile(job.account, child) == null
                }
                val completed = AtomicInteger(total - remaining.size)
                val needsTwoWayReconcile = AtomicBoolean(hadExistingLocalContent)
                drive.offlinePins.update(id, OfflinePinEvent.Progress(completed.get(), total))
                postNotification(
                    if (total == 0) "Finishing…" else "${completed.get()} of $total files",
                    progress = completed.get(),
                    max = total,
                    force = true,
                )

                val stopDispatch = AtomicBoolean(false)
                val retryableFailures = AtomicInteger(0)
                val retryableFailure = AtomicReference<Exception?>(null)
                val fatalFailure = AtomicReference<Exception?>(null)

                coroutineScope {
                    remaining.map { child ->
                        async(Dispatchers.IO) {
                            drive.transfersCoordinator.downloadPermits.withPermit {
                                ensureActive()
                                if (stopDispatch.get()) return@withPermit
                                if (drive.offlinePins.get(id)?.active != true) {
                                    stopDispatch.set(true)
                                    return@withPermit
                                }
                                if (drive.network.current() != NetworkState.Connected) {
                                    stopDispatch.set(true)
                                    retryableFailure.compareAndSet(
                                        null,
                                        DriveFailure("ERR_NO_VPN", "Waiting for Tailscale.", retryable = true),
                                    )
                                    return@withPermit
                                }
                                try {
                                    val target = drive.offline.resolveMirrorPath(mirrorRoot, child.path)
                                    if (target.isFile) {
                                        // Preserve any pre-existing local file (e.g. an existing Obsidian vault);
                                        // let the trailing 3-way sync reconcile or preserve conflict copies safely.
                                        needsTwoWayReconcile.set(true)
                                    } else {
                                        downloadAndPinFile(repository, job.account, child, explicitPin = false) {
                                            drive.offlinePins.get(id)?.active == true
                                        }
                                    }
                                    val done = completed.incrementAndGet()
                                    drive.offlinePins.update(id, OfflinePinEvent.Progress(done, total))
                                    postNotification("$done of $total files", progress = done, max = total)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    if (failure is DriveFailure && failure.retryable) {
                                        retryableFailure.compareAndSet(null, failure)
                                        if (drive.network.current() != NetworkState.Connected ||
                                            retryableFailures.incrementAndGet() >= 4
                                        ) {
                                            stopDispatch.set(true)
                                        }
                                    } else {
                                        fatalFailure.compareAndSet(null, failure)
                                        stopDispatch.set(true)
                                    }
                                }
                            }
                        }
                    }.awaitAll()
                }

                if (drive.offlinePins.get(id)?.active != true) {
                    return@withContext Result.success()
                }
                fatalFailure.get()?.let { fatal -> throw fatal }
                retryableFailure.get()?.let { transient -> throw transient }
                drive.offline.markFolderPinned(job.account, job.path, extraSyncedFolders = foldersToCreate)
                if (needsTwoWayReconcile.get()) {
                    postNotification("Syncing local changes in ${job.name}…", force = true)
                    drive.offlineSync.syncAccount(job.account, repository, onlyFolder = job.path)
                }
                drive.scheduleOfflineSync(connection, runNow = false)
                drive.offlinePins.update(id, OfflinePinEvent.Finish(total))
            } else {
                drive.offlinePins.update(id, OfflinePinEvent.Progress(0, 1))
                postNotification("Downloading ${job.name}…", progress = 0, max = 1, force = true)
                drive.transfersCoordinator.downloadPermits.withPermit {
                    downloadAndPinFile(repository, job.account, job.item, explicitPin = true) {
                        drive.offlinePins.get(id)?.active == true
                    }
                }
                if (drive.offlinePins.get(id)?.active != true) {
                    return@withContext Result.success()
                }
                drive.scheduleOfflineSync(connection, runNow = false)
                drive.offlinePins.update(id, OfflinePinEvent.Finish(1))
            }
            Result.success()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                if (drive.offlinePins.get(id)?.active == true) {
                    drive.offlinePins.update(id, OfflinePinEvent.WaitForNetwork)
                }
            }
            throw cancelled
        } catch (failure: Exception) {
            val connected = drive.network.current() == NetworkState.Connected
            if (shouldRetryBackgroundFailure(failure, connected, runAttemptCount)) {
                drive.offlinePins.update(id, OfflinePinEvent.WaitForNetwork)
                return@withContext Result.retry()
            }
            drive.offlinePins.update(
                id,
                OfflinePinEvent.Fail(failure.message ?: "Offline download failed."),
            )
            Result.success()
        }
    }

    private suspend fun collectFolderTree(
        repository: TailDriveRepository,
        rootPath: String,
    ): Pair<List<DriveItem>, List<String>> {
        val files = mutableListOf<DriveItem>()
        val folders = mutableListOf(DrivePaths.normalize(rootPath))
        val queue = ArrayDeque<String>()
        queue.add(rootPath)
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val dir = queue.removeFirst()
            for (child in repository.listAll(dir)) {
                if (isIgnoredMirrorName(child.name)) continue
                if (child.isFolder) {
                    folders.add(child.path)
                    queue.add(child.path)
                } else {
                    files.add(child)
                }
            }
        }
        return files to folders
    }

    private suspend fun downloadAndPinFile(
        repository: TailDriveRepository,
        accountKey: String,
        item: DriveItem,
        explicitPin: Boolean,
        stillActive: () -> Boolean,
    ) {
        withContext(Dispatchers.IO) {
            if (!stillActive()) return@withContext
            if (drive.offline.localFile(accountKey, item) != null) return@withContext
            val tmp = File.createTempFile("pin-", ".part", applicationContext.cacheDir)
            try {
                repository.download(item.path, tmp)
                ensureActive()
                if (!stillActive()) return@withContext
                drive.offline.installPinnedFile(accountKey, item, tmp, explicitPin = explicitPin)
            } finally {
                tmp.delete()
            }
        }
    }
}
