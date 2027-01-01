package com.taildrive.android

import android.content.SharedPreferences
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
                override suspend fun deleteUnchanged(item: DriveItem): Quota = quota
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

    @Test fun legacyPersistedTransferJsonDeserializesWithSafeDefaults() {
        val legacyJson = """
            {"id":"t1","account":"acct","uri":"content://docs/1","path":"Docs/a.pdf","mime":"application/pdf","kind":"Download","size":42,"createdAt":1000,"phase":"Queued","bytes":0,"attempt":0}
        """.trimIndent()
        val parsed = driveJson.decodeFromString<Transfer>(legacyJson)
        assertEquals(DownloadTargetKind.DocumentUri, parsed.downloadTarget)
        assertFalse(parsed.stagedSource)
        assertNull(parsed.relativeDestination)
        assertEquals("content://docs/1", parsed.effectivePermissionUri)
    }

    @Test fun downloadPathHelpersSanitizeTraversalAndPreserveFolderHierarchy() {
        val (dirs, file) = sanitizeDownloadSegments("Vacation/Day 1/../pic:1?.jpg", "fallback.jpg")
        assertEquals(listOf("Vacation", "Day 1"), dirs)
        assertEquals("pic_1_.jpg", file)
        assertEquals("Download/TailDrive/Vacation/Day 1/", publicDownloadsDirectory(dirs))
        assertEquals("Download/TailDrive/", publicDownloadsDirectory(emptyList()))

        assertEquals(
            "Vacation/Day1/pic.jpg",
            relativeDownloadPath("Docs/Vacation/Day1/pic.jpg", "Docs/Vacation", selectedIsFolder = true),
        )
        assertEquals(
            "report.pdf",
            relativeDownloadPath("Docs/report.pdf", "Docs/report.pdf", selectedIsFolder = false),
        )
    }

    @Test fun transferOrderingAndSummaryPrioritizeActiveQueuedFailedThenDone() {
        val list = listOf(
            queued.copy(id = "done", phase = TransferPhase.Done, createdAt = 500),
            queued.copy(id = "failed", phase = TransferPhase.Failed, createdAt = 400),
            queued.copy(id = "q-dl", kind = TransferKind.Download, phase = TransferPhase.Queued, createdAt = 300),
            queued.copy(id = "act-up", kind = TransferKind.Upload, phase = TransferPhase.Transferring, createdAt = 200),
            queued.copy(id = "act-dl", kind = TransferKind.Download, phase = TransferPhase.Preparing, createdAt = 600),
        )
        assertEquals(listOf("act-dl", "act-up", "q-dl", "failed", "done"), list.orderedForDisplay().map { it.id })
        val summary = list.summarize()
        assertEquals(1, summary.activeUploads)
        assertEquals(1, summary.activeDownloads)
        assertEquals(0, summary.queuedUploads)
        assertEquals(1, summary.queuedDownloads)
        assertEquals(1, summary.failed)
        assertEquals(1, summary.done)
        assertEquals(3, summary.pendingTotal)
    }

    @Test fun transferStoreStagesNonPersistableUploadsAndRefCountsSharedTreePermissions() {
        val prefs = TestSharedPreferences()
        val platform = FakeTransferPlatform(persistableUris = setOf("content://docs/persistable", "content://tree/downloads"))
        var nextId = 1
        var now = 10_000L
        val store = TransferStore(prefs, platform, clock = { now++ }, idFactory = { "id-${nextId++}" })
        val conn = Connection("https://drive.example.ts.net/", "tok")

        // Mixed multi-upload: one persistable SAF URI and one non-persistable Photo Picker / Share URI.
        val uploads = store.addUploads(
            conn,
            listOf(
                PendingUploadSpec("content://docs/persistable", "Docs/a.pdf", "application/pdf", 120),
                PendingUploadSpec("content://picker/temp-photo", "Docs/b.jpg", "image/jpeg", 240),
            ),
        )
        assertEquals(2, uploads.size)
        assertFalse(uploads[0].stagedSource)
        assertEquals("content://docs/persistable", uploads[0].effectivePermissionUri)
        assertTrue(uploads[1].stagedSource)
        assertEquals("file:///staged/id-2.stage", uploads[1].uri)
        assertNull(uploads[1].effectivePermissionUri)
        assertEquals(listOf("content://docs/persistable" to TransferStore.GRANT_READ), platform.takenPermissions)

        // Batch multi-download into one SAF DocumentTree takes tree permission once and holds it until last finishes.
        val treeDownloads = store.addDownloads(
            conn,
            listOf(
                PendingDownloadSpec("Docs/x.txt", "text/plain", 10, DownloadTargetKind.DocumentTree, uri = "content://tree/downloads", relativeDestination = "x.txt", permissionUri = "content://tree/downloads"),
                PendingDownloadSpec("Docs/y.txt", "text/plain", 20, DownloadTargetKind.DocumentTree, uri = "content://tree/downloads", relativeDestination = "y.txt", permissionUri = "content://tree/downloads"),
            ),
        )
        assertEquals(2, treeDownloads.size)
        assertEquals(1, platform.takenPermissions.count { it.first == "content://tree/downloads" })

        // PublicDownloads takes zero URI permissions.
        val publicDownloads = store.addDownloads(
            conn,
            listOf(PendingDownloadSpec("Docs/z.txt", "text/plain", 30, DownloadTargetKind.PublicDownloads, relativeDestination = "z.txt")),
        )
        assertEquals(1, publicDownloads.size)
        assertNull(publicDownloads.single().effectivePermissionUri)

        // Finishing the first tree download must NOT release the shared tree permission yet.
        store.update(treeDownloads[0].id, TransferEvent.Start)
        store.update(treeDownloads[0].id, TransferEvent.Finish)
        assertTrue(platform.releasedPermissions.none { it.first == "content://tree/downloads" })

        // Cancelling the second tree download releases the shared tree permission.
        assertNotEquals(null, store.cancel(treeDownloads[1].id))
        assertEquals(1, platform.releasedPermissions.count { it.first == "content://tree/downloads" })

        // Failing, retrying all failed, finishing staged upload, and clearing completed entries.
        store.update(uploads[0].id, TransferEvent.Start)
        store.update(uploads[0].id, TransferEvent.Fail("ERR_NETWORK", "Lost connection"))
        val requeued = store.retryAllFailed(conn.accountKey)
        assertEquals(listOf(uploads[0].id), requeued.map { it.id })
        assertEquals(TransferPhase.Queued, requeued.single().phase)

        store.update(uploads[1].id, TransferEvent.Start)
        store.update(uploads[1].id, TransferEvent.Finish)
        assertEquals(listOf("file:///staged/id-2.stage"), platform.deletedStagedFiles)

        val cleared = store.clearCompleted(conn.accountKey)
        assertEquals(2, cleared) // treeDownloads[0] + uploads[1]
        assertTrue(store.entries.value.none { it.phase == TransferPhase.Done })

        val cancelledAll = store.cancelAllPending(conn.accountKey)
        assertEquals(2, cancelledAll.size) // uploads[0] + publicDownloads[0]
        assertTrue(store.entries.value.isEmpty())
        assertEquals(1, platform.releasedPermissions.count { it.first == "content://docs/persistable" })
    }

    @Test fun uploadToDriveTreatsMissingSubfolder404AsEmptySiblings() = runBlocking {
        val dir = Files.createTempDirectory("td-nested-upload").toFile()
        try {
            val file = File(dir, "sunset.jpg").apply { writeText("photo-bytes") }
            val source = UploadSource(file, sha256(file.inputStream()), "image/jpeg")
            val quota = Quota(0, 10_000, 10_000, "ok")
            var uploadedPath: String? = null
            val repo = object : TailDriveRepository {
                override suspend fun health(): Health = Health("macmini-ci", quota)
                override suspend fun list(path: String, cursor: String?): FilePage {
                    throw DriveFailure("ERR_NOT_FOUND", "folder does not exist", status = 404)
                }
                override suspend fun createFolder(path: String): DriveItem = error("unused")
                override suspend fun delete(path: String, recursive: Boolean): Quota = quota
                override suspend fun deleteUnchanged(item: DriveItem): Quota = quota
                override suspend fun share(path: String): ShareLink = error("unused")
                override suspend fun upload(
                    path: String,
                    source: UploadSource,
                    progress: (TransferProgress) -> Unit,
                    ifMatch: String?,
                ): UploadResult {
                    uploadedPath = path
                    return UploadResult(
                        DriveItem("f1", "sunset.jpg", path, "file", source.digest.bytes, source.mime, source.digest.hex, "2026-12-14T00:00:00Z"),
                        quota,
                    )
                }
                override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) = Unit
            }

            val item = uploadToDrive(repo, "Trips/Day1/sunset.jpg", source, "tag", {}, coordinator = TransferCoordinator())
            assertEquals("Trips/Day1/sunset.jpg", uploadedPath)
            assertEquals("Trips/Day1/sunset.jpg", item.path)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class FakeTransferPlatform(private val persistableUris: Set<String>) : TransferPlatform {
        val takenPermissions = mutableListOf<Pair<String, Int>>()
        val releasedPermissions = mutableListOf<Pair<String, Int>>()
        val deletedStagedFiles = mutableListOf<String>()

        override fun takePermission(uri: String, flags: Int): Boolean {
            if (uri !in persistableUris) return false
            takenPermissions += uri to flags
            return true
        }

        override fun releasePermission(uri: String, flags: Int) {
            releasedPermissions += uri to flags
        }

        override fun stageUpload(uri: String, id: String): String = "file:///staged/$id.stage"

        override fun deleteStagedFile(uri: String) {
            deletedStagedFiles += uri
        }
    }

    private class TestSharedPreferences : SharedPreferences {
        private val values = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) =
                apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = REMOVED }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) values.clear()
                for ((key, value) in pending) {
                    if (value === REMOVED) values.remove(key) else values[key] = value
                }
            }
        }
        private companion object { val REMOVED = Any() }
    }
}
