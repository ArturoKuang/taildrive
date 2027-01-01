package com.taildrive.android

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.animation.core.animateFloat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun SetupPane(
    state: BrowserState,
    network: NetworkState,
    batteryUnrestricted: Boolean,
    offlineSync: OfflineSyncState,
    hasPinnedOffline: Boolean,
    connect: (String, String) -> Unit,
    openTailscale: () -> Unit,
    openBatterySettings: () -> Unit,
    enableSharedStorage: () -> Unit,
    openMirrorRoot: () -> Unit,
    syncOfflineNow: () -> Unit,
    updates: @Composable () -> Unit,
) {
    var host by rememberSaveable(state.connection?.url) {
        mutableStateOf(state.connection?.url?.trimEnd('/') ?: DEFAULT_SERVER)
    }
    var token by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    Box(Modifier.fillMaxSize().navigationBarsPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 480.dp).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Connect to your drive", style = MaterialTheme.typography.titleLarge)
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp).heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusDot(network)
                    Text(
                        when (network) {
                            NetworkState.Connected -> "Tailscale VPN active"
                            NetworkState.Disconnected -> "Tailscale disconnected"
                            NetworkState.Offline -> "No network connection"
                        },
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelMedium,
                    )
                    if (network != NetworkState.Connected) {
                        TextButton(onClick = openTailscale) { Text("Open Tailscale") }
                    }
                }
            }
            OutlinedTextField(
                value = host, onValueChange = { host = it }, label = { Text("MagicDNS hostname or Tailnet IP") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
                textStyle = monospace, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                supportingText = { Text("Example  arturos-mac-mini.<tailnet>.ts.net") },
                enabled = !state.testing,
            )
            OutlinedTextField(
                value = token, onValueChange = { token = it }, label = { Text("Scoped Bearer token") },
                singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !state.testing,
                visualTransformation = if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    if (network == NetworkState.Connected && host.isNotBlank() && token.isNotBlank()) {
                        keyboard?.hide()
                        connect(host, token)
                    }
                }),
                trailingIcon = {
                    TextButton(onClick = { tokenVisible = !tokenVisible }) {
                        Text(if (tokenVisible) "Hide" else "Show")
                    }
                },
            )
            state.setupError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(
                enabled = network == NetworkState.Connected && !state.testing && host.isNotBlank() && token.isNotBlank(),
                onClick = { keyboard?.hide(); connect(host, token) },
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                if (state.testing) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text(if (state.testing) "Testing connection…" else "Test connection")
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Local offline folder", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (state.sharedStorageAccess) {
                        "Mirrored to ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH} for Files and Obsidian (two-way sync)."
                    } else {
                        "Grant ${LocalMirrorAccess.permissionName} to mirror offline folders to ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH} so Files and Obsidian can open them directly."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                offlineSync.lastMessage?.let { msg ->
                    Text(msg, style = monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                offlineSync.lastError?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.sharedStorageAccess) {
                        TextButton(onClick = openMirrorRoot) { Text("Open folder") }
                    } else {
                        Button(onClick = enableSharedStorage, shape = MaterialTheme.shapes.small) {
                            Text("Enable ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}")
                        }
                    }
                    if (hasPinnedOffline && network == NetworkState.Connected) {
                        TextButton(enabled = !offlineSync.syncing, onClick = syncOfflineNow) {
                            Text(if (offlineSync.syncing) "Syncing…" else "Sync now")
                        }
                    }
                }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Background sync", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (batteryUnrestricted) {
                        "Unrestricted battery usage is enabled. Uploads, downloads, offline sync, and camera backup continue reliably in the background."
                    } else {
                        "Allow unrestricted battery usage so Android does not pause background transfers or offline folder downloads when the screen is off."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!batteryUnrestricted) {
                    TextButton(onClick = openBatterySettings) {
                        Text("Allow unrestricted background use")
                    }
                }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            updates()
        }
    }
}

internal fun visibleDriveItems(state: BrowserState): List<DriveItem> {
    val sourceItems = if (state.filter == FilesFilter.Offline) {
        state.offlineItems
    } else {
        state.files
    }
    val order = when (state.sort) {
        FileSort.Name -> compareBy<DriveItem> { it.name.lowercase() }
        FileSort.Largest -> compareByDescending<DriveItem> { if (it.isFolder) it.folderBytes ?: 0L else it.sizeBytes }
            .thenBy { it.name.lowercase() }
        FileSort.Modified -> compareByDescending<DriveItem> { it.updatedAt }.thenBy { it.name.lowercase() }
    }
    return sourceItems.filter { it.name.contains(state.query.trim(), ignoreCase = true) }
        .sortedWith(compareByDescending<DriveItem> { it.isFolder }.then(order))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FilesPane(
    state: BrowserState,
    offlineIndex: OfflineIndex,
    offlineSync: OfflineSyncState,
    online: Boolean,
    showSearch: Boolean,
    query: (String) -> Unit,
    sort: (FileSort) -> Unit,
    filter: (FilesFilter) -> Unit,
    openFolder: (String) -> Unit,
    openFile: (DriveItem, List<DriveItem>) -> Unit,
    openActions: (DriveItem) -> Unit,
    openLocally: (DriveItem) -> Unit,
    openFolderLocally: (String) -> Unit,
    syncOffline: () -> Unit,
    dismissRestored: () -> Unit,
    enableSharedStorage: () -> Unit,
    obsidianTargetForFolder: (String) -> ObsidianVaultTarget?,
    openInObsidian: (ObsidianVaultTarget) -> Unit,
    enterSelection: (String?) -> Unit,
    toggleSelect: (String) -> Unit,
    downloadSelected: (List<DriveItem>) -> Unit,
    downloadSelectedToFolder: (List<DriveItem>) -> Unit,
    pinSelected: (List<DriveItem>) -> Unit,
    deleteSelected: (List<DriveItem>) -> Unit,
    uploadIncomingShared: () -> Unit,
    discardIncomingShared: () -> Unit,
    clearOffline: () -> Unit,
    refresh: () -> Unit,
    upload: () -> Unit,
    loadThumbnail: suspend (DriveItem, Int) -> Bitmap?,
) {
    val visible = remember(state.files, state.offlineItems, state.filter, state.query, state.sort) {
        visibleDriveItems(state)
    }
    val selectedItems = remember(visible, state.selectedPaths) {
        visible.filter { it.path in state.selectedPaths }
    }
    val activeOfflineFolder = when {
        state.filter == FilesFilter.Offline -> state.offlinePath
        state.path.isNotEmpty() && offlineIndex.isInsidePinnedFolder(state.path) -> state.path
        else -> null
    }
    val folderObsidianTarget = remember(activeOfflineFolder, state.sharedStorageAccess, state.obsidianInstalled, offlineIndex) {
        activeOfflineFolder?.takeIf { it.isNotEmpty() }?.let(obsidianTargetForFolder)
    }

    Column(Modifier.fillMaxSize()) {
        state.health?.let { QuotaHeader(it, state.gridView) }
        if (state.incomingShared.isNotEmpty()) {
            IncomingSharedBanner(
                count = state.incomingShared.size,
                destination = state.path.ifEmpty { "My Drive" },
                online = online && !state.batchBusy,
                onUpload = uploadIncomingShared,
                onCancel = discardIncomingShared,
            )
        }
        if (state.batchBusy) {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        }
        if (showSearch) {
            val focus = remember { FocusRequester() }
            OutlinedTextField(
                value = state.query, onValueChange = query, placeholder = { Text("Search files") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).focusRequester(focus),
                singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { defaultKeyboardAction(ImeAction.Search) }),
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        }

        // Share the gap above the path with its 48 dp ancestor buttons.
        val nested = (if (state.filter == FilesFilter.All) state.path else state.offlinePath).isNotEmpty()
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                .padding(top = if (state.gridView) 2.dp else 6.dp, bottom = if (nested || state.gridView) 2.dp else 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = state.filter == FilesFilter.All,
                    onClick = { filter(FilesFilter.All) },
                    label = { Text("All") },
                )
                FilterChip(
                    selected = state.filter == FilesFilter.Offline,
                    onClick = { filter(FilesFilter.Offline) },
                    label = {
                        val count = offlineIndex.entries.size.takeIf { it > 0 } ?: offlineIndex.pinnedFolders.size
                        Text(if (count > 0) "Offline ($count)" else "Offline")
                    },
                )
            }
            if (state.filter == FilesFilter.Offline && offlineIndex.hasPinnedTargets) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(formatSize(offlineIndex.totalBytes), style = monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = clearOffline, modifier = Modifier.heightIn(min = 48.dp)) { Text("Clear") }
                }
            } else if (!state.selectionMode && visible.isNotEmpty() && state.filter == FilesFilter.All) {
                TextButton(onClick = { enterSelection(null) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Select")
                }
            }
        }

        if (state.filter == FilesFilter.All) {
            Breadcrumbs("My Drive", state.path, state.sort, openFolder, sort)
        } else if (state.offlinePath.isNotEmpty()) {
            Breadcrumbs("Offline", state.offlinePath, state.sort, openFolder, sort)
        } else {
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
        }

        // Outside offline folders the banner appears only when offline sync needs attention.
        val offlineNeedsAttention = offlineIndex.hasPinnedTargets &&
            (!state.sharedStorageAccess || offlineSync.lastError != null)
        if (offlineNeedsAttention || (activeOfflineFolder != null &&
                (state.filter == FilesFilter.All || offlineIndex.hasPinnedTargets || !state.sharedStorageAccess))
        ) {
            LocalMirrorBanner(
                folderPath = activeOfflineFolder.orEmpty(),
                sharedStorageAccess = state.sharedStorageAccess,
                offlineSync = offlineSync,
                online = online,
                obsidianTarget = folderObsidianTarget,
                onEnableStorage = enableSharedStorage,
                onOpenFolder = { openFolderLocally(activeOfflineFolder.orEmpty()) },
                onOpenObsidian = { target -> openInObsidian(target) },
                onSyncNow = syncOffline,
            )
        }
        restoredMessage(offlineIndex.restoredFolders)?.let { RestoredBanner(it, dismissRestored) }

        state.folderError?.takeIf { state.filter == FilesFilter.All }?.let { failure ->
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(failure, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = refresh) { Text("Retry") }
            }
        }

        PullToRefreshBox(
            isRefreshing = (state.loading && state.files.isNotEmpty() && state.filter == FilesFilter.All) ||
                (offlineSync.syncing && state.filter == FilesFilter.Offline),
            onRefresh = refresh,
            modifier = Modifier.weight(1f),
        ) {
            val bottomPadding = if (state.selectionMode) 16.dp else 84.dp
            if (state.gridView && !(state.loading && state.files.isEmpty() && state.filter == FilesFilter.All)) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = bottomPadding),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (visible.isEmpty() && state.folderError == null) {
                        item(span = { GridItemSpan(3) }) {
                            EmptyFolderContent(state, online, upload)
                        }
                    } else {
                        items(visible, key = { it.id }) { item ->
                            FileGridTile(
                                item = item,
                                isPinned = offlineIndex.isPinned(item),
                                selectionMode = state.selectionMode,
                                isSelected = item.path in state.selectedPaths,
                                loadThumbnail = loadThumbnail,
                                onClick = {
                                    if (state.selectionMode) toggleSelect(item.path)
                                    else if (item.isFolder) openFolder(item.path)
                                    else openFile(item, visible)
                                },
                                onLongClick = { enterSelection(item.path) },
                                onMore = { openActions(item) },
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 12.dp, bottom = bottomPadding),
                ) {
                    if (state.loading && state.files.isEmpty() && state.filter == FilesFilter.All) {
                        items(6) { LoadingRow() }
                    } else if (visible.isEmpty() && state.folderError == null) {
                        item { EmptyFolderContent(state, online, upload) }
                    } else {
                        items(visible, key = { it.id }) { item ->
                            FileRow(
                                item = item,
                                isPinned = offlineIndex.isPinned(item),
                                isPinning = item.path in state.pinningPaths,
                                selectionMode = state.selectionMode,
                                isSelected = item.path in state.selectedPaths,
                                showPathSubtitle = state.filter == FilesFilter.Offline && state.offlinePath.isEmpty() && !item.isFolder,
                                loadThumbnail = loadThumbnail,
                                onOpen = {
                                    if (state.selectionMode) toggleSelect(item.path)
                                    else if (item.isFolder) openFolder(item.path)
                                    else openFile(item, visible)
                                },
                                onOpenLocally = { openLocally(item) },
                                onLongClick = { enterSelection(item.path) },
                                onMore = { openActions(item) },
                            )
                        }
                    }
                }
            }
        }

        if (state.selectionMode) {
            SelectionActionBar(
                selectedCount = selectedItems.size,
                enabled = online && selectedItems.isNotEmpty() && !state.batchBusy,
                onDownload = { downloadSelected(selectedItems) },
                onDownloadToFolder = { downloadSelectedToFolder(selectedItems) },
                onOffline = { pinSelected(selectedItems) },
                onDelete = { deleteSelected(selectedItems) },
            )
        }
    }
}

@Composable
private fun IncomingSharedBanner(
    count: Int,
    destination: String,
    online: Boolean,
    onUpload: () -> Unit,
    onCancel: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painterResource(R.drawable.ic_upload),
                    null,
                    Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Column(Modifier.weight(1f).padding(start = 10.dp, end = 4.dp)) {
                    Text(
                        if (count == 1) "1 shared file ready" else "$count shared files ready",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        "Upload to $destination",
                        style = monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                    )
                }
                TextButton(enabled = online, onClick = onUpload) { Text("Upload") }
                TextButton(onClick = onCancel) { Text("Cancel") }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun SelectionActionBar(
    selectedCount: Int,
    enabled: Boolean,
    onDownload: () -> Unit,
    onDownloadToFolder: () -> Unit,
    onOffline: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth()) {
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SelectionActionItem(
                        label = if (selectedCount > 0) "Download ($selectedCount)" else "Download",
                        enabled = enabled,
                        icon = { Icon(painterResource(R.drawable.ic_download), null, Modifier.size(20.dp)) },
                        onClick = onDownload,
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        SelectionActionItem(
                            label = "Folder…",
                            description = "Choose a folder for selected downloads",
                            enabled = enabled,
                            icon = { Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(20.dp)) },
                            onClick = onDownloadToFolder,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SelectionActionItem(
                        label = "Offline",
                        description = "Make selected items available offline",
                        enabled = enabled,
                        icon = { Icon(painterResource(R.drawable.ic_offline_pin), null, Modifier.size(20.dp)) },
                        onClick = onOffline,
                    )
                    SelectionActionItem(
                        label = "Delete",
                        description = "Delete selected items",
                        enabled = enabled,
                        danger = true,
                        icon = {
                            Icon(
                                Icons.Default.Delete,
                                null,
                                Modifier.size(20.dp),
                                tint = if (enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        onClick = onDelete,
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionActionItem(
    label: String,
    description: String = label,
    enabled: Boolean,
    danger: Boolean = false,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    val contentColor = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        danger -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.onSurface
    }
    Column(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides contentColor,
        ) {
            icon()
            Text(label, style = MaterialTheme.typography.labelSmall, color = contentColor, maxLines = 1)
        }
    }
}

@Composable
private fun LocalMirrorBanner(
    folderPath: String,
    sharedStorageAccess: Boolean,
    offlineSync: OfflineSyncState,
    online: Boolean,
    obsidianTarget: ObsidianVaultTarget?,
    onEnableStorage: () -> Unit,
    onOpenFolder: () -> Unit,
    onOpenObsidian: (ObsidianVaultTarget) -> Unit,
    onSyncNow: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_offline_pin),
                    null,
                    Modifier.size(16.dp),
                    tint = if (sharedStorageAccess) LocalDriveColors.current.online else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f)) {
                    val pathText = if (folderPath.isEmpty()) {
                        LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH
                    } else {
                        "${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}/$folderPath"
                    }
                    Text(
                        if (sharedStorageAccess) pathText else "Offline files are only inside TailDrive",
                        style = monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when {
                        offlineSync.syncing -> "Syncing offline changes…"
                        offlineSync.lastError != null -> offlineSync.lastError
                        !sharedStorageAccess ->
                            "Allow file access to sync them with ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH} for Files and Obsidian"
                        !online -> "Connect Tailscale to sync. Local copies still open."
                        offlineSync.lastMessage != null -> offlineSync.lastMessage
                        else -> "Available locally · two-way sync"
                    }
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (offlineSync.lastError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!sharedStorageAccess) {
                    TextButton(onClick = onEnableStorage) { Text("Allow") }
                } else {
                    if (obsidianTarget != null) {
                        TextButton(onClick = { onOpenObsidian(obsidianTarget) }) { Text("Obsidian") }
                    }
                    TextButton(onClick = onOpenFolder) { Text("Open") }
                    if (offlineSync.syncing) {
                        CircularProgressIndicator(Modifier.size(18.dp).padding(end = 4.dp), strokeWidth = 2.dp)
                    } else if (online) {
                        IconButton(onClick = onSyncNow, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Refresh, "Sync offline folders", Modifier.size(18.dp))
                        }
                    }
                }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun RestoredBanner(message: String, dismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = dismiss) { Text("OK") }
    }
    HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun EmptyFolderContent(state: BrowserState, online: Boolean, upload: () -> Unit) {
    EmptyPane(
        when {
            state.filter == FilesFilter.Offline && state.offlinePath.isNotEmpty() -> "This offline folder is empty"
            state.filter == FilesFilter.Offline -> "No offline files yet — tap ⋮ on any file or folder to make it available offline."
            !online && !state.hasFolderSnapshot -> "No cached files. Check Offline for saved files or reconnect to load this folder."
            state.query.isNotBlank() -> "No matching files"
            else -> "This folder is empty"
        },
    ) {
        if (state.filter == FilesFilter.All && state.query.isBlank() && online) {
            TextButton(onClick = upload) { Text("Upload files") }
        }
    }
}

@Composable
private fun QuotaHeader(health: Health, gridView: Boolean) {
    val quota = health.quota
    val status = LocalDriveColors.current
    val color = when {
        quota.status == "full" || quota.fraction >= .95f -> status.danger
        quota.status == "warn" || quota.fraction >= .80f -> status.warning
        else -> MaterialTheme.colorScheme.primary
    }
    val closeToLimit = quota.status != "ok" || quota.fraction >= .80f
    val capacity = if (quota.remainingBytes <= 0) "Storage limit reached" else "Storage nearly full"
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = if (gridView) 4.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    health.node, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text("${formatSize(quota.usedBytes)} / ${formatSize(quota.limitBytes)}", style = monospace)
            }
            LinearProgressIndicator(
                progress = { quota.fraction }, color = color,
                trackColor = MaterialTheme.colorScheme.outlineVariant,
                modifier = Modifier.fillMaxWidth().height(4.dp),
            )
            if (closeToLimit) {
                Text(
                    "$capacity · ${formatSize(quota.remainingBytes)} remaining",
                    style = MaterialTheme.typography.labelSmall, color = color,
                )
            }
        }
    }
    HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun Breadcrumbs(rootLabel: String, path: String, selected: FileSort, open: (String) -> Unit, sort: (FileSort) -> Unit) {
    val segments = if (path.isEmpty()) emptyList() else path.split('/')
    val scroll = rememberScrollState()
    var openSort by remember { mutableStateOf(false) }
    LaunchedEffect(path, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Row(
        Modifier.fillMaxWidth().padding(end = if (segments.isEmpty()) 8.dp else 4.dp)
            .height(if (segments.isEmpty()) 44.dp else 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).horizontalScroll(scroll).padding(start = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            (listOf(rootLabel) + segments).forEachIndexed { index, name ->
                val style = if (index == 0) MaterialTheme.typography.labelMedium else monospace
                if (index == segments.size) {
                    Text(name, style = style, maxLines = 1)
                } else {
                    val destination = segments.take(index).joinToString("/")
                    Row(
                        Modifier.clickable(
                            role = Role.Button,
                            onClickLabel = "Open ${destination.ifEmpty { rootLabel }}",
                        ) { open(destination) }.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        Text(name, style = style, maxLines = 1)
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(12.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        Box {
            TextButton(
                onClick = { openSort = true },
                contentPadding = if (segments.isEmpty()) ButtonDefaults.TextButtonContentPadding
                    else PaddingValues(horizontal = 6.dp),
            ) {
                Text(selected.label)
                Icon(Icons.Default.KeyboardArrowDown, "Sort files", Modifier.size(16.dp))
            }
            DropdownMenu(expanded = openSort, onDismissRequest = { openSort = false }) {
                FileSort.entries.forEach { order ->
                    DropdownMenuItem(text = { Text(order.label) }, onClick = {
                        sort(order)
                        openSort = false
                    })
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun ItemThumbnailBox(
    item: DriveItem,
    modifier: Modifier,
    thumbPx: Int,
    loadThumbnail: suspend (DriveItem, Int) -> Bitmap?,
) {
    val thumbnailable = remember(item.path, item.sha256, item.sizeBytes) { item.isThumbnailable() }
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = item.path, key2 = item.sha256, key3 = thumbPx) {
        value = if (thumbnailable) loadThumbnail(item, thumbPx) else null
    }
    val kind = remember(item) { item.mediaKind() }

    Box(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            if (kind == MediaKind.Video) {
                Box(
                    Modifier
                        .size(26.dp)
                        .background(Color(0xB30F172A), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.PlayArrow, null, Modifier.size(16.dp), tint = Color.White)
                }
            }
        } else {
            val iconRes = when {
                item.isFolder -> R.drawable.ic_folder
                kind == MediaKind.Audio -> R.drawable.ic_audio
                else -> R.drawable.ic_file
            }
            Icon(
                painterResource(iconRes),
                null,
                Modifier.size(22.dp),
                tint = if (item.isFolder) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// The entire item is the selection target, including the checkmark.
internal fun Modifier.fileSelection(selecting: Boolean, checked: Boolean): Modifier =
    if (!selecting) this else semantics {
        role = Role.Checkbox
        toggleableState = ToggleableState(checked)
    }

@Composable
private fun AvailabilityIcon(pinned: Boolean, selecting: Boolean, size: Dp) {
    val label = if (pinned) "Available offline" else "Online-only on Macs"
    // An icon description would override the merged checkbox's name and metadata.
    val modifier = Modifier.size(size)
    Icon(
        painterResource(if (pinned) R.drawable.ic_offline_pin else R.drawable.ic_cloud),
        contentDescription = if (selecting) null else label,
        modifier = if (selecting) modifier.semantics { text = AnnotatedString(label) } else modifier,
        tint = if (pinned) LocalDriveColors.current.online else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileRow(
    item: DriveItem,
    isPinned: Boolean,
    isPinning: Boolean,
    selectionMode: Boolean,
    isSelected: Boolean,
    showPathSubtitle: Boolean,
    loadThumbnail: suspend (DriveItem, Int) -> Bitmap?,
    onOpen: () -> Unit,
    onOpenLocally: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit,
) {
    val rowBackground = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f) else Color.Transparent
    Row(
        Modifier
            .fillMaxWidth()
            .height(62.dp)
            .background(rowBackground)
            .fileSelection(selectionMode, isSelected)
            .combinedClickable(onClick = onOpen, onLongClick = onLongClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selectionMode) {
            Checkbox(
                checked = isSelected,
                onCheckedChange = null,
                modifier = Modifier.padding(end = 4.dp).size(48.dp),
            )
        }
        ItemThumbnailBox(
            item = item,
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)),
            thumbPx = 128,
            loadThumbnail = loadThumbnail,
        )
        Column(Modifier.padding(start = 12.dp, end = 6.dp).weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    item.name,
                    maxLines = 1,
                    overflow = if (item.isFolder) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isPinning) {
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                } else if (isPinned || item.isOnlineOnlyOnMac) {
                    AvailabilityIcon(isPinned, selectionMode, 14.dp)
                }
            }
            val sub = if (showPathSubtitle) {
                "${item.path.substringBeforeLast('/', "My Drive")} · ${formatSize(item.sizeBytes)}"
            } else if (item.isFolder) {
                val fb = item.folderBytes
                val fc = item.folderFileCount
                when {
                    fc != null && fc > 0 && fb != null && fb > 0 ->
                        "$fc ${if (fc == 1L) "file" else "files"} · ${formatSize(fb)}"
                    fb != null && fb > 0 -> "${formatSize(fb)} · ${formatDate(item.updatedAt)}"
                    else -> formatDate(item.updatedAt)
                }
            } else {
                "${formatSize(item.sizeBytes)} · ${formatDate(item.updatedAt)}"
            }
            Text(
                sub,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!selectionMode) {
            if (isPinned && !isPinning) {
                IconButton(onClick = onOpenLocally, modifier = Modifier.size(48.dp)) {
                    Icon(
                        painterResource(R.drawable.ic_open_in_new),
                        "Open ${item.name} locally",
                        Modifier.size(18.dp),
                        tint = LocalDriveColors.current.online,
                    )
                }
            }
            IconButton(onClick = onMore, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Default.MoreVert, "Actions for ${item.name}", Modifier.size(18.dp))
            }
        }
    }
    HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileGridTile(
    item: DriveItem,
    isPinned: Boolean,
    selectionMode: Boolean,
    isSelected: Boolean,
    loadThumbnail: suspend (DriveItem, Int) -> Bitmap?,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMore: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (isSelected) 2.dp else Dp.Hairline,
            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth()
            .fileSelection(selectionMode, isSelected)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                ItemThumbnailBox(
                    item = item,
                    modifier = Modifier.fillMaxSize(),
                    thumbPx = 256,
                    loadThumbnail = loadThumbnail,
                )
                if (selectionMode) {
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(6.dp)
                            .size(22.dp)
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.primary else Color(0x880F172A),
                                CircleShape,
                            )
                            .border(
                                width = 1.5.dp,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else Color.White,
                                shape = CircleShape,
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isSelected) {
                            Icon(
                                painterResource(R.drawable.ic_check),
                                null,
                                Modifier.size(14.dp),
                                tint = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    }
                }
                if (isPinned) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(5.dp)
                            .size(20.dp)
                            .background(Color.White, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        AvailabilityIcon(pinned = true, selecting = selectionMode, size = 16.dp)
                    }
                }
            }
            Text(
                item.name,
                maxLines = 1,
                overflow = if (item.isFolder) TextOverflow.Ellipsis else TextOverflow.MiddleEllipsis,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = if (selectionMode) 4.dp else 0.dp),
            )
            if (!selectionMode) {
                // Keep the entire hit area inside the rounded tile, away from the next row.
                Box(
                    Modifier.align(Alignment.End).padding(end = 4.dp, bottom = 4.dp)
                        .size(48.dp).clickable(role = Role.Button, onClick = onMore),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.MoreVert, "Actions for ${item.name}", Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun LoadingRow() {
    val alpha by androidx.compose.animation.core.rememberInfiniteTransition(label = "Loading rows").animateFloat(
        initialValue = 0.45f, targetValue = 0.85f,
        animationSpec = androidx.compose.animation.core.infiniteRepeatable(
            androidx.compose.animation.core.tween(680), androidx.compose.animation.core.RepeatMode.Reverse,
        ),
        label = "Loading row opacity",
    )
    val neutral = MaterialTheme.colorScheme.outlineVariant.copy(alpha = alpha)
    Row(
        Modifier.fillMaxWidth().height(62.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(44.dp).background(neutral, RoundedCornerShape(8.dp)))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.width(148.dp).height(11.dp).background(neutral, RoundedCornerShape(3.dp)))
            Box(Modifier.width(86.dp).height(8.dp).background(neutral, RoundedCornerShape(3.dp)))
        }
    }
    HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun BackupPane(
    backup: BackupStatus,
    freeUp: FreeUpState,
    network: NetworkState,
    permitted: Boolean,
    batteryUnrestricted: Boolean,
    openBatterySettings: () -> Unit,
    toggle: (Boolean) -> Unit,
    run: () -> Unit,
    freeUpSpace: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).heightIn(min = 56.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_backup), null, Modifier.size(22.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(Modifier.weight(1f)) {
                        Text("Camera auto-upload", style = MaterialTheme.typography.titleSmall)
                        Text("DCIM/Camera → Camera Uploads", style = monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = backup.enabled, onCheckedChange = toggle,
                        modifier = Modifier.semantics { contentDescription = "Camera auto-upload" },
                    )
                }
                HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Uploads new photos and videos automatically in the background over unmetered Wi-Fi with Tailscale.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (backup.enabled) {
                        Text(
                            when {
                                !permitted -> "Photo and video access required"
                                network != NetworkState.Connected -> "Waiting for Tailscale"
                                else -> backup.message ?: "Scheduled"
                            },
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = run) { Text(if (permitted) "Back up now" else "Allow access") }
                            if (!batteryUnrestricted) {
                                TextButton(onClick = openBatterySettings) { Text("Allow background") }
                            }
                        }
                    }
                }
            }
        }
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Free up device storage", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Removes local DCIM/Camera photos and videos only after verifying a matching SHA-256 copy exists in Camera Uploads.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                freeUp.message?.let { Text(it, style = MaterialTheme.typography.labelMedium) }
                Button(
                    enabled = network == NetworkState.Connected && !freeUp.scanning && !freeUp.deleting,
                    onClick = freeUpSpace,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    if (freeUp.scanning || freeUp.deleting) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        when {
                            freeUp.scanning -> "Scanning backed-up photos…"
                            freeUp.deleting -> "Freeing space…"
                            !permitted -> "Allow access to free up photos"
                            else -> "Free up backed-up photos"
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun TransfersPane(
    entries: List<Transfer>,
    offlinePins: List<OfflinePinJob>,
    retry: (Transfer) -> Unit,
    retryAllFailed: () -> Unit,
    cancel: (Transfer) -> Unit,
    cancelAll: () -> Unit,
    dismiss: (Transfer) -> Unit,
    clearCompleted: () -> Unit,
    retryPin: (OfflinePinJob) -> Unit,
    cancelPin: (OfflinePinJob) -> Unit,
    dismissPin: (OfflinePinJob) -> Unit,
) {
    val ordered = remember(entries) { entries.orderedForDisplay() }
    val orderedPins = remember(offlinePins) { offlinePins.sortedBy { it.phase == OfflinePinPhase.Done } }
    val summary = remember(entries) { entries.summarize() }
    Column(Modifier.fillMaxSize()) {
        if (ordered.isNotEmpty()) {
            TransferSummaryHeader(
                summary = summary,
                onRetryAll = retryAllFailed,
                onCancelAll = cancelAll,
                onClearDone = clearCompleted,
            )
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp)) {
            if (ordered.isEmpty() && orderedPins.isEmpty()) item { EmptyPane("No transfers") {} }
            items(orderedPins, key = { "pin-${it.id}" }) { job ->
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painterResource(R.drawable.ic_offline_pin), null, Modifier.size(20.dp),
                            tint = when (job.phase) {
                                OfflinePinPhase.Done -> LocalDriveColors.current.online
                                OfflinePinPhase.Failed -> LocalDriveColors.current.danger
                                else -> MaterialTheme.colorScheme.primary
                            },
                        )
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(
                                job.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmall,
                            )
                            val label = when (job.phase) {
                                OfflinePinPhase.Queued -> "Waiting to resume…"
                                OfflinePinPhase.Scanning -> "Scanning folder…"
                                OfflinePinPhase.Downloading -> job.downloadLabel()
                                OfflinePinPhase.Failed -> "Failed"
                                OfflinePinPhase.Done -> if (job.isFolder) {
                                    "${job.totalFiles} ${if (job.totalFiles == 1) "file" else "files"} offline"
                                } else {
                                    "Available offline"
                                }
                            }
                            val color = when (job.phase) {
                                OfflinePinPhase.Failed -> LocalDriveColors.current.danger
                                OfflinePinPhase.Done -> LocalDriveColors.current.online
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Text("Offline sync · $label", style = monospace, color = color)
                        }
                        if (job.active) {
                            TransferAction("Cancel", job.name) { cancelPin(job) }
                        } else {
                            if (job.phase == OfflinePinPhase.Failed) {
                                TransferAction("Retry", job.name) { retryPin(job) }
                            }
                            TransferAction("Dismiss", job.name) { dismissPin(job) }
                        }
                    }
                    if (job.phase == OfflinePinPhase.Downloading || job.phase == OfflinePinPhase.Scanning) {
                        val bar = Modifier.fillMaxWidth().padding(start = 30.dp).height(3.dp)
                        val fraction = if (job.phase == OfflinePinPhase.Downloading) job.downloadFraction() else null
                        if (fraction != null) {
                            LinearProgressIndicator(progress = { fraction }, modifier = bar)
                        } else {
                            LinearProgressIndicator(modifier = bar)
                        }
                    }
                    job.errorMessage?.let {
                        Text(it, Modifier.padding(start = 30.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            }
            items(ordered, key = { it.id }) { entry ->
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val dirIcon = if (entry.kind == TransferKind.Upload) R.drawable.ic_upload else R.drawable.ic_download
                        val dirTint = when (entry.phase) {
                            TransferPhase.Failed -> LocalDriveColors.current.danger
                            TransferPhase.Done -> LocalDriveColors.current.online
                            TransferPhase.Queued -> MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.primary
                        }
                        Icon(
                            painterResource(dirIcon),
                            if (entry.kind == TransferKind.Upload) "Upload" else "Download",
                            Modifier.size(20.dp),
                            tint = dirTint,
                        )
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(
                                entry.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmall,
                            )
                            val location = when {
                                entry.kind == TransferKind.Upload -> entry.path.substringBeforeLast('/', "").ifEmpty { "My Drive" }
                                entry.downloadTarget == DownloadTargetKind.PublicDownloads -> {
                                    val sub = entry.relativeDestination?.substringBeforeLast('/', "")
                                    if (!sub.isNullOrEmpty() && sub != entry.relativeDestination) "Downloads/$PUBLIC_DOWNLOADS_ROOT/$sub"
                                    else "Downloads/$PUBLIC_DOWNLOADS_ROOT"
                                }
                                entry.downloadTarget == DownloadTargetKind.DocumentTree -> {
                                    val sub = entry.relativeDestination?.substringBeforeLast('/', "")
                                    if (!sub.isNullOrEmpty() && sub != entry.relativeDestination) "Folder/$sub" else "Chosen folder"
                                }
                                else -> null
                            }
                            if (location != null) {
                                Text(
                                    location,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            val verb = if (entry.kind == TransferKind.Upload) "Upload" else "Download"
                            val label = when (entry.phase) {
                                TransferPhase.Queued -> "Queued"
                                TransferPhase.Preparing -> if (entry.kind == TransferKind.Upload) "Hashing…" else "Preparing…"
                                TransferPhase.Transferring -> if (entry.size > 0) {
                                    "${formatSize(entry.bytes)} / ${formatSize(entry.size)}"
                                } else {
                                    formatSize(entry.bytes)
                                }
                                TransferPhase.Backoff -> "Retrying (${entry.attempt}/3)…"
                                TransferPhase.Failed -> if (entry.needsRehash) "Integrity mismatch" else "Failed"
                                TransferPhase.Done -> "Complete"
                            }
                            val color = when (entry.phase) {
                                TransferPhase.Failed -> LocalDriveColors.current.danger
                                TransferPhase.Backoff -> LocalDriveColors.current.warning
                                TransferPhase.Done -> LocalDriveColors.current.online
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            }
                            Text("$verb · $label", style = monospace, color = color)
                        }
                        if (entry.pending) {
                            TransferAction("Cancel", entry.displayName) { cancel(entry) }
                        }
                        if (entry.phase == TransferPhase.Done) {
                            TransferAction("Dismiss", entry.displayName) { dismiss(entry) }
                        }
                    }
                    when {
                        entry.phase == TransferPhase.Transferring && entry.size > 0 -> {
                            LinearProgressIndicator(
                                progress = { (entry.bytes.toDouble() / entry.size).toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().padding(start = 30.dp).height(3.dp),
                            )
                        }
                        entry.phase == TransferPhase.Preparing || (entry.phase == TransferPhase.Transferring && entry.size <= 0) -> {
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth().padding(start = 30.dp).height(3.dp),
                            )
                        }
                    }
                    entry.errorMessage?.let {
                        Text(it, Modifier.padding(start = 30.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (entry.phase == TransferPhase.Failed) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            val retryLabel = if (entry.needsRehash) "Re-hash & Retry" else "Retry"
                            TransferAction(retryLabel, entry.displayName) { retry(entry) }
                            TransferAction("Dismiss", entry.displayName) { dismiss(entry) }
                        }
                    }
                }
                HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

@Composable
private fun TransferAction(label: String, name: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = "$label $name" },
    ) { Text(label) }
}

@Composable
private fun TransferSummaryHeader(
    summary: TransferSummary,
    onRetryAll: () -> Unit,
    onCancelAll: () -> Unit,
    onClearDone: () -> Unit,
) {
    val parts = buildList {
        if (summary.activeUploads > 0) add("${summary.activeUploads} uploading")
        if (summary.activeDownloads > 0) add("${summary.activeDownloads} downloading")
        if (summary.queuedTotal > 0) add("${summary.queuedTotal} queued")
        if (summary.failed > 0) add("${summary.failed} failed")
        if (isEmpty() && summary.done > 0) add("${summary.done} completed")
    }
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                parts.joinToString(" · "),
                Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp),
                style = monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.End,
            ) {
                if (summary.failed > 0) {
                    TextButton(onClick = onRetryAll) { Text("Retry failed") }
                }
                if (summary.pendingTotal > 0) {
                    TextButton(onClick = onCancelAll) { Text("Cancel all") }
                } else if (summary.done > 0) {
                    TextButton(onClick = onClearDone) { Text("Clear done") }
                }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileActionSheet(
    item: DriveItem,
    isPinned: Boolean,
    inheritedFrom: String?,
    isPinning: Boolean,
    pinJob: OfflinePinJob? = null,
    online: Boolean,
    sharedStorageAccess: Boolean,
    syncingOffline: Boolean,
    obsidianTarget: ObsidianVaultTarget?,
    dismiss: () -> Unit,
    onToggleOffline: (DriveItem) -> Unit,
    onOpenLocally: (DriveItem) -> Unit,
    onOpenParentFolder: (DriveItem) -> Unit,
    onOpenInObsidian: (ObsidianVaultTarget) -> Unit,
    onSyncNow: (DriveItem) -> Unit,
    onDownload: (DriveItem) -> Unit,
    onDownloadDirect: (DriveItem) -> Unit,
    onDownloadToFolder: (DriveItem) -> Unit,
    onShare: (DriveItem) -> Unit,
    onToggleMacSync: (DriveItem, Boolean) -> Unit,
    onDetails: (DriveItem) -> Unit,
    onDelete: (DriveItem) -> Unit,
) {
    val toggleEnabled = !isPinning && inheritedFrom == null && (online || isPinned)
    ModalBottomSheet(
        onDismissRequest = dismiss,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 12.dp),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val meta = if (item.isFolder) {
                    val fb = item.folderBytes
                    if (fb != null && fb > 0) "Folder · ${formatSize(fb)}" else "Folder"
                } else {
                    "${formatSize(item.sizeBytes)} · ${formatDate(item.updatedAt)}"
                }
                Text(meta, style = monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)

            // Dropbox-style per-device Offline toggle right at the top.
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = toggleEnabled || isPinning) { onToggleOffline(item) }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Icon(
                    painterResource(R.drawable.ic_offline_pin),
                    null,
                    Modifier.size(22.dp),
                    tint = if (isPinned) LocalDriveColors.current.online else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Column(Modifier.weight(1f)) {
                    Text("Make available offline", style = MaterialTheme.typography.bodyLarge)
                    val subtitle = when {
                        isPinning && pinJob != null && pinJob.isFolder && pinJob.totalFiles > 0 ->
                            "Downloading in background (${pinJob.completedFiles}/${pinJob.totalFiles} files) · Tap to cancel"
                        isPinning -> "Downloading offline copy in background… Tap to cancel"
                        inheritedFrom != null -> "Available offline via $inheritedFrom"
                        isPinned && sharedStorageAccess -> "Two-way synced in ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}"
                        isPinned -> "Stored inside TailDrive only. Allow file access to see it in ${LocalMirrorAccess.SHARED_MIRROR_RELATIVE_PATH}"
                        else -> "Online-only on this phone"
                    }
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isPinning) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Switch(
                        checked = isPinned,
                        enabled = toggleEnabled,
                        onCheckedChange = { onToggleOffline(item) },
                    )
                }
            }

            if (isPinned) {
                SheetActionRow(
                    label = if (item.isFolder) "Open folder locally" else "Open locally…",
                    enabled = true,
                    icon = { Icon(painterResource(R.drawable.ic_open_in_new), null, Modifier.size(20.dp)) },
                    onClick = { dismiss(); onOpenLocally(item) },
                )
                if (obsidianTarget != null) {
                    SheetActionRow(
                        label = if (item.isFolder) "Open vault in Obsidian" else "Open note in Obsidian",
                        enabled = true,
                        icon = { Icon(painterResource(R.drawable.ic_open_in_new), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onOpenInObsidian(obsidianTarget) },
                    )
                }
                if (!item.isFolder) {
                    SheetActionRow(
                        label = "Open folder locally",
                        enabled = true,
                        icon = { Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onOpenParentFolder(item) },
                    )
                } else {
                    SheetActionRow(
                        label = if (syncingOffline) "Syncing offline folder…" else "Sync now",
                        enabled = online && !syncingOffline,
                        icon = { Icon(Icons.Default.Refresh, null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onSyncNow(item) },
                    )
                }
            } else if (!item.isFolder) {
                SheetActionRow(
                    label = "Open with…",
                    enabled = online,
                    icon = { Icon(painterResource(R.drawable.ic_open_in_new), null, Modifier.size(20.dp)) },
                    onClick = { dismiss(); onOpenLocally(item) },
                )
            }

            if (!item.isFolder) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    SheetActionRow(
                        label = "Save to Downloads",
                        enabled = online,
                        icon = { Icon(painterResource(R.drawable.ic_download), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onDownloadDirect(item) },
                    )
                    SheetActionRow(
                        label = "Save copy as…",
                        enabled = online || isPinned,
                        icon = { Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onDownload(item) },
                    )
                } else {
                    SheetActionRow(
                        label = "Save copy to device",
                        enabled = online || isPinned,
                        icon = { Icon(painterResource(R.drawable.ic_download), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onDownload(item) },
                    )
                }
                SheetActionRow(
                    label = "Copy share link",
                    enabled = online,
                    icon = { Icon(Icons.Default.Share, null, Modifier.size(20.dp)) },
                    onClick = { onShare(item) },
                )
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    SheetActionRow(
                        label = "Download folder",
                        enabled = online,
                        icon = { Icon(painterResource(R.drawable.ic_download), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onDownloadDirect(item) },
                    )
                    SheetActionRow(
                        label = "Save folder to…",
                        enabled = online,
                        icon = { Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onDownloadToFolder(item) },
                    )
                } else {
                    SheetActionRow(
                        label = "Download folder…",
                        enabled = online,
                        icon = { Icon(painterResource(R.drawable.ic_download), null, Modifier.size(20.dp)) },
                        onClick = { dismiss(); onDownloadToFolder(item) },
                    )
                }
            }

            SheetActionRow(
                label = if (item.isOnlineOnlyOnMac) "Mac sync: Make available offline" else "Mac sync: Make online-only",
                enabled = online,
                icon = { Icon(painterResource(R.drawable.ic_cloud), null, Modifier.size(20.dp)) },
                onClick = { dismiss(); onToggleMacSync(item, !item.isOnlineOnlyOnMac) },
            )
            SheetActionRow(
                label = "File details",
                enabled = true,
                icon = { Icon(Icons.Default.Info, null, Modifier.size(20.dp)) },
                onClick = { onDetails(item) },
            )
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            SheetActionRow(
                label = "Delete",
                enabled = online,
                danger = true,
                icon = {
                    Icon(
                        Icons.Default.Delete, null, Modifier.size(20.dp),
                        tint = if (online) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                onClick = { dismiss(); onDelete(item) },
            )
        }
    }
}

@Composable
private fun SheetActionRow(
    label: String,
    enabled: Boolean,
    danger: Boolean = false,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        icon()
        Text(
            label,
            style = MaterialTheme.typography.bodyLarge,
            color = when {
                !enabled -> MaterialTheme.colorScheme.onSurfaceVariant
                danger -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurface
            },
        )
    }
}

@Composable
internal fun FileDetailsDialog(
    item: DriveItem,
    isPinned: Boolean,
    localPath: String?,
    onOpenLocally: (() -> Unit)?,
    dismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Path", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(item.path, style = monospace)
                if (isPinned && localPath != null) {
                    Text("Local mirror", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer { Text(localPath, style = monospace) }
                }
                Text(
                    if (item.isFolder) "Folder · ${formatDate(item.updatedAt)}"
                    else "${formatSize(item.sizeBytes)} · ${item.mime ?: "File"} · ${formatDate(item.updatedAt)}",
                    style = monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "This phone: ${if (isPinned) "Available offline" else "Online-only"}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Synced Macs: ${if (item.isOnlineOnlyOnMac) "Online-only" else "Available offline"}",
                    style = MaterialTheme.typography.bodySmall,
                )
                item.sha256?.let { hash ->
                    Text("SHA-256", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer { Text(hash, style = monospace) }
                }
            }
        },
        confirmButton = {
            if (isPinned && onOpenLocally != null) {
                TextButton(onClick = { dismiss(); onOpenLocally() }) { Text("Open locally") }
            } else {
                TextButton(onClick = dismiss) { Text("Close") }
            }
        },
        dismissButton = if (isPinned && onOpenLocally != null) {
            { TextButton(onClick = dismiss) { Text("Close") } }
        } else null,
    )
}

@Composable
private fun EmptyPane(title: String, action: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Default.Info, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        action()
    }
}

private val dateFormat = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault())
internal fun formatDate(timestamp: String): String =
    runCatching { dateFormat.format(Instant.parse(timestamp)) }.getOrDefault(timestamp)
