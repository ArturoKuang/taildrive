package com.taildrive.android

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferQueueTest {
    private val queued = Transfer("transfer", "account", "content://docs/photo",
        "Camera/photo.jpg", "image/jpeg", TransferKind.Upload, size = 100)

    @Test fun checksumFailureCanBeRehashedWithTheSamePersistedDocument() {
        val preparing = queued.advance(TransferEvent.Start)
        assertEquals(TransferPhase.Preparing, preparing.phase)
        val sending = preparing.advance(TransferEvent.Update(TransferProgress.Bytes(30, 100)))
        assertEquals(TransferPhase.Transferring, sending.phase)
        assertEquals(30L, sending.bytes)
        val waiting = sending.advance(TransferEvent.Update(TransferProgress.Backoff(1)))
        assertEquals(TransferPhase.Backoff, waiting.phase)
        assertEquals(1, waiting.attempt)
        val failure = waiting.advance(TransferEvent.Fail("ERR_CHECKSUM_MISMATCH", "Hash differs"))
        assertEquals(TransferPhase.Failed, failure.phase)
        assertTrue(failure.needsRehash)
        assertFalse(failure.pending)

        val restored = driveJson.decodeFromString<Transfer>(driveJson.encodeToString(failure))
        val requeued = restored.advance(TransferEvent.Retry)
        assertEquals(queued, requeued)
        assertNull(requeued.errorCode)
        val done = requeued.advance(TransferEvent.Start).advance(TransferEvent.Finish)
        assertEquals(TransferPhase.Done, done.phase)
        assertEquals(100L, done.bytes)
        assertFalse(done.pending)
        assertEquals(done, done.advance(TransferEvent.Retry))
        assertEquals(done, done.advance(TransferEvent.Update(TransferProgress.Bytes(0, 100))))
    }

    @Test fun networkLossReturnsActiveDownloadToThePersistentQueue() {
        val active = queued.copy(kind = TransferKind.Download, size = -1)
            .advance(TransferEvent.Start).advance(TransferEvent.Update(TransferProgress.Bytes(14, 80)))
        val waiting = active.advance(TransferEvent.WaitForNetwork)
        assertEquals(TransferPhase.Queued, waiting.phase)
        assertEquals(active.uri, waiting.uri)
        assertEquals(0L, waiting.bytes)
        assertEquals(80L, waiting.size)
        assertTrue(waiting.pending)
        assertEquals(waiting, waiting.advance(TransferEvent.Update(TransferProgress.Bytes(90, 100))))
    }

    @Test fun coordinatorRunsParallelUploadsResolvesSamePathCollisionsAndAllowsFullDuplexDownloads() = runBlocking {
        val dir = Files.createTempDirectory("td-parallel-android").toFile()
        try {
            val activeUploads = AtomicInteger(0)
            val maxUploads = AtomicInteger(0)
            val activeDownloads = AtomicInteger(0)
            val maxDownloads = AtomicInteger(0)
            val fullDuplexOverlaps = AtomicInteger(0)
            val quota = Quota(0, 100_000_000, 100_000_000, "ok")

            val repo = object : TailDriveRepository {
                override suspend fun health(): Health = Health("macmini-ci", quota)
                override suspend fun list(path: String, cursor: String?): FilePage = FilePage(emptyList(), null)
                override suspend fun createFolder(path: String): DriveItem = error("unused")
                override suspend fun delete(path: String, recursive: Boolean): Quota = quota
                override suspend fun share(path: String): ShareLink = error("unused")
                override suspend fun upload(
                    path: String,
                    source: UploadSource,
                    progress: (TransferProgress) -> Unit,
                    ifMatch: String?,
                ): UploadResult {
                    val cur = activeUploads.incrementAndGet()
                    maxUploads.accumulateAndGet(cur, ::maxOf)
                    if (activeDownloads.get() > 0) fullDuplexOverlaps.incrementAndGet()
                    delay(80)
                    if (activeDownloads.get() > 0) fullDuplexOverlaps.incrementAndGet()
                    activeUploads.decrementAndGet()
                    val item = DriveItem("id-$path", path.substringAfterLast('/'), path, "file",
                        source.digest.bytes, source.mime, source.digest.hex, "2026-12-13T00:00:00Z")
                    return UploadResult(item, quota)
                }

                override suspend fun download(
                    path: String,
                    destination: File,
                    progress: (TransferProgress) -> Unit,
                ) {
                    val cur = activeDownloads.incrementAndGet()
                    maxDownloads.accumulateAndGet(cur, ::maxOf)
                    if (activeUploads.get() > 0) fullDuplexOverlaps.incrementAndGet()
                    delay(80)
                    if (activeUploads.get() > 0) fullDuplexOverlaps.incrementAndGet()
                    destination.writeText("content-$path")
                    activeDownloads.decrementAndGet()
                }
            }

            fun makeSource(name: String, body: String): UploadSource {
                val file = File(dir, name).apply { writeText(body) }
                return UploadSource(file, sha256(file.inputStream()), "text/plain")
            }

            val coordinator = TransferCoordinator(maxUploads = 4, maxDownloads = 4)
            val s1 = makeSource("a.txt", "alpha")
            val s2 = makeSource("b.txt", "beta")
            val s3 = makeSource("c.txt", "gamma")
            val s4 = makeSource("d.txt", "delta")

            // Launch 4 uploads (2 colliding on the exact same path) AND 3 downloads simultaneously!
            val uploadJobs = listOf(
                async(Dispatchers.IO) {
                    coordinator.uploadPermits.withPermit {
                        uploadToDrive(repo, "Camera Uploads/dup.txt", s1, "tag1", {}, emptyList(), coordinator)
                    }
                },
                async(Dispatchers.IO) {
                    coordinator.uploadPermits.withPermit {
                        uploadToDrive(repo, "Camera Uploads/dup.txt", s2, "tag2", {}, emptyList(), coordinator)
                    }
                },
                async(Dispatchers.IO) {
                    coordinator.uploadPermits.withPermit {
                        uploadToDrive(repo, "Camera Uploads/other1.txt", s3, "tag3", {}, emptyList(), coordinator)
                    }
                },
                async(Dispatchers.IO) {
                    coordinator.uploadPermits.withPermit {
                        uploadToDrive(repo, "Camera Uploads/other2.txt", s4, "tag4", {}, emptyList(), coordinator)
                    }
                },
            )
            val downloadJobs = (1..3).map { idx ->
                async(Dispatchers.IO) {
                    coordinator.downloadPermits.withPermit {
                        val dest = File(dir, "dl-$idx.txt")
                        repo.download("remote/file-$idx.txt", dest)
                        dest.readText()
                    }
                }
            }

            val uploadedItems = uploadJobs.awaitAll()
            val downloadedBodies = downloadJobs.awaitAll()

            assertTrue("expected parallel uploads to overlap (max=${maxUploads.get()})", maxUploads.get() >= 2)
            assertTrue("expected parallel downloads to overlap (max=${maxDownloads.get()})", maxDownloads.get() >= 2)
            assertTrue("expected full-duplex upload/download overlap", fullDuplexOverlaps.get() >= 1)
            // The two colliding uploads to `Camera Uploads/dup.txt` must have received distinct paths!
            assertNotEquals(uploadedItems[0].path, uploadedItems[1].path)
            assertEquals(4, uploadedItems.map { it.path }.toSet().size)
            assertEquals(listOf("content-remote/file-1.txt", "content-remote/file-2.txt", "content-remote/file-3.txt"), downloadedBodies)
        } finally {
            dir.deleteRecursively()
        }
    }
}
