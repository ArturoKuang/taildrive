package com.taildrive.android

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Conditions found on real Android storage: refused names, moved mirrors, and missing or unreadable folders. */
class OfflineSyncSafetyTest : OfflineSyncTestCase() {
    @Test
    fun namesAndroidRefusesAreMirroredUnderSafeNamesAndSyncBothWays() = runBlocking {
        repo.putFolder("Vault")
        repo.putFolder("Vault/Q: why?")
        repo.putFile("Vault/plain.md", "plain")
        repo.putFile("Vault/Meeting: 10am?.md", "v1")
        repo.putFile("Vault/a*b.md", "star")
        repo.putFile("Vault/a|b.md", "pipe")
        repo.putFile("Vault/Q: why?/inner.md", "inner")
        assertEquals(5, pin("Vault")?.total)

        val names = shared.walkTopDown().map { it.name }.toList()
        assertTrue("$names", names.none { name -> name.any { it in "\"*:<>?|" } })
        assertEquals(5, shared.walkTopDown().count { it.isFile && !isIgnoredMirrorName(it.name) })
        assertEquals(0, sync().totalChanges)
        assertEquals(
            setOf("Vault/plain.md", "Vault/Meeting: 10am?.md", "Vault/a*b.md", "Vault/a|b.md", "Vault/Q: why?"),
            store.listOfflineItems("acct", "Vault").map { it.path }.toSet(),
        )

        fun mirrored(path: String) = store.mirrorTarget("acct", path)
        assertTrue(mirrored("Vault/Meeting: 10am?.md").name.endsWith(".md"))
        mirrored("Vault/Meeting: 10am?.md").writeText("edited on the phone")
        assertTrue(mirrored("Vault/a*b.md").delete())
        repo.putFile("Vault/a|b.md", "edited on the server")
        repo.putFile("Vault/Q: why?/inner.md", "inner v2")
        assertEquals(OfflineSyncSummary(uploaded = 1, downloaded = 2, deletedRemote = 1), sync())
        assertEquals("edited on the phone", repo.readText("Vault/Meeting: 10am?.md"))
        assertFalse(repo.exists("Vault/a*b.md"))
        assertEquals("edited on the server", mirrored("Vault/a|b.md").readText())
        assertEquals("inner v2", mirrored("Vault/Q: why?/inner.md").readText())
        assertEquals(4, repo.listAll("Vault").size)

        repo.remove("Vault/Q: why?/inner.md")
        repo.remove("Vault/Q: why?")
        sync()
        assertFalse(mirrored("Vault/Q: why?").exists())
        assertEquals(3, store.unpinFolder("acct", "Vault").removedFiles)
        assertFalse(File(shared, "Vault").exists())
    }

    @Test
    fun oneNameThePhoneCannotStoreDoesNotStopTheFolder() = runBlocking {
        val long = "Vault/${"long name ".repeat(30)}.md"
        repo.putFolder("Vault")
        repo.putFile("Vault/a.md", "a")
        repo.putFile(long, "long")
        repo.putFile("Vault/z.md", "z")
        assertEquals(3, pin("Vault")?.total)
        sync()
        assertEquals("a", File(shared, "Vault/a.md").readText())
        assertEquals("z", File(shared, "Vault/z.md").readText())
        assertEquals("long", store.mirrorTarget("acct", long).readText())
        assertEquals("long", repo.readText(long))
    }

    @Test
    fun aFileThePhoneRefusesToWriteDoesNotStopTheFolder() = runBlocking {
        seedNotes()
        repo.putFolder("Notes/Closed")
        repo.putFile("Notes/Closed/a.md", "closed")
        val closed = File(shared, "Notes/Closed")
        assertTrue(closed.mkdirs() && closed.setWritable(false))

        assertEquals(FolderPinResult(5, true), pin("Notes"))
        assertEquals("Top", File(shared, "Notes/top.md").readText())
        assertFalse(store.load("acct").syncedFiles.containsKey("Notes/Closed/a.md"))
        repeat(2) {
            val summary = sync()
            assertEquals(OfflineSyncSummary(skippedErrors = 1, problems = summary.problems), summary)
            assertTrue("${summary.problems}", summary.problems.single().startsWith("Notes/Closed/a.md: "))
            assertEquals("closed", repo.readText("Notes/Closed/a.md"))
        }
        assertTrue(closed.setWritable(true))
        assertEquals(OfflineSyncSummary(downloaded = 1), sync())
        assertEquals("closed", File(closed, "a.md").readText())
    }

    @Test
    fun aLocalFileInPlaceOfAServerFolderDoesNotStopTheRest() = runBlocking {
        seedNotes()
        File(shared, "Notes").mkdirs()
        File(shared, "Notes/Daily").writeText("a file of mine")
        assertEquals(FolderPinResult(1, true), pin("Notes"))
        assertEquals("Top", File(shared, "Notes/top.md").readText())

        assertEquals(1, sync().conflicts)
        assertServerIntact()
        repeat(3) { assertEquals("Note $it", File(shared, "Notes/Daily/$it.md").readText()) }
        val copy = repo.listAll("Notes").single { "(conflict" in it.name }
        assertEquals("a file of mine", repo.readText(copy.path))
        assertEquals(OfflineSyncSummary(), sync())
    }

    @Test
    fun oneFileTheServerRefusesDoesNotStopTheFolder() = runBlocking {
        seedNotes()
        val refusing = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) {
                if (path == "Notes/top.md") throw DriveFailure("ERR_FORBIDDEN", "This file is not allowed.", 403)
                repo.download(path, destination, progress)
            }
        }
        assertEquals(FolderPinResult(4, true), pin("Notes", refusing))
        assertEquals("Note 1", File(shared, "Notes/Daily/1.md").readText())
        repeat(2) {
            assertEquals(listOf("Notes/top.md: This file is not allowed."), sync(refusing).problems)
            assertServerIntact()
        }
        // Without a valid token nothing works, so that still stops the folder.
        val signedOut = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) =
                throw DriveFailure("ERR_UNAUTHORIZED", "Sign in again.", 401)
        }
        repo.putFolder("Other")
        repo.putFile("Other/a.md", "a")
        assertEquals("Sign in again.", runCatching { pin("Other", signedOut) }.exceptionOrNull()?.message)
    }

    @Test
    fun aFolderLeftEmptyByAnOlderVersionIsNotTakenForASecondFolder() = runBlocking {
        repo.putFolder("Vault")
        repo.putFolder("Vault/Q: why?")
        repo.putFile("Vault/Q: why?/inner.md", "inner")
        File(shared, "Vault/Q: why?").mkdirs()
        pin("Vault")
        sync()
        val names = File(shared, "Vault").list()!!.filterNot(::isIgnoredMirrorName)
        assertEquals(listOf(MirrorNames.safeName("Q: why?")), names)
        assertEquals("inner", store.mirrorTarget("acct", "Vault/Q: why?/inner.md").readText())
        assertEquals(1, repo.listAll("Vault").size)
    }

    @Test
    fun allowingFileAccessKeepsEmptyFoldersOnTheServer() = runBlocking {
        seedNotes()
        sharedAccess = false
        pin("Notes")
        sharedAccess = true
        assertEquals(4, store.migrateToActiveMirrorIfNeeded("acct"))
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()
        assertTrue(File(shared, "Notes/Empty").isDirectory)
    }

    @Test
    fun losingFileAccessNeverDeletesServerFiles() = runBlocking {
        seedNotes()
        pin("Notes")
        // Without access Android hides files that other apps wrote, so they look deleted.
        assertTrue(File(shared, "Notes/Daily").renameTo(File(tempRoot, "hidden")))
        sharedAccess = false
        store = openStore()
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()
        assertEquals("Note 1", store.mirrorTarget("acct", "Notes/Daily/1.md").readText())

        // Access returns together with an edit made in the meantime. Both versions survive.
        assertTrue(File(tempRoot, "hidden").renameTo(File(shared, "Notes/Daily")))
        File(shared, "Notes/Daily/1.md").writeText("Edited while access was off")
        sharedAccess = true
        store = openStore()
        assertEquals(0, sync().deletedRemote)
        val daily = repo.listAll("Notes/Daily").map { repo.readText(it.path) }
        assertTrue("$daily", daily.containsAll(listOf("Note 0", "Note 1", "Note 2", "Edited while access was off")))
    }

    @Test
    fun aNewTokenForTheSameServerKeepsOfflineFolders() = runBlocking {
        seedNotes()
        sharedAccess = false
        pin("Notes")
        store.adoptAccount("acct", "rotated")
        store = openStore()
        val index = store.load("rotated")
        assertEquals(setOf("Notes"), index.pinnedFolders)
        assertEquals("Top", store.localFileAnyVersion("rotated", "Notes/top.md")?.readText())
        assertFalse(store.load("acct").hasPinnedTargets)
        assertEquals(OfflineSyncSummary(), OfflineSyncEngine(store, cacheDir).syncAccount("rotated", repo))
        // An account that already has offline folders is never overwritten.
        store.markFolderPinned("other", "Books")
        store.adoptAccount("rotated", "other")
        assertEquals(setOf("Books"), store.load("other").pinnedFolders)
        assertEquals(setOf("Notes"), store.load("rotated").pinnedFolders)
        // Nor is one whose index was lost but whose files are still there.
        val unindexed = File(metadataDir, "damaged/mirror/Notes/edit.md")
        unindexed.parentFile!!.mkdirs()
        unindexed.writeText("only copy")
        store.adoptAccount("rotated", "damaged")
        assertEquals("only copy", unindexed.readText())
        assertEquals(setOf("Notes"), store.load("rotated").pinnedFolders)
    }

    @Test
    fun aVanishedOrEmptiedFolderIsRestoredFromTheServer() = runBlocking {
        seedNotes()
        pin("Notes")
        assertTrue(File(shared, "Notes").deleteRecursively())
        // Browsing the app must not turn "missing" into "emptied by the user".
        store.localFolder("acct", "Notes")
        store.listOfflineItems("acct", "")
        assertEquals(OfflineSyncSummary(downloaded = 4, restoredFolders = setOf("Notes")), sync())
        assertServerIntact()
        assertEquals("Note 2", File(shared, "Notes/Daily/2.md").readText())

        File(shared, "Notes").listFiles()!!.forEach { it.deleteRecursively() }
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()
        assertEquals("Top", File(shared, "Notes/top.md").readText())

        // Deleting some of the files is still a delete.
        assertTrue(File(shared, "Notes/top.md").delete())
        assertEquals(1, sync().deletedRemote)
        assertFalse(repo.exists("Notes/top.md"))
    }

    @Test
    fun theLastFileOfAFolderIsRestoredAndTheAppSaysHowToDeleteIt() = runBlocking {
        seedNotes()
        repo.putFolder("Vault")
        repo.putFolder("Vault/.obsidian")
        repo.putFile("Vault/.obsidian/app.json", "{}")
        repo.putFile("Vault/only.md", "only")
        pin("Notes")
        pin("Vault")
        // Deleting some of the files still is a delete, and needs no explanation.
        for (path in listOf("Notes/Daily/0.md", "Notes/Daily/1.md", "Notes/Daily/2.md")) {
            assertTrue(File(shared, path).delete())
            assertEquals(OfflineSyncSummary(deletedRemote = 1), sync())
            assertFalse(repo.exists(path))
        }
        assertEquals(null, restoredMessage(store.load("acct").restoredFolders))

        assertTrue(File(shared, "Notes/top.md").delete())
        assertTrue(File(shared, "Vault/only.md").delete())
        val restored = setOf("Notes", "Vault")
        assertEquals(OfflineSyncSummary(downloaded = 2, restoredFolders = restored), sync())
        assertEquals("Top", repo.readText("Notes/top.md"))
        assertEquals("Top", File(shared, "Notes/top.md").readText())
        assertEquals("only", File(shared, "Vault/only.md").readText())

        // The explanation stays until the user has seen it, across syncs and restarts.
        assertEquals(OfflineSyncSummary(), sync())
        store = openStore()
        assertEquals(restored, store.load("acct").restoredFolders)
        assertEquals(
            "Files of Notes and Vault were missing on this phone, so TailDrive restored them from the server. " +
                "To delete files for good, delete them in the TailDrive app.",
            restoredMessage(store.load("acct").restoredFolders),
        )
        store.forgetRestoredFolders("acct")
        assertEquals(null, restoredMessage(store.load("acct").restoredFolders))

        // Deleting the last file inside the app: first on the server, then here.
        repo.delete("Notes/top.md", recursive = false)
        assertEquals(1, store.unpinFile("acct", "Notes/top.md").removedFiles)
        // On another device: the sync removes it here.
        repo.remove("Vault/only.md")
        assertEquals(OfflineSyncSummary(deletedLocal = 1), sync())
        assertEquals(OfflineSyncSummary(), sync())
        for (path in listOf("Notes/top.md", "Vault/only.md")) {
            assertFalse(repo.exists(path))
            assertFalse(File(shared, path).exists())
        }
        assertTrue(repo.exists("Notes") && repo.exists("Vault/.obsidian/app.json"))
        assertEquals(emptySet<String>(), store.load("acct").restoredFolders)
    }

    @Test
    fun unreadableFilesAndFoldersAreReportedInsteadOfDeletedOrBlockingTheRest() = runBlocking {
        seedNotes()
        repo.putFolder("Notes/Locked")
        repo.putFile("Notes/Locked/a.md", "locked a")
        repo.putFile("Notes/secret.md", "secret")
        pin("Notes")
        File(shared, "Notes/top.md").writeText("Top edited")
        assertTrue(File(shared, "Notes/Locked").setReadable(false))
        assertTrue(File(shared, "Notes/secret.md").setReadable(false))
        File(shared, "Notes/secret.md").setLastModified(1_000L)

        val summary = sync()
        assertEquals(1, summary.uploaded)
        assertEquals(0, summary.deletedRemote)
        assertEquals("Top edited", repo.readText("Notes/top.md"))
        assertEquals("locked a", repo.readText("Notes/Locked/a.md"))
        assertEquals("secret", repo.readText("Notes/secret.md"))
        assertEquals(2, summary.skippedErrors)
        assertTrue("${summary.problems}", summary.problems.any { it.startsWith("Notes/Locked: ") })

        File(shared, "Notes/Locked").setReadable(true)
        File(shared, "Notes/secret.md").setReadable(true)
        assertEquals(OfflineSyncSummary(), sync())
    }

    @Test
    fun aVaultLeftWithOnlyHiddenFilesIsRestoredNotDeleted() = runBlocking {
        seedNotes()
        repo.putFolder("Notes/.obsidian")
        repo.putFile("Notes/.obsidian/app.json", "{}")
        repo.putFile("Notes/.obsidian/old.json", "old")
        pin("Notes")
        // "Select all, delete" in a file manager does not touch hidden folders.
        File(shared, "Notes").listFiles()!!.filterNot { it.name.startsWith(".") }.forEach { it.deleteRecursively() }
        File(shared, "Notes/.obsidian/app.json").writeText("{edited}")
        repo.remove("Notes/.obsidian/old.json")

        val summary = sync()
        assertEquals(0, summary.deletedRemote)
        assertServerIntact()
        assertEquals("Top", File(shared, "Notes/top.md").readText())
        // What is still on the phone keeps syncing normally.
        assertEquals("{edited}", repo.readText("Notes/.obsidian/app.json"))
        assertEquals(0, summary.conflicts)
        assertFalse(repo.exists("Notes/.obsidian/old.json"))
        assertFalse(File(shared, "Notes/.obsidian/old.json").exists())
        assertEquals(OfflineSyncSummary(), sync())

        // Deleting only some of the visible files is still a delete.
        assertTrue(File(shared, "Notes/Daily/1.md").delete())
        assertEquals(1, sync().deletedRemote)
        assertFalse(repo.exists("Notes/Daily/1.md"))
    }

    @Test
    fun aHalfReadableFolderThatLostItsFilesIsRestoredNotDeleted() = runBlocking {
        seedNotes()
        repo.putFolder("Notes/Locked")
        repo.putFile("Notes/Locked/a.md", "locked a")
        pin("Notes")
        assertTrue(File(shared, "Notes/Locked").setReadable(false))
        assertTrue(File(shared, "Notes/Daily").deleteRecursively())
        assertTrue(File(shared, "Notes/top.md").delete())

        assertEquals(0, sync().deletedRemote)
        assertServerIntact()
        assertEquals("Top", File(shared, "Notes/top.md").readText())

        File(shared, "Notes/Locked").setReadable(true)
        assertEquals(OfflineSyncSummary(), sync())
        assertEquals("locked a", repo.readText("Notes/Locked/a.md"))
    }

    @Test
    fun aFileEditedOnTheServerDuringThePinDoesNotFailTheFolder() = runBlocking {
        seedNotes()
        val busy = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) {
                if (path == "Notes/top.md") repo.putFile(path, "Top v2")
                if (path == "Notes/Daily/0.md") repo.remove(path)
                repo.download(path, destination, progress)
            }
        }
        assertEquals(FolderPinResult(4, true), pin("Notes", busy))
        assertEquals("Note 1", File(shared, "Notes/Daily/1.md").readText())
        sync()
        assertEquals("Top v2", File(shared, "Notes/top.md").readText())
        assertFalse(File(shared, "Notes/Daily/0.md").exists())
    }

    @Test
    fun skippedItemsCarryAReasonTheUserCanRead() = runBlocking {
        seedNotes()
        pin("Notes")
        repo.putFile("Notes/new.md", "new")
        val broken = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) =
                throw DriveFailure("ERR_FORBIDDEN", "This file is not allowed.", 403)
        }
        val engine = OfflineSyncEngine(store, cacheDir)
        engine.syncAccount("acct", broken)
        assertEquals(
            "1 item could not be synced. Notes/new.md: This file is not allowed.",
            engine.states.value.getValue("acct").lastError,
        )
        engine.syncAccount("acct", repo)
        assertEquals(null, engine.states.value.getValue("acct").lastError)
    }

    @Test
    fun aKilledDownloadDoesNotLeaveItsTempFileBehind() = runBlocking {
        seedNotes()
        store.markFolderPinned("acct", "Notes")
        sync()
        val old = System.currentTimeMillis() - 2 * 60 * 60 * 1000L
        fun temp(name: String, modified: Long) = File(shared, "Notes/$name").apply {
            writeText("partial")
            setLastModified(modified)
        }
        val abandoned = temp(".2440cb09-e96c-48e5-81a9-6d1576070275.taildrive.tmp", old)
        val inUse = temp(".3440cb09-e96c-48e5-81a9-6d1576070275.taildrive.tmp", System.currentTimeMillis())
        val notOurs = temp("mine.taildrive.tmp", old)

        sync()

        assertFalse(abandoned.exists())
        assertTrue(inUse.exists())
        assertTrue(notOurs.exists())
        assertServerIntact()
    }
}
