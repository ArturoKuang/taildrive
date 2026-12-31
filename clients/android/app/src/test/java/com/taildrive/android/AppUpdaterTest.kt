package com.taildrive.android

import com.taildrive.ffi.FfiException
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {
    private val prodBuild = AppBuildInfo(
        version = "0.1.0-main.48+aaaa111",
        channel = "main",
        buildNumber = 48L,
        commitSha = "aaaa111000000000000000000000000000000000",
        shortSha = "aaaa111",
        builtAt = "2026-12-06T00:00:00Z",
    )

    private val devBuild = AppBuildInfo(
        version = "0.1.0-dev",
        channel = "dev",
        buildNumber = 0L,
        commitSha = "dev",
        shortSha = "dev",
        builtAt = "",
    )

    private fun sampleRelease(
        payload: ByteArray = "fake-apk-bytes".encodeToByteArray(),
        buildNumber: Long = 49L,
        shortSha: String = "bbbb222",
    ): AppUpdateRelease {
        val digest = sha256(payload.inputStream())
        return AppUpdateRelease(
            version = "0.1.0-main.$buildNumber+$shortSha",
            channel = "main",
            buildNumber = buildNumber,
            commitSha = shortSha.padEnd(40, '0'),
            shortSha = shortSha,
            publishedAt = "2026-12-07T00:00:00Z",
            releaseUrl = "https://github.com/ArturoKuang/taildrive/releases/tag/main-$buildNumber",
            notes = "- Improved sync\n- Fixed mobile uploads",
            artifactKey = ANDROID_UPDATE_ARTIFACT_KEY,
            downloadUrl = "https://example.ts.net/v1/updates/artifacts/TailDrive-android-arm64-$shortSha.apk",
            sha256 = digest.hex,
            sizeBytes = digest.bytes,
        )
    }

    @Test fun scheduledAutoCheckRespectsPreferenceDevBuildAndInterval() {
        val now = 100_000_000L
        assertTrue(shouldRunScheduledAutoCheck(true, prodBuild, 0L, now))
        assertFalse(shouldRunScheduledAutoCheck(false, prodBuild, 0L, now))
        assertFalse(shouldRunScheduledAutoCheck(true, devBuild, 0L, now))
        assertFalse(shouldRunScheduledAutoCheck(true, prodBuild, now - UPDATE_CHECK_INTERVAL_MS + 1_000L, now))
        assertTrue(shouldRunScheduledAutoCheck(true, prodBuild, now - UPDATE_CHECK_INTERVAL_MS, now))
    }

    @Test fun serverLatestBuildTriggerOnlyFiresForNewerProductionBuilds() {
        assertTrue(shouldCheckForServerBuild(true, prodBuild, 49L, 0L))
        assertFalse(shouldCheckForServerBuild(true, prodBuild, 48L, 0L))
        assertFalse(shouldCheckForServerBuild(true, prodBuild, 49L, 49L))
        assertFalse(shouldCheckForServerBuild(false, prodBuild, 50L, 0L))
        assertFalse(shouldCheckForServerBuild(true, devBuild, 50L, 0L))
        assertFalse(shouldCheckForServerBuild(true, prodBuild, null, 0L))
    }

    @Test fun checkDownloadAndInstallEmitsInstallActionAndCachesVerifiedApk() = withTempDir { cacheDir ->
        runBlocking {
            val payload = "verified-apk-content".encodeToByteArray()
            val release = sampleRelease(payload)
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, release) },
                downloadHandler = { _, destPath, _, _, onProgress ->
                    assertTrue(onProgress(10L, payload.size.toLong()))
                    File(destPath).writeBytes(payload)
                    assertTrue(onProgress(payload.size.toLong(), payload.size.toLong()))
                },
            )
            val prefs = InMemoryUpdatePreferences()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = prefs,
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    clockMs = { 1_000_000L },
                    isAbiSupported = { true },
                )
                val conn = Connection.parse("https://drive.example.ts.net", "tok")
                controller.checkForUpdates(manual = true, connection = conn, network = NetworkState.Connected)

                assertEquals(UpdatePhase.Available(release), controller.state.value.phase)
                assertEquals(1_000_000L, prefs.lastCheckedAtMs)
                assertTrue(controller.state.value.hasUndismissedBanner)
                assertEquals("https://drive.example.ts.net/", backend.lastServerBaseUrl)
                assertEquals("tok", backend.lastBearerToken)

                controller.downloadAndInstall(conn, NetworkState.Connected)
                val action = withTimeout(2_000L) { controller.installActions.first() }
                assertTrue(action is UpdateInstallAction.InstallApk)
                val apkFile = (action as UpdateInstallAction.InstallApk).apkFile
                assertTrue(isVerifiedStagedApk(apkFile, release))
                assertEquals(UpdatePhase.ReadyToInstall(release, apkFile), controller.state.value.phase)
                assertEquals(1, backend.downloadCalls)

                // Re-tapping install reuses the already-staged APK without re-downloading.
                controller.downloadAndInstall(conn, NetworkState.Connected)
                val secondAction = withTimeout(2_000L) { controller.installActions.first() }
                assertEquals(action, secondAction)
                assertEquals(1, backend.downloadCalls)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun existingVerifiedCachedApkSkipsDownloadWhileCorruptCacheRedownloads() = withTempDir { cacheDir ->
        runBlocking {
            val payload = "good-apk-bytes".encodeToByteArray()
            val release = sampleRelease(payload)
            val staged = stagedApkFile(cacheDir, release)
            staged.parentFile?.mkdirs()

            // Corrupt cache must fail verification and trigger a fresh download.
            staged.writeBytes("corrupted-data".encodeToByteArray())
            assertFalse(isVerifiedStagedApk(staged, release))

            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, release) },
                downloadHandler = { _, destPath, _, _, _ -> File(destPath).writeBytes(payload) },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { true },
                )
                controller.checkForUpdates(manual = true, connection = null, network = NetworkState.Disconnected)
                assertTrue(controller.state.value.phase is UpdatePhase.Available)

                controller.downloadAndInstall(null, NetworkState.Disconnected)
                assertEquals(1, backend.downloadCalls)
                assertTrue(isVerifiedStagedApk(staged, release))

                // A fresh controller discovering the same release immediately sees ReadyToInstall.
                val secondController = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { true },
                )
                secondController.checkForUpdates(manual = true, connection = null, network = NetworkState.Disconnected)
                assertEquals(UpdatePhase.ReadyToInstall(release, staged), secondController.state.value.phase)
                secondController.downloadAndInstall(null, NetworkState.Disconnected)
                assertEquals(1, backend.downloadCalls)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun downloadCancellationReturnsToAvailableWithoutError() = withTempDir { cacheDir ->
        runBlocking {
            val release = sampleRelease()
            val started = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, release) },
                downloadHandler = { _, _, _, _, _ ->
                    started.complete(Unit)
                    hold.await()
                },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Default,
                    isAbiSupported = { true },
                )
                controller.checkForUpdates(manual = true, connection = null, network = NetworkState.Disconnected)
                withTimeout(2_000L) {
                    controller.state.first { it.phase is UpdatePhase.Available }
                }

                controller.downloadAndInstall(null, NetworkState.Disconnected)
                withTimeout(2_000L) { started.await() }
                controller.cancelDownload()

                assertEquals(UpdatePhase.Available(release), controller.state.value.phase)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun lateFailureFromACancelledDownloadDoesNotDisturbTheRetry() = withTempDir { cacheDir ->
        runBlocking {
            val release = sampleRelease()
            val firstStarted = CompletableDeferred<Unit>()
            val firstMayFail = CompletableDeferred<Unit>()
            val firstReturned = CompletableDeferred<Unit>()
            val retryStarted = CompletableDeferred<Unit>()
            var calls = 0
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, release) },
                downloadHandler = { _, _, _, _, _ ->
                    if (++calls == 1) {
                        firstStarted.complete(Unit)
                        // The native call ignores coroutine cancellation until it returns.
                        withContext(NonCancellable) { firstMayFail.await() }
                        firstReturned.complete(Unit)
                        throw IOException("late failure")
                    }
                    retryStarted.complete(Unit)
                    awaitCancellation()
                },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Default,
                    isAbiSupported = { true },
                )
                controller.checkForUpdates(manual = true, connection = null, network = NetworkState.Disconnected)
                withTimeout(2_000L) { controller.state.first { it.phase is UpdatePhase.Available } }
                controller.downloadAndInstall(null, NetworkState.Disconnected)
                withTimeout(2_000L) { firstStarted.await() }
                val firstJob = scope.coroutineContext.job.children.single { it.isActive }
                controller.cancelDownload()
                controller.downloadAndInstall(null, NetworkState.Disconnected)
                withTimeout(2_000L) { retryStarted.await() }

                firstMayFail.complete(Unit)
                withTimeout(2_000L) { firstReturned.await(); firstJob.join() }

                assertTrue(controller.state.value.phase is UpdatePhase.Downloading)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun silentCheckNeverOverwritesADownloadAndATapReplacesIt() = withTempDir { cacheDir ->
        runBlocking {
            val release = sampleRelease()
            val silentResult = CompletableDeferred<Unit>()
            var calls = 0
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ ->
                    if (++calls in 2..3) silentResult.await()
                    UpdateCheckOutcome.Available(prodBuild, release)
                },
                downloadHandler = { _, _, _, _, _ -> awaitCancellation() },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { true },
                )
                fun check(manual: Boolean) = controller.checkForUpdates(manual, null, NetworkState.Disconnected)
                check(manual = true)
                check(manual = false)
                check(manual = true)
                assertEquals(UpdatePhase.Checking, controller.state.value.phase)
                silentResult.complete(Unit)
                assertEquals(UpdatePhase.Available(release), controller.state.value.phase)
                assertEquals(3, calls)

                val slow = CompletableDeferred<Unit>()
                val racing = AppUpdateController(
                    scope = scope,
                    backend = FakeUpdateBackend(
                        buildInfo = prodBuild,
                        checkHandler = { _, _, _, allowDev ->
                            if (!allowDev) slow.await()
                            UpdateCheckOutcome.Available(prodBuild, release)
                        },
                        downloadHandler = { _, _, _, _, _ -> awaitCancellation() },
                    ),
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { true },
                )
                racing.checkForUpdates(true, null, NetworkState.Disconnected)
                racing.checkForUpdates(false, null, NetworkState.Disconnected)
                racing.downloadAndInstall(null, NetworkState.Disconnected)
                assertTrue(racing.state.value.phase is UpdatePhase.Downloading)
                slow.complete(Unit)
                assertTrue(racing.state.value.phase is UpdatePhase.Downloading)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun downloadFailurePreservesReleaseForRetryAndDismissalTracksBuildNumber() = withTempDir { cacheDir ->
        runBlocking {
            val release49 = sampleRelease(buildNumber = 49L, shortSha = "bbbb222")
            val release50 = sampleRelease(buildNumber = 50L, shortSha = "cccc333")
            var currentRelease = release49
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, currentRelease) },
                downloadHandler = { _, _, _, _, _ -> throw IOException("connection reset") },
            )
            val prefs = InMemoryUpdatePreferences()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = prefs,
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { true },
                )
                controller.checkForUpdates(manual = true, connection = null, network = NetworkState.Disconnected)
                controller.dismissBanner()
                assertFalse(controller.state.value.hasUndismissedBanner)
                assertTrue(controller.state.value.hasBadge)
                assertEquals(49L, prefs.dismissedBuildNumber)

                // A newer release re-shows the banner even though build 49 was dismissed.
                currentRelease = release50
                controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
                assertTrue(controller.state.value.hasUndismissedBanner)
                assertFalse(controller.state.value.hasBadge)

                // Download failure keeps the release so Retry can run directly.
                controller.downloadAndInstall(null, NetworkState.Disconnected)
                val phase = controller.state.value.phase as UpdatePhase.Error
                assertEquals("connection reset", phase.message)
                assertEquals(release50, phase.release)
                assertEquals(release50, controller.state.value.availableRelease)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun installPermissionFlowResumesInstallWhenGranted() = withTempDir { cacheDir ->
        runBlocking {
            val payload = "apk-payload".encodeToByteArray()
            val release = sampleRelease(payload)
            val apkFile = stagedApkFile(cacheDir, release).apply {
                parentFile?.mkdirs()
                writeBytes(payload)
            }
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, release) },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { true },
                )
                controller.markInstallPermissionRequired(release, apkFile)
                assertEquals(UpdatePhase.NeedsInstallPermission(release, apkFile), controller.state.value.phase)
                assertTrue(controller.state.value.hasUndismissedBanner)

                controller.onInstallPermissionResult(granted = false)
                assertEquals(UpdatePhase.NeedsInstallPermission(release, apkFile), controller.state.value.phase)

                controller.onInstallPermissionResult(granted = true)
                assertEquals(UpdatePhase.ReadyToInstall(release, apkFile), controller.state.value.phase)
                val action = withTimeout(2_000L) { controller.installActions.first() }
                assertEquals(UpdateInstallAction.InstallApk(release, apkFile), action)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun nonTailnetNetworkSkipsServerOriginAndValidationRejectsBadApk() = withTempDir { cacheDir ->
        runBlocking {
            val payload = "invalid-apk".encodeToByteArray()
            val release = sampleRelease(payload)
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, release) },
                downloadHandler = { _, destPath, _, _, _ -> File(destPath).writeBytes(payload) },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { true },
                    validateApk = { ApkProblem.WrongPackage("other.app") },
                )
                val conn = Connection.parse("https://drive.example.ts.net", "tok")
                controller.checkForUpdates(manual = true, connection = conn, network = NetworkState.Disconnected)
                assertNull(backend.lastServerBaseUrl)

                controller.downloadAndInstall(conn, NetworkState.Disconnected)
                val error = controller.state.value.phase as UpdatePhase.Error
                assertEquals(ApkProblem.WrongPackage("other.app").message, error.message)
                assertFalse(stagedApkFile(cacheDir, release).exists())
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun unsupportedAbiBlocksDownloadWithClearError() = withTempDir { cacheDir ->
        runBlocking {
            val release = sampleRelease()
            val backend = FakeUpdateBackend(
                buildInfo = prodBuild,
                checkHandler = { _, _, _, _ -> UpdateCheckOutcome.Available(prodBuild, release) },
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    ioDispatcher = Dispatchers.Unconfined,
                    isAbiSupported = { false },
                )
                controller.checkForUpdates(manual = true, connection = null, network = NetworkState.Disconnected)
                controller.downloadAndInstall(null, NetworkState.Disconnected)

                val error = controller.state.value.phase as UpdatePhase.Error
                assertTrue(error.message.contains("arm64-v8a"))
                assertEquals(0, backend.downloadCalls)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun cleanupStaleUpdateApksRemovesInstalledExpiredAndTempFiles() = withTempDir { cacheDir ->
        val updatesDir = updatesCacheDir(cacheDir).apply { mkdirs() }
        val now = 100_000_000L
        val installedApk = File(updatesDir, "TailDrive-android-arm64-aaaa111.apk").apply {
            writeText("old")
            setLastModified(now - 1_000L)
        }
        val expiredApk = File(updatesDir, "TailDrive-android-arm64-old0000.apk").apply {
            writeText("expired")
            setLastModified(now - STALE_APK_MAX_AGE_MS - 1_000L)
        }
        val tempFile = File(updatesDir, ".tmp1234").apply {
            writeText("partial")
            setLastModified(now - 1_000L)
        }
        val freshApk = File(updatesDir, "TailDrive-android-arm64-bbbb222.apk").apply {
            writeText("fresh")
            setLastModified(now - 1_000L)
        }

        cleanupStaleUpdateApks(cacheDir, currentShortSha = "aaaa111", nowMs = now)

        assertFalse(installedApk.exists())
        assertFalse(expiredApk.exists())
        assertFalse(tempFile.exists())
        assertTrue(freshApk.exists())
    }

    @Test fun controllerFindsTheGithubReleaseWhileTheServerStalls() = withTempDir { cacheDir ->
        runBlocking {
            val stalled = CountDownLatch(1)
            val calls = CopyOnWriteArrayList<Triple<String?, String?, String?>>()
            val release = sampleRelease()
            val backend = FfiUpdateBackend(
                nativeCheck = NativeUpdateCheck { _, server, token, fallback, _ ->
                    calls += Triple(server, token, fallback)
                    if (server != null) stalled.await(20, TimeUnit.SECONDS)
                    com.taildrive.ffi.UpdateCheck.Available(ffiBuild(prodBuild), ffiRelease(release))
                },
                runner = UpdateCheckRunner(),
                ensureLoaded = {},
            )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val controller = AppUpdateController(
                    scope = scope,
                    backend = backend,
                    prefs = InMemoryUpdatePreferences(),
                    cacheRoot = cacheDir,
                    isAbiSupported = { true },
                )
                val conn = Connection.parse("https://drive.example.ts.net", "tok")
                controller.checkForUpdates(manual = true, connection = conn, network = NetworkState.Connected)
                withTimeout(15_000L) { controller.state.first { it.phase == UpdatePhase.Available(release) } }
                assertEquals(
                    listOf(Triple(conn.url, "tok", NO_FALLBACK_MANIFEST), Triple(null, null, null)),
                    calls.toList(),
                )
            } finally {
                stalled.countDown()
                scope.cancel()
            }
        }
    }

    private fun ffiBuild(build: AppBuildInfo) = com.taildrive.ffi.BuildInfo(
        version = build.version,
        channel = build.channel,
        buildNumber = build.buildNumber.toULong(),
        commitSha = build.commitSha,
        shortSha = build.shortSha,
        builtAt = build.builtAt,
    )

    private fun ffiRelease(release: AppUpdateRelease) = com.taildrive.ffi.UpdateRelease(
        version = release.version,
        channel = release.channel,
        buildNumber = release.buildNumber.toULong(),
        commitSha = release.commitSha,
        shortSha = release.shortSha,
        publishedAt = release.publishedAt,
        releaseUrl = release.releaseUrl,
        notes = release.notes,
        artifactKey = release.artifactKey,
        downloadUrl = release.downloadUrl,
        sha256 = release.sha256,
        sizeBytes = release.sizeBytes.toULong(),
    )

    @Test fun settingsOnlyMentionTheServerWhenItCanServeUpdates() {
        val https = Connection.parse("https://drive.example.ts.net", "tok").url
        assertTrue(updateSourceText(https).contains("server first"))
        assertEquals("Checks GitHub releases.", updateSourceText(Connection.parse("http://100.64.0.9:8787", "tok").url))
        assertEquals("Checks GitHub releases.", updateSourceText(null))
    }

    @Test fun onlyAReadableApkOfAnotherPackageIsACertainRejection() {
        assertNull(apkProblem("com.taildrive.android", "com.taildrive.android"))
        assertEquals(ApkProblem.WrongPackage("other.app"), apkProblem("other.app", "com.taildrive.android"))
        assertEquals(ApkProblem.Unreadable, apkProblem(null, "com.taildrive.android"))
        // What an earlier version saved for an unreadable file no longer blocks anything.
        assertTrue(runCatching {
            driveJson.decodeFromString<RejectedApk>("""{"sha256":"aa","message":"Downloaded APK could not be parsed."}""")
        }.isFailure)
    }

    @Test fun nativeFailuresUseReadableMessages() {
        val checksum = formatUpdateError(FfiException.Integrity("artifact checksum mismatch (expected aa, got bb)"))
        assertEquals("The update failed its integrity check and was not installed.", checksum)
        assertTrue(formatUpdateError(FfiException.Transport("error decoding response body", retryable = true)).startsWith("Lost connection"))
    }

    @Test fun healthJsonDeserializesWithAndWithoutUpdateFields() {
        val legacy = driveJson.decodeFromString<Health>(
            """{"node":"mini","quota":{"used_bytes":10,"limit_bytes":100,"remaining_bytes":90,"status":"ok"}}""",
        )
        assertNull(legacy.latestBuildNumber)

        val modern = driveJson.decodeFromString<Health>(
            """{"node":"mini","quota":{"used_bytes":10,"limit_bytes":100,"remaining_bytes":90,"status":"ok"},""" +
                """"server_version":"0.1.0-main.49+6a97852","latest_build_number":49}""",
        )
        assertEquals(49L, modern.latestBuildNumber)
    }

    private class InMemoryUpdatePreferences : UpdatePreferences {
        override var autoCheckEnabled: Boolean = true
        override var lastCheckedAtMs: Long = 0L
        override var dismissedBuildNumber: Long? = null
        override var pendingInstall: PendingInstall? = null
        override var newestSeen: AppUpdateRelease? = null
        override var rejectedApk: RejectedApk? = null
    }

    private class FakeUpdateBackend(
        private val buildInfo: AppBuildInfo,
        private val checkHandler: suspend (String, String?, String?, Boolean) -> UpdateCheckOutcome,
        private val downloadHandler: suspend (
            AppUpdateRelease,
            String,
            String?,
            String?,
            (Long, Long) -> Boolean,
        ) -> Unit = { _, _, _, _, _ -> },
    ) : UpdateBackend {
        var lastServerBaseUrl: String? = null
        var lastBearerToken: String? = null
        var downloadCalls: Int = 0

        override suspend fun currentBuildInfo(): AppBuildInfo = buildInfo

        override suspend fun checkForUpdate(
            artifactKey: String,
            serverBaseUrl: String?,
            bearerToken: String?,
            allowDevUpgrade: Boolean,
        ): UpdateCheckOutcome {
            lastServerBaseUrl = serverBaseUrl
            lastBearerToken = bearerToken
            return checkHandler(artifactKey, serverBaseUrl, bearerToken, allowDevUpgrade)
        }

        override suspend fun downloadArtifact(
            release: AppUpdateRelease,
            destPath: String,
            authOrigin: String?,
            bearerToken: String?,
            onProgress: (downloadedBytes: Long, totalBytes: Long) -> Boolean,
        ) {
            downloadCalls++
            downloadHandler(release, destPath, authOrigin, bearerToken, onProgress)
        }
    }

    private fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("taildrive-updater-test-").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
