package com.taildrive.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.taildrive.ffi.FfiException
import com.taildrive.ffi.TransferObserver
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal const val ANDROID_UPDATE_ARTIFACT_KEY = "android-apk-arm64"
internal const val ANDROID_REQUIRED_ABI = "arm64-v8a"
internal val UPDATE_CHECK_INTERVAL_MS = TimeUnit.HOURS.toMillis(4)
internal val FAILED_CHECK_BACKOFF_MS = TimeUnit.MINUTES.toMillis(15)
internal val STALE_APK_MAX_AGE_MS = TimeUnit.HOURS.toMillis(24)

internal data class AppBuildInfo(
    val version: String,
    val channel: String,
    val buildNumber: Long,
    val commitSha: String,
    val shortSha: String,
    val builtAt: String,
) {
    val isDev: Boolean get() = channel == "dev" || buildNumber <= 0L
}

@Serializable
internal data class AppUpdateRelease(
    val version: String,
    val channel: String,
    val buildNumber: Long,
    val commitSha: String,
    val shortSha: String,
    val publishedAt: String,
    val releaseUrl: String,
    val notes: String,
    val artifactKey: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
)

internal sealed interface UpdateCheckOutcome {
    data class UpToDate(val current: AppBuildInfo) : UpdateCheckOutcome
    data class Available(val current: AppBuildInfo, val release: AppUpdateRelease) : UpdateCheckOutcome
}

internal sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data object Checking : UpdatePhase
    data object UpToDate : UpdatePhase
    data class Available(val release: AppUpdateRelease) : UpdatePhase
    data class Downloading(
        val release: AppUpdateRelease,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdatePhase {
        val progress: Float?
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            } else {
                null
            }
    }
    data class ReadyToInstall(val release: AppUpdateRelease, val apkFile: File) : UpdatePhase
    data class NeedsInstallPermission(val release: AppUpdateRelease, val apkFile: File) : UpdatePhase

    /** [release] can be retried. [rejected] can never be installed on this device, so it is only explained. */
    data class Error(
        val message: String,
        val release: AppUpdateRelease? = null,
        val rejected: AppUpdateRelease? = null,
    ) : UpdatePhase
}

internal data class UpdateState(
    val currentBuild: AppBuildInfo? = null,
    val autoCheckEnabled: Boolean = true,
    val phase: UpdatePhase = UpdatePhase.Idle,
    val dismissedBuildNumber: Long? = null,
    val newestSeen: AppUpdateRelease? = null,
) {
    /** Set while [availableRelease] is older than a release that can't be reached right now. */
    val unreachableNewer: AppUpdateRelease?
        get() = newestSeen?.takeIf { it.buildNumber > (availableRelease?.buildNumber ?: Long.MAX_VALUE) }

    val isBusy: Boolean
        get() = phase is UpdatePhase.Checking || phase is UpdatePhase.Downloading

    val availableRelease: AppUpdateRelease?
        get() = when (val current = phase) {
            is UpdatePhase.Available -> current.release
            is UpdatePhase.Downloading -> current.release
            is UpdatePhase.ReadyToInstall -> current.release
            is UpdatePhase.NeedsInstallPermission -> current.release
            is UpdatePhase.Error -> current.release
            UpdatePhase.Idle, UpdatePhase.Checking, UpdatePhase.UpToDate -> null
        }

    val hasUndismissedBanner: Boolean
        get() = when (val current = phase) {
            is UpdatePhase.Available -> dismissedBuildNumber != current.release.buildNumber
            is UpdatePhase.Downloading -> true
            is UpdatePhase.ReadyToInstall -> dismissedBuildNumber != current.release.buildNumber
            is UpdatePhase.NeedsInstallPermission -> dismissedBuildNumber != current.release.buildNumber
            is UpdatePhase.Error -> (current.rejected ?: current.release).let {
                it != null && dismissedBuildNumber != it.buildNumber
            }
            UpdatePhase.Idle, UpdatePhase.Checking, UpdatePhase.UpToDate -> false
        }

    val hasBadge: Boolean
        get() = availableRelease != null && !hasUndismissedBanner
}

internal sealed interface UpdateInstallAction {
    data class InstallApk(val release: AppUpdateRelease, val apkFile: File) : UpdateInstallAction
    data class OpenInstallPermissionSettings(val release: AppUpdateRelease, val apkFile: File) : UpdateInstallAction
}

/** A downloaded update, kept so it survives Android stopping the app before it is installed. */
@Serializable
internal data class PendingInstall(val release: AppUpdateRelease, val awaitingPermission: Boolean)

/**
 * A verified file that turned out to be another app. It would fail again, so it is not offered again.
 * Holding the package name means nothing less certain can be saved here.
 */
@Serializable
internal data class RejectedApk(val sha256: String, val packageName: String)

internal sealed interface ApkProblem {
    val message: String

    data class WrongPackage(val packageName: String) : ApkProblem {
        override val message get() = "Downloaded APK package ($packageName) does not match TailDrive."
    }

    /** Android also fails to read a good APK at times, so this can always be retried. */
    data object Unreadable : ApkProblem {
        override val message get() = "Android could not read the downloaded update. Try again."
    }
}

internal fun apkProblem(archivePackage: String?, ownPackage: String): ApkProblem? = when (archivePackage) {
    null -> ApkProblem.Unreadable
    ownPackage -> null
    else -> ApkProblem.WrongPackage(archivePackage)
}

internal interface UpdatePreferences {
    var autoCheckEnabled: Boolean
    var lastCheckedAtMs: Long
    var dismissedBuildNumber: Long?
    var pendingInstall: PendingInstall?

    /** After a restart this is looked up again rather than shown from memory. */
    var newestSeen: AppUpdateRelease?
    var rejectedApk: RejectedApk?
}

internal class SharedPrefsUpdateStore(context: Context) : UpdatePreferences {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)

    override var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()
        }

    override var lastCheckedAtMs: Long
        get() = prefs.getLong(KEY_LAST_CHECKED_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_CHECKED_AT, value).apply()
        }

    override var dismissedBuildNumber: Long?
        get() = if (prefs.contains(KEY_DISMISSED_BUILD)) prefs.getLong(KEY_DISMISSED_BUILD, 0L) else null
        set(value) {
            val editor = prefs.edit()
            if (value == null) editor.remove(KEY_DISMISSED_BUILD) else editor.putLong(KEY_DISMISSED_BUILD, value)
            editor.apply()
        }

    override var pendingInstall: PendingInstall?
        get() = prefs.getString(KEY_PENDING_INSTALL, null)?.let { json ->
            runCatching { driveJson.decodeFromString<PendingInstall>(json) }.getOrNull()
        }
        set(value) {
            prefs.edit().putString(KEY_PENDING_INSTALL, value?.let { driveJson.encodeToString(it) }).apply()
        }

    override var newestSeen: AppUpdateRelease?
        get() = prefs.getString(KEY_NEWEST_SEEN, null)?.let { json ->
            runCatching { driveJson.decodeFromString<AppUpdateRelease>(json) }.getOrNull()
        }
        set(value) {
            prefs.edit().putString(KEY_NEWEST_SEEN, value?.let { driveJson.encodeToString(it) }).apply()
        }

    override var rejectedApk: RejectedApk?
        get() = prefs.getString(KEY_REJECTED_APK, null)?.let { json ->
            runCatching { driveJson.decodeFromString<RejectedApk>(json) }.getOrNull()
        }
        set(value) {
            prefs.edit().putString(KEY_REJECTED_APK, value?.let { driveJson.encodeToString(it) }).apply()
        }

    private companion object {
        const val KEY_REJECTED_APK = "rejected_apk"
        const val KEY_NEWEST_SEEN = "newest_seen"
        const val KEY_AUTO_CHECK = "auto_check_enabled"
        const val KEY_LAST_CHECKED_AT = "last_checked_at_ms"
        const val KEY_PENDING_INSTALL = "pending_install"
        const val KEY_DISMISSED_BUILD = "dismissed_build_number"
    }
}

internal interface UpdateBackend {
    suspend fun currentBuildInfo(): AppBuildInfo
    suspend fun checkForUpdate(
        artifactKey: String,
        serverBaseUrl: String?,
        bearerToken: String?,
        allowDevUpgrade: Boolean,
    ): UpdateCheckOutcome

    suspend fun downloadArtifact(
        release: AppUpdateRelease,
        destPath: String,
        authOrigin: String?,
        bearerToken: String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Boolean,
    )
}

internal fun interface NativeUpdateCheck {
    fun check(
        artifactKey: String,
        serverBaseUrl: String?,
        bearerToken: String?,
        fallbackManifestUrl: String?,
        allowDevUpgrade: Boolean,
    ): com.taildrive.ffi.UpdateCheck
}

// The native check refuses this URL at once, which turns its GitHub fallback off so the
// server and GitHub can each have their own time limit.
internal const val NO_FALLBACK_MANIFEST = "about:blank"

internal class FfiUpdateBackend(
    private val runner: UpdateCheckRunner = UpdateCheckRunner(),
    private val nativeCheck: NativeUpdateCheck = NativeUpdateCheck { artifactKey, server, token, fallback, allowDev ->
        com.taildrive.ffi.checkForUpdateServerFirst(
            artifactKey = artifactKey,
            serverBaseUrl = server,
            bearerToken = token,
            fallbackManifestUrl = fallback,
            publicKeyB64 = null,
            allowDevUpgrade = allowDev,
        )
    },
    private val ensureLoaded: () -> Unit,
) : UpdateBackend {
    override suspend fun currentBuildInfo(): AppBuildInfo {
        ensureLoaded()
        return com.taildrive.ffi.currentBuildInfo().toModel()
    }

    override suspend fun checkForUpdate(
        artifactKey: String,
        serverBaseUrl: String?,
        bearerToken: String?,
        allowDevUpgrade: Boolean,
    ): UpdateCheckOutcome {
        val server = serverBaseUrl?.let { url ->
            {
                ensureLoaded()
                nativeCheck.check(
                    artifactKey, url, bearerToken?.ifBlank { null }, NO_FALLBACK_MANIFEST, allowDevUpgrade,
                )
            }
        }
        val check = runner.check(server) {
            ensureLoaded()
            nativeCheck.check(artifactKey, null, null, null, allowDevUpgrade)
        }
        return when (check) {
            is com.taildrive.ffi.UpdateCheck.UpToDate -> UpdateCheckOutcome.UpToDate(check.current.toModel())
            is com.taildrive.ffi.UpdateCheck.Available -> UpdateCheckOutcome.Available(
                current = check.current.toModel(),
                release = check.release.toModel(),
            )
        }
    }

    override suspend fun downloadArtifact(
        release: AppUpdateRelease,
        destPath: String,
        authOrigin: String?,
        bearerToken: String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Boolean,
    ) {
        ensureLoaded()
        val ctx = coroutineContext
        val observer = object : TransferObserver {
            override fun progress(bytes: ULong, total: ULong): Boolean {
                if (!ctx.isActive) return false
                return onProgress(bytes.toLong(), total.toLong())
            }
        }
        com.taildrive.ffi.downloadUpdateArtifactWithAuth(
            release = release.toFfi(),
            destPath = destPath,
            authOrigin = authOrigin,
            bearerToken = bearerToken?.ifBlank { null },
            observer = observer,
        )
    }
}

internal fun shouldRunScheduledAutoCheck(
    autoCheckEnabled: Boolean,
    currentBuild: AppBuildInfo?,
    lastCheckedAtMs: Long,
    nowMs: Long,
    intervalMs: Long = UPDATE_CHECK_INTERVAL_MS,
): Boolean {
    if (!autoCheckEnabled) return false
    if (currentBuild != null && currentBuild.isDev) return false
    return lastCheckedAtMs <= 0L || (nowMs - lastCheckedAtMs) >= intervalMs
}

internal fun shouldCheckForServerBuild(
    autoCheckEnabled: Boolean,
    currentBuild: AppBuildInfo?,
    remoteBuildNumber: Long?,
    lastObservedServerBuild: Long,
): Boolean {
    if (!autoCheckEnabled) return false
    if (currentBuild == null || currentBuild.isDev) return false
    if (remoteBuildNumber == null || remoteBuildNumber <= 0L) return false
    return remoteBuildNumber > currentBuild.buildNumber && remoteBuildNumber > lastObservedServerBuild
}

internal fun updatesCacheDir(cacheRoot: File): File = File(cacheRoot, "updates")

internal fun stagedApkFile(cacheRoot: File, release: AppUpdateRelease): File {
    val safeSha = release.shortSha.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
        .ifEmpty { release.buildNumber.toString() }
    return File(updatesCacheDir(cacheRoot), "TailDrive-android-arm64-$safeSha.apk")
}

internal fun isVerifiedStagedApk(file: File, release: AppUpdateRelease): Boolean {
    if (!file.isFile) return false
    if (release.sizeBytes > 0L && file.length() != release.sizeBytes) return false
    if (release.sha256.isBlank()) return false
    return runCatching {
        file.inputStream().use { input ->
            sha256(input).hex.equals(release.sha256, ignoreCase = true)
        }
    }.getOrDefault(false)
}

internal fun cleanupStaleUpdateApks(
    cacheRoot: File,
    currentShortSha: String? = null,
    nowMs: Long = System.currentTimeMillis(),
    maxAgeMs: Long = STALE_APK_MAX_AGE_MS,
) {
    val dir = updatesCacheDir(cacheRoot)
    val files = dir.listFiles() ?: return
    for (entry in files) {
        val isInstalledApk = !currentShortSha.isNullOrBlank() &&
            entry.name.contains(currentShortSha, ignoreCase = true)
        val isExpired = (nowMs - entry.lastModified()) > maxAgeMs
        val isTempFile = !entry.name.endsWith(".apk", ignoreCase = true)
        if (isInstalledApk || isExpired || isTempFile) {
            entry.deleteRecursively()
        }
    }
}

internal fun formatUpdateError(failure: Throwable): String = when (failure) {
    is FfiException.Integrity -> "The update failed its integrity check and was not installed."
    is FfiException.Configuration -> failure.message?.takeIf { it.isNotBlank() }
        ?: "Update configuration error."
    is FfiException.Io -> failure.message?.takeIf { it.isNotBlank() }
        ?: "Could not write update file."
    is FfiException.Transport -> "Lost connection to the update server. Check your network and try again."
    is FfiException.Http -> failure.message?.takeIf { it.isNotBlank() }
        ?: "Update server returned HTTP ${failure.status}."
    is FfiException.Cancelled -> "Update download cancelled."
    else -> failure.message?.takeIf { it.isNotBlank() } ?: "Could not complete update."
}

internal object ApkInstaller {
    fun isDeviceAbiSupported(supportedAbis: Array<String> = Build.SUPPORTED_ABIS): Boolean =
        supportedAbis.any { it.equals(ANDROID_REQUIRED_ABI, ignoreCase = true) }

    fun canRequestPackageInstalls(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun installSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun validateApkPackage(context: Context, apkFile: File): ApkProblem? {
        val archiveInfo = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
        } catch (_: Exception) {
            null
        }
        return apkProblem(archiveInfo?.packageName, context.packageName)
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun launchInstall(context: Context, apkFile: File): String? = try {
        context.startActivity(buildInstallIntent(context, apkFile))
        null
    } catch (_: ActivityNotFoundException) {
        "No Android package installer is available on this device."
    } catch (failure: Exception) {
        failure.message ?: "Could not open Android package installer."
    }

    fun fallbackBuildInfo(context: Context): AppBuildInfo {
        val pkg = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val versionName = pkg?.versionName?.takeIf { it.isNotBlank() } ?: "0.1.0"
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkg?.longVersionCode ?: 0L
        } else {
            @Suppress("DEPRECATION")
            pkg?.versionCode?.toLong() ?: 0L
        }
        return AppBuildInfo(
            version = versionName,
            channel = if (versionName.contains("-dev")) "dev" else "main",
            buildNumber = versionCode,
            commitSha = "",
            shortSha = "",
            builtAt = "",
        )
    }
}

private sealed interface StagedApk {
    data object Missing : StagedApk
    data class Rejected(val message: String) : StagedApk
    data class Unreadable(val file: File) : StagedApk
    data class Ready(val file: File) : StagedApk

    /** The checksum matched. The installer still needs [Ready], which is checked again on every tap. */
    val verifiedFile: File?
        get() = when (this) {
            is Ready -> file
            is Unreadable -> file
            else -> null
        }
}

internal class AppUpdateController(
    private val scope: CoroutineScope,
    private val backend: UpdateBackend,
    private val prefs: UpdatePreferences,
    private val cacheRoot: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val isAbiSupported: () -> Boolean = { ApkInstaller.isDeviceAbiSupported() },
    private val validateApk: (File) -> ApkProblem? = { null },
    private val canInstallPackages: () -> Boolean = { false },
    private val fallbackBuildInfo: () -> AppBuildInfo? = { null },
) {
    private val mutable = MutableStateFlow(
        UpdateState(
            currentBuild = fallbackBuildInfo(),
            autoCheckEnabled = prefs.autoCheckEnabled,
            dismissedBuildNumber = prefs.dismissedBuildNumber,
        ),
    )
    val state: StateFlow<UpdateState> = mutable.asStateFlow()

    private val actions = Channel<UpdateInstallAction>(Channel.BUFFERED)
    val installActions = actions.receiveAsFlow()

    private var checkJob: Job? = null
    private var downloadJob: Job? = null
    private var announcedServerBuild: Long? = null
    private var lastObservedServerBuild: Long = 0L
    private var permissionPromptOpen = false
    private var initialized = false
    private var failedAutoChecks = 0
    private var missedBuildChecks = 0
    private var lastAutoCheckFailureAtMs = 0L

    /** Runs the automatic checks: at start, when the network changes and when the server has a newer build. */
    suspend fun observe(
        connection: () -> Connection?,
        currentNetwork: () -> NetworkState,
        networkChanges: Flow<NetworkState>,
        serverBuilds: Flow<Long?>,
    ) = coroutineScope {
        initialize(connection, currentNetwork)
        launch {
            serverBuilds.distinctUntilChanged().collect { onServerLatestBuild(it, connection(), currentNetwork()) }
        }
        networkChanges.collect { maybeAutoCheck(connection(), it) }
    }

    /** The only way to change the phase, so what is saved can never disagree with what is shown. */
    private fun transition(change: (UpdateState) -> UpdateState) {
        val next = mutable.updateAndGet { change(it).withNewestSeen() }
        prefs.newestSeen = next.newestSeen
        savePhase(next.phase)
    }

    private fun UpdateState.withNewestSeen() = copy(
        newestSeen = when (phase) {
            UpdatePhase.UpToDate -> null
            // A file that can't be installed must not count as a newer release to wait for.
            else -> listOfNotNull(newestSeen, availableRelease)
                .filter { it.sha256 != (phase as? UpdatePhase.Error)?.rejected?.sha256 }
                .maxByOrNull { it.buildNumber }
        },
    )

    private fun savePhase(phase: UpdatePhase) {
        when (phase) {
            is UpdatePhase.ReadyToInstall -> prefs.pendingInstall = PendingInstall(phase.release, awaitingPermission = false)
            is UpdatePhase.NeedsInstallPermission -> prefs.pendingInstall = PendingInstall(phase.release, permissionPromptOpen)
            // An older download is outdated from here on. Only its successor may be offered.
            is UpdatePhase.Available, UpdatePhase.Idle, UpdatePhase.UpToDate -> prefs.pendingInstall = null
            // Passing states: whatever was saved before is still right.
            is UpdatePhase.Error -> if (phase.rejected != null && phase.release == null) prefs.pendingInstall = null
            UpdatePhase.Checking, is UpdatePhase.Downloading -> Unit
        }
    }

    fun initialize(connectionProvider: () -> Connection?, networkProvider: () -> NetworkState) {
        scope.launch {
            val build = withContext(ioDispatcher) {
                runCatching { backend.currentBuildInfo() }.getOrNull() ?: fallbackBuildInfo()
            }
            if (build != null) {
                mutable.update { it.copy(currentBuild = build) }
            }
            withContext(ioDispatcher) {
                cleanupStaleUpdateApks(cacheRoot, currentShortSha = build?.shortSha, nowMs = clockMs())
            }
            if (build != null) {
                val newest = prefs.newestSeen?.takeIf { it.buildNumber > build.buildNumber }
                mutable.update { it.copy(newestSeen = it.newestSeen ?: newest) }
                restorePendingInstall(build)
                val restored = mutable.value
                val isShown = restored.phase != UpdatePhase.Idle && restored.unreachableNewer == null
                if (restored.newestSeen != null && !isShown) prefs.lastCheckedAtMs = 0L
            }
            // The build info set until now is a guess that can mistake a local build for a release.
            initialized = true
            maybeAutoCheck(connectionProvider(), networkProvider())
        }
    }

    private suspend fun restorePendingInstall(build: AppBuildInfo) {
        val pending = withContext(ioDispatcher) { prefs.pendingInstall } ?: return
        val release = pending.release
        val isNewer = if (build.isDev) release.commitSha != build.commitSha else release.buildNumber > build.buildNumber
        val staged = if (isNewer) checkStagedApk(release) else StagedApk.Missing
        if (mutable.value.phase != UpdatePhase.Idle) return
        val file = staged.verifiedFile
        when {
            // Nothing is offered from memory. If the file is gone, the check that follows finds the release again.
            file == null -> prefs.pendingInstall = null
            !pending.awaitingPermission ->
                transition { it.copy(phase = UpdatePhase.ReadyToInstall(release, file)) }
            // The app was stopped while the user was granting the permission: carry on.
            canInstallPackages() -> installStaged(release, staged)
            else -> transition { it.copy(phase = UpdatePhase.NeedsInstallPermission(release, file)) }
        }
    }

    fun setAutoCheckEnabled(enabled: Boolean, connection: Connection?, network: NetworkState) {
        prefs.autoCheckEnabled = enabled
        mutable.update { it.copy(autoCheckEnabled = enabled) }
        if (enabled) {
            maybeAutoCheck(connection, network)
        }
    }

    fun onServerLatestBuild(remoteBuildNumber: Long?, connection: Connection?, network: NetworkState) {
        if (remoteBuildNumber == null) return
        if (remoteBuildNumber != announcedServerBuild) missedBuildChecks = 0
        announcedServerBuild = remoteBuildNumber
        if (initialized && isServerBuildDue(mutable.value)) {
            checkForUpdates(manual = false, connection = connection, network = network)
        }
    }

    // Stays due until a check finds the build. GitHub can lag behind the server's announcement,
    // so every check that misses it makes the next one wait longer.
    private fun isServerBuildDue(current: UpdateState) = (
        missedBuildChecks == 0 || clockMs() - prefs.lastCheckedAtMs !in 0L until retryWaitMs(missedBuildChecks)
        ) && shouldCheckForServerBuild(
        current.autoCheckEnabled,
        current.currentBuild,
        announcedServerBuild,
        maxOf(lastObservedServerBuild, current.availableRelease?.buildNumber ?: 0L),
    )

    fun maybeAutoCheck(connection: Connection?, network: NetworkState) {
        if (!initialized || network == NetworkState.Offline || isBackingOff()) return
        val current = mutable.value
        if (current.isBusy) return
        // A downloaded APK stays installable, but a release that still has to be downloaded can move.
        val downloaded = current.phase is UpdatePhase.ReadyToInstall ||
            current.phase is UpdatePhase.NeedsInstallPermission
        // A newer release that was out of reach is worth another look sooner, downloaded or not.
        val newerIsOut = current.unreachableNewer != null ||
            (current.availableRelease == null && current.newestSeen != null)
        val interval = if (newerIsOut) retryWaitMs(missedBuildChecks) else UPDATE_CHECK_INTERVAL_MS
        val scheduled = (!downloaded || newerIsOut) && shouldRunScheduledAutoCheck(
            current.autoCheckEnabled, current.currentBuild, prefs.lastCheckedAtMs, clockMs(), interval,
        )
        if (!scheduled && !isServerBuildDue(current)) return
        checkForUpdates(manual = false, connection = connection, network = network)
    }

    private fun isBackingOff(): Boolean {
        if (failedAutoChecks == 0) return false
        return clockMs() - lastAutoCheckFailureAtMs in 0L until retryWaitMs(failedAutoChecks)
    }

    private fun retryWaitMs(attempts: Int): Long =
        (FAILED_CHECK_BACKOFF_MS shl (attempts - 1).coerceIn(0, 4)).coerceAtMost(UPDATE_CHECK_INTERVAL_MS)

    fun checkForUpdates(manual: Boolean, connection: Connection?, network: NetworkState) {
        val current = mutable.value
        // The phase stays unchanged while a cached APK is verified, so look at the job as well.
        if (current.isBusy || downloadJob?.isActive == true || (!manual && permissionPromptOpen)) return
        if (checkJob?.isActive == true) {
            // A tap replaces a silent check so it always gets visible feedback.
            if (!manual) return
            checkJob?.cancel()
        }
        if (network == NetworkState.Offline) {
            if (manual) {
                transition {
                    it.copy(phase = UpdatePhase.Error("No network connection.", it.availableRelease))
                }
            }
            return
        }
        // Checking replaces the phase, so hold on to a release a failed check must not lose.
        val knownRelease = current.availableRelease
        checkJob = scope.launch {
            if (manual) {
                transition { it.copy(phase = UpdatePhase.Checking) }
            }
            // A download may start while a silent check runs; never overwrite it.
            val startPhase = mutable.value.phase
            try {
                // Only query the TailDrive server origin when Tailscale VPN is active so
                // non-Tailnet networks fall back to GitHub immediately without waiting on timeouts.
                val serverConnection = connection?.takeIf { network == NetworkState.Connected }
                val outcome = withContext(ioDispatcher) {
                    backend.checkForUpdate(
                        artifactKey = ANDROID_UPDATE_ARTIFACT_KEY,
                        serverBaseUrl = serverConnection?.url,
                        bearerToken = serverConnection?.token,
                        allowDevUpgrade = manual,
                    )
                }
                prefs.lastCheckedAtMs = clockMs()
                failedAutoChecks = 0
                val foundBuild = when (outcome) {
                    is UpdateCheckOutcome.UpToDate -> outcome.current.buildNumber
                    is UpdateCheckOutcome.Available -> outcome.release.buildNumber
                }
                lastObservedServerBuild = maxOf(lastObservedServerBuild, foundBuild)
                val expectedBuild = maxOf(announcedServerBuild ?: 0L, mutable.value.newestSeen?.buildNumber ?: 0L)
                missedBuildChecks = when {
                    foundBuild >= expectedBuild -> 0
                    // Tapping repeatedly must not stretch the wait for automatic checks.
                    manual -> missedBuildChecks.coerceAtLeast(1)
                    else -> missedBuildChecks + 1
                }
                when (outcome) {
                    is UpdateCheckOutcome.UpToDate -> {
                        // GitHub is published after the server, so it may not know a newer release yet.
                        val installed = outcome.current.buildNumber
                        val newer = knownRelease?.takeIf { it.buildNumber > installed }
                        val apkFile = newer?.let { checkStagedApk(it).verifiedFile }
                        transition {
                            if (it.phase != startPhase) return@transition it
                            val seen = it.newestSeen?.takeIf { release -> release.buildNumber > installed }
                            it.copy(
                                currentBuild = outcome.current,
                                newestSeen = seen,
                                phase = when {
                                    newer != null && apkFile != null -> downloadedPhase(startPhase, newer, apkFile)
                                    manual && seen != null -> UpdatePhase.Error(
                                        "Build ${seen.buildNumber} can't be reached right now. Try again later.",
                                        newer,
                                    )
                                    newer != null -> UpdatePhase.Available(newer)
                                    manual -> UpdatePhase.UpToDate
                                    else -> UpdatePhase.Idle
                                },
                            )
                        }
                    }
                    is UpdateCheckOutcome.Available -> {
                        val found = checkStagedApk(outcome.release)
                        if (found is StagedApk.Rejected) {
                            val usable = knownRelease?.takeIf { it.sha256 != outcome.release.sha256 }
                            transition { state ->
                                val it = state.copy(
                                    newestSeen = state.newestSeen?.takeIf { it.sha256 != outcome.release.sha256 },
                                )
                                when {
                                    it.phase != startPhase -> it
                                    manual -> it.copy(
                                        phase = UpdatePhase.Error(found.message, usable, outcome.release),
                                        dismissedBuildNumber = null,
                                    )
                                    knownRelease != null && usable == null -> it.copy(phase = UpdatePhase.Idle)
                                    else -> it
                                }
                            }
                            return@launch
                        }
                        val staged = found.verifiedFile
                        // With the server away GitHub may only have an older release. Keep a newer download.
                        val newerDownload = knownRelease?.takeIf { it.buildNumber > outcome.release.buildNumber }
                            ?.let { checkStagedApk(it).verifiedFile }
                        val release = if (newerDownload != null) knownRelease else outcome.release
                        val apkFile = newerDownload ?: staged
                        transition { existing ->
                            if (existing.phase != startPhase) return@transition existing
                            val nextPhase = if (apkFile == null) {
                                UpdatePhase.Available(release)
                            } else {
                                downloadedPhase(startPhase, release, apkFile)
                            }
                            existing.copy(
                                currentBuild = outcome.current,
                                phase = nextPhase,
                                dismissedBuildNumber = if (manual) null else existing.dismissedBuildNumber,
                            )
                        }
                        if (manual) {
                            prefs.dismissedBuildNumber = null
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (manual) {
                    transition {
                        if (it.phase != startPhase) return@transition it
                        it.copy(phase = UpdatePhase.Error(formatUpdateError(failure), knownRelease))
                    }
                } else {
                    failedAutoChecks++
                    lastAutoCheckFailureAtMs = clockMs()
                }
            }
        }
    }

    // Granting the permission must still open the installer.
    private fun downloadedPhase(before: UpdatePhase, release: AppUpdateRelease, apkFile: File) =
        if (before is UpdatePhase.NeedsInstallPermission && before.apkFile == apkFile) {
            UpdatePhase.NeedsInstallPermission(release, apkFile)
        } else {
            UpdatePhase.ReadyToInstall(release, apkFile)
        }

    fun downloadAndInstall(connection: Connection?, network: NetworkState) {
        val current = mutable.value
        if (current.isBusy || downloadJob?.isActive == true) return
        val release = current.availableRelease ?: return
        val permissionPending = current.phase is UpdatePhase.NeedsInstallPermission
        // A silent check must not change the release the user just chose.
        checkJob?.cancel()
        downloadJob = scope.launch {
            val job = coroutineContext.job
            try {
                val cached = checkStagedApk(release)
                if (cached is StagedApk.Ready && permissionPending) {
                    permissionPromptOpen = true
                    savePhase(mutable.value.phase)
                    actions.trySend(UpdateInstallAction.OpenInstallPermissionSettings(release, cached.file))
                    return@launch
                }
                if (cached == StagedApk.Missing && network == NetworkState.Offline) {
                    transition { it.copy(phase = UpdatePhase.Error("No network connection.", release)) }
                    return@launch
                }
                val serverConnection = connection?.takeIf { network == NetworkState.Connected }
                if (cached == StagedApk.Missing) {
                    downloadLatest(release, serverConnection, job)
                } else {
                    installStaged(release, cached)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // cancelDownload() already set the state. The blocking native call can return
                // much later, when a retry may own the phase.
                ensureActive()
                transition {
                    it.copy(phase = UpdatePhase.Error(formatUpdateError(failure), it.availableRelease ?: release))
                }
            }
        }
    }

    /**
     * The server that offered [known] may be gone or replaced, so ask again where to download from.
     * If that server then fails to deliver, use GitHub, which never receives the server's token.
     */
    private suspend fun downloadLatest(known: AppUpdateRelease, server: Connection?, job: Job) {
        transition { it.copy(phase = UpdatePhase.Downloading(known, 0L, known.sizeBytes)) }
        val release = resolveRelease(server)
        if (offerOlderInstead(known, release)) return
        val staged = try {
            download(release, server, job)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            job.ensureActive()
            if (server == null || failure is FfiException.Io) throw failure
            val fromGithub = try {
                resolveRelease(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw failure
            }
            if (fromGithub.downloadUrl == release.downloadUrl) throw failure
            if (offerOlderInstead(known, fromGithub)) return
            return installStaged(fromGithub, download(fromGithub, null, job))
        }
        installStaged(release, staged)
    }

    /** The user agreed to [known], so an older release is only shown. Installing it takes another tap. */
    private suspend fun offerOlderInstead(known: AppUpdateRelease, found: AppUpdateRelease): Boolean {
        if (found.buildNumber >= known.buildNumber) return false
        (checkStagedApk(found) as? StagedApk.Rejected)?.let { throw IOException(it.message) }
        prefs.dismissedBuildNumber = null
        transition {
            it.copy(
                phase = UpdatePhase.Available(found),
                dismissedBuildNumber = null,
            )
        }
        return true
    }

    private suspend fun resolveRelease(server: Connection?): AppUpdateRelease {
        val outcome = withContext(ioDispatcher) {
            backend.checkForUpdate(
                artifactKey = ANDROID_UPDATE_ARTIFACT_KEY,
                serverBaseUrl = server?.url,
                bearerToken = server?.token,
                allowDevUpgrade = true,
            )
        }
        return (outcome as? UpdateCheckOutcome.Available)?.release
            ?: throw IOException("This update is not available right now. Try again later.")
    }

    private fun installStaged(release: AppUpdateRelease, staged: StagedApk) {
        when (staged) {
            is StagedApk.Ready -> {
                transition { it.copy(phase = UpdatePhase.ReadyToInstall(release, staged.file)) }
                actions.trySend(UpdateInstallAction.InstallApk(release, staged.file))
            }
            is StagedApk.Rejected ->
                transition { it.copy(phase = UpdatePhase.Error(staged.message, rejected = release)) }
            is StagedApk.Unreadable ->
                transition { it.copy(phase = UpdatePhase.Error(ApkProblem.Unreadable.message, release)) }
            StagedApk.Missing -> transition { it.copy(phase = UpdatePhase.Available(release)) }
        }
    }

    /** Every APK passes these checks right before it is offered to the installer. */
    private suspend fun checkStagedApk(release: AppUpdateRelease): StagedApk = withContext(ioDispatcher) {
        val file = stagedApkFile(cacheRoot, release)
        val rejected = prefs.rejectedApk?.takeIf { it.sha256.equals(release.sha256, ignoreCase = true) }
        if (!isAbiSupported()) {
            StagedApk.Rejected("This release requires an arm64-v8a Android device.")
        } else if (rejected != null) {
            StagedApk.Rejected(ApkProblem.WrongPackage(rejected.packageName).message)
        } else if (!isVerifiedStagedApk(file, release)) {
            StagedApk.Missing
        } else {
            when (val problem = validateApk(file)) {
                null -> StagedApk.Ready(file)
                // Android may clear the cache between the checksum and this check.
                ApkProblem.Unreadable -> if (file.isFile) StagedApk.Unreadable(file) else StagedApk.Missing
                is ApkProblem.WrongPackage -> {
                    file.delete()
                    prefs.rejectedApk = RejectedApk(release.sha256, problem.packageName)
                    StagedApk.Rejected(problem.message)
                }
            }
        }
    }

    private suspend fun download(release: AppUpdateRelease, server: Connection?, job: Job): StagedApk {
        // The release found just now may differ from the one checked before, and be downloaded already.
        checkStagedApk(release).let { if (it != StagedApk.Missing) return it }
        val targetFile = stagedApkFile(cacheRoot, release)
        transition { it.copy(phase = UpdatePhase.Downloading(release, 0L, release.sizeBytes)) }
        var lastReportMs = 0L
        withContext(ioDispatcher) {
            updatesCacheDir(cacheRoot).mkdirs()
            if (targetFile.exists()) targetFile.delete()
            backend.downloadArtifact(
                release = release,
                destPath = targetFile.absolutePath,
                authOrigin = server?.url,
                bearerToken = server?.token,
            ) { downloaded, total ->
                // The native call can outlive a cancel, when a retry may own the phase.
                if (!job.isActive) return@downloadArtifact false
                val now = clockMs()
                val effectiveTotal = if (total > 0L) total else release.sizeBytes
                if (now - lastReportMs >= 100L || (effectiveTotal > 0L && downloaded >= effectiveTotal)) {
                    lastReportMs = now
                    mutable.update { existing ->
                        if (job.isActive && existing.phase is UpdatePhase.Downloading) {
                            existing.copy(phase = UpdatePhase.Downloading(release, downloaded, effectiveTotal))
                        } else {
                            existing
                        }
                    }
                }
                true
            }
        }
        val staged = checkStagedApk(release)
        if (staged == StagedApk.Missing) throw IOException("The downloaded update could not be verified.")
        return staged
    }

    fun cancelDownload() {
        val currentPhase = mutable.value.phase as? UpdatePhase.Downloading ?: return
        downloadJob?.cancel()
        downloadJob = null
        transition { it.copy(phase = UpdatePhase.Available(currentPhase.release)) }
    }

    fun markInstallPermissionRequired(release: AppUpdateRelease, apkFile: File) {
        permissionPromptOpen = true
        transition { it.copy(phase = UpdatePhase.NeedsInstallPermission(release, apkFile)) }
    }

    fun onInstallPermissionResult(granted: Boolean) {
        permissionPromptOpen = false
        val pending = mutable.value.phase as? UpdatePhase.NeedsInstallPermission ?: return
        if (!granted) {
            savePhase(pending)
            return
        }
        transition { it.copy(phase = UpdatePhase.ReadyToInstall(pending.release, pending.apkFile)) }
        checkJob?.cancel()
        downloadJob?.cancel()
        downloadJob = scope.launch { installStaged(pending.release, checkStagedApk(pending.release)) }
    }

    fun markInstallError(release: AppUpdateRelease, message: String) {
        permissionPromptOpen = false
        transition { it.copy(phase = UpdatePhase.Error(message, release)) }
    }

    fun dismissBanner() {
        val current = mutable.value
        val shown = (current.phase as? UpdatePhase.Error)?.rejected ?: current.availableRelease
        val buildNumber = shown?.buildNumber ?: return
        prefs.dismissedBuildNumber = buildNumber
        mutable.update { it.copy(dismissedBuildNumber = buildNumber) }
    }
}

private fun com.taildrive.ffi.BuildInfo.toModel() = AppBuildInfo(
    version = version,
    channel = channel,
    buildNumber = buildNumber.toLong(),
    commitSha = commitSha,
    shortSha = shortSha,
    builtAt = builtAt,
)

private fun com.taildrive.ffi.UpdateRelease.toModel() = AppUpdateRelease(
    version = version,
    channel = channel,
    buildNumber = buildNumber.toLong(),
    commitSha = commitSha,
    shortSha = shortSha,
    publishedAt = publishedAt,
    releaseUrl = releaseUrl,
    notes = notes,
    artifactKey = artifactKey,
    downloadUrl = downloadUrl,
    sha256 = sha256,
    sizeBytes = sizeBytes.toLong(),
)

private fun AppUpdateRelease.toFfi() = com.taildrive.ffi.UpdateRelease(
    version = version,
    channel = channel,
    buildNumber = buildNumber.coerceAtLeast(0L).toULong(),
    commitSha = commitSha,
    shortSha = shortSha,
    publishedAt = publishedAt,
    releaseUrl = releaseUrl,
    notes = notes,
    artifactKey = artifactKey,
    downloadUrl = downloadUrl,
    sha256 = sha256,
    sizeBytes = sizeBytes.coerceAtLeast(0L).toULong(),
)
