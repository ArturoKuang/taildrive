package com.taildrive.android

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The server refuses a file that changes while it is being sent with 409 ERR_SOURCE_CHANGED. */
class ChangingFileUploadTest : OfflineSyncTestCase() {
    private val sent = mutableListOf<String>()

    private fun sourceChanged() =
        DriveFailure("ERR_SOURCE_CHANGED", "The file changed while it was being uploaded.", 409, retryable = true)

    /** Edits [path] during each of the first [times] uploads of it. */
    private fun edits(path: String, times: Int) = object : TailDriveRepository by repo {
        override suspend fun upload(
            path: String,
            source: UploadSource,
            progress: (TransferProgress) -> Unit,
            ifMatch: String?,
        ): UploadResult {
            assertEquals("$path was sent with an old hash", source.file.digest(), source.digest)
            if (path == busyPath) {
                sent += source.file.readText()
                if (sent.size <= times) {
                    source.file.appendText(" +${sent.size}")
                    throw sourceChanged()
                }
            }
            return repo.upload(path, source, progress, ifMatch)
        }

        private val busyPath = path
    }

    @Test
    fun oneEditDuringAnUploadIsUploadedInTheSameSync() = runBlocking {
        seedNotes()
        pin("Notes")
        File(shared, "Notes/top.md").writeText("Top v2")
        File(shared, "Notes/new.md").writeText("new")
        val engine = OfflineSyncEngine(store, cacheDir)
        val summary = engine.syncAccount("acct", edits("Notes/top.md", times = 1))
        assertEquals(OfflineSyncSummary(uploaded = 2), summary)
        assertEquals(listOf("Top v2", "Top v2 +1"), sent)
        assertEquals("Top v2 +1", repo.readText("Notes/top.md"))
        assertNull(engine.states.value.getValue("acct").lastError)
        assertEquals(OfflineSyncSummary(), sync())
    }

    @Test
    fun aFileThatKeepsChangingIsReportedAndEverythingElseSyncs() = runBlocking {
        seedNotes()
        repo.putFolder("Zoo")
        repo.putFile("Zoo/a.md", "a")
        pin("Notes")
        pin("Zoo")
        for (path in listOf("Notes/top.md", "Notes/recording.log")) {
            sent.clear()
            File(shared, path).writeText("started")
            File(shared, "Notes/Daily/new.md").writeText("new for $path")
            repo.putFile("Notes/Daily/0.md", "from the Mac for $path")
            repo.putFile("Notes/Daily/gone.md", "gone")
            sync(edits(path, times = 99))
            assertTrue(File(shared, "Notes/Daily/gone.md").delete())
            File(shared, "Zoo/a.md").writeText("a for $path")

            val engine = OfflineSyncEngine(store, cacheDir)
            val summary = engine.syncAccount("acct", edits(path, times = 99))
            assertEquals(1, summary.deletedRemote)
            assertEquals(0, summary.conflicts)
            assertEquals(
                "1 item could not be synced. $path: The file keeps changing. TailDrive uploads it once that stops.",
                engine.states.value.getValue("acct").lastError,
            )
            assertEquals("new for $path", repo.readText("Notes/Daily/new.md"))
            assertEquals("from the Mac for $path", File(shared, "Notes/Daily/0.md").readText())
            assertEquals("a for $path", repo.readText("Zoo/a.md"))
            assertFalse(repo.exists("Notes/Daily/gone.md"))
            assertTrue(shared.walkTopDown().none { "(conflict" in it.name })

            // It is uploaded once it is left alone.
            assertEquals(OfflineSyncSummary(uploaded = 1), sync())
            assertEquals(File(shared, path).readText(), repo.readText(path))
        }
    }

    @Test
    fun aSinglePinnedFileThatChangesDoesNotStopTheOthers() = runBlocking {
        for (name in listOf("a.md", "b.md")) {
            repo.putFile(name, "v1")
            val item = repo.find(name)!!
            val download = File(cacheDir, name)
            repo.download(name, download)
            store.installPinnedFile("acct", item, download)
        }
        File(shared, "a.md").writeText("a v2")
        File(shared, "b.md").writeText("b v2")
        assertEquals(OfflineSyncSummary(uploaded = 2), sync(edits("a.md", times = 1)))
        assertEquals("a v2 +1", repo.readText("a.md"))

        File(shared, "a.md").writeText("a v3")
        File(shared, "b.md").writeText("b v3")
        sent.clear()
        val summary = sync(edits("a.md", times = 99))
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.conflicts)
        assertEquals(
            listOf("a.md: The file keeps changing. TailDrive uploads it once that stops."), summary.problems,
        )
        assertEquals("b v3", repo.readText("b.md"))
        assertEquals("a v2 +1", repo.readText("a.md"))
        assertEquals(OfflineSyncSummary(uploaded = 1), sync())
    }

    @Test
    fun aFileEditedJustBeforeItsUploadIsNotTakenForAConflict() = runBlocking {
        seedNotes()
        pin("Notes")
        val top = File(shared, "Notes/top.md")
        top.writeText("Top v2")
        // The core reads the file after the engine did, so the server gets, and confirms, the newer text.
        repo.onBeforeUpload = { top.writeText("Top v3") }
        val afterUpload = object : TailDriveRepository by repo {
            override suspend fun upload(
                path: String,
                source: UploadSource,
                progress: (TransferProgress) -> Unit,
                ifMatch: String?,
            ): UploadResult = repo.upload(path, source, progress, ifMatch).also {
                if (top.readText() == "Top v3") top.writeText("Top v4")
            }
        }
        val summary = sync(afterUpload)
        assertEquals(0, summary.conflicts)
        assertEquals("Top v4", repo.readText("Notes/top.md"))
        assertEquals(OfflineSyncSummary(), sync())
        assertEquals(3, repo.listAll("Notes").size)
    }

    @Test
    fun aFileEditedAgainDuringARefusedUploadIsSettledInTheSameSync() = runBlocking {
        seedNotes()
        pin("Notes")
        val top = File(shared, "Notes/top.md")
        top.writeText("Top v2")
        repo.onBeforeUpload = { path ->
            top.writeText("Top v3")
            repo.putFile(path, "Top from the Mac")
        }
        val summary = sync()
        assertEquals(OfflineSyncSummary(uploaded = 1, downloaded = 1, conflicts = 1), summary)
        assertEquals("Top from the Mac", repo.readText("Notes/top.md"))
        assertEquals("Top from the Mac", top.readText())
        val copy = repo.listAll("Notes").single { "(conflict" in it.name }
        assertEquals("Top v3", repo.readText(copy.path))
    }

    @Test
    fun theIndexForgetsAFileBeforeItMovesToAConflictCopy() = runBlocking {
        seedNotes()
        pin("Notes")
        val folder = File(shared, "Notes")
        File(folder, "top.md").writeText("Top from the phone")
        repo.putFile("Notes/top.md", "Top from the Mac")
        // The move fails. After a crash in the same place, the file would be missing instead.
        assertTrue(folder.setWritable(false))
        assertEquals(1, sync().skippedErrors)
        assertFalse(openStore().load("acct").syncedFiles.containsKey("Notes/top.md"))

        assertTrue(folder.setWritable(true))
        assertEquals(1, sync().conflicts)
        assertEquals("Top from the Mac", File(folder, "top.md").readText())
        assertEquals(1, repo.listAll("Notes").count { "(conflict" in it.name && repo.readText(it.path) == "Top from the phone" })
    }

    @Test
    fun aRetryNeverSendsAChangedFileAgain() = runBlocking {
        val file = File(cacheDir, "note.md")
        suspend fun upload(failures: Int, betweenTries: () -> Unit): Result<UploadResult> {
            file.writeText("v1")
            sent.clear()
            return runCatching {
                repo.uploadWithRetries("note.md", UploadSource(file, file.digest(), null), {}, { betweenTries() }) {
                    sent += file.readText()
                    if (sent.size <= failures) throw DriveFailure("ERR_NETWORK", "The connection dropped.", retryable = true)
                    repo.upload("note.md", UploadSource(file, file.digest(), null), {}, repo.etag("note.md"))
                }
            }
        }

        val changed = upload(failures = 1) { file.writeText("v2") }.exceptionOrNull() as DriveFailure
        assertTrue(changed.isSourceChanged)
        assertFalse(changed.isLostRace)
        assertEquals(listOf("v1"), sent)
        assertFalse(repo.exists("note.md"))

        assertTrue(upload(failures = 2) {}.isSuccess)
        assertEquals(listOf("v1", "v1", "v1"), sent)
        assertEquals("v1", repo.readText("note.md"))

        // The first try arrived, only its answer was lost.
        repo.remove("note.md")
        assertTrue(upload(failures = 1) { repo.putFile("note.md", "v1") }.isSuccess)
        assertEquals(listOf("v1"), sent)
    }

    @Test
    fun aChangedFileIsNotRetriedOrTakenForALostRaceInManualUploads() = runBlocking {
        val file = File(cacheDir, "photo.jpg").apply { writeText("photo") }
        var calls = 0
        val busy = object : TailDriveRepository by repo {
            override suspend fun upload(
                path: String,
                source: UploadSource,
                progress: (TransferProgress) -> Unit,
                ifMatch: String?,
            ): UploadResult = retryTransfer(progress, pause = {}) {
                calls++
                throw sourceChanged()
            }
        }
        val failure = runCatching {
            uploadToDrive(busy, "photo.jpg", UploadSource(file, file.digest(), null), "tag", {})
        }.exceptionOrNull() as DriveFailure
        assertTrue(failure.isSourceChanged)
        assertEquals(1, calls)
        // The worker starts over from the original file, with a new hash.
        assertTrue(shouldRetryBackgroundFailure(failure, networkConnected = true, runAttemptCount = 0))
    }
}
