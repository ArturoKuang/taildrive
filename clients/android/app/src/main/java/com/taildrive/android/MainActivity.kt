package com.taildrive.android

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

class MainActivity : ComponentActivity() {
    private val sharedUrisChannel = Channel<List<Uri>>(Channel.BUFFERED)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            dispatchSharedIntent(intent)
        }
        setContent { TailDriveTheme { TailDriveApp(sharedBatches = sharedUrisChannel.receiveAsFlow()) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        dispatchSharedIntent(intent)
    }

    private fun dispatchSharedIntent(intent: Intent?) {
        val uris = extractSharedUris(intent)
        if (uris.isNotEmpty()) {
            sharedUrisChannel.trySend(uris)
        }
    }

    private fun extractSharedUris(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val collected = linkedSetOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(collected::add)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.forEach(collected::add)
            }
            else -> return emptyList()
        }
        intent.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                clip.getItemAt(index)?.uri?.let(collected::add)
            }
        }
        return collected.toList()
    }
}

@Composable
private fun TailDriveApp(
    sharedBatches: Flow<List<Uri>>,
    model: DriveViewModel = viewModel(),
) {
    val state by model.state.collectAsStateWithLifecycle()
    val network by model.network.collectAsStateWithLifecycle()
    val transfers by model.transfers.collectAsStateWithLifecycle()
    val offlinePins by model.offlinePins.collectAsStateWithLifecycle()
    val backups by model.backups.collectAsStateWithLifecycle()
    val offlineIndices by model.offlineIndices.collectAsStateWithLifecycle()
    val offlineSyncStates by model.offlineSyncStates.collectAsStateWithLifecycle()
    val updateState by model.updater.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val account = state.connection?.accountKey
    val accountTransfers = remember(transfers, account) { transfers.filter { it.account == account } }
    val accountOfflinePins = remember(offlinePins, account) { offlinePins.filter { it.account == account } }
    val pendingTransfersCount = remember(accountTransfers, accountOfflinePins) {
        accountTransfers.count { it.pending } + accountOfflinePins.count { it.active }
    }
    val backup = backups[account] ?: BackupStatus()
    val offlineIndex = offlineIndices[account] ?: OfflineIndex()
    val offlineSync = offlineSyncStates[account] ?: OfflineSyncState()
    val visibleItems = remember(state.files, state.offlineItems, state.filter, state.query, state.sort) {
        visibleDriveItems(state)
    }
    val online = network == NetworkState.Connected && state.folderError == null
    var batteryUnrestricted by remember { mutableStateOf(context.isIgnoringBatteryOptimizations()) }
    var promptedNotifications by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf(false) }
    var fabOpen by remember { mutableStateOf(false) }
    var folderDialog by rememberSaveable { mutableStateOf(false) }
    var folderName by rememberSaveable { mutableStateOf("") }
    var uploadParent by rememberSaveable { mutableStateOf("") }
    var downloadId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingTreeDownloadItems by remember { mutableStateOf<List<DriveItem>>(emptyList()) }
    var pendingTreeDownloadPaths by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var deleting by remember { mutableStateOf<DriveItem?>(null) }
    var deletingBatch by remember { mutableStateOf<List<DriveItem>?>(null) }
    var pendingCameraAction by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteCount by rememberSaveable { mutableStateOf(0) }
    var pendingDeleteBytes by rememberSaveable { mutableStateOf(0L) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun requestNotificationsOnce() {
        if (Build.VERSION.SDK_INT >= 33 && !promptedNotifications && !context.hasNotificationPermission()) {
            promptedNotifications = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val openFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            requestNotificationsOnce()
            model.queueUploads(uris, uploadParent)
        }
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isNotEmpty()) {
            requestNotificationsOnce()
            model.queueUploads(uris, uploadParent)
        }
    }
    val openUploadFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) {
            requestNotificationsOnce()
            model.queueFolderUpload(treeUri, uploadParent)
        }
    }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val selected = state.actionSheetItem?.takeIf { it.id == downloadId }
            ?: state.viewer?.items?.firstOrNull { it.id == downloadId }
            ?: state.files.firstOrNull { it.id == downloadId }
            ?: state.offlineItems.firstOrNull { it.id == downloadId }
        if (uri != null && selected != null) {
            requestNotificationsOnce()
            model.queueDownload(uri, selected)
        }
        downloadId = null
    }
    val legacyStoragePermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val granted = results.values.all { it }
        model.onLegacyStoragePermissionResult(granted)
        val canAskAgain = LocalMirrorAccess.legacyStoragePermissions().any {
            (context as? Activity)?.shouldShowRequestPermissionRationale(it) == true
        }
        if (!granted && !canAskAgain) LocalMirrorAccess.openAppSettings(context)
    }
    val chooseDownloadFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        val items = pendingTreeDownloadItems.ifEmpty {
            val lookup = (state.files + state.offlineItems).associateBy { it.path }
            pendingTreeDownloadPaths.mapNotNull(lookup::get)
        }
        pendingTreeDownloadItems = emptyList()
        pendingTreeDownloadPaths = emptyList()
        if (treeUri != null && items.isNotEmpty()) {
            requestNotificationsOnce()
            model.queueDownloadsToTree(treeUri, items)
        }
    }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pendingCameraAction
        pendingCameraAction = null
        if (action != null && context.hasCameraPermissions()) {
            when (action) {
                "backup" -> {
                    requestNotificationsOnce()
                    model.backup(true)
                }
                "freeUp" -> model.scanFreeUpSpace()
            }
        } else if (action != null) {
            model.notify("Allow access to all photos and videos to continue.")
        }
    }
    val deleteMedia = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val count = pendingDeleteCount
        val bytes = pendingDeleteBytes
        pendingDeleteCount = 0
        pendingDeleteBytes = 0L
        model.onFreeUpDeleteResult(result.resultCode == Activity.RESULT_OK, count, bytes)
    }

    fun openTailscale() {
        val intent = context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("tailscale://"))
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            model.notify("Install Tailscale to connect to the drive.")
        }
    }

    fun openUrl(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            model.notify("No browser found to open $url")
        }
    }

    fun openBatterySettings() {
        val batteryIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        val appDetailsIntent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        )
        try {
            context.startActivity(batteryIntent)
        } catch (_: ActivityNotFoundException) {
            runCatching { context.startActivity(appDetailsIntent) }
                .onFailure { model.notify("Open Android Settings → Apps → TailDrive → Battery to allow unrestricted background usage.") }
        }
    }

    fun toggleOffline(item: DriveItem) {
        if (!offlineIndex.isPinned(item) && item.path !in state.pinningPaths) {
            requestNotificationsOnce()
        }
        model.toggleOfflinePin(item)
    }

    fun upload() {
        uploadParent = state.path
        openFiles.launch(arrayOf("*/*"))
    }

    fun uploadPhotosAndVideos() {
        uploadParent = state.path
        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
    }

    fun uploadFolder() {
        uploadParent = state.path
        openUploadFolder.launch(null)
    }

    fun download(item: DriveItem) {
        downloadId = item.id
        saveFile.launch(item.name)
    }

    fun downloadToChosenFolder(items: List<DriveItem>) {
        if (items.isEmpty()) return
        pendingTreeDownloadItems = items
        pendingTreeDownloadPaths = ArrayList(items.map { it.path })
        chooseDownloadFolder.launch(null)
    }

    fun downloadBatch(items: List<DriveItem>) {
        if (items.isEmpty()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            requestNotificationsOnce()
            model.queueDownloadsToPublicDownloads(items)
        } else {
            downloadToChosenFolder(items)
        }
    }

    LaunchedEffect(sharedBatches, model) {
        sharedBatches.collect { uris -> model.receiveSharedUris(uris) }
    }
    LaunchedEffect(model) {
        model.messages.collect { notice ->
            val actionLabel = if (notice.showTransfersAction && model.state.value.tab != DriveTab.Transfers) {
                "Transfers"
            } else {
                null
            }
            val result = snackbar.showSnackbar(
                message = notice.message,
                actionLabel = actionLabel,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                model.tab(DriveTab.Transfers)
            }
        }
    }
    LaunchedEffect(model) {
        model.localOpenRequests.collect { request ->
            when (request) {
                is LocalOpenRequest.OpenFile -> {
                    val outcome = LocalMirrorAccess.openFileLocally(context, request.file, request.item, request.grantWrite)
                    if (outcome is LocalOpenOutcome.Failed) model.notify(outcome.message)
                }
                is LocalOpenRequest.OpenFolder -> {
                    val outcome = LocalMirrorAccess.openFolderLocally(context, request.dir)
                    if (outcome is LocalOpenOutcome.Failed) model.notify(outcome.message)
                }
                is LocalOpenRequest.OpenObsidian -> {
                    val outcome = LocalMirrorAccess.openInObsidian(context, request.target)
                    if (outcome is LocalOpenOutcome.Failed) model.notify(outcome.message)
                }
                LocalOpenRequest.RequestAllFilesAccess -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        if (!LocalMirrorAccess.openAllFilesAccessSettings(context)) {
                            model.notify("Open Android Settings → Apps → TailDrive → All files access.")
                        }
                    } else {
                        legacyStoragePermissions.launch(LocalMirrorAccess.legacyStoragePermissions())
                    }
                }
            }
        }
    }
    UpdateInstallEffect(model.updater)
    LifecycleResumeEffect(model) {
        batteryUnrestricted = context.isIgnoringBatteryOptimizations()
        model.onResume()
        onPauseOrDispose {}
    }
    BackHandler(state.showSetup && state.connection != null) { model.cancelSetup() }
    BackHandler(!state.showSetup && state.viewer == null && state.tab == DriveTab.Files && state.selectionMode) {
        model.clearSelection()
    }
    BackHandler(!state.showSetup && state.viewer == null && state.tab == DriveTab.Files && (search || state.filter == FilesFilter.Offline || state.path.isNotEmpty())) {
        when {
            search -> {
                model.query("")
                search = false
            }
            state.filter == FilesFilter.Offline && state.offlinePath.isNotEmpty() ->
                model.offlineFolder(state.offlinePath.substringBeforeLast('/', ""))
            state.filter == FilesFilter.Offline -> model.filter(FilesFilter.All)
            else -> model.folder(state.path.substringBeforeLast('/', ""))
        }
    }
    BackHandler(!state.showSetup && state.viewer == null && state.tab != DriveTab.Files) { model.tab(DriveTab.Files) }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal),
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                val selecting = !state.showSetup && !state.initializing && state.tab == DriveTab.Files && state.selectionMode
                val selectedCount = state.selectedPaths.count { path -> visibleItems.any { it.path == path } }
                val allVisibleSelected = visibleItems.isNotEmpty() && visibleItems.all { it.path in state.selectedPaths }
                Surface(color = if (selecting) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surface) {
                    Column(Modifier.statusBarsPadding()) {
                        if (selecting) {
                            Row(
                                Modifier.fillMaxWidth().height(56.dp).padding(start = 4.dp, end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconButton(onClick = model::clearSelection) {
                                    Icon(Icons.Default.Close, "Exit selection")
                                }
                                Text(
                                    if (selectedCount == 0) "Select items" else "$selectedCount selected",
                                    Modifier.weight(1f).padding(start = 4.dp),
                                    style = MaterialTheme.typography.titleLarge,
                                )
                                TextButton(
                                    enabled = visibleItems.isNotEmpty(),
                                    onClick = { model.toggleSelectAll(visibleItems) },
                                ) {
                                    Text(if (allVisibleSelected) "Clear all" else "Select all")
                                }
                            }
                        } else {
                            val title = if (state.showSetup || state.initializing) "TailDrive" else state.tab.title
                            Row(
                                Modifier.fillMaxWidth().height(56.dp).padding(start = 16.dp, end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (state.showSetup && state.connection != null) {
                                    IconButton(onClick = model::cancelSetup) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                                    }
                                }
                                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                                StatusDot(network)
                                if (!state.showSetup && !state.initializing) {
                                    if (state.tab == DriveTab.Files) {
                                        IconButton(onClick = model::toggleGridView) {
                                            if (state.gridView) {
                                                Icon(Icons.AutoMirrored.Filled.List, "Switch to list view")
                                            } else {
                                                Icon(painterResource(R.drawable.ic_grid), "Switch to grid view", Modifier.size(20.dp))
                                            }
                                        }
                                        IconButton(onClick = {
                                            search = !search
                                            if (!search) model.query("")
                                        }) {
                                            Icon(
                                                if (search) Icons.Default.Close else Icons.Default.Search,
                                                if (search) "Close search" else "Search",
                                            )
                                        }
                                    }
                                    IconButton(onClick = { model.editConnection() }) {
                                        BadgedBox(badge = {
                                            if (updateState.hasBadge) {
                                                Badge(Modifier.semantics { contentDescription = "Update available" })
                                            }
                                        }) { Icon(Icons.Default.Settings, "Connection settings") }
                                    }
                                } else Spacer(Modifier.width(8.dp))
                            }
                        }
                        HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            },
            bottomBar = {
                if (!state.showSetup && !state.initializing) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Column(Modifier.navigationBarsPadding()) {
                            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
                            NavigationBar(
                                modifier = Modifier.height(64.dp),
                                containerColor = MaterialTheme.colorScheme.surface,
                                tonalElevation = 0.dp,
                                windowInsets = WindowInsets(0, 0, 0, 0),
                            ) {
                                DriveTab.entries.forEach { tab ->
                                    NavigationBarItem(
                                        selected = state.tab == tab,
                                        onClick = { model.tab(tab) },
                                        icon = {
                                            val icon = when (tab) {
                                                DriveTab.Files -> R.drawable.ic_folder
                                                DriveTab.Backup -> R.drawable.ic_backup
                                                DriveTab.Transfers -> R.drawable.ic_transfers
                                            }
                                            if (tab == DriveTab.Transfers && pendingTransfersCount > 0) {
                                                BadgedBox(
                                                    badge = {
                                                        Badge {
                                                            Text(if (pendingTransfersCount > 99) "99+" else "$pendingTransfersCount")
                                                        }
                                                    },
                                                ) {
                                                    Icon(painterResource(icon), null, Modifier.size(22.dp))
                                                }
                                            } else {
                                                Icon(painterResource(icon), null, Modifier.size(22.dp))
                                            }
                                        },
                                        label = { Text(tab.title, style = MaterialTheme.typography.labelMedium) },
                                    )
                                }
                            }
                        }
                    }
                }
            },
            floatingActionButton = {
                if (online && !state.showSetup && !state.initializing && !state.selectionMode && state.tab == DriveTab.Files && state.filter == FilesFilter.All) {
                    Box {
                        FloatingActionButton(
                            onClick = { fabOpen = true },
                            modifier = Modifier.size(56.dp),
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ) { Icon(Icons.Default.Add, "Add to drive") }
                        DropdownMenu(expanded = fabOpen, onDismissRequest = { fabOpen = false }) {
                            DropdownMenuItem(text = { Text("Upload files") }, onClick = {
                                fabOpen = false
                                upload()
                            })
                            DropdownMenuItem(text = { Text("Upload photos & videos") }, onClick = {
                                fabOpen = false
                                uploadPhotosAndVideos()
                            })
                            DropdownMenuItem(text = { Text("Upload folder") }, onClick = {
                                fabOpen = false
                                uploadFolder()
                            })
                            DropdownMenuItem(text = { Text("New folder") }, onClick = {
                                fabOpen = false
                                folderName = ""
                                folderDialog = true
                            })
                        }
                    }
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when {
                    state.initializing -> CircularProgressIndicator(Modifier.size(28.dp).align(Alignment.Center))
                    state.showSetup -> SetupPane(
                        state = state,
                        network = network,
                        batteryUnrestricted = batteryUnrestricted,
                        offlineSync = offlineSync,
                        hasPinnedOffline = offlineIndex.hasPinnedTargets,
                        connect = model::connect,
                        openTailscale = ::openTailscale,
                        openBatterySettings = ::openBatterySettings,
                        enableSharedStorage = { model.requestSharedStorageAccess("") },
                        openMirrorRoot = { model.openFolderLocally("") },
                        syncOfflineNow = { model.syncOfflineNow(silent = false) },
                        updates = {
                            UpdatesSettingsCard(
                                updateState = updateState,
                                serverUrl = state.connection?.url,
                                checkForUpdates = model::checkForUpdates,
                                toggleAutoCheck = model::setAutoCheckUpdates,
                                downloadAndInstall = model::downloadAndInstallUpdate,
                                cancelDownload = model.updater::cancelDownload,
                                openUrl = ::openUrl,
                            )
                        },
                    )
                    else -> Column(Modifier.fillMaxSize()) {
                        if (network != NetworkState.Connected) {
                            NetworkBanner(network, model::refresh, ::openTailscale)
                        }
                        if (updateState.hasUndismissedBanner) {
                            UpdateBanner(
                                updateState = updateState,
                                onInstall = model::downloadAndInstallUpdate,
                                onCancel = model.updater::cancelDownload,
                                onDismiss = model.updater::dismissBanner,
                            )
                        }
                        when (state.tab) {
                            DriveTab.Files -> FilesPane(
                                state = state,
                                offlineIndex = offlineIndex,
                                offlineSync = offlineSync,
                                online = online,
                                showSearch = search,
                                query = model::query,
                                sort = model::sort,
                                filter = model::filter,
                                openFolder = model::folder,
                                openFile = model::openViewer,
                                openActions = model::openActionSheet,
                                openLocally = model::openLocally,
                                openFolderLocally = model::openFolderLocally,
                                syncOffline = { model.syncOfflineNow(silent = false) },
                                dismissRestored = model::dismissRestored,
                                enableSharedStorage = {
                                    val target = if (state.filter == FilesFilter.Offline) state.offlinePath else state.path
                                    model.requestSharedStorageAccess(target)
                                },
                                obsidianTargetForFolder = model::obsidianTargetForFolder,
                                openInObsidian = model::openInObsidian,
                                enterSelection = model::enterSelection,
                                toggleSelect = model::toggleSelection,
                                downloadSelected = { items ->
                                    requestNotificationsOnce()
                                    downloadBatch(items)
                                },
                                downloadSelectedToFolder = ::downloadToChosenFolder,
                                pinSelected = { items ->
                                    requestNotificationsOnce()
                                    model.pinSelectedOffline(items)
                                },
                                deleteSelected = { items -> deletingBatch = items },
                                uploadIncomingShared = {
                                    requestNotificationsOnce()
                                    model.uploadIncomingShared()
                                },
                                discardIncomingShared = model::discardIncomingShared,
                                clearOffline = model::clearOfflineFiles,
                                refresh = model::refresh,
                                upload = ::upload,
                                loadThumbnail = model::loadThumbnailBitmap,
                            )
                            DriveTab.Backup -> BackupPane(
                                backup = backup,
                                freeUp = state.freeUp,
                                network = network,
                                permitted = context.hasCameraPermissions(),
                                batteryUnrestricted = batteryUnrestricted,
                                openBatterySettings = ::openBatterySettings,
                                toggle = { enabled ->
                                    if (enabled && !context.hasCameraPermissions()) {
                                        pendingCameraAction = "backup"
                                        permissions.launch(cameraPermissionRequest())
                                    } else {
                                        if (enabled) requestNotificationsOnce()
                                        model.backup(enabled)
                                    }
                                },
                                run = {
                                    if (context.hasCameraPermissions()) {
                                        requestNotificationsOnce()
                                        model.backup(true)
                                    } else {
                                        pendingCameraAction = "backup"
                                        permissions.launch(cameraPermissionRequest())
                                    }
                                },
                                freeUpSpace = {
                                    if (context.hasCameraPermissions()) model.scanFreeUpSpace()
                                    else {
                                        pendingCameraAction = "freeUp"
                                        permissions.launch(cameraPermissionRequest())
                                    }
                                },
                            )
                            DriveTab.Transfers -> TransfersPane(
                                entries = accountTransfers,
                                offlinePins = accountOfflinePins,
                                retry = model::retry,
                                retryAllFailed = model::retryAllFailed,
                                cancel = model::cancel,
                                cancelAll = model::cancelAllPending,
                                dismiss = model::dismiss,
                                clearCompleted = model::clearCompletedTransfers,
                                retryPin = model::retryOfflinePin,
                                cancelPin = model::cancelOfflinePin,
                                dismissPin = model::dismissOfflinePin,
                            )
                        }
                    }
                }
            }
        }

        // Full-screen Dropbox-style swipeable media & document viewer.
        if (!state.showSetup) {
            state.viewer?.let { launch ->
                MediaViewerScreen(
                    items = launch.items,
                    initialPath = launch.initialPath,
                    offlineIndex = offlineIndex,
                    pinningPaths = state.pinningPaths,
                    online = online,
                    onClose = model::closeViewer,
                    onLoadThumbnail = model::loadThumbnailBitmap,
                    onResolveStreamUri = model::resolveStreamUri,
                    onResolveLocalFile = model::resolveLocalFile,
                    onToggleOffline = ::toggleOffline,
                    onOpenWith = model::openWithExternalApp,
                    onOpenParentFolder = model::openParentFolderLocally,
                    obsidianTargetFor = model::obsidianTargetFor,
                    onOpenInObsidian = model::openInObsidian,
                    onDownload = ::download,
                    onShare = model::share,
                    onShowDetails = model::showDetails,
                    onDelete = { item -> deleting = item },
                )
            }
        }
    }

    if (!state.showSetup) {
        state.actionSheetItem?.let { item ->
            val activePinJob = accountOfflinePins.firstOrNull { it.path == item.path && it.active }
            val isPinned = offlineIndex.isPinned(item)
            val inheritedFrom = if (!offlineIndex.isExplicitlyPinned(item)) offlineIndex.pinnedAncestorOf(item.path) else null
            val obsidianTarget = remember(item.path, isPinned, state.sharedStorageAccess, state.obsidianInstalled) {
                if (isPinned) model.obsidianTargetFor(item) else null
            }
            FileActionSheet(
                item = item,
                isPinned = isPinned,
                inheritedFrom = inheritedFrom,
                isPinning = item.path in state.pinningPaths,
                pinJob = activePinJob,
                online = online,
                sharedStorageAccess = state.sharedStorageAccess,
                syncingOffline = offlineSync.syncing,
                obsidianTarget = obsidianTarget,
                dismiss = model::dismissActionSheet,
                onToggleOffline = ::toggleOffline,
                onOpenLocally = model::openLocally,
                onOpenParentFolder = model::openParentFolderLocally,
                onOpenInObsidian = model::openInObsidian,
                onSyncNow = { target -> model.syncOfflineNow(onlyFolder = target.path, silent = false) },
                onDownload = ::download,
                onDownloadDirect = { target -> downloadBatch(listOf(target)) },
                onDownloadToFolder = { target -> downloadToChosenFolder(listOf(target)) },
                onShare = model::share,
                onToggleMacSync = model::setMacSyncMode,
                onDetails = model::showDetails,
                onDelete = { target -> deleting = target },
            )
        }
        state.detailItem?.let { item ->
            val isPinned = offlineIndex.isPinned(item)
            FileDetailsDialog(
                item = item,
                isPinned = isPinned,
                localPath = if (isPinned) model.localDisplayPath(item.path) else null,
                onOpenLocally = if (isPinned) ({ model.openLocally(item) }) else null,
                dismiss = model::dismissDetails,
            )
        }
        state.storageAccessPrompt?.let { prompt ->
            AlertDialog(
                onDismissRequest = model::dismissStorageAccessPrompt,
                title = { Text("Enable local folder access") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (prompt.whilePinning) {
                            Text("Your offline files are being saved inside TailDrive, where other apps cannot open or edit them.")
                        }
                        Text(
                            "Allow TailDrive ${LocalMirrorAccess.permissionName} to mirror offline folders to ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH} so you can open them in Files and use them directly as vaults in Obsidian.",
                        )
                        Text(prompt.label, style = monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                confirmButton = {
                    TextButton(onClick = model::confirmStorageAccessPrompt) {
                        Text(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "Open Settings" else "Allow access")
                    }
                },
                dismissButton = {
                    TextButton(onClick = model::dismissStorageAccessPrompt) { Text("Not now") }
                },
            )
        }
        if (folderDialog) {
            AlertDialog(
                onDismissRequest = { folderDialog = false },
                title = { Text("New folder") },
                text = {
                    OutlinedTextField(
                        value = folderName, onValueChange = { folderName = it },
                        label = { Text("Folder name") }, singleLine = true,
                    )
                },
                confirmButton = {
                    TextButton(enabled = online && folderName.isNotBlank(), onClick = {
                        model.addFolder(state.path, folderName.trim()) { folderDialog = false }
                    }) { Text("Create") }
                },
                dismissButton = { TextButton(onClick = { folderDialog = false }) { Text("Cancel") } },
            )
        }
        deleting?.let { item ->
            AlertDialog(
                onDismissRequest = { deleting = null },
                title = { Text("Delete ${item.name}?") },
                text = {
                    Text(
                        if (item.isFolder) "This permanently deletes the folder and its contents."
                        else "This permanently deletes the file.",
                    )
                },
                confirmButton = {
                    TextButton(enabled = online, onClick = { deleting = null; model.delete(item) }) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
            )
        }
        deletingBatch?.let { items ->
            val hasFolders = items.any { it.isFolder }
            AlertDialog(
                onDismissRequest = { deletingBatch = null },
                title = { Text("Delete ${items.size} ${if (items.size == 1) "item" else "items"}?") },
                text = {
                    Text(
                        if (hasFolders) "This permanently deletes the selected files and folders along with all folder contents."
                        else "This permanently deletes the selected files.",
                    )
                },
                confirmButton = {
                    TextButton(enabled = online, onClick = { deletingBatch = null; model.deleteSelected(items) }) {
                        Text("Delete", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = { TextButton(onClick = { deletingBatch = null }) { Text("Cancel") } },
            )
        }
        state.share?.let { link ->
            AlertDialog(
                onDismissRequest = model::dismissShare,
                title = { Text("Share link") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(link.url, style = monospace)
                        Text("Expires ${formatDate(link.expiresAt)}")
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        context.getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("TailDrive share link", link.url))
                        model.dismissShare()
                        model.notify("Link copied")
                    }) { Text("Copy link") }
                },
                dismissButton = { TextButton(onClick = model::dismissShare) { Text("Close") } },
            )
        }
        state.freeUp.pending?.let { plan ->
            val batch = plan.items.take(FREE_UP_DELETE_BATCH_SIZE)
            val batchBytes = batch.sumOf { it.sizeBytes }
            val fileLabel = if (plan.items.size == 1) "file" else "files"
            AlertDialog(
                onDismissRequest = model::dismissFreeUp,
                title = { Text("Free up ${formatSize(plan.totalBytes)}?") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "${plan.items.size} $fileLabel in DCIM/Camera " +
                                "${if (plan.items.size == 1) "is" else "are"} verified in Camera Uploads by SHA-256. " +
                                "Removing local copies keeps them safely in TailDrive.",
                        )
                        if (plan.items.size > batch.size) {
                            Text(
                                "This will remove the first ${batch.size} files (${formatSize(batchBytes)}) now, " +
                                    "then prompt for the remaining ${plan.items.size - batch.size}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (plan.skippedUnreadable > 0) {
                            Text(
                                "${plan.skippedUnreadable} unreadable local files were skipped and will not be touched.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = !state.freeUp.deleting, onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            try {
                                pendingDeleteCount = batch.size
                                pendingDeleteBytes = batchBytes
                                model.beginFreeUpDelete()
                                val intentSender = MediaStore.createDeleteRequest(
                                    context.contentResolver,
                                    batch.map { it.uri },
                                ).intentSender
                                deleteMedia.launch(IntentSenderRequest.Builder(intentSender).build())
                            } catch (failure: Exception) {
                                pendingDeleteCount = 0
                                pendingDeleteBytes = 0L
                                model.dismissFreeUp()
                                model.notify(failure.message ?: "Could not open Android delete confirmation.")
                            }
                        } else {
                            model.completeLegacyFreeUp()
                        }
                    }) {
                        Text("Free up space", color = MaterialTheme.colorScheme.error)
                    }
                },
                dismissButton = {
                    TextButton(enabled = !state.freeUp.deleting, onClick = model::dismissFreeUp) { Text("Cancel") }
                },
            )
        }
        state.quotaAlert?.let { message ->
            AlertDialog(
                onDismissRequest = model::dismissQuota,
                title = { Text("Storage limit reached") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.health?.quota?.let { Text("${formatSize(it.usedBytes)} / ${formatSize(it.limitBytes)}") }
                        Text(message)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        model.dismissQuota()
                        model.tab(DriveTab.Files)
                        model.sort(FileSort.Largest)
                    }) { Text("Sort by largest") }
                },
                dismissButton = { TextButton(onClick = model::dismissQuota) { Text("Close") } },
            )
        }
    }
}

@Composable
internal fun StatusDot(network: NetworkState) {
    val (color, label) = when (network) {
        NetworkState.Connected -> LocalDriveColors.current.online to "Tailscale connected"
        NetworkState.Disconnected -> MaterialTheme.colorScheme.outline to "Tailscale disconnected"
        NetworkState.Offline -> LocalDriveColors.current.warning to "Offline"
    }
    Box(Modifier.size(8.dp).background(color, CircleShape).semantics { contentDescription = label })
}

@Composable
private fun NetworkBanner(network: NetworkState, retry: () -> Unit, tailscale: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp).heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (network == NetworkState.Offline) "Offline · pinned files available" else "Tailscale disconnected",
                    Modifier.weight(1f),
                    color = LocalDriveColors.current.warning,
                    style = MaterialTheme.typography.labelMedium,
                )
                if (network == NetworkState.Disconnected) TextButton(onClick = tailscale) { Text("Open Tailscale") }
                IconButton(onClick = retry) { Icon(Icons.Default.Refresh, "Retry connection") }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}
