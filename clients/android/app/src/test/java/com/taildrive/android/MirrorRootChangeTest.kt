package com.taildrive.android

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline files move between private and shared storage when the user allows or revokes file access. */
class MirrorRootChangeTest : OfflineSyncTestCase() {
    private fun local(path: String) = File(shared, path)

    private fun startOver(moment: Int) {
        tearDown()
        setUp()
        sharedAccess = true
        lookups = 0
        this.moment = moment
    }

    private var lookups = 0
    private var moment = 0

    private fun atMoment(change: () -> Unit) {
        lookups = 0
        onMirrorLookup = { if (++lookups == moment) change() }
    }

    /** Runs [scenario] once for every point at which the app asks where the mirror is. */
    private fun atEveryMoment(scenario: suspend () -> Unit) = runBlocking {
        var reached = 0
        for (next in 1..60) {
            startOver(next)
            try {
                scenario()
            } catch (failure: Throwable) {
                throw AssertionError("moment $next: ${failure.message}", failure)
            }
            if (lookups < next) break
            reached = next
        }
        assertTrue("$reached", reached > 5)
    }

    private suspend fun pinFile(path: String) {
        val download = Files.createTempFile(cacheDir.toPath(), "pin", ".part").toFile()
        repo.download(path, download)
        store.installPinnedFile("acct", repo.find(path)!!, download)
    }

    private fun serverTexts(folder: String) =
        runBlocking { repo.listAll(folder) }.filter { !it.isFolder }.map { repo.readText(it.path) }

    private fun assertAllHere() {
        repeat(3) { assertEquals("Note $it", local("Notes/Daily/$it.md").readText()) }
        assertEquals("Top", local("Notes/top.md").readText())
        assertTrue(local("Notes/Empty").isDirectory)
    }

    @Test
    fun allowingFileAccessDuringASyncNeverDeletesServerFiles() = atEveryMoment {
        seedNotes()
        repo.putFolder("Archive")
        repo.putFile("Archive/a.md", "a")
        repo.putFile("Archive/b.md", "b")
        sharedAccess = false
        pin("Archive")
        pin("Notes")
        // Left behind by an earlier time with file access.
        local("Notes").mkdirs()
        local("Notes/top.md").writeText("Older top")
        atMoment { sharedAccess = true }

        repeat(2) {
            assertEquals(0, sync().deletedRemote)
            assertServerIntact()
        }
        sharedAccess = true
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()
        assertAllHere()
        assertEquals("b", local("Archive/b.md").readText())
        assertTrue("${serverTexts("Notes")}", "Older top" in serverTexts("Notes"))
        assertEquals(OfflineSyncSummary(), sync())
    }

    @Test
    fun movingTheFilesDuringASyncNeverDeletesServerFiles() = atEveryMoment {
        seedNotes()
        sharedAccess = false
        pin("Notes")
        repo.putFile("Notes/new.md", "new")
        // What the app does as soon as the user comes back from the settings.
        atMoment {
            sharedAccess = true
            store.migrateToActiveMirrorIfNeeded("acct")
        }
        assertEquals(0, sync().deletedRemote)
        sharedAccess = true
        assertEquals(0, sync().deletedRemote)
        assertServerIntact()
        assertAllHere()
        assertEquals("new", local("Notes/new.md").readText())
        assertEquals(shared.path, store.load("acct").mirrorRoot)
    }

    @Test
    fun allowingFileAccessDuringASyncNeverMixesUpSinglePinnedFiles() = atEveryMoment {
        repo.putFile("plan.md", "Plan v2")
        repo.putFile("other.md", "Other")
        sharedAccess = false
        pinFile("other.md")
        pinFile("plan.md")
        local("plan.md").writeText("Plan v1")
        atMoment { sharedAccess = true }

        repeat(2) { sync() }
        assertEquals("Plan v2", repo.readText("plan.md"))
        assertEquals("Other", repo.readText("other.md"))
        sharedAccess = true
        sync()
        assertEquals("Plan v2", repo.readText("plan.md"))
        assertEquals("Plan v2", local("plan.md").readText())
        assertEquals("Other", local("other.md").readText())
        val names = shared.list()!!.toList()
        assertTrue("$names", names.any { "(conflict" in it && local(it).readText() == "Plan v1" })
    }

    @Test
    fun losingFileAccessDuringASyncKeepsSinglePinnedFiles() = atEveryMoment {
        repo.putFile("plan.md", "Plan v1")
        repo.putFile("other.md", "Other")
        pinFile("other.md")
        pinFile("plan.md")
        local("plan.md").writeText("Plan v2")
        atMoment { sharedAccess = false }

        repeat(2) { sync() }
        assertEquals(setOf("plan.md", "other.md"), store.load("acct").pinnedFiles.filterNot { "(conflict" in it }.toSet())
        assertTrue(repo.readText("plan.md") in setOf("Plan v1", "Plan v2"))
        sharedAccess = true
        onMirrorLookup = {}
        sync()
        assertEquals("Other", repo.readText("other.md"))
        assertTrue("${serverTexts("")}", "Plan v2" in serverTexts(""))
    }

    @Test
    fun allowingFileAccessWhileAFolderIsDownloadedKeepsEmptyFoldersOnTheServer() = atEveryMoment {
        seedNotes()
        sharedAccess = false
        atMoment { sharedAccess = true }
        pin("Notes")
        sharedAccess = true
        repeat(2) {
            assertEquals(0, sync().deletedRemote)
            assertServerIntact()
        }
        assertAllHere()
        assertEquals(OfflineSyncSummary(), sync())
    }

    @Test
    fun aFilePinnedAfterAllowingFileAccessDoesNotHideThatFoldersStillHaveToMove() = runBlocking {
        repo.putFolder("Notes")
        repo.putFolder("Notes/Empty")
        repo.putFile("plan.md", "Plan")
        sharedAccess = false
        pin("Notes")
        sharedAccess = true
        pinFile("plan.md")
        assertTrue(local("Notes/Empty").isDirectory)
        assertEquals(OfflineSyncSummary(), sync())
        assertTrue(repo.exists("Notes/Empty"))
    }
}
