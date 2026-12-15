package com.taildrive.android

import java.io.IOException
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundSyncTest {
    private val folder = DriveItem(
        id = "folder-1",
        name = "SecondBrain",
        path = "SecondBrain",
        type = "folder",
        sizeBytes = 0L,
        updatedAt = "2026-12-14T00:00:00Z",
    )

    @Test fun offlinePinJobStateMachinePersistsAndResumesAcrossBackgroundInterruptions() {
        val queued = OfflinePinJob(
            id = "pin-1",
            account = "acct-1",
            path = folder.path,
            name = folder.name,
            isFolder = true,
            item = folder,
            createdAt = 1_700_000_000_000L,
        )
        assertTrue(queued.active)

        val scanning = queued.advance(OfflinePinEvent.StartScan)
        assertEquals(OfflinePinPhase.Scanning, scanning.phase)
        assertTrue(scanning.active)

        val midDownload = scanning.advance(OfflinePinEvent.Progress(120, 350))
        assertEquals(OfflinePinPhase.Downloading, midDownload.phase)
        assertEquals(120, midDownload.completedFiles)
        assertEquals(350, midDownload.totalFiles)

        // Background interruption returns job to Queued while preserving progress counters.
        val waiting = midDownload.advance(OfflinePinEvent.WaitForNetwork)
        assertEquals(OfflinePinPhase.Queued, waiting.phase)
        assertTrue(waiting.active)
        assertEquals(120, waiting.completedFiles)
        assertEquals(350, waiting.totalFiles)

        // JSON persistence round-trip survives process death.
        val restored = driveJson.decodeFromString<OfflinePinJob>(driveJson.encodeToString(waiting))
        assertEquals(waiting, restored)

        val failed = restored.advance(OfflinePinEvent.Fail("Temporary error"))
        assertEquals(OfflinePinPhase.Failed, failed.phase)
        assertFalse(failed.active)
        assertEquals("Temporary error", failed.errorMessage)

        val retried = failed.advance(OfflinePinEvent.Retry)
        assertEquals(OfflinePinPhase.Queued, retried.phase)
        assertTrue(retried.active)
        assertNull(retried.errorMessage)

        val done = retried.advance(OfflinePinEvent.Finish(350))
        assertEquals(OfflinePinPhase.Done, done.phase)
        assertFalse(done.active)
        assertEquals(350, done.completedFiles)
        assertEquals(350, done.totalFiles)
        // Terminal Done ignores further updates.
        assertEquals(done, done.advance(OfflinePinEvent.Progress(1, 350)))
        assertEquals(done, done.advance(OfflinePinEvent.Retry))
    }

    @Test fun backgroundRetryPolicyRetriesTransientErrorsEvenWhileTailnetReportsConnected() {
        val transientTransport = DriveFailure("ERR_NETWORK", "error decoding response body", retryable = true)
        val nonRetryableAuth = DriveFailure("ERR_UNAUTHORIZED", "Unauthorized", status = 401, retryable = false)
        val nonRetryableQuota = DriveFailure("ERR_QUOTA_EXCEEDED", "Full", status = 507, retryable = false)
        val localIo = IOException("disk full")

        // When Tailnet VPN still reports Connected, retry transient errors up to the cap.
        assertTrue(shouldRetryBackgroundFailure(transientTransport, networkConnected = true, runAttemptCount = 0, maxConnectedRetries = 8))
        assertTrue(shouldRetryBackgroundFailure(transientTransport, networkConnected = true, runAttemptCount = 7, maxConnectedRetries = 8))
        assertFalse(shouldRetryBackgroundFailure(transientTransport, networkConnected = true, runAttemptCount = 8, maxConnectedRetries = 8))

        // When Tailnet is disconnected, keep retrying regardless of attempt count.
        assertTrue(shouldRetryBackgroundFailure(transientTransport, networkConnected = false, runAttemptCount = 20, maxConnectedRetries = 8))

        // Non-retryable failures and local I/O errors fail immediately instead of spinning in background.
        assertFalse(shouldRetryBackgroundFailure(nonRetryableAuth, networkConnected = false, runAttemptCount = 0))
        assertFalse(shouldRetryBackgroundFailure(nonRetryableQuota, networkConnected = true, runAttemptCount = 0))
        assertFalse(shouldRetryBackgroundFailure(localIo, networkConnected = false, runAttemptCount = 0))
    }
}
