package com.taildrive.android

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

@Composable
internal fun UpdateBanner(
    updateState: UpdateState,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val phase = updateState.phase
    val isError = phase is UpdatePhase.Error
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.surfaceVariant
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    Surface(color = containerColor) {
        Column(Modifier.fillMaxWidth()) {
            when (phase) {
                is UpdatePhase.Available -> {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_download),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = contentColor,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "Update available · ${phase.release.shortSha}",
                                style = MaterialTheme.typography.labelLarge,
                                color = contentColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val subtitle = updateState.unreachableNewer?.let(::olderReleaseNote) ?: buildString {
                                if (phase.release.sizeBytes > 0L) append(formatSize(phase.release.sizeBytes))
                                val noteLine = phase.release.notes.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
                                if (!noteLine.isNullOrBlank()) {
                                    if (isNotEmpty()) append(" · ")
                                    append(noteLine)
                                }
                            }
                            if (subtitle.isNotEmpty()) {
                                Text(
                                    subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = contentColor.copy(alpha = 0.85f),
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        TextButton(onClick = onInstall) { Text("Update") }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, "Dismiss update", Modifier.size(18.dp), tint = contentColor)
                        }
                    }
                }
                is UpdatePhase.Downloading -> {
                    Column(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            val progressLabel = phase.progress?.let { pct ->
                                "Downloading ${phase.release.shortSha} · ${(pct * 100).toInt()}%"
                            } ?: "Downloading ${phase.release.shortSha}…"
                            Text(
                                progressLabel,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.labelMedium,
                                color = contentColor,
                            )
                            TextButton(onClick = onCancel) { Text("Cancel") }
                        }
                        val fraction = phase.progress
                        if (fraction != null) {
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth().height(3.dp),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(3.dp))
                        }
                    }
                }
                is UpdatePhase.ReadyToInstall -> {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_download),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = contentColor,
                        )
                        Text(
                            "Update ${phase.release.shortSha} verified · ready to install",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = contentColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TextButton(onClick = onInstall) { Text("Install") }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, "Dismiss update", Modifier.size(18.dp), tint = contentColor)
                        }
                    }
                }
                is UpdatePhase.NeedsInstallPermission -> {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Allow TailDrive to install updates",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelMedium,
                            color = contentColor,
                        )
                        TextButton(onClick = onInstall) { Text("Open settings") }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, "Dismiss update", Modifier.size(18.dp), tint = contentColor)
                        }
                    }
                }
                is UpdatePhase.Error -> {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            phase.message,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (phase.release != null) {
                            TextButton(onClick = onInstall) { Text("Retry") }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, "Dismiss update error", Modifier.size(18.dp))
                        }
                    }
                }
                UpdatePhase.Idle, UpdatePhase.Checking, UpdatePhase.UpToDate -> Unit
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
internal fun UpdatesSettingsCard(
    updateState: UpdateState,
    serverUrl: String?,
    checkForUpdates: () -> Unit,
    toggleAutoCheck: (Boolean) -> Unit,
    downloadAndInstall: () -> Unit,
    cancelDownload: () -> Unit,
    openUrl: (String) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).heightIn(min = 52.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("App updates", style = MaterialTheme.typography.titleSmall)
                    updateState.currentBuild?.version?.takeIf { it.isNotBlank() }?.let { version ->
                        Text("Installed: $version", style = monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Automatically check for updates", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        updateSourceText(serverUrl),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = updateState.autoCheckEnabled,
                    onCheckedChange = toggleAutoCheck,
                    modifier = Modifier.semantics { contentDescription = "Automatically check for updates" },
                )
            }
            HorizontalDivider(thickness = Dp.Hairline, color = MaterialTheme.colorScheme.outlineVariant)
            Column(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (val phase = updateState.phase) {
                    UpdatePhase.Idle -> Unit
                    UpdatePhase.Checking -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Text("Checking for updates…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    UpdatePhase.UpToDate -> {
                        val suffix = updateState.currentBuild?.shortSha?.takeIf { it.isNotBlank() }
                            ?.let { " ($it)" }.orEmpty()
                        Text(
                            "You are on the latest release$suffix.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    is UpdatePhase.Available -> {
                        val sizePart = if (phase.release.sizeBytes > 0L) " · ${formatSize(phase.release.sizeBytes)}" else ""
                        Text(
                            "New release available: ${phase.release.version}$sizePart",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        updateState.unreachableNewer?.let { newer ->
                            Text(
                                olderReleaseNote(newer),
                                style = MaterialTheme.typography.bodySmall,
                                color = LocalDriveColors.current.warning,
                            )
                        }
                        if (phase.release.notes.isNotBlank()) {
                            Text(
                                phase.release.notes,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is UpdatePhase.Downloading -> {
                        val stats = if (phase.totalBytes > 0L) {
                            val pct = ((phase.progress ?: 0f) * 100).toInt()
                            "${formatSize(phase.downloadedBytes)} / ${formatSize(phase.totalBytes)} ($pct%)"
                        } else {
                            formatSize(phase.downloadedBytes)
                        }
                        Text("Downloading ${phase.release.version}…", style = MaterialTheme.typography.bodyMedium)
                        Text(stats, style = monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val fraction = phase.progress
                        if (fraction != null) {
                            LinearProgressIndicator(
                                progress = { fraction },
                                modifier = Modifier.fillMaxWidth().height(4.dp),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp))
                        }
                    }
                    is UpdatePhase.ReadyToInstall -> {
                        Text(
                            "Update ${phase.release.version} downloaded and SHA-256 verified.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        updateState.unreachableNewer?.let { newer ->
                            Text(
                                olderReleaseNote(newer),
                                style = MaterialTheme.typography.bodySmall,
                                color = LocalDriveColors.current.warning,
                            )
                        }
                        if (phase.release.notes.isNotBlank()) {
                            Text(
                                phase.release.notes,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is UpdatePhase.NeedsInstallPermission -> {
                        Text(
                            "Allow TailDrive to install unknown apps in Android Settings to install ${phase.release.version}.",
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalDriveColors.current.warning,
                        )
                    }
                    is UpdatePhase.Error -> {
                        Text(phase.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }

                val release = updateState.availableRelease
                val primaryLabel = when (updateState.phase) {
                    is UpdatePhase.Available -> "Download & install"
                    is UpdatePhase.ReadyToInstall -> "Install update"
                    is UpdatePhase.NeedsInstallPermission -> "Open install settings"
                    is UpdatePhase.Error -> if (release != null) "Retry download" else null
                    else -> null
                }
                if (primaryLabel != null) {
                    Button(
                        onClick = downloadAndInstall,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(primaryLabel)
                    }
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (updateState.phase is UpdatePhase.Downloading) {
                        TextButton(onClick = cancelDownload) { Text("Cancel download") }
                    } else {
                        TextButton(enabled = !updateState.isBusy, onClick = checkForUpdates) {
                            Text(if (updateState.phase is UpdatePhase.Checking) "Checking…" else "Check for updates")
                        }
                    }
                    val releaseUrl = release?.releaseUrl?.takeIf { it.isNotBlank() }
                    if (releaseUrl != null) {
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { openUrl(releaseUrl) }) { Text("Release notes") }
                    }
                }
            }
        }
    }
}

internal fun olderReleaseNote(newer: AppUpdateRelease): String =
    "The newer build ${newer.buildNumber} can't be reached right now. This is an older update."

/** Updates are only accepted over HTTPS, so a server reached over plain HTTP is never used for them. */
internal fun updateSourceText(serverUrl: String?): String =
    if (serverUrl?.startsWith("https://", ignoreCase = true) == true) {
        "Checks your TailDrive server first, then GitHub releases."
    } else {
        "Checks GitHub releases."
    }

/** Hands verified APKs to the system installer, asking for the install permission first if needed. */
@Composable
internal fun UpdateInstallEffect(updater: AppUpdateController) {
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        updater.onInstallPermissionResult(ApkInstaller.canRequestPackageInstalls(context))
    }

    fun openPermissionSettings(release: AppUpdateRelease) {
        try {
            permission.launch(ApkInstaller.installSettingsIntent(context))
        } catch (_: ActivityNotFoundException) {
            updater.markInstallError(release, "Allow TailDrive to install unknown apps in Android Settings.")
        }
    }

    LaunchedEffect(updater) {
        updater.installActions.collect { action ->
            val allowed = ApkInstaller.canRequestPackageInstalls(context)
            when (action) {
                is UpdateInstallAction.InstallApk -> if (allowed) {
                    ApkInstaller.launchInstall(context, action.apkFile)
                        ?.let { updater.markInstallError(action.release, it) }
                } else {
                    updater.markInstallPermissionRequired(action.release, action.apkFile)
                    openPermissionSettings(action.release)
                }
                is UpdateInstallAction.OpenInstallPermissionSettings ->
                    if (allowed) updater.onInstallPermissionResult(true) else openPermissionSettings(action.release)
            }
        }
    }
    LifecycleResumeEffect(updater) {
        // Covers leaving Settings without returning through the launcher.
        updater.onInstallPermissionResult(ApkInstaller.canRequestPackageInstalls(context))
        onPauseOrDispose {}
    }
}
