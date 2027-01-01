package com.taildrive.android

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** A file missing on the phone is deleted on the server only if the user removed it. */
class RemoteDeleteEvidenceTest : OfflineSyncTestCase() {
    private fun local(path: String) = File(shared, path)

    private fun assertPhoneIntact() {
        repeat(3) { assertEquals("Note $it", local("Notes/Daily/$it.md").readText()) }
        assertEquals("Top", local("Notes/top.md").readText())
        assertTrue(local("Notes/Empty").isDirectory)
    }

    private fun assumeCaseIsIgnored() {
        local("probe").writeText("")
        assumeTrue("Needs storage that ignores case, like Android's", local("PROBE").exists())
    }

    private fun moveAside(): File = File(tempRoot, "aside").also { assertTrue(local("Notes").renameTo(it)) }

    @Test
    fun aMirrorThatIsNotAFolderNeverDeletesAnything() = runBlocking {
        seedNotes()
        pin("Notes")
        val aside = moveAside()

        // Storage is not mounted: the folder is missing and cannot be created either.
        val parent = shared.parentFile!!
        assertTrue(shared.delete() && parent.setWritable(false))
        repeat(2) {
            val summary = runCatching { sync() }.getOrNull()
            assertEquals(0, summary?.deletedRemote ?: 0)
            assertServerIntact()
        }
        assertTrue(parent.setWritable(true) && shared.mkdirs())

        // Something above the folder is a file.
        assertTrue(shared.delete())
        shared.writeText("not a folder")
        assertEquals(0, runCatching { sync() }.getOrNull()?.deletedRemote ?: 0)
        assertServerIntact()
        assertTrue(shared.delete() && shared.mkdirs())

        // The folder is there but closed to the app.
        assertTrue(aside.renameTo(local("Notes")))
        assertTrue(local("Notes").setReadable(false) && local("Notes").setExecutable(false))
        val closed = sync()
        assertEquals(OfflineSyncSummary(skippedErrors = 1, problems = closed.problems), closed)
        assertEquals(listOf("Notes: This phone could not read the folder."), closed.problems)
        assertServerIntact()
        assertTrue(local("Notes").setReadable(true) && local("Notes").setExecutable(true))

        // Once it is back, nothing has to be transferred.
        assertEquals(OfflineSyncSummary(), sync())
        assertPhoneIntact()

        // The folder itself is a file.
        moveAside()
        local("Notes").writeText("a file")
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()
        assertPhoneIntact()
    }

    @Test
    fun aRecreatedAndPartlyFilledFolderIsRestored() = runBlocking {
        seedNotes()
        pin("Notes")
        assertTrue(local("Notes").deleteRecursively())
        assertTrue(local("Notes/Daily").mkdirs())
        local("Notes/Daily/1.md").writeText("Note 1")

        val summary = sync()
        assertEquals(OfflineSyncSummary(downloaded = 3, restoredFolders = setOf("Notes")), summary)
        assertServerIntact()
        assertPhoneIntact()

        // From here on the folder is known again, so a delete is a delete.
        assertTrue(local("Notes/Daily/1.md").delete())
        assertEquals(1, sync().deletedRemote)
        assertFalse(repo.exists("Notes/Daily/1.md"))
    }

    @Test
    fun aFolderRestoredFromAnOlderCopyNeitherDeletesNorOverwritesNewerFiles() = runBlocking {
        seedNotes()
        pin("Notes")
        val backup = File(tempRoot, "backup")
        assertTrue(local("Notes").copyRecursively(backup))
        assertTrue(File(backup, "Daily/2.md").delete())
        local("Notes/top.md").writeText("Top, newer")
        assertEquals(1, sync().uploaded)

        assertTrue(local("Notes").deleteRecursively())
        assertTrue(backup.copyRecursively(local("Notes")))
        val summary = sync()
        assertEquals(0, summary.deletedRemote)
        assertEquals("Top, newer", repo.readText("Notes/top.md"))
        assertEquals("Top, newer", local("Notes/top.md").readText())
        assertEquals("Note 2", repo.readText("Notes/Daily/2.md"))
        // The older text survives next to it.
        val copies = repo.listAll("Notes").filter { "(conflict" in it.name }
        assertEquals(listOf("Top"), copies.map { repo.readText(it.path) })
    }

    @Test
    fun aCopyOfTheFolderThatLacksFilesIsCompletedAndItsEditsAreKept() = runBlocking {
        seedNotes()
        pin("Notes")
        val copy = File(tempRoot, "copy")
        assertTrue(local("Notes").copyRecursively(copy))
        assertTrue(File(copy, "Daily/2.md").delete())
        File(copy, "top.md").writeText("Top edited")
        assertTrue(local("Notes").deleteRecursively())
        // Later than the original by more than the clock slack.
        Thread.sleep(1100)
        assertTrue(copy.copyRecursively(local("Notes")))
        assertEquals(OfflineSyncSummary(uploaded = 1, downloaded = 1, restoredFolders = setOf("Notes")), sync())
        assertEquals("Note 2", local("Notes/Daily/2.md").readText())
        assertEquals("Top edited", repo.readText("Notes/top.md"))
    }

    @Test
    fun aMirrorThatVanishesAtAnyPointOfASyncLosesNothing() = runBlocking {
        seedNotes()
        pin("Notes")
        var aside = File(tempRoot, "none")
        for (moment in 1..40) {
            local("Notes/top.md").writeText("Top")
            var lookups = 0
            onMirrorLookup = { if (++lookups == moment && local("Notes").isDirectory) aside = moveAside() }
            assertEquals(0, runCatching { sync() }.getOrNull()?.deletedRemote ?: 0)
            onMirrorLookup = {}
            assertServerIntact()
            if (aside.isDirectory) {
                local("Notes").deleteRecursively()
                assertTrue(aside.renameTo(local("Notes")))
            }
            assertEquals("moment $moment", 0, sync().deletedRemote)
            assertServerIntact()
            assertPhoneIntact()
        }
    }

    @Test
    fun losingFileAccessAtAnyPointOfASyncLosesNothing() = runBlocking {
        seedNotes()
        pin("Notes")
        val hidden = File(tempRoot, "hidden")
        for (moment in 1..40) {
            var lookups = 0
            onMirrorLookup = {
                // Without access, Android still lists what the app created but hides everything else.
                if (++lookups == moment) {
                    assertTrue(local("Notes/Daily").renameTo(hidden))
                    sharedAccess = false
                }
            }
            assertEquals(0, runCatching { sync() }.getOrNull()?.deletedRemote ?: 0)
            onMirrorLookup = {}
            assertServerIntact()
            if (hidden.isDirectory) {
                local("Notes/Daily").deleteRecursively()
                assertTrue(hidden.renameTo(local("Notes/Daily")))
            }
            sharedAccess = true
            assertEquals("moment $moment", 0, sync().deletedRemote)
            assertServerIntact()
            assertPhoneIntact()
        }
    }

    @Test
    fun aFileMovedDuringTheScanKeepsACopyOnTheServerThroughout() = runBlocking {
        seedNotes()
        pin("Notes")
        val content = "Note 1"
        repo.onBeforeDelete = { path ->
            if (path.startsWith("Notes/")) {
                val others = runBlocking { repo.listAll("Notes") + repo.listAll("Notes/Daily") }.filter { it.path != path }
                assertTrue("$path was the only copy", others.any { !it.isFolder && repo.readText(it.path) == content })
            }
        }
        var from = "Notes/Daily/1.md"
        for (moment in 1..30) {
            val to = "Notes/moved $moment.md"
            val transit = File(tempRoot, "transit")
            var lookups = 0
            onMirrorLookup = {
                lookups++
                // The scan runs between two lookups and finds the file in neither place.
                if (lookups == moment) local(from).renameTo(transit)
                if (lookups == moment + 1) transit.renameTo(local(to))
            }
            sync()
            onMirrorLookup = {}
            if (transit.isFile) transit.renameTo(local(to))
            sync()
            if (!local(to).isFile) continue
            assertEquals(content, repo.readText(to))
            assertFalse(repo.exists(from))
            from = to
        }
        assertEquals(1, repo.listAll("Notes").count { it.name.startsWith("moved") })
    }

    @Test
    fun aFileRenamedToANameTailDriveRefusesKeepsItsServerCopy() = runBlocking {
        seedNotes()
        repo.putFile("Notes/other.md", "Other")
        pin("Notes")
        assertTrue(local("Notes/top.md").renameTo(local("Notes/top\\1.md")))

        val summary = sync()
        assertEquals(OfflineSyncSummary(downloaded = 1, skippedErrors = 1, problems = summary.problems), summary)
        assertEquals(
            listOf("Notes/top\\1.md: TailDrive cannot use this name. Rename it to sync it."), summary.problems,
        )
        assertServerIntact()
        assertPhoneIntact()

        // The item is known now, so it does not hold back a later delete.
        assertTrue(local("Notes/other.md").delete())
        assertEquals(1, sync().deletedRemote)
        assertFalse(repo.exists("Notes/other.md"))

        // Moving another file into a refused folder is a new case.
        assertTrue(local("Notes/bad\\dir/deep").mkdirs())
        sync()
        assertTrue(local("Notes/Daily/1.md").renameTo(local("Notes/bad\\dir/deep/1.md")))
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()

        // Renamed properly, everything syncs and nothing is reported any more.
        assertTrue(local("Notes/bad\\dir").renameTo(local("Notes/good")))
        assertTrue(local("Notes/top\\1.md").renameTo(local("Notes/top 1.md")))
        assertEquals(0, sync().skippedErrors)
        assertEquals("Note 1", repo.readText("Notes/good/deep/1.md"))
        assertEquals("Top", repo.readText("Notes/top 1.md"))
    }

    @Test
    fun aRenamedFileKeepsItsServerCopyUntilTheNewNameIsUploaded() = runBlocking {
        seedNotes()
        pin("Notes")
        assertTrue(local("Notes/top.md").renameTo(local("Notes/renamed.md")))
        val full = object : TailDriveRepository by repo {
            override suspend fun upload(
                path: String,
                source: UploadSource,
                progress: (TransferProgress) -> Unit,
                ifMatch: String?,
            ): UploadResult = throw DriveFailure("ERR_DISK_FLOOR", "The server is out of space.", 507)
        }
        repeat(2) {
            val summary = sync(full)
            assertEquals(0, summary.deletedRemote)
            assertEquals(listOf("Notes/renamed.md: The server is out of space."), summary.problems)
            assertServerIntact()
        }
        assertEquals(OfflineSyncSummary(uploaded = 1, deletedRemote = 1), sync())
        assertEquals("Top", repo.readText("Notes/renamed.md"))
        assertFalse(repo.exists("Notes/top.md"))
    }

    @Test
    fun aFileMovedIntoAnUnreadableFolderKeepsItsServerCopy() = runBlocking {
        seedNotes()
        pin("Notes")
        assertTrue(local("Notes/Private").mkdirs())
        assertTrue(local("Notes/top.md").renameTo(local("Notes/Private/top.md")))
        assertTrue(local("Notes/Private").setReadable(false))
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()

        // The folder stays unreadable, but it cannot explain what is deleted afterwards.
        assertTrue(local("Notes/Daily/2.md").delete())
        val later = sync()
        assertEquals(1, later.deletedRemote)
        assertEquals(1, later.skippedErrors)
        assertFalse(repo.exists("Notes/Daily/2.md"))
    }

    @Test
    fun namesThatDifferOnlyByCaseAreOneFileOnThePhone() = runBlocking {
        assumeCaseIsIgnored()
        seedNotes()
        pin("Notes")
        fun recase(from: String, to: String) {
            val between = File(tempRoot, "between")
            assertTrue(local(from).renameTo(between) && between.renameTo(local(to)))
        }
        recase("Notes/top.md", "Notes/TOP.md")
        recase("Notes/Daily", "Notes/daily")
        repeat(2) { assertEquals(OfflineSyncSummary(), sync()) }
        assertServerIntact()

        local("Notes/TOP.md").writeText("Top edited")
        local("Notes/daily/0.md").writeText("Note 0 edited")
        assertEquals(OfflineSyncSummary(uploaded = 2), sync())
        assertEquals("Top edited", repo.readText("Notes/top.md"))
        assertEquals("Note 0 edited", repo.readText("Notes/Daily/0.md"))
        assertEquals(3, repo.listAll("Notes").size)
        assertEquals(
            listOf("Notes/Daily", "Notes/Empty", "Notes/top.md"),
            store.listOfflineItems("acct", "Notes").map { it.path }.sorted(),
        )
        repo.putFile("Notes/top.md", "Top from the Mac")
        assertEquals(OfflineSyncSummary(downloaded = 1), sync())
        assertEquals("Top from the Mac", local("Notes/top.md").readText())

        assertTrue(local("Notes/TOP.md").delete())
        assertEquals(1, sync().deletedRemote)
        assertFalse(repo.exists("Notes/top.md"))
    }

    @Test
    fun serverFilesWhoseNamesDifferOnlyByCaseAreNeverMixedUp() = runBlocking {
        assumeCaseIsIgnored()
        repo.putFolder("Notes")
        repo.putFile("Notes/Plan.md", "first")
        repo.putFile("Notes/plan.md", "second")
        repo.putFile("Notes/other.md", "other")
        pin("Notes")
        repeat(3) {
            assertEquals(0, sync().deletedRemote)
            assertEquals("first", repo.readText("Notes/Plan.md"))
            assertEquals("second", repo.readText("Notes/plan.md"))
        }
        assertEquals(1, sync().skippedErrors)
        assertEquals(3, repo.listAll("Notes").size)

        // Deleting the one the phone could store brings in the other.
        val stored = local("Notes").list()!!.single { it.equals("plan.md", ignoreCase = true) }
        val kept = if (stored == "plan.md") "Notes/Plan.md" else "Notes/plan.md"
        assertTrue(local("Notes/$stored").delete())
        assertEquals(1, sync().deletedRemote)
        assertFalse(repo.exists("Notes/$stored"))
        sync()
        assertEquals(repo.readText(kept), local(kept).readText())
    }

    @Test
    fun aServerRenameThatOnlyChangesCaseReachesThePhone() = runBlocking {
        assumeCaseIsIgnored()
        seedNotes()
        pin("Notes")
        repo.remove("Notes/top.md")
        repo.putFile("Notes/Top.md", "Top")
        repo.remove("Notes/Empty")
        repo.putFolder("Notes/empty")
        repo.putFolder("Notes/daily")
        repeat(3) {
            repo.remove("Notes/Daily/$it.md")
            repo.putFile("Notes/daily/$it.md", "Note $it")
        }
        repo.remove("Notes/Daily")
        local("Notes/Daily/.trashed-1767200000-old.md").writeText("in the trash")
        repo.putFile("Notes/daily/1.md", "Note 1 from the Mac")
        local("Notes/Daily/2.md").writeText("Note 2 from the phone")

        assertEquals(OfflineSyncSummary(uploaded = 1, downloaded = 1), sync())
        assertEquals(OfflineSyncSummary(), sync())
        assertEquals(listOf("Top.md", "daily", "empty"), repo.listAll("Notes").map { it.name })
        assertEquals(listOf("Top.md", "daily", "empty"), store.listOfflineItems("acct", "Notes").map { it.name }.sorted())
        val daily = listOf("Note 0", "Note 1 from the Mac", "Note 2 from the phone")
        assertEquals(daily, List(3) { local("Notes/daily/$it.md").readText() })
        assertEquals(daily, List(3) { repo.readText("Notes/daily/$it.md") })
    }

    @Test
    fun serverFoldersWhoseNamesDifferOnlyByCaseAreNotMergedOnThePhone() = runBlocking {
        assumeCaseIsIgnored()
        repo.putFolder("Notes")
        repo.putFolder("Notes/Daily")
        repo.putFolder("Notes/daily")
        repo.putFile("Notes/Daily/a.md", "a")
        repo.putFile("Notes/daily/b.md", "b")
        pin("Notes")
        repeat(3) {
            val summary = sync()
            assertEquals(0, summary.uploaded + summary.deletedRemote + summary.conflicts)
        }
        assertEquals(1, sync().skippedErrors)
        assertEquals(listOf("a.md"), repo.listAll("Notes/Daily").map { it.name })
        assertEquals(listOf("b.md"), repo.listAll("Notes/daily").map { it.name })
    }

    @Test
    fun aFolderDeletedOnTheServerStaysAwayWhileAndroidKeepsFilesInIt() = runBlocking {
        seedNotes()
        pin("Notes")
        local("Notes/Daily/.trashed-1767200000-old.md").writeText("in the trash")
        local("Notes/Daily/.nomedia").writeText("")
        repo.delete("Notes/Daily", recursive = true)
        repeat(3) { repo.remove("Notes/Daily/$it.md") }

        assertEquals(OfflineSyncSummary(deletedLocal = 3), sync())
        repeat(3) {
            assertEquals(OfflineSyncSummary(), sync())
            assertFalse(repo.exists("Notes/Daily"))
        }
        assertEquals("in the trash", local("Notes/Daily/.trashed-1767200000-old.md").readText())

        // A new file makes it a normal folder again.
        local("Notes/Daily/new.md").writeText("new")
        assertEquals(1, sync().uploaded)
        assertEquals("new", repo.readText("Notes/Daily/new.md"))
        repo.remove("Notes/Daily/new.md")
        repo.remove("Notes/Daily")
        sync()

        // Once Android empties its trash, the folder goes too.
        local("Notes/Daily").listFiles()!!.filter { it.name.startsWith(".") }.forEach { it.delete() }
        assertEquals(OfflineSyncSummary(deletedLocal = 1), sync())
        assertFalse(local("Notes/Daily").exists())
        assertFalse(repo.exists("Notes/Daily"))
    }

    @Test
    fun anOfflineFolderDeletedOnTheServerIsUnpinnedEvenIfAndroidKeepsFilesInIt() = runBlocking {
        repo.putFolder("Notes")
        repo.putFile("Notes/a.md", "a")
        pin("Notes")
        local("Notes/.trashed-1767200000-old.md").writeText("in the trash")
        repo.remove("Notes/a.md")
        repo.remove("Notes")

        val engine = OfflineSyncEngine(store, cacheDir)
        engine.syncAccount("acct", repo)
        assertNull(engine.states.value.getValue("acct").lastError)
        assertFalse(store.load("acct").hasPinnedTargets)
        engine.syncAccount("acct", repo)
        assertFalse(repo.exists("Notes"))
        assertEquals(listOf(".trashed-1767200000-old.md"), local("Notes").list()!!.toList())
    }

    private fun heldDelete(path: String) = OfflineSyncSummary(
        skippedErrors = 1,
        pendingSaveNotices = listOf("$path: Delete held. Finish the pending save, then retry sync."),
    )

    @Test
    fun aPendingSaveWithANewerServerCopyNeverSuggestsDeletion() = runBlocking {
        seedNotes()
        pin("Notes")
        repo.putFile("Notes/top.md", "Changed elsewhere")
        val pending = local("Notes/.pending-1-top.md")
        pending.writeText("Still saving")
        assertTrue(local("Notes/top.md").delete())

        val summary = sync()
        assertEquals(0, summary.totalChanges)
        assertEquals("Changed elsewhere", repo.readText("Notes/top.md"))
        assertEquals("Still saving", pending.readText())
        assertFalse(local("Notes/top.md").exists())
        assertEquals(
            "1 item could not be synced. Notes/top.md: Server copy changed. Finish the pending save, then retry sync.",
            summary.problemMessage(),
        )
    }

    @Test
    fun aTransferFailureTakesPriorityOverPendingSaves() = runBlocking {
        seedNotes()
        pin("Notes")
        assertTrue(local("Notes/top.md").renameTo(local("Notes/.pending-1-top.md")))
        local("Notes/new_big.md").writeText("Waiting to upload")
        repo.onBeforeUpload = { throw DriveFailure("ERR_QUOTA_EXCEEDED", "Storage limit reached.", 507) }
        val engine = OfflineSyncEngine(store, cacheDir)
        val summary = engine.syncAccount("acct", repo)
        assertEquals(0, summary.totalChanges)
        assertServerIntact()
        assertFalse(repo.exists("Notes/new_big.md"))
        assertEquals(heldDelete("Notes/top.md").pendingSaveNotices, summary.pendingSaveNotices)
        assertEquals(
            "2 items could not be synced. Notes/new_big.md: Storage limit reached.",
            engine.states.value["acct"]?.lastError,
        )
    }

    @Test
    fun aLaterFailureBeatsEvenAFullListOfPendingSaves() = runBlocking {
        seedNotes()
        pin("Notes")
        for (name in listOf("2", "0", "1")) {
            assertTrue(local("Notes/Daily/$name.md").renameTo(local("Notes/Daily/.pending-1-$name.md")))
        }
        val pending = sync()
        assertEquals(3, pending.skippedErrors)
        assertTrue(pending.problemMessage().orEmpty().contains("Notes/Daily/0.md"))
        val error = OfflineSyncSummary(skippedErrors = 1, problems = listOf("Work/z.md: Storage limit reached."))
        val expected = "4 items could not be synced. Work/z.md: Storage limit reached."
        assertEquals(expected, (pending + error).problemMessage())
        assertEquals(expected, (error + pending).problemMessage())
    }

    @Test
    fun anAbandonedSaveExplainsTheHeldDeleteWithoutLosingEitherCopy() = runBlocking {
        seedNotes()
        pin("Notes")
        val unfinished = local("Notes/.pending-1-top.md")
        unfinished.writeText("Still saving")
        assertEquals(OfflineSyncSummary(), sync())
        assertTrue(local("Notes/top.md").delete())
        val engine = OfflineSyncEngine(store, cacheDir)
        repeat(3) {
            val summary = engine.syncAccount("acct", repo)
            assertServerIntact()
            assertEquals("Still saving", unfinished.readText())
            assertFalse(local("Notes/top.md").exists())
            assertEquals(heldDelete("Notes/top.md"), summary)
            assertEquals("1 item could not be synced. ${summary.pendingSaveNotices.single()}", engine.states.value["acct"]?.lastError)
        }
        assertTrue(unfinished.renameTo(local("Notes/top.md")))
        assertEquals(OfflineSyncSummary(uploaded = 1), engine.syncAccount("acct", repo))
        assertNull(engine.states.value["acct"]?.lastError)
        assertEquals("Still saving", repo.readText("Notes/top.md"))
    }

    @Test
    fun aFileAnAppIsStillWritingIsNeitherUploadedNorTakenForDeleted() = runBlocking {
        seedNotes()
        pin("Notes")
        // Android stores a file under this name until the app that writes it is done.
        assertTrue(local("Notes/top.md").renameTo(local("Notes/.pending-1767200000-top.md")))
        repeat(2) { assertEquals(heldDelete("Notes/top.md"), sync()) }
        assertServerIntact()
        local("Notes/.pending-1767200000-top.md").writeText("Top edited")
        assertTrue(local("Notes/.pending-1767200000-top.md").renameTo(local("Notes/top.md")))
        assertEquals(OfflineSyncSummary(uploaded = 1), sync())
        assertEquals("Top edited", repo.readText("Notes/top.md"))
        assertEquals(3, repo.listAll("Notes").size)
    }

    /** Lets another app write [name] in the place of [path], and expects the server to keep [path] meanwhile. */
    private suspend fun assertKeptWhileAnAppWrites(path: String, name: String) {
        val place = store.mirrorTarget("acct", path)
        val text = place.readText()
        // As seen on Android 15.
        val hidden = StringBuilder(".pending-1767200000-$name")
        if (hidden.length > 255) {
            while (hidden.length > 252) hidden.deleteCharAt(hidden.length / 2)
            hidden.insert(hidden.length / 2, "...")
        }
        val pending = File(place.parentFile, "$hidden")
        assertTrue(place.renameTo(pending))
        repeat(3) { assertEquals("$path as $name", heldDelete(path), sync()) }
        assertEquals(text, repo.readText(path))

        pending.writeText("$text, edited")
        assertTrue(pending.renameTo(File(place.parentFile, name)))
        assertEquals("$path as $name", OfflineSyncSummary(uploaded = 1), sync())
        assertEquals("$text, edited", repo.readText(path))
        assertEquals(OfflineSyncSummary(), sync())
    }

    @Test
    fun aFileAnAppIsStillWritingUnderItsSafeNameIsNotTakenForDeleted() = runBlocking {
        val files = listOf("Meeting: 10am?.md", "Plan: B/Why?.md", "Plan: B/plain.md", "${"Long ".repeat(47)}.md", "${"Longer? ".repeat(40)}.md")
            .map { "Vault/$it" }
        repo.putFolder("Vault")
        repo.putFolder("Vault/Plan: B")
        repo.putFile("Vault/other.md", "other")
        files.forEach { repo.putFile(it, it) }
        pin("Vault")
        for (path in files) assertKeptWhileAnAppWrites(path, MirrorNames.safeName(path.substringAfterLast('/')))
    }

    @Test
    fun aFileAnAppIsStillWritingInOtherCaseIsNotTakenForDeleted() = runBlocking {
        assumeCaseIsIgnored()
        seedNotes()
        repo.putFile("Notes/Meeting: 10am?.md", "Meeting")
        pin("Notes")
        assertKeptWhileAnAppWrites("Notes/top.md", "TOP.md")
        assertKeptWhileAnAppWrites("Notes/Meeting: 10am?.md", MirrorNames.safeName("Meeting: 10am?.md").uppercase())

        // A file that is there as well can be synced and deleted as always.
        local("Notes/.pending-1767200000-TOP.md").writeText("another one")
        store.mirrorTarget("acct", "Notes/top.md").writeText("edited")
        assertEquals(OfflineSyncSummary(uploaded = 1), sync())
        assertEquals("edited", repo.readText("Notes/top.md"))
    }

    @Test
    fun pinningAFileAgainKeepsAnEditThatWasNeverUploaded() = runBlocking {
        repo.putFile("plan.md", "v1")
        suspend fun pinFile() {
            val item = repo.find("plan.md")!!
            val download = Files.createTempFile(cacheDir.toPath(), "pin", ".part").toFile()
            repo.download("plan.md", download)
            store.installPinnedFile("acct", item, download)
        }
        pinFile()
        local("plan.md").writeText("edited on the phone")
        assertEquals(1, store.unpinFile("acct", "plan.md").keptModifiedFiles)
        repo.putFile("plan.md", "v2")
        pinFile()
        assertEquals("v2", local("plan.md").readText())
        val copies = shared.listFiles()!!.filter { "(conflict" in it.name }
        assertEquals(listOf("edited on the phone"), copies.map { it.readText() })

        // A file that was not edited is simply replaced.
        repo.putFile("plan.md", "v3")
        pinFile()
        assertEquals("v3", local("plan.md").readText())
        assertEquals(2, shared.listFiles()!!.size)
    }
}
