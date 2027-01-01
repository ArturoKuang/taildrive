package com.taildrive.android

import java.io.IOException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

// UniFFI blocks the calling thread, and a stalled native check can hold it for over a minute
// after we stop waiting. The server and GitHub use separate threads so an unreachable server
// can never use up the ones GitHub needs, and checks never queue behind stale requests.
internal class UpdateCheckRunner(serverThreads: Int = 2, githubThreads: Int = 6) {
    private val server = executor("TailDrive-update-server", serverThreads)
    private val github = executor("TailDrive-update-github", githubThreads)

    /** Tries [server] briefly, then gives [github] whatever remains of [totalTimeoutMs]. */
    suspend fun <T : Any> check(
        server: (() -> T)?,
        serverTimeoutMs: Long = SERVER_TIMEOUT_MS,
        totalTimeoutMs: Long = TOTAL_TIMEOUT_MS,
        github: () -> T,
    ): T {
        val startedAt = System.nanoTime()
        if (server != null) {
            try {
                return run(this.server, serverTimeoutMs, server)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Any server failure falls back to the signed GitHub manifest.
            }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        return run(this.github, (totalTimeoutMs - elapsedMs).coerceAtLeast(1L), github)
    }

    private suspend fun <T : Any> run(executor: ThreadPoolExecutor, timeoutMs: Long, request: () -> T): T =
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

    private fun executor(name: String, threads: Int) = ThreadPoolExecutor(
        0, threads, 30, TimeUnit.SECONDS, SynchronousQueue(),
        { task -> Thread(task, name).apply { isDaemon = true } },
    )

    private companion object {
        const val SERVER_TIMEOUT_MS = 6_000L
        const val TOTAL_TIMEOUT_MS = 20_000L
    }
}
