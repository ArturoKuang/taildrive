package com.taildrive.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateControllerTest {
    private val home = Connection.parse("https://home.example.ts.net", "home-token")
    private val payload = "verified-apk".encodeToByteArray()
    private val fromServer = release(49L, "https://home.example.ts.net/v1/updates/artifacts/app.apk")
    private val fromGithub = release(49L, "https://github.com/example/releases/app.apk")

    private val wrongPackage = ApkProblem.WrongPackage("other.app")
    private val brokenNewer = release(50L, "https://github.com/example/releases/broken.apk").copy(sha256 = "b".repeat(64))
    private val newer = release(50L, "https://home.example.ts.net/v1/updates/artifacts/new.apk")

    // The download address is resolved again.

    @Test fun updateFallsBackToGithubWhenTheServerIsGoneByTheTimeItIsTapped() = harness {
        find(fromServer)
        checkHandler = { server -> if (server != null) throw IOException("unreachable") else available(fromGithub) }
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(listOf(fromGithub.downloadUrl), downloads.map { it.url })
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
    }

    @Test fun updateUsesTheServerTheUserIsConnectedToNow() = harness {
        find(fromServer)
        val other = Connection.parse("https://other.example.ts.net", "other-token")
        val fromOther = release(50L, "https://other.example.ts.net/v1/updates/artifacts/app.apk")
        checkHandler = { server -> available(if (server == other.url) fromOther else fromGithub) }
        controller.downloadAndInstall(other, NetworkState.Connected)
        assertEquals(listOf(Download(fromOther.downloadUrl, other.url, "other-token")), downloads)
        assertEquals(UpdatePhase.ReadyToInstall(fromOther, staged(fromOther)), phase)
    }

    @Test fun failedServerDownloadFallsBackToGithubWithoutTheToken() = harness {
        find(fromServer)
        checkHandler = { server -> available(if (server != null) fromServer else fromGithub) }
        downloadHandler = { url, dest ->
            if (url == fromServer.downloadUrl) throw IOException("HTTP 404")
            dest.writeBytes(payload)
        }
        controller.downloadAndInstall(home, NetworkState.Connected)
        assertEquals(
            listOf(
                Download(fromServer.downloadUrl, home.url, "home-token"),
                Download(fromGithub.downloadUrl, null, null),
            ),
            downloads,
        )
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
    }

    @Test fun aFailedDownloadIsCheckedAgainOnceTheIntervalPasses() = harness {
        find(fromGithub)
        downloadHandler = { _, _ -> throw IOException("reset") }
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertTrue(phase is UpdatePhase.Error)
        val newer = release(50L, fromGithub.downloadUrl)
        checkHandler = { available(newer) }
        now += UPDATE_CHECK_INTERVAL_MS
        start()
        assertEquals(UpdatePhase.Available(newer), phase)
    }

    // A downloaded update survives Android stopping the app.

    @Test fun installContinuesWhenTheAppWasStoppedWhileThePermissionWasGranted() = harness {
        downloadAndAskForPermission()
        canInstall = true
        restartApp()
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
        assertEquals(1, downloads.size)
    }

    @Test fun permissionStepIsRestoredWhenTheAppWasStoppedBeforeTheGrant() = harness {
        downloadAndAskForPermission()
        restartApp()
        assertEquals(UpdatePhase.NeedsInstallPermission(fromGithub, staged(fromGithub)), phase)
        assertNull(nextAction())
    }

    @Test fun refusedPermissionDoesNotOpenTheInstallerOnALaterStart() = harness {
        downloadAndAskForPermission()
        controller.onInstallPermissionResult(granted = false)
        canInstall = true
        restartApp()
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
        assertNull(nextAction())
    }

    @Test fun restoredApkIsVerifiedAndNeverOlderThanTheInstalledBuild() = harness {
        downloadAndAskForPermission()
        canInstall = true
        staged(fromGithub).writeText("changed on disk")
        restartApp()
        assertEquals(UpdatePhase.Available(fromGithub), phase)
        assertNull(nextAction())

        prefs.pendingInstall = PendingInstall(fromGithub, awaitingPermission = true)
        stage(fromGithub)
        buildInfo = { prodBuild.copy(buildNumber = 49L) }
        restartApp()
        assertEquals(UpdatePhase.Idle, phase)
        assertNull(nextAction())
        assertNull(prefs.pendingInstall)
    }

    @Test fun rejectedNewerReleaseLeavesAnInstallableDownloadAlone() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        prefs.rejectedApk = RejectedApk(brokenNewer.sha256, wrongPackage.packageName)
        checkHandler = { available(brokenNewer) }
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
        check()
        assertEquals(UpdatePhase.Error(wrongPackage.message, fromGithub, brokenNewer), phase)
        restartApp()
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
    }

    private suspend fun Harness.downloadAndAskForPermission() {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        nextAction()
        controller.markInstallPermissionRequired(fromGithub, staged(fromGithub))
    }

    // A refused install permission can be dismissed.

    @Test fun refusedInstallPermissionBannerCanBeDismissed() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        controller.markInstallPermissionRequired(fromGithub, staged(fromGithub))
        controller.onInstallPermissionResult(granted = false)
        assertTrue(controller.state.value.hasUndismissedBanner)
        controller.dismissBanner()
        assertFalse(controller.state.value.hasUndismissedBanner)
        assertTrue(controller.state.value.hasBadge)
    }

    // A server build is never forgotten, and silent checks keep the permission step.

    @Test fun serverBuildSeenWhileOfflineIsCheckedWhenTheNetworkReturns() = harness {
        prefs.lastCheckedAtMs = now
        start()
        controller.onServerLatestBuild(49L, home, NetworkState.Offline)
        assertEquals(0, checks)
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals(1, checks)
        assertEquals(UpdatePhase.Available(fromGithub), phase)
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals(1, checks)
    }

    @Test fun silentCheckKeepsAPendingInstallPermission() = harness {
        prefs.lastCheckedAtMs = now
        start()
        stage(fromGithub)
        controller.markInstallPermissionRequired(fromGithub, staged(fromGithub))
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        assertEquals(UpdatePhase.NeedsInstallPermission(fromGithub, staged(fromGithub)), phase)
        controller.onInstallPermissionResult(granted = false)
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        assertEquals(1, checks)
        assertEquals(UpdatePhase.NeedsInstallPermission(fromGithub, staged(fromGithub)), phase)
        controller.onInstallPermissionResult(granted = true)
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
    }

    // Automatic checks back off and wait for the real build info.

    @Test fun failedAutomaticChecksBackOff() = harness {
        checkHandler = { throw IOException("unreachable") }
        start()
        assertEquals(1, checks)
        repeat(5) { controller.maybeAutoCheck(null, NetworkState.Disconnected) }
        assertEquals(1, checks)
        now += 15 * 60_000L
        repeat(2) { controller.maybeAutoCheck(null, NetworkState.Disconnected) }
        assertEquals(2, checks)
        now += 15 * 60_000L
        controller.maybeAutoCheck(null, NetworkState.Disconnected)
        assertEquals("the wait doubles", 2, checks)
        now += 15 * 60_000L
        controller.maybeAutoCheck(null, NetworkState.Disconnected)
        assertEquals(3, checks)
    }

    @Test fun automaticChecksWaitForTheRealBuildInfo() = harness {
        val gate = CompletableDeferred<Unit>()
        buildInfo = { gate.await(); devBuild }
        start()
        controller.maybeAutoCheck(home, NetworkState.Connected)
        controller.onServerLatestBuild(49L, home, NetworkState.Connected)
        assertEquals(0, checks)
        gate.complete(Unit)
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals(0, checks)
    }

    @Test fun observedServerBuildsAndNetworkChangesStartChecks() = harness {
        prefs.lastCheckedAtMs = now
        val network = MutableStateFlow(NetworkState.Offline)
        val serverBuild = MutableStateFlow<Long?>(null)
        val servers = mutableListOf<String?>()
        checkHandler = { server -> servers += server; available(fromGithub) }
        val observing = scope.launch { controller.observe({ home }, { network.value }, network, serverBuild) }
        serverBuild.value = 48L
        serverBuild.value = 49L
        assertEquals(emptyList<String?>(), servers)
        network.value = NetworkState.Connected
        assertEquals(listOf<String?>(home.url), servers)
        network.value = NetworkState.Disconnected
        assertEquals(1, servers.size)
        observing.cancel()
    }

    // A failed manual check keeps what was already found.

    @Test fun failedManualCheckKeepsAKnownRelease() = harness {
        find(fromGithub)
        checkHandler = { throw IOException("unreachable") }
        check()
        assertEquals(UpdatePhase.Error("unreachable", fromGithub), phase)
    }

    @Test fun failedManualCheckKeepsADownloadedRelease() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        nextAction()
        checkHandler = { throw IOException("unreachable") }
        check()
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
        assertEquals(1, downloads.size)
    }

    // A cached APK gets the same checks as a fresh download.

    @Test fun changedCachedApkIsDownloadedAgainInsteadOfInstalled() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        nextAction()
        staged(fromGithub).writeText("changed on disk")
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(2, downloads.size)
        assertTrue(isVerifiedStagedApk(staged(fromGithub), fromGithub))
    }

    @Test fun changedApkIsNotInstalledAfterThePermissionIsGranted() = harness {
        stage(fromGithub)
        controller.markInstallPermissionRequired(fromGithub, staged(fromGithub))
        staged(fromGithub).writeText("changed on disk")
        controller.onInstallPermissionResult(granted = true)
        assertNull(nextAction())
        assertEquals(UpdatePhase.Available(fromGithub), phase)
    }

    @Test fun cachedApkOfAnotherPackageIsRejected() = harness {
        stage(fromGithub)
        apkProblem = wrongPackage
        controller.markInstallPermissionRequired(fromGithub, stage(fromGithub))
        controller.onInstallPermissionResult(granted = true)
        assertNull(nextAction())
        assertEquals(UpdatePhase.Error(wrongPackage.message, rejected = fromGithub), phase)
    }

    @Test fun cachedApkIsNotInstalledOnAnUnsupportedDevice() = harness {
        abiSupported = false
        stage(fromGithub)
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertNull(nextAction())
        assertTrue((phase as UpdatePhase.Error).message.contains("arm64-v8a"))
    }

    // Progress belongs to its own download.

    @Test fun lateProgressFromACancelledDownloadIsIgnored() = harness {
        find(fromGithub)
        downloadHandler = { _, _ -> awaitCancellation() }
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        controller.cancelDownload()
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertTrue(progress[1](3L, 12L))
        val before = phase
        now += 1_000L
        assertFalse("a cancelled download is told to stop", progress[0](9L, 12L))
        assertEquals(before, phase)
    }

    // An older downloaded update never wins over a newer release.

    @Test fun olderDownloadDoesNotReplaceANewerReleaseAfterARestart() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        nextAction()
        find(newer)
        assertEquals(UpdatePhase.Available(newer), phase)
        assertNull(prefs.pendingInstall)
        restartApp()
        assertEquals(UpdatePhase.Available(newer), phase)
        now += UPDATE_CHECK_INTERVAL_MS
        val before = checks
        controller.maybeAutoCheck(null, NetworkState.Disconnected)
        assertEquals("scheduled checks are not paused", before + 1, checks)
    }

    @Test fun silentCheckFindingANewerReleaseAlsoDropsTheOlderDownload() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        checkHandler = { available(newer) }
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        checkHandler = { throw IOException("unreachable") }
        restartApp()
        assertEquals(UpdatePhase.Idle, phase)
    }

    @Test fun newerDownloadIsKeptWhenACheckOnlyFindsAnOlderRelease() = harness {
        find(newer)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        find(fromGithub)
        assertEquals(UpdatePhase.ReadyToInstall(newer, staged(newer)), phase)
        restartApp()
        assertEquals(UpdatePhase.ReadyToInstall(newer, staged(newer)), phase)
    }

    // Update never switches to an older release without asking.

    @Test fun olderFallbackIsOfferedInsteadOfInstalled() = harness {
        find(newer)
        stage(fromGithub)
        checkHandler = { server -> if (server != null) available(newer) else available(fromGithub) }
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(UpdatePhase.Available(fromGithub), phase)
        assertEquals(newer, controller.state.value.unreachableNewer)
        assertTrue(olderReleaseNote(newer).contains("build 50 can't be reached"))
        assertNull(nextAction())
        assertEquals(emptyList<Download>(), downloads)
        check()
        assertEquals("the note survives another check", newer, controller.state.value.unreachableNewer)
        // The older file is downloaded already, so that check offers it as ready, still with a tap to go.
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
        assertNull(nextAction())
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
    }

    @Test fun olderFallbackAfterAFailedServerDownloadIsOfferedInsteadOfDownloaded() = harness {
        find(newer)
        checkHandler = { server -> available(if (server != null) newer else fromGithub) }
        downloadHandler = { url, dest -> if (url == newer.downloadUrl) throw IOException("HTTP 404") else dest.writeBytes(payload) }
        controller.downloadAndInstall(home, NetworkState.Connected)
        assertEquals(UpdatePhase.Available(fromGithub), phase)
        assertEquals(listOf(newer.downloadUrl), downloads.map { it.url })
    }

    @Test fun acceptedOlderReleaseDoesNotPauseChecksForTheNewerOneAfterARestart() = harness {
        find(newer)
        checkHandler = { server -> available(if (server != null) newer else fromGithub) }
        repeat(2) { controller.downloadAndInstall(null, NetworkState.Disconnected) }
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
        restartApp()
        assertEquals(newer, controller.state.value.unreachableNewer)
        now += FAILED_CHECK_BACKOFF_MS
        controller.maybeAutoCheck(home, NetworkState.Connected)
        // The server answers again.
        assertEquals(UpdatePhase.Available(newer), phase)
    }

    @Test fun newerReleaseIsOfferedAgainOnceTheServerAnswers() = harness {
        find(newer)
        checkHandler = { server -> available(if (server != null) newer else fromGithub) }
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(UpdatePhase.Available(fromGithub), phase)
        start()
        now += FAILED_CHECK_BACKOFF_MS
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals(UpdatePhase.Available(newer), phase)
        assertNull(controller.state.value.unreachableNewer)
    }

    // A saved download that can no longer be installed is not offered unchecked.

    @Test fun expiredDownloadIsNotOfferedUntilACheckFindsItAgain() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        staged(fromGithub).delete()
        prefs.autoCheckEnabled = false
        restartApp()
        assertEquals(UpdatePhase.Idle, phase)
        assertNull(prefs.pendingInstall)
        prefs.autoCheckEnabled = true
        prefs.pendingInstall = PendingInstall(fromGithub, awaitingPermission = false)
        restartApp()
        assertEquals("the normal check runs at once", UpdatePhase.Available(fromGithub), phase)
    }

    @Test fun rejectedDownloadIsNotOfferedAgain() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        nextAction()
        apkProblem = wrongPackage
        restartApp()
        assertEquals(UpdatePhase.Idle, phase)
        restartApp()
        assertEquals(UpdatePhase.Idle, phase)
        check()
        assertEquals(wrongPackage.message, (phase as UpdatePhase.Error).message)
        assertNull(controller.state.value.availableRelease)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(1, downloads.size)
        apkProblem = null
        val newer = newer.copy(sha256 = "c".repeat(64))
        find(newer)
        assertEquals(UpdatePhase.Available(newer), phase)
    }

    @Test fun rejectedFreshDownloadShowsWhyAndCannotBeRetried() = harness {
        find(fromGithub)
        apkProblem = wrongPackage
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(wrongPackage.message, (phase as UpdatePhase.Error).message)
        assertNull(controller.state.value.availableRelease)
        assertTrue(controller.state.value.hasUndismissedBanner)
        controller.dismissBanner()
        assertFalse(controller.state.value.hasUndismissedBanner)
    }

    // A check never disturbs a running install or download.

    @Test fun manualCheckDoesNotStartWhileTheCachedApkIsVerified() = harness {
        val io = ManualDispatcher()
        find(fromGithub)
        stage(fromGithub)
        controller = newController(io)
        check()
        io.runAll()
        checkHandler = { throw IOException("unreachable") }
        val before = checks
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        check()
        io.runAll()
        assertEquals(before, checks)
        assertEquals(UpdatePhase.ReadyToInstall(fromGithub, staged(fromGithub)), phase)
    }

    @Test fun installTapStopsASilentCheckThatCouldChangeTheRelease() = harness {
        find(fromGithub)
        stage(fromGithub)
        val io = ManualDispatcher()
        controller = newController(io)
        check()
        io.runAll()
        checkHandler = { available(newer) }
        val seen = mutableListOf<UpdatePhase>()
        val watching = scope.launch { controller.state.collect { seen += it.phase } }
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        io.runNext()
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        io.runAll()
        watching.cancel()
        assertFalse(UpdatePhase.Available(newer) in seen)
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
    }

    @Test fun failedManualCheckDoesNotReplaceAPhaseThatChangedMeanwhile() = harness {
        find(fromGithub)
        val answer = CompletableDeferred<Unit>()
        checkHandler = { answer.await(); throw IOException("unreachable") }
        check()
        controller.markInstallPermissionRequired(fromGithub, stage(fromGithub))
        answer.complete(Unit)
        assertEquals(UpdatePhase.NeedsInstallPermission(fromGithub, staged(fromGithub)), phase)
    }

    // Only a certain rejection blocks a release.

    @Test fun unreadableApkCanBeRetriedWithoutAnotherDownload() = harness {
        find(fromGithub)
        apkProblem = ApkProblem.Unreadable
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(fromGithub, (phase as UpdatePhase.Error).release)
        assertNull(prefs.rejectedApk)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(fromGithub, (phase as UpdatePhase.Error).release)
        apkProblem = null
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
        assertEquals(1, downloads.size)
    }

    @Test fun unreadableApkCanStillBeInstalledAfterARestart() = harness {
        find(fromGithub)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        nextAction()
        apkProblem = ApkProblem.Unreadable
        repeat(2) {
            restartApp()
            assertEquals(fromGithub, controller.state.value.availableRelease)
        }
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(fromGithub, (phase as UpdatePhase.Error).release)
        assertNull(nextAction())
        restartApp()
        apkProblem = null
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
        assertEquals(1, downloads.size)
    }

    @Test fun apkClearedWhileItIsReadIsOfferedAgain() = harness {
        find(fromGithub)
        stage(fromGithub)
        onValidate = { it.delete() }
        apkProblem = ApkProblem.Unreadable
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        onValidate = {}
        apkProblem = null
        assertEquals(fromGithub, controller.state.value.availableRelease)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        assertEquals(UpdateInstallAction.InstallApk(fromGithub, staged(fromGithub)), nextAction())
    }

    // GitHub may lag behind the server, so "up to date" does not undo a newer release.

    @Test fun upToDateAnswerKeepsANewerDownload() = harness {
        find(newer)
        controller.downloadAndInstall(null, NetworkState.Disconnected)
        checkHandler = { UpdateCheckOutcome.UpToDate(prodBuild) }
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        assertEquals(UpdatePhase.ReadyToInstall(newer, staged(newer)), phase)
        check()
        assertEquals(UpdatePhase.ReadyToInstall(newer, staged(newer)), phase)
        restartApp()
        assertEquals(UpdatePhase.ReadyToInstall(newer, staged(newer)), phase)
    }

    @Test fun upToDateAnswerKeepsAPendingInstallPermission() = harness {
        controller.markInstallPermissionRequired(newer, stage(newer))
        controller.onInstallPermissionResult(granted = false)
        checkHandler = { UpdateCheckOutcome.UpToDate(prodBuild) }
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        assertEquals(UpdatePhase.NeedsInstallPermission(newer, staged(newer)), phase)
    }

    @Test fun upToDateAnswerDoesNotForgetANewerReleaseThatWasSeen() = harness {
        find(newer)
        checkHandler = { server -> if (server != null) available(newer) else UpdateCheckOutcome.UpToDate(prodBuild) }
        controller.checkForUpdates(manual = false, connection = null, network = NetworkState.Disconnected)
        assertEquals(UpdatePhase.Available(newer), phase)
        check()
        assertEquals(UpdatePhase.Error("Build 50 can't be reached right now. Try again later.", newer), phase)
        restartApp()
        assertEquals("not shown from memory", UpdatePhase.Idle, phase)
        now += FAILED_CHECK_BACKOFF_MS
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals(UpdatePhase.Available(newer), phase)
    }

    @Test fun upToDateAnswerForgetsAReleaseThatIsInstalledNow() = harness {
        find(newer)
        buildInfo = { prodBuild.copy(buildNumber = 50L) }
        checkHandler = { UpdateCheckOutcome.UpToDate(prodBuild.copy(buildNumber = 50L)) }
        restartApp()
        check()
        assertEquals(UpdatePhase.UpToDate, phase)
        assertNull(prefs.newestSeen)
    }

    // An announced build stays pending until a check finds it.

    @Test fun announcedBuildIsLookedForUntilGithubHasIt() = harness {
        prefs.lastCheckedAtMs = now
        start()
        checkHandler = { UpdateCheckOutcome.UpToDate(prodBuild) }
        controller.onServerLatestBuild(50L, home, NetworkState.Connected)
        assertEquals(1, checks)
        // Neither resuming, nor hearing the same announcement again, polls GitHub.
        repeat(5) { controller.maybeAutoCheck(home, NetworkState.Connected) }
        controller.onServerLatestBuild(50L, home, NetworkState.Connected)
        assertEquals(1, checks)
        now += FAILED_CHECK_BACKOFF_MS
        repeat(5) { controller.maybeAutoCheck(home, NetworkState.Connected) }
        assertEquals(2, checks)
        now += FAILED_CHECK_BACKOFF_MS
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals("the wait doubles", 2, checks)
        // An older release in between does not count as the announced one.
        now += FAILED_CHECK_BACKOFF_MS
        checkHandler = { available(fromGithub) }
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals(UpdatePhase.Available(fromGithub), phase)
        now += 4 * FAILED_CHECK_BACKOFF_MS
        checkHandler = { available(newer) }
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals(UpdatePhase.Available(newer), phase)
        assertEquals(4, checks)
        now += UPDATE_CHECK_INTERVAL_MS - 1
        controller.maybeAutoCheck(home, NetworkState.Connected)
        assertEquals("found, so the normal interval applies", 4, checks)
    }

    @Test fun aNewerAnnouncementIsCheckedAtOnce() = harness {
        prefs.lastCheckedAtMs = now
        start()
        checkHandler = { UpdateCheckOutcome.UpToDate(prodBuild) }
        controller.onServerLatestBuild(49L, home, NetworkState.Connected)
        controller.onServerLatestBuild(50L, home, NetworkState.Connected)
        assertEquals(2, checks)
    }

    private fun release(build: Long, url: String) = AppUpdateRelease(
        version = "0.1.0-main.$build",
        channel = "main",
        buildNumber = build,
        commitSha = "$build".padEnd(40, '0'),
        shortSha = "sha$build",
        publishedAt = "2026-12-07T00:00:00Z",
        releaseUrl = "https://github.com/example/releases/$build",
        notes = "",
        artifactKey = ANDROID_UPDATE_ARTIFACT_KEY,
        downloadUrl = url,
        sha256 = sha256(payload.inputStream()).hex,
        sizeBytes = payload.size.toLong(),
    )

    private fun harness(block: suspend Harness.() -> Unit) {
        val dir = Files.createTempDirectory("taildrive-updater-test-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            runBlocking { Harness(dir, scope).block() }
        } finally {
            scope.cancel()
            dir.deleteRecursively()
        }
    }

    private data class Download(val url: String, val origin: String?, val token: String?)

    private inner class Harness(private val dir: File, val scope: CoroutineScope) : UpdateBackend {
        val prodBuild = AppBuildInfo("0.1.0-main.48", "main", 48L, "a".repeat(40), "aaaaaaa", "")
        val devBuild = AppBuildInfo("0.1.0-dev", "dev", 0L, "dev", "dev", "")
        val prefs = TestPreferences()
        val downloads = mutableListOf<Download>()
        val progress = mutableListOf<(Long, Long) -> Boolean>()
        var checks = 0
        var now = 1_000_000_000L
        var abiSupported = true
        var apkProblem: ApkProblem? = null
        var onValidate: (File) -> Unit = {}
        var buildInfo: suspend () -> AppBuildInfo = { prodBuild }
        var checkHandler: suspend (server: String?) -> UpdateCheckOutcome = { available(fromGithub) }
        var downloadHandler: suspend (url: String, dest: File) -> Unit = { _, dest -> dest.writeBytes(payload) }
        var canInstall = false
        var controller = newController()
        val phase get() = controller.state.value.phase

        fun newController(io: CoroutineDispatcher = Dispatchers.Unconfined) = AppUpdateController(
            scope = scope,
            backend = this,
            prefs = prefs,
            cacheRoot = dir,
            ioDispatcher = io,
            clockMs = { now },
            isAbiSupported = { abiSupported },
            validateApk = { onValidate(it); apkProblem },
            canInstallPackages = { canInstall },
            fallbackBuildInfo = { prodBuild },
        )

        fun available(release: AppUpdateRelease) = UpdateCheckOutcome.Available(prodBuild, release)
        fun staged(release: AppUpdateRelease) = stagedApkFile(dir, release)
        fun stage(release: AppUpdateRelease) = staged(release).apply {
            parentFile?.mkdirs()
            writeBytes(payload)
        }
        fun restartApp() {
            controller = newController()
            start()
        }
        fun start() = controller.initialize({ null }, { NetworkState.Disconnected })
        fun check() = controller.checkForUpdates(manual = true, connection = null, network = NetworkState.Disconnected)
        fun find(release: AppUpdateRelease) {
            checkHandler = { available(release) }
            check()
        }
        suspend fun nextAction() = withTimeoutOrNull(200L) { controller.installActions.first() }

        override suspend fun currentBuildInfo() = buildInfo()

        override suspend fun checkForUpdate(
            artifactKey: String,
            serverBaseUrl: String?,
            bearerToken: String?,
            allowDevUpgrade: Boolean,
        ): UpdateCheckOutcome {
            checks++
            return checkHandler(serverBaseUrl)
        }

        override suspend fun downloadArtifact(
            release: AppUpdateRelease,
            destPath: String,
            authOrigin: String?,
            bearerToken: String?,
            onProgress: (downloadedBytes: Long, totalBytes: Long) -> Boolean,
        ) {
            downloads += Download(release.downloadUrl, authOrigin, bearerToken)
            progress += onProgress
            downloadHandler(release.downloadUrl, File(destPath))
        }
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue += block }
        fun runNext() = queue.removeFirst().run()
        fun runAll() { while (queue.isNotEmpty()) runNext() }
    }

    private class TestPreferences : UpdatePreferences {
        override var autoCheckEnabled = true
        override var lastCheckedAtMs = 0L
        override var dismissedBuildNumber: Long? = null
        override var pendingInstall: PendingInstall? = null
        override var newestSeen: AppUpdateRelease? = null
        override var rejectedApk: RejectedApk? = null
    }
}
