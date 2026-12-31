package com.taildrive.android

import com.taildrive.android.OfflineMirrorAndSyncTest.InMemoryTailDriveRepository
import com.taildrive.ffi.DeleteResponse
import com.taildrive.ffi.FfiException
import com.taildrive.ffi.FileItem
import com.taildrive.ffi.FileType
import com.taildrive.ffi.HealthResponse
import com.taildrive.ffi.ListFilesResponse
import com.taildrive.ffi.NoHandle
import com.taildrive.ffi.QuotaInfo
import com.taildrive.ffi.QuotaStatus
import com.taildrive.ffi.SyncMode
import com.taildrive.ffi.TailDriveFfiClient
import com.taildrive.ffi.TransferObserver
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The server may save an upload that the app has just cancelled. */
class CancelledUploadTest : OfflineSyncTestCase() {
    private val opened = mutableListOf<FakeNativeClient>()
    private val connection = Connection.parse("http://100.64.0.1:8787", "token")
    private val sessions = ConnectionSessions<TailDriveFfiClient> { FakeNativeClient(repo).also { opened += it } }
    private val native get() = NativeTailDriveRepository(connection, sessions)
    private val client get() = opened.single()

    /** Cancels [action] while it uploads [path], and returns once it has ended. */
    private suspend fun cancelDuringUpload(
        path: String,
        outcome: Outcome,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        whileSending: () -> Unit = {},
        action: suspend () -> Unit,
    ) {
        native.health()
        cancelWhen(client.interruptUpload(path, outcome), dispatcher, whileSending, action)
    }

    private suspend fun cancelWhen(
        sending: CompletableDeferred<Unit>,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        whileSending: () -> Unit = {},
        action: suspend () -> Unit,
    ) {
        val job = CoroutineScope(dispatcher).launch { action() }
        withTimeout(10_000) {
            sending.await()
            whileSending()
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
    }

    private fun source(file: File) = UploadSource(file, file.digest(), "text/markdown")

    @Test
    fun aCancelledCallerStillGetsAnUploadThatWasSaved() = runBlocking {
        val file = File(tempRoot, "a.md").apply { writeText("content") }
        for (dispatcher in listOf(Dispatchers.Default, Dispatchers.IO, Dispatchers.Unconfined)) {
            val path = "$dispatcher.md"
            var result: UploadResult? = null
            cancelDuringUpload(path, Outcome.Saved, dispatcher) { result = native.upload(path, source(file), {}) }
            assertEquals("$dispatcher", repo.etag(path), result?.item?.etag)
        }
    }

    @Test
    fun aCancelledUploadThatWasNotSavedStaysCancelled() = runBlocking {
        val file = File(tempRoot, "a.md").apply { writeText("content") }
        var result: UploadResult? = null
        cancelDuringUpload("a.md", Outcome.NotSaved) { result = native.upload("a.md", source(file), {}) }
        assertNull(result)
        assertFalse(repo.exists("a.md"))
        // An upload that starts after the cancel never reaches the native client.
        val job = CoroutineScope(Dispatchers.Default).launch {
            cancel()
            native.upload("late.md", source(file), {})
        }
        job.join()
        assertEquals(listOf("a.md"), client.uploads)
    }

    private fun phone(path: String) = File(shared, path)

    private fun conflictCopies() = shared.walk().filter { "conflict" in it.name }.toList()

    private suspend fun seedPinnedNotes() {
        seedNotes()
        pin("Notes", native)
    }

    @Test
    fun anUploadThatFinishedAfterTheCancelIsRecordedAtOnce() = runBlocking {
        seedPinnedNotes()
        phone("Notes/top.md").writeText("Top v2")
        cancelDuringUpload("Notes/top.md", Outcome.Saved) { sync(native) }
        val recorded = store.load("acct").syncedFiles.getValue("Notes/top.md")
        assertEquals("Top v2", repo.readText("Notes/top.md"))
        assertEquals(phone("Notes/top.md").digest().hex, recorded.sha256)
        assertEquals(repo.etag("Notes/top.md"), recorded.etag)
        assertEquals(emptySet<String>(), store.load("acct").unconfirmedUploads.keys)
        assertEquals(OfflineSyncSummary(), sync(native))
    }

    @Test
    fun anEditAfterACancelledUploadIsNoConflict() = runBlocking {
        seedPinnedNotes()
        for (outcome in Outcome.entries) {
            for (path in listOf("Notes/top.md", "Notes/new $outcome.md")) {
                phone(path).writeText("first $outcome")
                cancelDuringUpload(path, outcome) { sync(native) }
                phone(path).writeText("second $outcome")
                // The app may have been killed in between.
                store = openStore()
                assertEquals("$path $outcome", OfflineSyncSummary(uploaded = 1), sync(native))
                assertEquals("second $outcome", repo.readText(path))
                assertEquals(OfflineSyncSummary(), sync(native))
            }
        }
        assertEquals(emptyList<File>(), conflictCopies())
        assertEquals("the client stayed open", 1, opened.size)
    }

    @Test
    fun aFileDeletedAfterACancelledUploadStaysDeleted() = runBlocking {
        seedPinnedNotes()
        for (outcome in listOf(Outcome.Saved, Outcome.SavedButNotKnown)) {
            for (path in listOf("Notes/Daily/1.md", "Notes/new.md")) {
                repo.putFile("Notes/Daily/1.md", "Note 1")
                sync(native)
                phone(path).writeText("first $outcome")
                cancelDuringUpload(path, outcome) { sync(native) }
                assertTrue(phone(path).delete())
                assertEquals("$path $outcome", 1, sync(native).deletedRemote)
                assertFalse(repo.exists(path))
                assertFalse(phone(path).exists())
            }
        }
    }

    @Test
    fun anotherDevicesVersionAfterACancelledUploadIsStillKept() = runBlocking {
        seedPinnedNotes()
        phone("Notes/top.md").writeText("phone 1")
        cancelDuringUpload("Notes/top.md", Outcome.SavedButNotKnown) { sync(native) }
        repo.putFile("Notes/top.md", "mac")
        phone("Notes/top.md").writeText("phone 2")
        assertEquals(1, sync(native).conflicts)
        assertEquals("mac", repo.readText("Notes/top.md"))
        assertEquals("phone 2", conflictCopies().single().readText())

        // It wrote what this phone had sent, but only after this phone had seen something else.
        repo.putFile("Notes/top.md", "phone 1")
        assertEquals(1, sync(native).downloaded)
        assertEquals("phone 1", phone("Notes/top.md").readText())
    }

    @Test
    fun anUploadThatArrivesDuringTheNextOneIsNoConflict() = runBlocking {
        seedPinnedNotes()
        for (path in listOf("Notes/top.md", "Notes/new.md")) {
            phone(path).writeText("first")
            cancelDuringUpload(path, Outcome.NotSaved) { sync(native) }
            phone(path).writeText("second")
            repo.onBeforeUpload = { repo.putFile(path, "first") }
            assertEquals(OfflineSyncSummary(uploaded = 1), sync(native))
            assertEquals("second", repo.readText(path))
        }
        assertEquals(emptyList<File>(), conflictCopies())
    }

    @Test
    fun onlyUploadsWithoutAnAnswerAreRemembered() = runBlocking {
        seedPinnedNotes()
        // In no fixed order, the server refuses one file, and the next is cancelled before the last starts.
        val files = List(3) { "Notes/new $it.md" }.onEach { phone(it).writeText(it) }
        val sending = CompletableDeferred<Unit>()
        native.health()
        repo.onBeforeUpload = { path ->
            (files - path).forEach { client.interruptUpload(it, Outcome.NotSaved, sending) }
            throw DriveFailure("ERR_FORBIDDEN", "Not allowed.", 403)
        }
        var whileSending = emptySet<String>()
        cancelWhen(sending, whileSending = { whileSending = store.load("acct").unconfirmedUploads.keys }) {
            OfflineSyncEngine(store, cacheDir, TransferCoordinator(maxUploads = 1)).syncAccount("acct", native)
        }
        val (refused, cancelled) = client.uploads
        val waiting = (files - refused - cancelled).single()
        assertEquals("a refusal settles an upload at once", setOf(cancelled, waiting), whileSending)
        assertEquals(setOf(cancelled), store.load("acct").unconfirmedUploads.keys)

        // So the same content from another device is not taken for an upload of this phone.
        for (path in listOf(refused, waiting)) {
            repo.putFile(path, path)
            assertTrue(phone(path).delete())
        }
        assertEquals(OfflineSyncSummary(uploaded = 1, downloaded = 2), sync(native))
        for (path in listOf(refused, waiting)) {
            assertEquals(path, phone(path).readText())
            assertEquals(path, repo.readText(path))
        }
    }

    @Test
    fun aLaterFileWithTheSameContentIsNotTakenForTheCancelledUpload() = runBlocking {
        seedPinnedNotes()
        phone("Notes/new.md").writeText("same")
        cancelDuringUpload("Notes/new.md", Outcome.NotSaved) { sync(native) }
        assertTrue(phone("Notes/new.md").delete())
        assertEquals(OfflineSyncSummary(), sync(native))
        repo.putFile("Notes/new.md", "same")
        assertEquals(OfflineSyncSummary(downloaded = 1), sync(native))
        assertEquals("same", phone("Notes/new.md").readText())
    }

    /**
     * After an upload that never arrived, another device writes the same content. The phone was offline
     * for [minutes], and sees that only now.
     */
    private suspend fun meetTheSameContent(path: String, minutes: Int) {
        phone(path).writeText("same")
        cancelDuringUpload(path, Outcome.NotSaved) { sync(native) }
        repo.putFile(path, "same")
        elapsedMs += minutes * 60_000L
    }

    @Test
    fun anOldUploadWithoutAnAnswerIsNotTakenForAnotherDevicesFile() = runBlocking {
        seedPinnedNotes()
        // The last one is a clock that was set back.
        for (minutes in listOf(16, 24 * 60, -5)) {
            for (syncedBefore in listOf(true, false)) {
                val case = "$minutes, $syncedBefore"
                val deleted = "Notes/deleted $case.md"
                val edited = "Notes/edited $case.md"
                if (syncedBefore) listOf(deleted, edited).forEach { repo.putFile(it, "v1") }
                sync(native)

                meetTheSameContent(deleted, minutes)
                assertTrue(phone(deleted).delete())
                assertEquals(case, OfflineSyncSummary(downloaded = 1), sync(native))
                assertEquals("same", repo.readText(deleted))
                assertEquals("same", phone(deleted).readText())

                meetTheSameContent(edited, minutes)
                phone(edited).writeText("edited here")
                assertEquals(case, 1, sync(native).conflicts)
                assertEquals("same", repo.readText(edited))
                assertEquals("edited here", conflictCopies().single { it.name.startsWith("edited $case") }.readText())
            }
        }
    }

    @Test
    fun anUploadIsNoLongerThisPhonesOwnOnceBothSidesAgree() = runBlocking {
        seedPinnedNotes()
        meetTheSameContent("Notes/top.md", 0)
        assertEquals(OfflineSyncSummary(), sync(native))
        phone("Notes/top.md").writeText("next")
        assertEquals(1, sync(native).uploaded)
        repo.putFile("Notes/top.md", "same")
        assertTrue(phone("Notes/top.md").delete())
        assertEquals(OfflineSyncSummary(downloaded = 1), sync(native))
        assertEquals("same", repo.readText("Notes/top.md"))
    }

    @Test
    fun anOldUploadOfASingleOfflineFileIsNotTakenForAnotherDevicesVersion() = runBlocking {
        repo.putFile("Single.md", "v1")
        val item = native.listAll("").single()
        store.installPinnedFile("acct", item, File(tempRoot, "dl").apply { writeText("v1") })
        meetTheSameContent("Single.md", 16)
        phone("Single.md").writeText("edited here")
        assertEquals(1, sync(native).conflicts)
        assertEquals("same", repo.readText("Single.md"))
        assertEquals("edited here", conflictCopies().single().readText())
    }

    @Test
    fun aRefusedUploadOfASingleOfflineFileIsForgottenAtOnce() = runBlocking {
        repo.putFile("Single.md", "v1")
        val item = native.listAll("").single()
        store.installPinnedFile("acct", item, File(tempRoot, "dl").apply { writeText("v1") })
        phone("Single.md").writeText("same")
        repo.onBeforeUpload = { throw DriveFailure("ERR_FORBIDDEN", "Not allowed.", 403) }
        assertEquals(1, sync(native).skippedErrors)
        repo.putFile("Single.md", "same")
        phone("Single.md").writeText("edited here")
        assertEquals(1, sync(native).conflicts)
        assertEquals("same", repo.readText("Single.md"))
    }

    @Test
    fun aFolderSetAsideTakesItsUnansweredUploadsAlong() = runBlocking {
        val refusedName = "Notes/Daily/10am?.md"
        val new = "Notes/Daily/new.md"
        val daily = List(3) { "Notes/Daily/$it.md" }
        seedNotes()
        repo.putFile(refusedName, "v1")
        pin("Notes", native)
        phone(new).writeText("same")
        cancelDuringUpload(new, Outcome.NotSaved) { sync(native) }
        // Files that cannot be read cannot be compared, so their uploads stay open.
        val unreadable = listOf(refusedName, new)
        unreadable.forEach { assertTrue(store.mirrorTarget("acct", it).setReadable(false)) }
        (daily + refusedName).forEach(repo::remove)
        repo.putFile("Notes/Daily", "a file now")
        // Another device soon brings the folder back, with the very content this phone had tried to upload.
        var passes = 0
        repo.onBeforeList = {
            if (it == "Notes" && ++passes == 2) {
                repo.putFolder("Notes/Daily")
                (daily + unreadable).forEach { path -> repo.putFile(path, "same") }
                shared.walk().filter(File::isFile).forEach { file -> file.setReadable(true) }
            }
        }
        val first = sync(native)
        assertEquals(1, first.conflicts)
        assertEquals(0, first.deletedRemote + List(3) { sync(native).deletedRemote }.sum())
        assertEquals("same", repo.readText(new))
        val copy = repo.listAll("Notes").single { it.isFolder && "(conflict" in it.name }
        assertEquals("v1", repo.readText("${copy.path}/10am?.md"))
        assertEquals("same", repo.readText("${copy.path}/new.md"))
    }

    @Test
    fun theAgeOfAnUploadCountsFromItsEnd() = runBlocking {
        seedPinnedNotes()
        repo.putFile("Single.md", "v1")
        val item = native.listAll("").single { it.path == "Single.md" }
        store.installPinnedFile("acct", item, File(tempRoot, "dl").apply { writeText("v1") })
        for (path in listOf("Notes/top.md", "Single.md")) {
            phone(path).writeText("takes an hour")
            cancelDuringUpload(path, Outcome.SavedButNotKnown, whileSending = { elapsedMs += 60 * 60_000L }) { sync(native) }
            elapsedMs += 14 * 60_000L
            phone(path).writeText("edited right after")
            assertEquals(path, OfflineSyncSummary(uploaded = 1), sync(native))
            assertEquals("edited right after", repo.readText(path))
        }
        assertEquals(emptyList<File>(), conflictCopies())
    }

    @Test
    fun aSingleOfflineFileKeepsItsNameAfterACancelledUpload() = runBlocking {
        repo.putFile("Single.md", "v1")
        val item = native.listAll("").single()
        store.installPinnedFile("acct", item, File(tempRoot, "dl").apply { writeText("v1") })
        for (outcome in Outcome.entries) {
            phone("Single.md").writeText("first $outcome")
            cancelDuringUpload("Single.md", outcome) { sync(native) }
            if (outcome == Outcome.Saved) {
                assertEquals(repo.etag("Single.md"), store.load("acct").syncedFiles.getValue("Single.md").etag)
            }
            phone("Single.md").writeText("second $outcome")
            if (outcome == Outcome.NotSaved) repo.onBeforeUpload = { repo.putFile("Single.md", "first $outcome") }
            assertEquals("$outcome", OfflineSyncSummary(uploaded = 1), sync(native))
            assertEquals("second $outcome", repo.readText("Single.md"))
        }
        assertEquals(emptyList<File>(), conflictCopies())
        assertTrue(store.load("acct").unconfirmedUploads.getValue("Single.md").values.all { it.reverted })
    }

    private suspend fun pinSingle(path: String) {
        if (!repo.exists(path)) repo.putFile(path, "Top")
        val item = native.listAll("").single { it.path == path }
        store.installPinnedFile("acct", item, File(tempRoot, "dl").apply { writeText("Top") })
    }

    /**
     * Another file in the same folder keeps it from looking emptied. [beforeRevert] runs between the cancelled
     * upload of "mine" and the way back to "Top", [afterRevert] once both sides have "Top" again. Only then does
     * the server save "mine". It accepts that, because ETags are content hashes: "Top" is what the upload names.
     */
    private suspend fun assertALateSaveKeepsTheRevertedVersion(
        case: String,
        single: Boolean,
        beforeRevert: suspend (String) -> Unit = {},
        afterRevert: suspend (String) -> Unit = {},
    ) {
        val path = if (single) "Single $case.md" else "Notes $case/top.md"
        fun place() = store.mirrorTarget("acct", path)
        if (single) {
            pinSingle(path)
        } else {
            repo.putFolder("Notes $case")
            repo.putFile("Notes $case/other.md", "Other")
            repo.putFile(path, "Top")
            pin("Notes $case", native)
        }
        place().writeText("mine")
        cancelDuringUpload(path, Outcome.NotSaved) { sync(native) }
        beforeRevert(path)
        place().writeText("Top")
        repeat(2) { sync(native) }
        assertEquals(case, "Top", repo.readText(path))
        afterRevert(path)

        repo.putFile(path, "mine")
        repeat(3) { sync(native) }
        val versions = repo.listAll(path.substringBeforeLast('/', "")).filter { it.path.startsWith(path.removeSuffix(".md")) }
        assertEquals("$path: ${versions.map { it.name }}", setOf("Top", "mine"), versions.map { repo.readText(it.path) }.toSet())
        assertEquals(case, "mine", repo.readText(path))
        assertEquals(case, "mine", place().readText())
        assertEquals(case, OfflineSyncSummary(), sync(native))
    }

    @Test
    fun aCancelledUploadSavedAfterARevertKeepsBothVersions() = runBlocking {
        for (single in listOf(false, true)) {
            assertALateSaveKeepsTheRevertedVersion("reverted", single)
            assertALateSaveKeepsTheRevertedVersion("app restarted", single, afterRevert = { store = openStore() })
            assertALateSaveKeepsTheRevertedVersion("edited in between", single, beforeRevert = {
                phone(it).writeText("third")
                assertEquals(1, sync(native).uploaded)
            })
            assertALateSaveKeepsTheRevertedVersion("sent twice", single, beforeRevert = {
                assertEquals(1, sync(native).uploaded)
                assertEquals("mine", repo.readText(it))
                assertEquals(listOf(true), store.load("acct").unconfirmedUploads.getValue(it).values.map { sent -> sent.reverted })
            })
            assertALateSaveKeepsTheRevertedVersion("deleted in between", single, beforeRevert = {
                assertTrue(phone(it).delete())
                sync(native)
            })
            assertALateSaveKeepsTheRevertedVersion("conflict in between", single, beforeRevert = {
                repo.putFile(it, "mac")
                assertEquals(1, sync(native).conflicts)
            })
        }
    }

    @Test
    fun aRevertedUploadIsRememberedWhenTheOfflineFilesAreSetUpAgain() = runBlocking {
        fun folder(path: String) = path.substringBeforeLast('/')
        assertALateSaveKeepsTheRevertedVersion("pinned again", false, afterRevert = { pin(folder(it), native) })
        assertALateSaveKeepsTheRevertedVersion("unpinned", false, afterRevert = {
            store.unpinFolder("acct", folder(it))
            pin(folder(it), native)
        })
        assertALateSaveKeepsTheRevertedVersion("single unpinned", true, afterRevert = {
            store.unpinFile("acct", it)
            pinSingle(it)
        })
        assertALateSaveKeepsTheRevertedVersion("single pinned over an edit", true, beforeRevert = {
            phone(it).writeText("third")
            pinSingle(it)
            assertEquals("Top", phone(it).readText())
        })
        assertALateSaveKeepsTheRevertedVersion("moved", false, afterRevert = {
            sharedAccess = false
            sync(native)
        })
    }

    @Test
    fun aRevertedUploadIsNeverTakenForThisPhonesOwn() = runBlocking {
        seedPinnedNotes()
        pinSingle("Single.md")
        for (path in listOf("Notes/top.md", "Single.md")) {
            for (case in listOf("deleted", "edited", "edited during the upload")) {
                phone(path).writeText("mine $case")
                cancelDuringUpload(path, Outcome.NotSaved) { sync(native) }
                phone(path).writeText("Top")
                sync(native)

                // This phone cannot tell whether that is its own upload or another device's version.
                if (case == "deleted") assertTrue(phone(path).delete()) else phone(path).writeText("later $case")
                if (case == "edited during the upload") {
                    repo.onBeforeUpload = { repo.putFile(path, "mine $case") }
                } else {
                    repo.putFile(path, "mine $case")
                }
                val summary = sync(native)
                assertEquals("$path $case", if (case == "deleted") 0 else 1, summary.conflicts)
                assertEquals("$path $case", 0, summary.deletedRemote)
                assertEquals("mine $case", repo.readText(path))
                assertEquals("mine $case", phone(path).readText())
                if (case != "deleted") assertTrue(conflictCopies().any { it.readText() == "later $case" })
                phone(path).writeText("Top")
                sync(native)
            }
        }
    }

    @Test
    fun anEditMadeAgainAfterARevertMakesNoCopy() = runBlocking {
        seedPinnedNotes()
        for (duringUpload in listOf(false, true)) {
            repo.putFile("Notes/top.md", "Top")
            sync(native)
            phone("Notes/top.md").writeText("mine")
            cancelDuringUpload("Notes/top.md", Outcome.NotSaved) { sync(native) }
            phone("Notes/top.md").writeText("Top")
            sync(native)
            phone("Notes/top.md").writeText("mine")
            if (duringUpload) repo.onBeforeUpload = { repo.putFile("Notes/top.md", "mine") } else repo.putFile("Notes/top.md", "mine")
            sync(native)
            assertEquals(OfflineSyncSummary(), sync(native))
            assertEquals("mine", repo.readText("Notes/top.md"))
            assertEquals(emptyList<File>(), conflictCopies())
            assertTrue(phone("Notes/top.md").delete())
            assertEquals(1, sync(native).deletedRemote)
        }
    }

    @Test
    fun aRevertedUploadIsForgottenAfter15Minutes() = runBlocking {
        seedPinnedNotes()
        phone("Notes/top.md").writeText("mine")
        cancelDuringUpload("Notes/top.md", Outcome.NotSaved) { sync(native) }
        phone("Notes/top.md").writeText("Top")
        sync(native)
        elapsedMs += 16 * 60_000L
        repo.putFile("Notes/top.md", "mine")
        assertEquals(OfflineSyncSummary(downloaded = 1), sync(native))
        assertEquals(emptySet<String>(), store.load("acct").unconfirmedUploads.keys)
    }

    @Test
    fun aFinishedUploadIsNotRemembered() = runBlocking {
        seedPinnedNotes()
        pinSingle("Single.md")
        for (path in listOf("Notes/top.md", "Single.md")) {
            for (text in listOf("v2", "v3")) {
                phone(path).writeText(text)
                assertEquals(1, sync(native).uploaded)
            }
            // Another device goes back to a version that this phone had written.
            repo.putFile(path, "v2")
            assertEquals(path, OfflineSyncSummary(downloaded = 1), sync(native))
        }
    }

    @Test
    fun aRefusalForgetsOnlyTheRefusedUpload() = runBlocking {
        seedPinnedNotes()
        pinSingle("Single.md")
        val refusals = listOf(
            DriveFailure("ERR_CONFLICT", "Another upload is in progress.", 409),
            DriveFailure("ERR_NOT_FOUND", "Upload session not found.", 404),
            DriveFailure("ERR_FORBIDDEN", "Not allowed.", 403),
            DriveFailure("ERR_QUOTA_EXCEEDED", "Storage limit reached.", 507),
        )
        for (path in listOf("Notes/top.md", "Single.md")) {
            for (refusal in refusals) {
                // The refused upload can also have the same content as the one that is still being saved.
                for (refused in listOf("v3", "v2")) {
                    val case = "$path ${refusal.status} $refused"
                    phone(path).writeText("v2 $case")
                    cancelDuringUpload(path, Outcome.NotSaved) { sync(native) }
                    phone(path).writeText("$refused $case")
                    // Every attempt of this sync is refused.
                    val refusing = object : TailDriveRepository by native {
                        override suspend fun upload(
                            path: String, source: UploadSource, progress: (TransferProgress) -> Unit, ifMatch: String?,
                        ): UploadResult = throw refusal
                    }
                    assertEquals(case, 0, sync(refusing).uploaded)
                    repo.putFile(path, "v2 $case")
                    phone(path).writeText("v3 $case")
                    assertEquals(case, 1, sync(native).uploaded)
                    assertEquals("v3 $case", repo.readText(path))
                    assertEquals(case, emptyList<File>(), conflictCopies())
                }
            }
        }
    }

    @Test
    fun anUploadThatNeverStartedDoesNotForgetAnEarlierOne() = runBlocking {
        seedPinnedNotes()
        phone("Notes/top.md").writeText("v2")
        cancelDuringUpload("Notes/top.md", Outcome.NotSaved) { sync(native) }
        phone("Notes/top.md").writeText("v3")
        val full = object : TailDriveRepository by native {
            override suspend fun health() = native.health().let { it.copy(quota = it.quota.copy(remainingBytes = 0L)) }
        }
        phone("Notes/top.md").writeText("v3 is longer than Top")
        assertEquals(1, sync(full).skippedErrors)
        repo.putFile("Notes/top.md", "v2")
        assertEquals(OfflineSyncSummary(uploaded = 1), sync(native))
        assertEquals("v3 is longer than Top", repo.readText("Notes/top.md"))
        assertEquals(emptyList<File>(), conflictCopies())
    }

    @Test
    fun aManualUploadIsNotRepeatedAfterACancel() = runBlocking {
        val coordinator = TransferCoordinator()
        val file = File(tempRoot, "a.md").apply { writeText("content") }
        for (outcome in listOf(Outcome.Saved, Outcome.SavedButNotKnown)) {
            val path = "$outcome.md"
            var finished: DriveItem? = null
            suspend fun send() {
                finished = uploadToDrive(native, path, source(file), "tag", {}, coordinator = coordinator)
            }
            cancelDuringUpload(path, outcome) { send() }
            assertEquals(outcome == Outcome.Saved, finished != null)
            // WorkManager starts an unfinished transfer again, with the same file.
            if (finished == null) send()
            assertEquals(path, finished?.path)
            assertEquals(listOf(path), native.listAll("").map { it.path }.filter { "$outcome" in it })
            assertEquals(1, client.uploads.count { it == path })
        }
    }
}

private enum class Outcome {
    /** The new core finds out that the server saved the file, and succeeds. */
    Saved,
    /** The old core gives up. So does the new one if it cannot reach the server. */
    SavedButNotKnown,
    NotSaved,
}

/** Stands for the Rust core. It blocks its thread, and only the observer can end a transfer early. */
private class FakeNativeClient(private val server: InMemoryTailDriveRepository) : TailDriveFfiClient(NoHandle) {
    val uploads: MutableList<String> = CopyOnWriteArrayList()
    private val interrupted = ConcurrentHashMap<String, Pair<Outcome, CompletableDeferred<Unit>>>()

    /** The next upload of [path] runs until it is cancelled. The result completes when it is running. */
    fun interruptUpload(
        path: String,
        outcome: Outcome,
        sending: CompletableDeferred<Unit> = CompletableDeferred(),
    ): CompletableDeferred<Unit> = sending.also { interrupted[path] = outcome to it }

    override fun uploadWithProgress(
        remotePath: String,
        localFilePath: String,
        ifMatch: String?,
        observer: TransferObserver?,
    ): com.taildrive.ffi.UploadResult {
        uploads += remotePath
        val (outcome, sending) = interrupted.remove(remotePath) ?: (null to null)
        sending?.complete(Unit)
        while (sending != null && observer!!.progress(1u, 2u)) Thread.sleep(2)
        if (outcome == Outcome.NotSaved) throw FfiException.Cancelled()
        val file = File(localFilePath)
        val result = ask { upload(remotePath, UploadSource(file, file.digest(), null), {}, ifMatch) }
        if (outcome == Outcome.SavedButNotKnown) throw FfiException.Cancelled()
        return com.taildrive.ffi.UploadResult(result.item.native(), result.quota.native())
    }

    override fun health() = ask { health() }.let {
        HealthResponse("ok", it.node, null, "memory", it.quota.native(), null, null, null)
    }

    override fun listFiles(path: String, cursor: String?, limit: UShort?) =
        ListFilesResponse(path, ask { list(path, cursor) }.items.map { it.native() }, null)

    override fun createFolder(path: String) = ask { createFolder(path) }.native()

    override fun deleteUnchanged(path: String, id: String, etag: String?) =
        ask { deleteUnchanged(DriveItem(id, path, path, "file", 0L, updatedAt = "", etag = etag)) }.let {
            DeleteResponse(true, path, 0u, it.native())
        }

    override fun downloadWithProgress(remotePath: String, destLocalPath: String, observer: TransferObserver?) =
        ask { download(remotePath, File(destLocalPath)) {} }

    private fun <T> ask(request: suspend InMemoryTailDriveRepository.() -> T): T = runBlocking {
        try {
            server.request()
        } catch (failure: DriveFailure) {
            throw FfiException.Http((failure.status ?: 500).toUShort(), failure.code, failure.message, failure.retryable)
        }
    }

    private fun DriveItem.native() = FileItem(
        id, name, path, if (isFolder) FileType.FOLDER else FileType.FILE, sizeBytes.toULong(), mime, sha256,
        1u, etag, updatedAt, SyncMode.OFFLINE, true, null, null,
    )

    private fun Quota.native() = QuotaInfo(
        usedBytes.toULong(), limitBytes.toULong(), remainingBytes.toULong(), null, 0u, QuotaStatus.OK,
    )
}
