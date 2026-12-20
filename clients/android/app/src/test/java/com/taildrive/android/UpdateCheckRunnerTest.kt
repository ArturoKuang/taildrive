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
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        try {
            val error = runCatching {
                UpdateCheckRunner.check(250L) {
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
            assertEquals("fresh", UpdateCheckRunner.check(2_000L) { "fresh" })
            assertEquals(1L, finished.count)
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
    }
}
