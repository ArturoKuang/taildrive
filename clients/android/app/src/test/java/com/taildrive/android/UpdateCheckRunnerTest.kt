package com.taildrive.android

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckRunnerTest {
    @Test
    fun timeoutReleasesTheCallerAndAllowsRetryEvenWhenNativeCodeIgnoresInterrupts() = runBlocking {
        val runner = UpdateCheckRunner()
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            val error = runCatching {
                runner.check<String>(null, totalTimeoutMs = 250L) {
                    try {
                        try {
                            release.await(5, TimeUnit.SECONDS)
                        } catch (_: InterruptedException) {
                            release.await(5, TimeUnit.SECONDS)
                        }
                        "stale"
                    } finally {
                        finished.countDown()
                    }
                }
            }.exceptionOrNull()
            assertTrue(error is IOException && error.message.orEmpty().contains("timed out"))
            assertEquals("fresh", runner.check(null, totalTimeoutMs = 2_000L) { "fresh" })
            assertEquals(1L, finished.count)
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun aStalledServerFallsBackToGithubEveryTimeItIsChecked() = runBlocking {
        val runner = UpdateCheckRunner()
        val stalled = CountDownLatch(1)
        try {
            repeat(5) {
                val result = runner.check(
                    server = { awaitIgnoringInterrupts(stalled); "server" },
                    serverTimeoutMs = 50L,
                    totalTimeoutMs = 5_000L,
                ) { "github" }
                assertEquals("github", result)
            }
        } finally {
            stalled.countDown()
        }
    }

    @Test
    fun repeatedGithubTimeoutsStillLeaveRoomForTheNextCheck() = runBlocking {
        val runner = UpdateCheckRunner()
        val stalled = CountDownLatch(1)
        try {
            repeat(4) {
                val error = runCatching {
                    runner.check<String>(null, totalTimeoutMs = 50L) { awaitIgnoringInterrupts(stalled); "late" }
                }.exceptionOrNull()
                assertTrue(error?.message.orEmpty(), error?.message.orEmpty().contains("timed out"))
            }
            assertEquals("fresh", runner.check(null, totalTimeoutMs = 5_000L) { "fresh" })
        } finally {
            stalled.countDown()
        }
    }

    private fun awaitIgnoringInterrupts(latch: CountDownLatch) {
        while (true) {
            try {
                latch.await(10, TimeUnit.SECONDS)
                return
            } catch (_: InterruptedException) {
                // Native code does not stop when its thread is interrupted.
            }
        }
    }
}
