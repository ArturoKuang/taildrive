package com.taildrive.android

import java.io.IOException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

// UniFFI blocks the calling thread. A coroutine timeout around withContext alone would
// still wait for the native call to return. Keep one spare thread for a retry while
// a timed-out call winds down, and never queue checks behind stale requests.
internal object UpdateCheckRunner {
    private val executor = ThreadPoolExecutor(
        0, 2, 30, TimeUnit.SECONDS, SynchronousQueue(),
        { task -> Thread(task, "TailDrive-update").apply { isDaemon = true } },
    )

    suspend fun <T : Any> check(timeoutMs: Long = 20_000L, request: () -> T): T =
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<T> { continuation ->
                val future = try {
                    executor.submit {
                        continuation.resumeWith(runCatching(request))
                    }
                } catch (_: RejectedExecutionException) {
                    throw IOException("Previous update checks are still finishing. Try again shortly.")
                }
                continuation.invokeOnCancellation { future.cancel(true) }
            }
        } ?: throw IOException("Update check timed out. Check your connection and try again.")
}
