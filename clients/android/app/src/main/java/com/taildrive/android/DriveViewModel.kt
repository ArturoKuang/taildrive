package com.taildrive.android

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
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

internal sealed interface LocalOpenRequest {
    data class OpenFile(val file: File, val item: DriveItem, val grantWrite: Boolean) : LocalOpenRequest
    data class OpenFolder(val dir: File) : LocalOpenRequest
    data class OpenObsidian(val target: ObsidianVaultTarget) : LocalOpenRequest
    data object RequestAllFilesAccess : LocalOpenRequest
}

internal data class StorageAccessPrompt(
    val targetFolderPath: String? = null,
    val label: String = LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH,
)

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
    val offlinePath: String = "",
    val files: List<DriveItem> = emptyList(),
    val offlineItems: List<DriveItem> = emptyList(),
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
    val sharedStorageAccess: Boolean = false,
    val obsidianInstalled: Boolean = false,
    val storageAccessPrompt: StorageAccessPrompt? = null,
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
    val offlineSyncStates = drive.offlineSync.states
    private val notices = Channel<String>(Channel.BUFFERED)
    val messages = notices.receiveAsFlow()
    private val openRequests = Channel<LocalOpenRequest>(Channel.BUFFERED)
    val localOpenRequests = openRequests.receiveAsFlow()
    private var browserJob: Job? = null
    private var connectingJob: Job? = null
    private var freeUpJob: Job? = null
    private var offlineSyncJob: Job? = null
    private var pendingLocalFolderAfterGrant: String? = null
    private var lastAutoSyncAttemptMs: Long = 0L

    init {
        viewModelScope.launch {
            try {
                val hasShared = LocalMirrorAccess.hasSharedStorageAccess(drive.context)
                val hasObsidian = LocalMirrorAccess.isObsidianInstalled(drive.context)
                val existing = drive.activeConnection()
                if (existing != null) {
                    withContext(Dispatchers.IO) {
                        drive.offline.load(existing.accountKey)
                        if (hasShared) drive.offline.migrateToActiveMirrorIfNeeded(existing.accountKey)
                    }
                }
                val initialOfflineItems = if (existing != null) {
                    withContext(Dispatchers.IO) { drive.offline.listOfflineItems(existing.accountKey, "") }
                } else {
                    emptyList()
                }
                val activePinPaths = drive.offlinePins.jobs.value
                    .filter { it.account == existing?.accountKey && it.active }
                    .map { it.path }
                    .toSet()
                mutable.update {
                    it.copy(
                        connection = existing,
                        initializing = false,
                        sharedStorageAccess = hasShared,
                        obsidianInstalled = hasObsidian,
                        offlineItems = initialOfflineItems,
                        pinningPaths = activePinPaths,
                    )
                }
                if (existing != null) {
                    resumeWork(existing)
                    refresh()
                    maybeAutoSyncOffline(existing)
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
                        state.value.connection?.let { conn ->
                            resumeWork(conn, reconnecting = true)
                            maybeAutoSyncOffline(conn, force = true)
                        }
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
                            if (account != null) reloadOfflineItems(account, state.value.offlinePath)
                            val where = if (state.value.sharedStorageAccess) {
                                " in ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}/${job.path}"
                            } else ""
                            val message = if (job.isFolder) {
                                val count = job.totalFiles
                                "Made ${job.name} available offline$where ($count ${if (count == 1) "file" else "files"})"
                            } else {
                                "${job.name} is now available offline$where"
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
        viewModelScope.launch {
            offlineIndices.collect {
                val account = state.value.connection?.accountKey ?: return@collect
                reloadOfflineItems(account, state.value.offlinePath)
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
                val hasShared = LocalMirrorAccess.hasSharedStorageAccess(drive.context)
                val hasObsidian = LocalMirrorAccess.isObsidianInstalled(drive.context)
                withContext(Dispatchers.IO) {
                    drive.credentials.save(connection)
                    drive.offline.load(connection.accountKey)
                    if (hasShared) drive.offline.migrateToActiveMirrorIfNeeded(connection.accountKey)
                }
                if (previous != null && previous.accountKey != connection.accountKey) {
                    drive.stopBackup(previous.accountKey)
                    drive.stopOfflineSync(previous.accountKey)
                }
                val activePinPaths = drive.offlinePins.jobs.value
                    .filter { it.account == connection.accountKey && it.active }
                    .map { it.path }
                    .toSet()
                val offlineItems = withContext(Dispatchers.IO) {
                    drive.offline.listOfflineItems(connection.accountKey, "")
                }
                mutable.value = BrowserState(
                    initializing = false,
                    connection = connection,
                    health = health,
                    gridView = drive.uiPrefs.gridView,
                    pinningPaths = activePinPaths,
                    sharedStorageAccess = hasShared,
                    obsidianInstalled = hasObsidian,
                    offlineItems = offlineItems,
                )
                resumeWork(connection)
                refresh()
                maybeAutoSyncOffline(connection, force = true)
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
        val hasShared = LocalMirrorAccess.hasSharedStorageAccess(drive.context)
        val hasObsidian = LocalMirrorAccess.isObsidianInstalled(drive.context)
        val gainedShared = hasShared && !state.value.sharedStorageAccess
        mutable.update { it.copy(sharedStorageAccess = hasShared, obsidianInstalled = hasObsidian) }

        val connection = state.value.connection ?: return
        resumeWork(connection)
        if (state.value.folderError != null && drive.network.current() == NetworkState.Connected) {
            refresh()
        }
        viewModelScope.launch {
            if (hasShared) {
                val migrated = withContext(Dispatchers.IO) {
                    drive.offline.migrateToActiveMirrorIfNeeded(connection.accountKey)
                }
                if (migrated > 0) {
                    notices.trySend("Mirrored $migrated offline ${if (migrated == 1) "file" else "files"} to ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}")
                }
                val pendingFolder = pendingLocalFolderAfterGrant
                if (pendingFolder != null) {
                    pendingLocalFolderAfterGrant = null
                    openFolderLocally(pendingFolder)
                }
            } else {
                pendingLocalFolderAfterGrant = null
            }
            reloadOfflineItems(connection.accountKey, state.value.offlinePath)
            if (gainedShared && drive.offline.load(connection.accountKey).hasPinnedTargets) {
                maybeAutoSyncOffline(connection, force = true)
            } else {
                maybeAutoSyncOffline(connection, force = false)
            }
        }
    }

    fun onLegacyStoragePermissionResult(granted: Boolean) {
        if (granted) {
            onResume()
        } else {
            pendingLocalFolderAfterGrant = null
            notices.trySend("Allow storage access to mirror offline folders to ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}.")
        }
    }

    fun tab(tab: DriveTab) { mutable.update { it.copy(tab = tab) } }
    fun query(query: String) { mutable.update { it.copy(query = query) } }
    fun sort(sort: FileSort) { mutable.update { it.copy(sort = sort) } }
    fun toggleGridView() {
        val next = mutable.updateAndGet { it.copy(gridView = !it.gridView) }.gridView
        drive.uiPrefs.gridView = next
    }

    fun filter(filter: FilesFilter) {
        mutable.update {
            it.copy(
                filter = filter,
                query = "",
                offlinePath = if (filter == FilesFilter.All) "" else it.offlinePath,
            )
        }
        val account = state.value.connection?.accountKey ?: return
        if (filter == FilesFilter.Offline) {
            viewModelScope.launch { reloadOfflineItems(account, state.value.offlinePath) }
        }
    }

    fun folder(path: String) {
        if (state.value.filter == FilesFilter.Offline) {
            offlineFolder(path)
            return
        }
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

    fun offlineFolder(path: String) {
        mutable.update {
            it.copy(
                tab = DriveTab.Files,
                filter = FilesFilter.Offline,
                offlinePath = path,
                query = "",
            )
        }
        val account = state.value.connection?.accountKey ?: return
        viewModelScope.launch { reloadOfflineItems(account, path) }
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

    fun dismissStorageAccessPrompt() {
        pendingLocalFolderAfterGrant = null
        mutable.update { it.copy(storageAccessPrompt = null) }
    }

    fun confirmStorageAccessPrompt() {
        val target = state.value.storageAccessPrompt?.targetFolderPath
        pendingLocalFolderAfterGrant = target
        mutable.update { it.copy(storageAccessPrompt = null) }
        openRequests.trySend(LocalOpenRequest.RequestAllFilesAccess)
    }

    fun requestSharedStorageAccess(targetFolderPath: String? = null) {
        if (LocalMirrorAccess.hasSharedStorageAccess(drive.context)) {
            if (targetFolderPath != null) openFolderLocally(targetFolderPath)
            return
        }
        pendingLocalFolderAfterGrant = targetFolderPath
        openRequests.trySend(LocalOpenRequest.RequestAllFilesAccess)
    }

    fun refresh() {
        val connection = state.value.connection ?: return
        if (state.value.filter == FilesFilter.Offline) {
            viewModelScope.launch {
                reloadOfflineItems(connection.accountKey, state.value.offlinePath)
                if (drive.network.current() == NetworkState.Connected) {
                    syncOfflineNow(silent = false)
                }
            }
            return
        }
        val path = state.value.path
        browserJob?.cancel()
        browserJob = viewModelScope.launch {
            mutable.update { it.copy(loading = true, folderError = null) }
            try {
                val cached = withContext(Dispatchers.IO) { drive.cache.read(connection, path) }
                val offlineIndex = withContext(Dispatchers.IO) { drive.offline.load(connection.accountKey) }
                val inPinnedFolder = path.isNotEmpty() && offlineIndex.isInsidePinnedFolder(path)
                val localChildren = if (inPinnedFolder) {
                    withContext(Dispatchers.IO) { drive.offline.listOfflineItems(connection.accountKey, path) }
                } else {
                    emptyList()
                }

                val connected = drive.network.current() == NetworkState.Connected
                if (!connected && inPinnedFolder) {
                    mutable.update {
                        it.copy(
                            files = localChildren,
                            health = it.health ?: cached?.health,
                            hasFolderSnapshot = true,
                        )
                    }
                    return@launch
                }
                if (cached != null) {
                    mutable.update {
                        it.copy(files = cached.items, health = it.health ?: cached.health, hasFolderSnapshot = true)
                    }
                } else if (inPinnedFolder) {
                    mutable.update {
                        it.copy(files = localChildren, hasFolderSnapshot = true)
                    }
                }
                if (!connected) return@launch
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
        if (item.isFolder) {
            openFolderLocally(item.path)
            return
        }
        viewModelScope.launch {
            try {
                val connection = requireConnection()
                val existingLocal = withContext(Dispatchers.IO) {
                    drive.offline.localFileAnyVersion(connection.accountKey, item.path)
                }
                val file = if (existingLocal != null) {
                    existingLocal
                } else {
                    notices.trySend("Preparing ${item.name}…")
                    resolveLocalFile(item)
                }
                val inShared = state.value.sharedStorageAccess &&
                    LocalMirrorAccess.isInsideDirectory(LocalMirrorAccess.sharedMirrorRoot(), file)
                openRequests.trySend(LocalOpenRequest.OpenFile(file, item, grantWrite = inShared))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
    }

    fun openLocally(item: DriveItem) {
        if (item.isFolder) {
            openFolderLocally(item.path)
        } else {
            openWithExternalApp(item)
        }
    }

    fun openFolderLocally(folderPath: String) {
        val account = state.value.connection?.accountKey ?: return
        if (!LocalMirrorAccess.hasSharedStorageAccess(drive.context)) {
            val label = if (folderPath.isEmpty()) {
                LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH
            } else {
                "${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}/$folderPath"
            }
            mutable.update { it.copy(storageAccessPrompt = StorageAccessPrompt(folderPath, label)) }
            return
        }
        viewModelScope.launch {
            val dir = withContext(Dispatchers.IO) {
                drive.offline.migrateToActiveMirrorIfNeeded(account)
                drive.offline.localFolder(account, folderPath)
            }
            if (dir == null) {
                notices.trySend("Make this folder available offline first to open it locally.")
                return@launch
            }
            openRequests.trySend(LocalOpenRequest.OpenFolder(dir))
        }
    }

    fun openParentFolderLocally(item: DriveItem) {
        val parent = item.path.substringBeforeLast('/', "")
        openFolderLocally(parent)
    }

    fun obsidianTargetFor(item: DriveItem): ObsidianVaultTarget? {
        if (!state.value.obsidianInstalled || !state.value.sharedStorageAccess) return null
        val account = state.value.connection?.accountKey ?: return null
        val sharedRoot = LocalMirrorAccess.sharedMirrorRoot()
        val local = if (item.isFolder) {
            drive.offline.localFolder(account, item.path)
        } else {
            drive.offline.localFileAnyVersion(account, item.path)
        } ?: return null
        return LocalMirrorAccess.findObsidianVault(sharedRoot, local)
    }

    fun obsidianTargetForFolder(folderPath: String): ObsidianVaultTarget? {
        if (!state.value.obsidianInstalled || !state.value.sharedStorageAccess || folderPath.isEmpty()) return null
        val account = state.value.connection?.accountKey ?: return null
        val dir = drive.offline.localFolder(account, folderPath) ?: return null
        return LocalMirrorAccess.findObsidianVault(LocalMirrorAccess.sharedMirrorRoot(), dir)
    }

    fun openInObsidian(target: ObsidianVaultTarget) {
        openRequests.trySend(LocalOpenRequest.OpenObsidian(target))
    }

    fun localDisplayPath(path: String): String? {
        if (!state.value.sharedStorageAccess) return null
        return if (path.isEmpty()) {
            LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH
        } else {
            "${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}/$path"
        }
    }

    fun syncOfflineNow(onlyFolder: String? = null, silent: Boolean = false) {
        val connection = state.value.connection ?: return
        if (offlineSyncJob?.isActive == true) return
        offlineSyncJob = viewModelScope.launch {
            try {
                if (drive.network.current() != NetworkState.Connected) {
                    if (!silent) notices.trySend("Connect Tailscale to sync offline folders.")
                    return@launch
                }
                val repository = drive.repositories.open(connection)
                val summary = drive.offlineSync.syncAccount(connection.accountKey, repository, onlyFolder)
                reloadOfflineItems(connection.accountKey, state.value.offlinePath)
                if (summary.totalChanges > 0 && state.value.filter == FilesFilter.All) {
                    refresh()
                }
                if (!silent || summary.totalChanges > 0) {
                    notices.trySend(summary.formatMessage())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!silent) showFailure(failure)
            }
        }
    }

    fun toggleOfflinePin(item: DriveItem) {
        val connection = state.value.connection ?: return
        val account = connection.accountKey
        val currentlyPinning = item.path in state.value.pinningPaths
        val index = drive.offline.load(account)
        val currentlyPinned = index.isPinned(item)
        if (currentlyPinned || currentlyPinning) {
            if (!currentlyPinning && currentlyPinned && !index.isExplicitlyPinned(item)) {
                val inheritedFrom = index.pinnedAncestorOf(item.path)
                if (inheritedFrom != null) {
                    notices.trySend("Available offline via $inheritedFrom — unpin $inheritedFrom to remove.")
                    return
                }
            }
            viewModelScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        val cancelled = drive.offlinePins.cancelForPath(account, item.path, item.isFolder)
                        drive.cancelOfflinePinJobs(cancelled)
                        if (item.isFolder) drive.offline.unpinFolder(account, item.path)
                        else drive.offline.unpinFile(account, item.path)
                    }
                    if (!drive.offline.load(account).hasPinnedTargets) {
                        drive.stopOfflineSync(account)
                    }
                    reloadOfflineItems(account, state.value.offlinePath)
                    val message = when {
                        currentlyPinning && !currentlyPinned -> "Canceled offline download for ${item.name}"
                        result.keptModifiedFiles > 0 -> {
                            val label = if (result.keptModifiedFiles == 1) "file" else "files"
                            "Removed ${item.name} from offline sync · kept ${result.keptModifiedFiles} modified $label locally"
                        }
                        else -> "Removed ${item.name} from offline storage"
                    }
                    notices.trySend(message)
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
            val result = withContext(Dispatchers.IO) {
                drive.cancelOfflinePinJobs(drive.offlinePins.clearAccount(account))
                drive.offline.clearAccount(account)
            }
            drive.stopOfflineSync(account)
            mutable.update { it.copy(offlinePath = "", offlineItems = emptyList()) }
            val message = if (result.keptModifiedFiles > 0) {
                val label = if (result.keptModifiedFiles == 1) "file" else "files"
                "Cleared offline sync · kept ${result.keptModifiedFiles} modified $label locally"
            } else {
                "Cleared offline files on this device"
            }
            notices.trySend(message)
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
                if (!drive.offline.load(account).hasPinnedTargets) {
                    drive.stopOfflineSync(account)
                }
            }
            reloadOfflineItems(account, state.value.offlinePath)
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

    fun queueDownload(uri: Uri, item: DriveItem) {
        val connection = state.value.connection ?: return
        viewModelScope.launch {
            try {
                val localOffline = withContext(Dispatchers.IO) {
                    drive.offline.localFileAnyVersion(connection.accountKey, item.path)
                }
                if (localOffline != null && drive.network.current() != NetworkState.Connected) {
                    withContext(Dispatchers.IO) {
                        val output = drive.context.contentResolver.openOutputStream(uri, "rwt")
                            ?: throw IOException("Cannot open the destination.")
                        output.use { dest ->
                            localOffline.inputStream().use { src -> src.copyTo(dest, 64 * 1024) }
                        }
                    }
                    dismissActionSheet()
                    notices.trySend("Saved ${item.name} from offline copy")
                    return@launch
                }
                if (drive.network.current() != NetworkState.Connected) {
                    throw DriveFailure("ERR_NO_VPN", "Connect Tailscale to reach TailDrive.")
                }
                val task = withContext(Dispatchers.IO) {
                    drive.transfers.add(connection, uri, item.path, item.mime, TransferKind.Download, item.sizeBytes)
                }
                drive.schedule(task)
                dismissActionSheet()
                notices.trySend("Download queued")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                showFailure(failure)
            }
        }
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

    private suspend fun reloadOfflineItems(accountKey: String, offlinePath: String) {
        val items = withContext(Dispatchers.IO) {
            drive.offline.listOfflineItems(accountKey, offlinePath)
        }
        mutable.update { current ->
            if (current.connection?.accountKey == accountKey && current.offlinePath == offlinePath) {
                current.copy(offlineItems = items)
            } else {
                current
            }
        }
    }

    private fun maybeAutoSyncOffline(connection: Connection, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAutoSyncAttemptMs < AUTO_SYNC_DEBOUNCE_MS) return
        if (drive.network.current() != NetworkState.Connected) return
        val index = drive.offline.load(connection.accountKey)
        if (!index.hasPinnedTargets) return
        lastAutoSyncAttemptMs = now
        syncOfflineNow(silent = true)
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
        const val AUTO_SYNC_DEBOUNCE_MS = 5_000L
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
