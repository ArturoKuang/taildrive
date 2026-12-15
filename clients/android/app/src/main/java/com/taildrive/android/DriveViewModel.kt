package com.taildrive.android

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class DriveTab(val title: String) { Files("Files"), Backup("Backup"), Transfers("Transfers") }
internal enum class FileSort(val label: String) { Name("Name"), Largest("Largest"), Modified("Modified") }
internal enum class FilesFilter(val label: String) { All("All"), Offline("Offline") }

internal data class UpdateBannerState(
    val currentVersion: String? = null,
    val checking: Boolean = false,
    val upToDate: Boolean = false,
    val availableVersion: String? = null,
    val downloadUrl: String? = null,
    val notes: String? = null,
    val error: String? = null,
)

internal data class FreeUpState(
    val scanning: Boolean = false,
    val deleting: Boolean = false,
    val pending: FreeUpPlan? = null,
    val message: String? = null,
)

internal data class ViewerLaunch(
    val items: List<DriveItem>,
    val initialPath: String,
)

internal data class BrowserState(
    val initializing: Boolean = true,
    val editingConnection: Boolean = false,
    val testing: Boolean = false,
    val setupError: String? = null,
    val connection: Connection? = null,
    val health: Health? = null,
    val tab: DriveTab = DriveTab.Files,
    val path: String = "",
    val files: List<DriveItem> = emptyList(),
    val query: String = "",
    val sort: FileSort = FileSort.Name,
    val filter: FilesFilter = FilesFilter.All,
    val gridView: Boolean = false,
    val loading: Boolean = false,
    val hasFolderSnapshot: Boolean = false,
    val folderError: String? = null,
    val quotaAlert: String? = null,
    val actionSheetItem: DriveItem? = null,
    val detailItem: DriveItem? = null,
    val viewer: ViewerLaunch? = null,
    val pinningPaths: Set<String> = emptySet(),
    val share: ShareLink? = null,
    val update: UpdateBannerState = UpdateBannerState(),
    val freeUp: FreeUpState = FreeUpState(),
) {
    val showSetup: Boolean get() = !initializing && (connection == null || editingConnection)
}

internal class DriveViewModel(application: Application) : AndroidViewModel(application) {
    private val drive = application.drive
    private val mutable = MutableStateFlow(BrowserState(gridView = drive.uiPrefs.gridView))
    val state = mutable.asStateFlow()
    val network = drive.network.state
    val transfers = drive.transfers.entries
    val offlinePins = drive.offlinePins.jobs
    val backups = drive.backup.states
    val offlineIndices = drive.offline.indices
    private val notices = Channel<String>(Channel.BUFFERED)
    val messages = notices.receiveAsFlow()
    private val openFileRequests = Channel<Pair<File, DriveItem>>(Channel.BUFFERED)
    val openExternally = openFileRequests.receiveAsFlow()
    private var browserJob: Job? = null
    private var connectingJob: Job? = null
    private var freeUpJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                val existing = drive.activeConnection()
                if (existing != null) {
                    withContext(Dispatchers.IO) { drive.offline.load(existing.accountKey) }
                }
                val activePinPaths = drive.offlinePins.jobs.value
                    .filter { it.account == existing?.accountKey && it.active }
                    .map { it.path }
                    .toSet()
                mutable.update {
                    it.copy(connection = existing, initializing = false, pinningPaths = activePinPaths)
                }
                if (existing != null) {
                    resumeWork(existing)
                    refresh()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutable.update { it.copy(initializing = false, setupError = "Enter your connection details again.") }
            }
        }
        viewModelScope.launch {
            var previous = network.value
            network.collect { status ->
                if (status != previous) {
                    if (status == NetworkState.Connected) {
                        state.value.connection?.let { resumeWork(it, reconnecting = true) }
                        refresh()
                    }
                    previous = status
                }
            }
        }
        viewModelScope.launch {
            var previous = transfers.value.associate { it.id to it.phase }
            transfers.collect { entries ->
                val account = state.value.connection?.accountKey
                val changed = entries.filter { it.account == account && previous[it.id] != it.phase }
                if (changed.any { it.phase == TransferPhase.Done && it.kind == TransferKind.Upload }) refresh()
                changed.filter { it.phase == TransferPhase.Failed }.forEach { entry ->
                    if (entry.needsRehash) notices.trySend(entry.errorMessage.orEmpty())
                    if (entry.errorCode in QUOTA_ERRORS) {
                        mutable.update { it.copy(quotaAlert = entry.errorMessage) }
                    }
                    if (entry.errorCode == "ERR_UNAUTHORIZED") editConnection("The server rejected the Bearer token.")
                }
                previous = entries.associate { it.id to it.phase }
            }
        }
        viewModelScope.launch {
            var previous = offlinePins.value.associate { it.id to it.phase }
            offlinePins.collect { jobs ->
                val account = state.value.connection?.accountKey
                val activePaths = jobs.filter { it.account == account && it.active }.map { it.path }.toSet()
                mutable.update { if (it.pinningPaths == activePaths) it else it.copy(pinningPaths = activePaths) }
                val changed = jobs.filter { it.account == account && previous[it.id] != it.phase }
                changed.forEach { job ->
                    when (job.phase) {
                        OfflinePinPhase.Done -> {
                            val message = if (job.isFolder) {
                                val count = job.totalFiles
                                "Made ${job.name} available offline ($count ${if (count == 1) "file" else "files"})"
                            } else {
                                "${job.name} is now available offline"
                            }
                            notices.trySend(message)
                        }
                        OfflinePinPhase.Failed -> {
                            notices.trySend(job.errorMessage ?: "Offline download failed for ${job.name}.")
                        }
                        else -> Unit
                    }
                }
                previous = jobs.associate { it.id to it.phase }
            }
        }
    }

    fun connect(host: String, token: String) {
        if (connectingJob?.isActive == true) return
        connectingJob = viewModelScope.launch {
            mutable.update { it.copy(testing = true, setupError = null) }
            try {
                val connection = Connection.parse(host, token)
                if (drive.network.current() != NetworkState.Connected) {
                    throw DriveFailure("ERR_NO_VPN", "Connect Tailscale, then test the connection again.")
                }
                val health = drive.repositories.open(connection).health()
                val previous = state.value.connection
                withContext(Dispatchers.IO) {
                    drive.credentials.save(connection)
                    drive.offline.load(connection.accountKey)
                }
                if (previous != null && previous.accountKey != connection.accountKey) {
                    drive.stopBackup(previous.accountKey)
                }
                val activePinPaths = drive.offlinePins.jobs.value
                    .filter { it.account == connection.accountKey && it.active }
                    .map { it.path }
                    .toSet()
                mutable.value = BrowserState(
                    initializing = false,
                    connection = connection,
                    health = health,
                    gridView = drive.uiPrefs.gridView,
                    pinningPaths = activePinPaths,
                )
                resumeWork(connection)
                refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update { it.copy(setupError = failure.message ?: "Could not reach TailDrive.") }
            } finally {
                mutable.update { it.copy(testing = false) }
            }
        }
    }

    fun editConnection(error: String? = null) {
        closeViewer()
        dismissActionSheet()
        dismissDetails()
        freeUpJob?.cancel()
        mutable.update { it.copy(editingConnection = true, setupError = error, freeUp = FreeUpState()) }
    }

    fun cancelSetup() {
        connectingJob?.cancel()
        mutable.update { it.copy(editingConnection = false, setupError = null) }
    }

    fun onResume() {
        drive.network.update()
        val connection = state.value.connection ?: return
        resumeWork(connection)
        if (state.value.folderError != null && drive.network.current() == NetworkState.Connected) {
            refresh()
        }
    }

    fun tab(tab: DriveTab) { mutable.update { it.copy(tab = tab) } }
    fun query(query: String) { mutable.update { it.copy(query = query) } }
    fun sort(sort: FileSort) { mutable.update { it.copy(sort = sort) } }
    fun filter(filter: FilesFilter) { mutable.update { it.copy(filter = filter) } }
    fun toggleGridView() {
        val next = mutable.updateAndGet { it.copy(gridView = !it.gridView) }.gridView
        drive.uiPrefs.gridView = next
    }

    fun folder(path: String) {
        mutable.update {
            it.copy(
                tab = DriveTab.Files,
                filter = FilesFilter.All,
                path = path,
                files = emptyList(),
                query = "",
                hasFolderSnapshot = false,
            )
        }
        refresh()
    }

    fun openViewer(item: DriveItem, siblings: List<DriveItem>) {
        if (item.isFolder) {
            folder(item.path)
            return
        }
        val filesOnly = siblings.filterNot { it.isFolder }.ifEmpty { listOf(item) }
        mutable.update { it.copy(actionSheetItem = null, viewer = ViewerLaunch(filesOnly, item.path)) }
    }

    fun closeViewer() { mutable.update { it.copy(viewer = null) } }
    fun openActionSheet(item: DriveItem) { mutable.update { it.copy(actionSheetItem = item) } }
    fun dismissActionSheet() { mutable.update { it.copy(actionSheetItem = null) } }
    fun showDetails(item: DriveItem) { mutable.update { it.copy(actionSheetItem = null, detailItem = item) } }
    fun dismissDetails() { mutable.update { it.copy(detailItem = null) } }

    fun refresh() {
        val connection = state.value.connection ?: return
        val path = state.value.path
        browserJob?.cancel()
        browserJob = viewModelScope.launch {
            mutable.update { it.copy(loading = true, folderError = null) }
            try {
                val cached = withContext(Dispatchers.IO) { drive.cache.read(connection, path) }
                if (cached != null) {
                    mutable.update {
                        it.copy(files = cached.items, health = it.health ?: cached.health, hasFolderSnapshot = true)
                    }
                }
                if (drive.network.current() != NetworkState.Connected) return@launch
                val repository = drive.repositories.open(connection)
                val health = repository.health()
                mutable.update { it.copy(health = health) }
                val files = repository.listAll(path)
                withContext(Dispatchers.IO) { drive.cache.save(connection, path, CachedFolder(files, health)) }
                mutable.update { it.copy(files = files, hasFolderSnapshot = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if ((failure as? DriveFailure)?.status == 401) {
                    editConnection(failure.message)
                } else {
                    mutable.update { it.copy(folderError = failure.message ?: "Could not load this folder.") }
                }
            } finally {
                mutable.update { it.copy(loading = false) }
            }
        }
    }

    suspend fun loadThumbnailBitmap(item: DriveItem, size: Int): Bitmap? {
        val connection = state.value.connection ?: return null
        val offlineFile = drive.offline.localFile(connection.accountKey, item)
        return drive.mediaCache.loadOrFetchBitmap(item, size, offlineFile) {
            if (drive.network.current() != NetworkState.Connected) {
                throw DriveFailure("ERR_NO_VPN", "Offline")
            }
            drive.repositories.open(connection).fetchThumbnail(item.path, size)
        }
    }

    suspend fun resolveStreamUri(item: DriveItem): Uri {
        val connection = requireConnection()
        val offlineFile = withContext(Dispatchers.IO) {
            drive.offline.localFile(connection.accountKey, item)
                ?: drive.offline.localFileAnyVersion(connection.accountKey, item.path)
        }
        if (offlineFile != null) return Uri.fromFile(offlineFile)
        if (drive.network.current() != NetworkState.Connected) {
            throw DriveFailure("ERR_NO_VPN", "Connect Tailscale to stream this file.")
        }
        val ticket = drive.repositories.open(connection).createMediaTicket(item.path, 900L)
        return Uri.parse(ticket.contentUrl)
    }

    suspend fun resolveLocalFile(item: DriveItem): File {
        val connection = requireConnection()
        val offlineFile = withContext(Dispatchers.IO) {
            drive.offline.localFile(connection.accountKey, item)
                ?: drive.offline.localFileAnyVersion(connection.accountKey, item.path)
        }
        return drive.mediaCache.getOrDownloadViewerFile(item, offlineFile) { temp ->
            if (drive.network.current() != NetworkState.Connected) {
                throw DriveFailure("ERR_NO_VPN", "Connect Tailscale to load this file.")
            }
            drive.repositories.open(connection).download(item.path, temp)
        }
    }

    fun openWithExternalApp(item: DriveItem) {
        if (item.isFolder) return
        viewModelScope.launch {
            try {
                notices.trySend("Preparing ${item.name}…")
                val file = resolveLocalFile(item)
                openFileRequests.trySend(file to item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun toggleOfflinePin(item: DriveItem) {
        val connection = state.value.connection ?: return
        val account = connection.accountKey
        val currentlyPinning = item.path in state.value.pinningPaths
        val currentlyPinned = drive.offline.load(account).isPinned(item)
        if (currentlyPinned || currentlyPinning) {
            viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val cancelled = drive.offlinePins.cancelForPath(account, item.path, item.isFolder)
                        drive.cancelOfflinePinJobs(cancelled)
                        if (item.isFolder) drive.offline.unpinFolder(account, item.path)
                        else drive.offline.unpinFile(account, item.path)
                    }
                    notices.trySend(
                        if (currentlyPinning && !currentlyPinned) "Canceled offline download for ${item.name}"
                        else "Removed ${item.name} from offline storage",
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    showFailure(failure)
                }
            }
            return
        }
        viewModelScope.launch {
            try {
                if (drive.network.current() != NetworkState.Connected) {
                    throw DriveFailure("ERR_NO_VPN", "Connect Tailscale to download offline copies.")
                }
                val job = withContext(Dispatchers.IO) { drive.offlinePins.enqueue(account, item) }
                drive.scheduleOfflinePin(job)
                notices.trySend("Downloading ${item.name} offline in background…")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun retryOfflinePin(job: OfflinePinJob) {
        viewModelScope.launch {
            try {
                val queued = withContext(Dispatchers.IO) {
                    drive.offlinePins.update(job.id, OfflinePinEvent.Retry)
                }
                queued?.takeIf { it.phase == OfflinePinPhase.Queued }?.let {
                    drive.scheduleOfflinePin(it, replace = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun cancelOfflinePin(job: OfflinePinJob) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val cancelled = drive.offlinePins.cancelForPath(job.account, job.path, job.isFolder)
                    drive.cancelOfflinePinJobs(cancelled)
                }
                notices.trySend("Canceled offline download for ${job.name}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun dismissOfflinePin(job: OfflinePinJob) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { drive.offlinePins.dismiss(job.id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun clearOfflineFiles() {
        val account = state.value.connection?.accountKey ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                drive.cancelOfflinePinJobs(drive.offlinePins.clearAccount(account))
                drive.offline.clearAccount(account)
            }
            notices.trySend("Cleared offline files on this device")
        }
    }

    fun setMacSyncMode(item: DriveItem, onlineOnly: Boolean) = action { repository ->
        val updated = repository.setSyncMode(item.path, onlineOnly)
        mutable.update { st ->
            st.copy(
                files = st.files.map { if (it.path == updated.path) updated else it },
                actionSheetItem = st.actionSheetItem?.let { if (it.path == updated.path) updated else it },
                detailItem = st.detailItem?.let { if (it.path == updated.path) updated else it },
            )
        }
        notices.trySend(
            if (onlineOnly) "${item.name} set to Online-only on Macs"
            else "${item.name} set to Available offline on Macs",
        )
    }

    fun addFolder(parent: String, name: String, onSuccess: () -> Unit) = action {
        it.createFolder(DrivePaths.child(parent, name))
        onSuccess()
        refresh()
    }

    fun delete(item: DriveItem) = action {
        val account = state.value.connection?.accountKey
        val quota = it.delete(item.path, recursive = item.isFolder)
        if (account != null) {
            withContext(Dispatchers.IO) {
                drive.cancelOfflinePinJobs(drive.offlinePins.cancelForPath(account, item.path, item.isFolder))
                if (item.isFolder) drive.offline.unpinFolder(account, item.path)
                else drive.offline.unpinFile(account, item.path)
            }
        }
        mutable.update { state ->
            state.copy(
                health = state.health?.copy(quota = quota),
                actionSheetItem = null,
                detailItem = null,
                viewer = state.viewer?.let { v ->
                    val remaining = v.items.filterNot { entry -> entry.path == item.path }
                    if (remaining.isEmpty()) null else v.copy(items = remaining)
                },
            )
        }
        refresh()
        notices.trySend("Deleted ${item.name}")
    }

    fun share(item: DriveItem) = action { repository ->
        val link = repository.share(item.path)
        mutable.update { it.copy(actionSheetItem = null, share = link) }
    }

    fun dismissShare() { mutable.update { it.copy(share = null) } }

    fun queueUpload(uri: Uri, parent: String) = queueUploads(listOf(uri), parent)

    fun queueUploads(uris: List<Uri>, parent: String) = action { repository ->
        if (uris.isEmpty()) return@action
        val connection = requireConnection()
        val resolution = drive.context.contentResolver
        val infos = withContext(Dispatchers.IO) { uris.map { it to resolution.documentInfo(it) } }
        val knownTotal = infos.sumOf { (_, info) -> info.size.coerceAtLeast(0L) }
        if (knownTotal > 0L) repository.health().quota.checkUpload(knownTotal)
        val tasks = withContext(Dispatchers.IO) {
            infos.map { (uri, info) ->
                val path = DrivePaths.child(parent, info.name)
                drive.transfers.add(connection, uri, path, info.mime, TransferKind.Upload, info.size)
            }
        }
        tasks.forEach { drive.schedule(it) }
        notices.trySend(if (tasks.size == 1) "Upload queued" else "${tasks.size} uploads queued")
    }

    fun queueDownload(uri: Uri, item: DriveItem) = action {
        val connection = requireConnection()
        val task = withContext(Dispatchers.IO) {
            drive.transfers.add(connection, uri, item.path, item.mime, TransferKind.Download, item.sizeBytes)
        }
        drive.schedule(task)
        dismissActionSheet()
        notices.trySend("Download queued")
    }

    fun retry(entry: Transfer) {
        viewModelScope.launch {
            try {
                val pending = withContext(Dispatchers.IO) { drive.transfers.update(entry.id, TransferEvent.Retry) }
                pending?.takeIf { it.phase == TransferPhase.Queued }?.let { drive.schedule(it, replace = true) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun dismiss(entry: Transfer) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { drive.transfers.dismiss(entry.id) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun backup(enabled: Boolean, runNow: Boolean = enabled) {
        val connection = state.value.connection ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    drive.backup.update(connection.accountKey) {
                        it.copy(enabled = enabled, message = if (enabled) "Waiting for unmetered Tailnet access" else null)
                    }
                }
                if (enabled) drive.scheduleBackup(connection, runNow) else drive.stopBackup(connection.accountKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun scanFreeUpSpace() {
        val current = state.value.freeUp
        if (current.scanning || current.deleting) return
        val connection = state.value.connection ?: return
        freeUpJob?.cancel()
        freeUpJob = viewModelScope.launch {
            if (drive.network.current() != NetworkState.Connected) {
                mutable.update { it.copy(freeUp = FreeUpState(message = "Connect Tailscale to verify backed-up photos.")) }
                return@launch
            }
            mutable.update {
                it.copy(freeUp = FreeUpState(scanning = true, message = "Verifying backed-up photos and videos…"))
            }
            try {
                val repository = drive.repositories.open(connection)
                val plan = findBackedUpCameraMedia(drive.context, repository)
                if (plan.items.isEmpty()) {
                    val skipped = if (plan.skippedUnreadable > 0) " (${plan.skippedUnreadable} unreadable skipped)" else ""
                    val msg = "No backed-up photos or videos on this device to free up$skipped."
                    mutable.update { it.copy(freeUp = FreeUpState(message = msg)) }
                } else {
                    mutable.update { it.copy(freeUp = FreeUpState(pending = plan)) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update { it.copy(freeUp = FreeUpState(message = failure.message ?: "Could not verify backed-up photos.")) }
                showFailure(failure)
            }
        }
    }

    fun dismissFreeUp() { mutable.update { it.copy(freeUp = it.freeUp.copy(pending = null, deleting = false)) } }
    fun beginFreeUpDelete() { mutable.update { it.copy(freeUp = it.freeUp.copy(deleting = true)) } }

    fun onFreeUpDeleteResult(approved: Boolean, batchCount: Int, batchBytes: Long) {
        val current = state.value.freeUp.pending
        if (!approved) {
            val message = if (current != null && current.priorFreedCount > 0) {
                val label = if (current.priorFreedCount == 1) "file" else "files"
                "Freed ${current.priorFreedCount} $label (${formatSize(current.priorFreedBytes)}) before canceling."
            } else {
                "Canceled — no photos or videos were removed."
            }
            mutable.update { it.copy(freeUp = FreeUpState(message = message)) }
            return
        }
        val remaining = current?.items?.drop(batchCount).orEmpty()
        val totalCount = (current?.priorFreedCount ?: 0) + batchCount
        val totalBytes = (current?.priorFreedBytes ?: 0L) + batchBytes
        if (remaining.isNotEmpty()) {
            mutable.update {
                it.copy(
                    freeUp = FreeUpState(
                        pending = FreeUpPlan(remaining, current?.skippedUnreadable ?: 0, totalCount, totalBytes),
                        message = "Freed $totalCount so far (${formatSize(totalBytes)})…",
                    ),
                )
            }
        } else {
            val label = if (totalCount == 1) "file" else "files"
            val message = "Freed $totalCount $label (${formatSize(totalBytes)})"
            mutable.update { it.copy(freeUp = FreeUpState(message = message)) }
            notices.trySend(message)
        }
    }

    fun completeLegacyFreeUp() {
        val plan = state.value.freeUp.pending ?: return
        freeUpJob?.cancel()
        freeUpJob = viewModelScope.launch {
            mutable.update { it.copy(freeUp = it.freeUp.copy(deleting = true)) }
            try {
                val (removedCount, removedBytes) = withContext(Dispatchers.IO) {
                    var count = 0
                    var bytes = 0L
                    for (item in plan.items) {
                        val deleted = runCatching { drive.context.contentResolver.delete(item.uri, null, null) }.getOrDefault(0)
                        if (deleted > 0) {
                            count++
                            bytes += item.sizeBytes
                        }
                    }
                    count to bytes
                }
                val label = if (removedCount == 1) "file" else "files"
                val message = if (removedCount > 0) "Freed $removedCount $label (${formatSize(removedBytes)})"
                else "No local files could be removed."
                mutable.update { it.copy(freeUp = FreeUpState(message = message)) }
                if (removedCount > 0) notices.trySend(message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update { it.copy(freeUp = FreeUpState(message = failure.message ?: "Could not remove local files.")) }
            }
        }
    }

    fun dismissQuota() { mutable.update { it.copy(quotaAlert = null) } }
    fun notify(message: String) { notices.trySend(message) }

    fun checkForUpdates() {
        if (state.value.update.checking) return
        viewModelScope.launch {
            mutable.update {
                it.copy(update = it.update.copy(checking = true, error = null, upToDate = false))
            }
            try {
                val connection = state.value.connection
                val result = withContext(Dispatchers.IO) {
                    drive.ffiClients.ensureLoaded()
                    com.taildrive.ffi.checkForUpdateServerFirst(
                        "android-apk-arm64",
                        connection?.url,
                        connection?.token?.ifBlank { null },
                        null,
                        null,
                        true,
                    )
                }
                when (result) {
                    is com.taildrive.ffi.UpdateCheck.UpToDate -> {
                        mutable.update {
                            it.copy(
                                update = UpdateBannerState(
                                    currentVersion = result.current.version,
                                    upToDate = true,
                                ),
                            )
                        }
                    }
                    is com.taildrive.ffi.UpdateCheck.Available -> {
                        mutable.update {
                            it.copy(
                                update = UpdateBannerState(
                                    currentVersion = result.current.version,
                                    availableVersion = result.release.version,
                                    downloadUrl = result.release.downloadUrl,
                                    notes = result.release.notes.ifBlank { null },
                                ),
                            )
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update {
                    it.copy(
                        update = it.update.copy(
                            checking = false,
                            error = failure.message ?: "Could not check for updates.",
                        ),
                    )
                }
            }
        }
    }

    private fun resumeWork(connection: Connection, reconnecting: Boolean = false) {
        drive.resumePendingWork(connection, reconnecting)
    }

    private fun action(block: suspend (TailDriveRepository) -> Unit) {
        viewModelScope.launch {
            try {
                if (drive.network.current() != NetworkState.Connected) {
                    throw DriveFailure("ERR_NO_VPN", "Connect Tailscale to reach TailDrive.")
                }
                block(drive.repositories.open(requireConnection()))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    private fun requireConnection(): Connection = checkNotNull(state.value.connection) { "Connect to TailDrive first." }

    private fun showFailure(failure: Exception) {
        val driveFailure = failure as? DriveFailure
        val message = failure.message ?: "Something went wrong."
        when {
            driveFailure?.isQuota == true -> mutable.update { it.copy(quotaAlert = message) }
            driveFailure?.status == 401 -> editConnection(message)
            else -> notices.trySend(message)
        }
    }

    private companion object {
        val QUOTA_ERRORS = setOf("ERR_QUOTA_EXCEEDED", "ERR_DISK_FLOOR", "HTTP_413", "HTTP_507")
    }
}

internal fun formatSize(size: Long): String = when {
    size < 0 -> "—"
    size < 1024 -> "$size B"
    size < 1024L * 1024 -> String.format(Locale.getDefault(), "%.1f KiB", size / 1024.0)
    size < 1024L * 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f MiB", size / 1048576.0)
    else -> String.format(Locale.getDefault(), "%.2f GiB", size / 1073741824.0)
}
