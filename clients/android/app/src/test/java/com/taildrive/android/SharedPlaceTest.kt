package com.taildrive.android

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Server names that cannot be told apart on the phone, and names the phone has to replace. */
class SharedPlaceTest : OfflineSyncTestCase() {
    private fun local(path: String) = File(shared, path)

    private fun mirrored(path: String) = store.mirrorTarget("acct", path)

    private fun assumeCaseIsIgnored() {
        local("probe").writeText("")
        assumeTrue("Needs storage that ignores case, like Android's", local("PROBE").exists())
        assertTrue(local("probe").delete())
    }

    private fun visible(folder: String) = local(folder).list()!!.filterNot(::isIgnoredMirrorName).sorted()

    private fun serverFiles(folder: String) = runBlocking { repo.listAll(folder) }
        .associate { it.path to if (it.isFolder) null else repo.readText(it.path) }

    /** Syncs until nothing moves, and checks that the server and the phone's [owner] stay as they are. */
    private suspend fun assertSettled(owner: String, text: String, other: String) {
        val before = serverFiles("Vault")
        val downloads = mutableListOf<String>()
        val counting = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) {
                downloads += path
                repo.download(path, destination, progress)
            }
        }
        repeat(3) {
            val summary = sync(counting)
            assertEquals(OfflineSyncSummary(skippedErrors = 1, problems = summary.problems), summary)
            assertTrue("${summary.problems}", summary.problems.single().startsWith("$other: "))
            assertEquals(before, serverFiles("Vault"))
        }
        assertEquals(emptyList<String>(), downloads)
        assertEquals(text, mirrored(owner).readText())
        assertFalse(store.load("acct").syncedFiles.containsKey(other))
        assertFalse(store.load("acct").entries.containsKey(other))
    }

    @Test
    fun serverFilesNamedAlikeAreNeverInstalledOverEachOther() = runBlocking {
        assumeCaseIsIgnored()
        repeat(10) { round ->
            val folder = "Vault"
            tearDown()
            setUp()
            repo.putFolder(folder)
            repo.putFile("$folder/a.md", "a")
            pin(folder)
            repo.putFile("$folder/ReadMe.md", "upper $round")
            repo.putFile("$folder/readme.md", "lower $round")
            sync()
            assertSettled("Vault/ReadMe.md", "upper $round", "Vault/readme.md")

            // Deleting one makes room for the other. Nobody has to rename anything any more.
            assertTrue(local("Vault/ReadMe.md").delete())
            assertEquals(OfflineSyncSummary(downloaded = 1, deletedRemote = 1), sync())
            assertFalse(repo.exists("Vault/ReadMe.md"))
            assertEquals("lower $round", repo.readText("Vault/readme.md"))
            assertEquals("lower $round", local("Vault/readme.md").readText())
            assertEquals(OfflineSyncSummary(), sync())
        }
    }

    @Test
    fun foldersNamedAlikeAreNeitherMergedNorDeleted() = runBlocking {
        assumeCaseIsIgnored()
        repo.putFolder("Vault")
        repo.putFolder("Vault/Notes")
        repo.putFile("Vault/Notes/a.md", "a")
        repo.putFile("Vault/Notes/same.md", "in Notes")
        pin("Vault")
        repo.putFolder("Vault/notes")
        repo.putFile("Vault/notes/b.md", "b")
        repo.putFile("Vault/notes/same.md", "in notes")
        sync()
        assertSettled("Vault/Notes/same.md", "in Notes", "Vault/notes")
        assertEquals(listOf("a.md", "same.md"), visible("Vault/Notes"))
        assertEquals(mapOf("Vault/notes/b.md" to "b", "Vault/notes/same.md" to "in notes"), serverFiles("Vault/notes"))
        assertEquals(mapOf("Vault/Notes/a.md" to "a", "Vault/Notes/same.md" to "in Notes"), serverFiles("Vault/Notes"))

        // The other folder arrives once this one is gone.
        repo.putFile("Vault/keep.md", "keep")
        sync()
        assertTrue(local("Vault/Notes").deleteRecursively())
        repeat(3) { sync() }
        assertFalse(repo.exists("Vault/Notes"))
        assertEquals("in notes", local("Vault/notes/same.md").readText())
        assertEquals("b", repo.readText("Vault/notes/b.md"))
    }

    private val refused = "Vault/a:b.md"
    private val likeItsSafeName = "Vault/${MirrorNames.safeName("a:b.md")}"

    @Test
    fun aNameEqualToTheSafeNameOfASyncedFileIsReportedNotDownloadedForever() = runBlocking {
        repo.putFolder("Vault")
        repo.putFile(refused, "refused")
        pin("Vault")
        repo.putFile(likeItsSafeName, "real")
        sync()
        assertSettled(refused, "refused", likeItsSafeName)

        mirrored(refused).writeText("refused, edited")
        assertEquals(1, sync().uploaded)
        assertEquals("refused, edited", repo.readText(refused))
        assertEquals("real", repo.readText(likeItsSafeName))

        repo.putFile("Vault/keep.md", "keep")
        sync()
        assertTrue(mirrored(refused).delete())
        repeat(2) { sync() }
        assertFalse(repo.exists(refused))
        assertEquals("real", local(likeItsSafeName).readText())
        assertEquals("real", repo.readText(likeItsSafeName))
    }

    @Test
    fun aRefusedNameThatMapsToASyncedFileDoesNotDeleteIt() = runBlocking {
        repo.putFolder("Vault")
        repo.putFile(likeItsSafeName, "real")
        pin("Vault")
        repo.putFile(refused, "refused")
        sync()
        assertSettled(likeItsSafeName, "real", refused)

        // It takes over the place when the server drops the other.
        repo.remove(likeItsSafeName)
        repeat(2) { assertEquals(0, sync().conflicts) }
        assertEquals("refused", mirrored(refused).readText())
        assertEquals(mapOf(refused to "refused"), serverFiles("Vault"))
    }

    @Test
    fun aFolderWithBothNamesCanStillBeMadeAvailableOffline() = runBlocking {
        repo.putFolder("Vault")
        repo.putFile(refused, "refused")
        repo.putFile(likeItsSafeName, "real")
        repo.putFolder("Vault/Q: why?")
        repo.putFile("Vault/Q: why?/inner.md", "inner")
        val folder = "Vault/${MirrorNames.safeName("Q: why?")}"
        repo.putFolder(folder)
        repo.putFile("$folder/real.md", "real inner")
        assertTrue(pin("Vault")!!.reconcile)
        val before = serverFiles("Vault")
        repeat(3) {
            val summary = sync()
            assertEquals(OfflineSyncSummary(skippedErrors = 2, problems = summary.problems), summary)
            assertEquals(before, serverFiles("Vault"))
            assertEquals(mapOf("Vault/Q: why?/inner.md" to "inner"), serverFiles("Vault/Q: why?"))
            assertEquals(mapOf("$folder/real.md" to "real inner"), serverFiles(folder))
        }
        assertEquals("real", local(likeItsSafeName).readText())
        assertEquals(listOf("real.md"), visible(folder))
    }

    @Test
    fun anIndexThatClaimsOneFileForTwoNamesIsRepairedWithoutLosingEither() = runBlocking {
        repo.putFolder("Vault")
        repo.putFile(likeItsSafeName, "real")
        repo.putFile("Vault/other.md", "other")
        pin("Vault")
        repo.putFile(refused, "refused")
        // The last download won the place, and the index lists both as synced.
        local(likeItsSafeName).writeText("refused")
        store.updateIndex("acct") { current ->
            val item = runBlocking { repo.find(refused)!! }
            current.copy(
                syncedFiles = current.syncedFiles + (refused to SyncBaselineFile(item.sha256!!, item.etag)),
                entries = current.entries + (refused to OfflineEntry(item, local(likeItsSafeName).path, 1L, item.sha256)),
            )
        }
        repeat(3) { assertEquals(0, sync().deletedRemote) }
        assertEquals("real", repo.readText(likeItsSafeName))
        assertEquals("refused", repo.readText(refused))
        assertEquals("real", local(likeItsSafeName).readText())
    }

    @Test
    fun singlePinnedFilesNeverShareOnePlace() = runBlocking {
        suspend fun pinFile(path: String): Throwable? = runCatching {
            val download = Files.createTempFile(cacheDir.toPath(), "pin", ".part").toFile()
            repo.download(path, download)
            store.installPinnedFile("acct", repo.find(path)!!, download)
        }.exceptionOrNull()
        repo.putFolder("Vault")
        repo.putFile(refused, "refused")
        repo.putFile(likeItsSafeName, "real")
        assertEquals(null, pinFile(refused))
        assertTrue("${pinFile(likeItsSafeName)?.message}", "cannot tell" in pinFile(likeItsSafeName)?.message.orEmpty())
        assertEquals("refused", mirrored(refused).readText())
        assertEquals(OfflineSyncSummary(), sync())

        // An older version accepted both.
        store.updateIndex("acct") { it.copy(pinnedFiles = it.pinnedFiles + likeItsSafeName) }
        repeat(2) {
            assertEquals(1, sync().skippedErrors)
            assertEquals(mapOf(refused to "refused", likeItsSafeName to "real"), serverFiles("Vault"))
            assertEquals("refused", mirrored(refused).readText())
        }
    }

    private fun seedTwinFolders() {
        for (folder in listOf("Vault", "vault")) {
            repo.putFolder(folder)
            repo.putFolder("$folder/Empty $folder")
            repo.putFile("$folder/in $folder.md", folder)
        }
        repo.putFile("vault/single.md", "single")
    }

    private fun assertTwinFoldersApart() {
        assertEquals(mapOf("Vault/Empty Vault" to null, "Vault/in Vault.md" to "Vault"), serverFiles("Vault"))
        assertEquals(
            mapOf("vault/Empty vault" to null, "vault/in vault.md" to "vault", "vault/single.md" to "single"),
            serverFiles("vault"),
        )
    }

    private suspend fun pinSingle() {
        val download = Files.createTempFile(cacheDir.toPath(), "pin", ".part").toFile()
        repo.download("vault/single.md", download)
        store.installPinnedFile("acct", repo.find("vault/single.md")!!, download)
    }

    @Test
    fun offlineFoldersNamedAlikeAreNeverMixedUp() = runBlocking {
        assumeCaseIsIgnored()
        seedTwinFolders()
        pin("Vault")
        for (attempt in listOf(runCatching { pin("vault") }, runCatching { pinSingle() })) {
            assertTrue("$attempt", "cannot tell its name from Vault" in attempt.exceptionOrNull()?.message.orEmpty())
        }
        assertEquals(OfflineSyncSummary(), sync())
        assertTwinFoldersApart()

        // An older version accepted them.
        store.updateIndex("acct") {
            it.copy(pinnedFolders = it.pinnedFolders + "vault", pinnedFiles = it.pinnedFiles + "vault/single.md")
        }
        repeat(3) {
            val summary = sync()
            assertEquals(OfflineSyncSummary(skippedErrors = 1, problems = summary.problems), summary)
            assertTwinFoldersApart()
        }
        assertEquals("Vault", local("Vault/in Vault.md").readText())

        // Dropping the second one leaves the first one's files and folders alone.
        store.unpinFolder("acct", "vault")
        assertEquals(OfflineSyncSummary(), sync())
        assertTrue(local("Vault/Empty Vault").isDirectory)
        assertTwinFoldersApart()
    }

    @Test
    fun offlineFoldersNamedAlikeStayApartWhenTheyMoveToSharedStorage() = runBlocking {
        assumeCaseIsIgnored()
        seedTwinFolders()
        sharedAccess = false
        pin("Vault")
        // What an older version did on private storage, where names may differ only by case.
        val file = File(metadataDir, "acct/lower/in vault.md").apply { parentFile!!.mkdirs(); writeText("vault") }
        store.updateIndex("acct") {
            val item = runBlocking { repo.find("vault/in vault.md")!! }
            it.copy(
                pinnedFolders = it.pinnedFolders + "vault",
                syncedFolders = it.syncedFolders + "vault" + "vault/Empty vault",
                syncedFiles = it.syncedFiles + (item.path to SyncBaselineFile(item.sha256!!, item.etag)),
                entries = it.entries + (item.path to OfflineEntry(item, file.path, 1L, item.sha256)),
            )
        }
        sharedAccess = true
        repeat(3) {
            val summary = sync()
            assertEquals(OfflineSyncSummary(skippedErrors = 1, problems = summary.problems), summary)
            assertTwinFoldersApart()
        }
        assertEquals(listOf("Empty Vault", "in Vault.md"), visible("Vault"))
    }

    @Test
    fun deletingTheHiddenTwinOfAFolderInTheAppLeavesTheOtherAlone() = runBlocking {
        assumeCaseIsIgnored()
        repo.putFolder("Vault")
        repo.putFolder("Vault/Notes")
        repo.putFolder("Vault/Notes/Empty")
        repo.putFile("Vault/keep.md", "keep")
        pin("Vault")
        repo.putFolder("Vault/notes")
        sync()
        repo.remove("Vault/notes")
        store.unpinFolder("acct", "Vault/notes")
        repeat(2) { assertEquals(OfflineSyncSummary(), sync()) }
        assertTrue(repo.exists("Vault/Notes/Empty"))
        assertTrue(local("Vault/Notes/Empty").isDirectory)
    }

    @Test
    fun emptyFoldersAnOlderVersionCouldNotFillAreMovedToTheirSafeName() = runBlocking {
        repo.putFolder("Vault")
        repo.putFolder("Vault/Q: why?")
        repo.putFolder("Vault/Q: why?/Sub")
        repo.putFile("Vault/Q: why?/Sub/inner.md", "inner")
        repo.putFolder("Vault/Q: why?/Empty")
        repo.putFolder("Vault/Q: why?/Empty/deep | er")
        // Android lets an app create folders with these names, but no file below them.
        assertTrue(local("Vault/Q: why?/Sub").mkdirs())
        assertTrue(local("Vault/Q: why?/Empty/deep | er").mkdirs())
        assertTrue(local("Vault/Q: why?/Mine").mkdirs())
        pin("Vault")
        sync()
        val names = shared.walkTopDown().map { it.name }.toList()
        assertTrue("$names", names.none { name -> name.any { it in "\"*:<>?|" } })
        assertEquals("inner", mirrored("Vault/Q: why?/Sub/inner.md").readText())
        assertTrue(mirrored("Vault/Q: why?/Empty/deep | er").isDirectory)
        // The folder the user added is kept as well.
        assertTrue(repo.exists("Vault/Q: why?/Mine"))
        assertEquals(1, repo.listAll("Vault").size)
        assertEquals(OfflineSyncSummary(), sync())
        assertTrue(repo.exists("Vault/Q: why?/Empty/deep | er"))
    }

    @Test
    fun aFolderThatHoldsFilesKeepsTheNameThePhoneAccepted() = runBlocking {
        // Private storage and Android 10 accept these names.
        repo.putFolder("Vault")
        repo.putFolder("Vault/Q: why?")
        repo.putFile("Vault/Q: why?/inner.md", "inner")
        assertTrue(local("Vault/Q: why?").mkdirs())
        local("Vault/Q: why?/mine.md").writeText("mine")
        pin("Vault")
        sync()
        assertEquals("mine", repo.readText("Vault/Q: why?/mine.md"))
        assertEquals("inner", local("Vault/Q: why?/inner.md").readText())
        assertEquals(OfflineSyncSummary(), sync())

        // A second folder with files under the safe name is left alone, and nothing is deleted.
        val second = local("Vault/${MirrorNames.safeName("Q: why?")}")
        assertTrue(second.mkdirs())
        File(second, "extra.md").writeText("extra")
        repeat(2) {
            val summary = sync()
            assertEquals(OfflineSyncSummary(skippedErrors = 1, problems = summary.problems), summary)
        }
        assertEquals(1, repo.listAll("Vault").size)
        assertEquals("extra", File(second, "extra.md").readText())
        assertTrue(File(second, "extra.md").renameTo(local("Vault/Q: why?/extra.md")))
        assertEquals(OfflineSyncSummary(uploaded = 1), sync())
        assertFalse(second.exists())
    }

    @Test
    fun theConflictCopyOfARefusedNameKeepsItsRealName() = runBlocking {
        val path = "Vault/Meeting: 10am?.md"
        repo.putFolder("Vault")
        repo.putFile(path, "v1")
        repo.putFile("Vault/plain.md", "plain")
        pin("Vault")
        mirrored(path).writeText("from the phone")
        repo.putFile(path, "from the Mac")
        // The first upload of the copy fails, so its name has to survive until the next sync.
        val full = object : TailDriveRepository by repo {
            override suspend fun upload(
                path: String,
                source: UploadSource,
                progress: (TransferProgress) -> Unit,
                ifMatch: String?,
            ): UploadResult = throw DriveFailure("ERR_DISK_FLOOR", "The server is out of space.", 507)
        }
        assertEquals(1, sync(full).conflicts)
        store = openStore()
        assertEquals(OfflineSyncSummary(uploaded = 1), sync())
        assertEquals("from the Mac", mirrored(path).readText())
        val copy = repo.listAll("Vault").single { "(conflict" in it.name }
        assertTrue(copy.name, copy.name.startsWith("Meeting: 10am? (conflict android-"))
        assertEquals("from the phone", repo.readText(copy.path))
        assertEquals(3, repo.listAll("Vault").size)
        assertEquals(OfflineSyncSummary(), sync())
    }

    @Test
    fun theConflictCopyOfARefusedFolderNameKeepsItsRealName() = runBlocking {
        repo.putFolder("Vault")
        repo.putFolder("Vault/Q: why?")
        repo.putFile("Vault/Q: why?/inner.md", "inner")
        repo.putFile("Vault/plain.md", "plain")
        pin("Vault")
        mirrored("Vault/Q: why?/inner.md").writeText("inner, edited")
        repo.remove("Vault/Q: why?/inner.md")
        repo.remove("Vault/Q: why?")
        repo.putFile("Vault/Q: why?", "now a file")
        repeat(2) { sync() }
        val copy = repo.listAll("Vault").single { "(conflict" in it.name }
        assertTrue(copy.name, copy.isFolder && copy.name.startsWith("Q: why? (conflict android-"))
        assertEquals("inner, edited", repo.readText("${copy.path}/inner.md"))
        assertEquals("now a file", mirrored("Vault/Q: why?").readText())
        assertEquals(OfflineSyncSummary(), sync())
    }

    /**
     * Another device puts the file [standIn] in place of [folder], whose files were edited here, and brings
     * the folder back as it was before this phone lists the files for the [restoredBefore]th time.
     */
    private suspend fun assertAFolderSetAsideIsForgotten(folder: String, standIn: String, restoredBefore: Int) {
        val root = folder.substringBefore('/')
        val case = "$folder, $standIn, $restoredBefore"
        val files = listOf("child.md", "10am?.md", "sub: x/deep?.md", "sub: x/plain.md")
        fun fill() {
            listOf(root, folder, "$folder/sub: x").forEach(repo::putFolder)
            files.forEach { repo.putFile("$folder/$it", "v1 of $it") }
        }
        repo.putFolder(root)
        repo.putFile("$root/plain.md", "plain")
        fill()
        pin(root)
        assertEquals(case, OfflineSyncSummary(), sync())
        files.forEach { mirrored("$folder/$it").writeText("v2 of $it") }
        mirrored("$folder/new idea.md").writeText("new")
        files.forEach { repo.remove("$folder/$it") }
        listOf("$folder/sub: x", folder).forEach(repo::remove)
        repo.putFile(standIn, "a file now")
        var passes = 0
        repo.onBeforeList = { path ->
            if (path == folder.substringBeforeLast('/', "") && ++passes == restoredBefore) {
                repo.remove(standIn)
                fill()
            }
        }
        assertEquals(case, 0, List(4) { sync().deletedRemote }.sum())
        assertTrue("$case: $passes passes", passes >= restoredBefore)
        // The next sync already finds the stand-in on the phone, and keeps that too.
        val copies = serverFiles(root).filterKeys { "(conflict" in it }
        assertEquals("$case: $copies", listOf("a file now").drop(3 - restoredBefore), copies.values.filterNotNull())
        val copy = copies.keys.single { copies[it] == null }
        assertTrue("$case: $copy", copy.startsWith("$standIn (conflict android-"))
        for (file in files) {
            assertEquals("$case, $file", "v1 of $file", repo.readText("$folder/$file"))
            assertEquals("$case, $file", "v1 of $file", mirrored("$folder/$file").readText())
            assertTrue("$case, $file: ${serverFiles(copy)}", repo.exists("$copy/$file"))
            assertEquals("$case, $file", "v2 of $file", repo.readText("$copy/$file"))
        }
        assertEquals(case, "new", repo.readText("$copy/new idea.md"))
        val names = serverFiles(copy).keys.mapTo(HashSet()) { it.substringAfterLast('/') }
        assertEquals(case, setOf("child.md", "10am?.md", "sub: x", "new idea.md"), names)
        assertEquals(case, OfflineSyncSummary(), sync())
    }

    @Test
    fun aFolderSetAsideIsForgottenWithEverythingInItWhateverItsNames() = runBlocking {
        for (folder in listOf("Vault/docs", "Vault/Q: why?")) {
            for (restoredBefore in 2..3) {
                tearDown()
                setUp()
                assertAFolderSetAsideIsForgotten(folder, folder, restoredBefore)
            }
        }
    }

    @Test
    fun aCopyNobodyElseKnowsKeepsItsRealNameWhenItsFolderIsSetAside() = runBlocking {
        val path = "Vault/docs/Meeting: 10am?.md"
        listOf("Vault", "Vault/docs").forEach(repo::putFolder)
        repo.putFile("Vault/plain.md", "plain")
        repo.putFile(path, "v1")
        pin("Vault")
        mirrored(path).writeText("from the phone")
        repo.putFile(path, "from the Mac")
        val full = object : TailDriveRepository by repo {
            override suspend fun upload(
                path: String,
                source: UploadSource,
                progress: (TransferProgress) -> Unit,
                ifMatch: String?,
            ): UploadResult = throw DriveFailure("ERR_DISK_FLOOR", "The server is out of space.", 507)
        }
        assertEquals(1, sync(full).conflicts)
        repo.remove(path)
        repo.remove("Vault/docs")
        repo.putFile("Vault/docs", "a file now")
        repeat(2) { sync() }
        val folder = repo.listAll("Vault").single { it.isFolder }
        val names = repo.listAll(folder.path).map { it.name }
        assertTrue("$names", names.single { "(conflict" in it }.startsWith("Meeting: 10am? (conflict android-"))
    }

    @Test
    fun aFolderSetAsideForAFileInOtherCaseIsForgottenAsWell() = runBlocking {
        assumeCaseIsIgnored()
        // Names the phone refuses need no such case: their safe names differ by more than case.
        for (restoredBefore in 2..3) {
            tearDown()
            setUp()
            assertAFolderSetAsideIsForgotten("Vault/Docs", "Vault/docs", restoredBefore)
        }
    }
}
