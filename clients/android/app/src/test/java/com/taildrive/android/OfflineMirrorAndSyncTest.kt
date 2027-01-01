package com.taildrive.android

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OfflineMirrorAndSyncTest {
    private lateinit var tempRoot: File
    private lateinit var metadataDir: File
    private lateinit var sharedMirrorDir: File
    private lateinit var cacheDir: File

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("td-mirror-sync-test").toFile()
        metadataDir = File(tempRoot, "app-files/offline").apply { mkdirs() }
        sharedMirrorDir = File(tempRoot, "storage/Documents/TailDrive").apply { mkdirs() }
        cacheDir = File(tempRoot, "app-cache").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    @Test
    fun obsidianVaultDetectionAndUriEncodingWorkForFoldersSubfoldersAndNotes() {
        val vault = File(sharedMirrorDir, "Second Brain").apply { mkdirs() }
        File(vault, ".obsidian").mkdirs()
        File(vault, ".obsidian/app.json").writeText("{}")
        val dailyDir = File(vault, "Daily Notes").apply { mkdirs() }
        val note = File(dailyDir, "2026-12-14 café.md").apply { writeText("# Hello") }
        val nonVault = File(sharedMirrorDir, "Books").apply { mkdirs() }
        val bookFile = File(nonVault, "dune.pdf").apply { writeText("pdf") }

        val vaultHit = LocalMirrorAccess.findObsidianVault(sharedMirrorDir, vault)
        assertNotNull(vaultHit)
        assertEquals("Second Brain", vaultHit!!.vaultName)
        assertNull(vaultHit.relativeFilePath)
        assertEquals("obsidian://open?vault=Second%20Brain", LocalMirrorAccess.buildObsidianUri(vaultHit))

        val subHit = LocalMirrorAccess.findObsidianVault(sharedMirrorDir, dailyDir)
        assertNotNull(subHit)
        assertEquals("Second Brain", subHit!!.vaultName)
        assertNull(subHit.relativeFilePath)

        val noteHit = LocalMirrorAccess.findObsidianVault(sharedMirrorDir, note)
        assertNotNull(noteHit)
        assertEquals("Second Brain", noteHit!!.vaultName)
        assertEquals("Daily Notes/2026-12-14 café.md", noteHit.relativeFilePath)
        assertEquals(
            "obsidian://open?vault=Second%20Brain&file=Daily%20Notes%2F2026-12-14%20caf%C3%A9.md",
            LocalMirrorAccess.buildObsidianUri(noteHit),
        )

        assertNull(LocalMirrorAccess.findObsidianVault(sharedMirrorDir, nonVault))
        assertNull(LocalMirrorAccess.findObsidianVault(sharedMirrorDir, bookFile))

        assertEquals(
            "Documents/TailDrive/Second Brain",
            LocalMirrorAccess.displayLocalPath(vault, File(tempRoot, "storage")),
        )
        assertEquals("text/markdown", LocalMirrorAccess.inferMimeType("note.md", null))
        assertEquals("text/markdown", LocalMirrorAccess.inferMimeType("note.md", "application/octet-stream"))
        assertEquals("application/pdf", LocalMirrorAccess.inferMimeType("doc.pdf", "application/pdf"))
    }

    @Test
    fun pinLargeVaultWhileCheckingForUpdates() = runBlocking {
        val vault = "Second Brain"
        val longNote = "$vault/${"a".repeat(240)}.md"
        val repo = InMemoryTailDriveRepository().apply {
            putFolder(vault)
            putFolder("$vault/.obsidian")
            putFolder("$vault/Empty")
            putFile("$vault/.obsidian/app.json", "{}")
            putFile("$vault/.DS_Store", "ignore")
            putFile(longNote, "")
            repeat(320) { putFile("$vault/café $it.md", "Note $it") }
        }
        val entered = CountDownLatch(MAX_CONCURRENT_DOWNLOADS)
        val release = CountDownLatch(1)
        val blocked = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                repo.download(path, destination, progress)
            }
        }
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val coordinator = TransferCoordinator()
        val pin = OfflineFolderPin(store, coordinator, cacheDir)
        val checkpoints = mutableSetOf<Int>()
        val download = async(Dispatchers.IO) {
            pin.pin("acct", vault, blocked, { true }, { true }) {
                checkpoints += store.load("acct").entries.size
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(0, coordinator.downloadPermits.availablePermits)
            assertEquals("current", UpdateCheckRunner().check(null, totalTimeoutMs = 2_000) { "current" })
            assertFalse(download.isCompleted)
        } finally {
            release.countDown()
        }
        assertEquals(FolderPinResult(322, false), download.await())
        assertTrue("Too many index rewrites: $checkpoints", checkpoints.size in 2..7)
        val restored = OfflineStore(metadataDir) { sharedMirrorDir }.load("acct")
        assertEquals(setOf(vault), restored.pinnedFolders)
        assertEquals(322, restored.entries.size)
        assertEquals(restored.entries.keys, restored.syncedFiles.keys)
        assertTrue(restored.pinnedFiles.isEmpty())
        assertTrue(File(sharedMirrorDir, "$vault/Empty").isDirectory)
        assertTrue(File(sharedMirrorDir, longNote).isFile)
        assertEquals("{}", File(sharedMirrorDir, "$vault/.obsidian/app.json").readText())
        assertFalse(File(sharedMirrorDir, "$vault/.DS_Store").exists())
        assertTrue(cacheDir.list().orEmpty().isEmpty())
    }

    @Test
    fun pinShowsPartialBytesAndFinishesNotesBeforeSlowAttachments() = runBlocking {
        val vault = "SecondBrain"
        val repo = InMemoryTailDriveRepository().apply {
            putFolder(vault)
            repeat(4) { putFile("$vault/attachment-$it", "x".repeat(1024)) }
            repeat(620) { putFile("$vault/note-$it.md", "note") }
        }
        val release = CompletableDeferred<Unit>()
        val partial = CompletableDeferred<OfflinePinEvent.Progress>()
        val slow = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) {
                if ("attachment" in path) {
                    progress(TransferProgress.Bytes(512, 1024))
                    release.await()
                }
                repo.download(path, destination, progress)
            }
        }
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val pin = OfflineFolderPin(store, TransferCoordinator(), cacheDir)
        val updates = mutableListOf<OfflinePinEvent.Progress>()
        val download = async {
            withFolderPinProgress(publish = { event ->
                updates += event
                if (event.completed == 620 && event.bytes == 620 * 4L + 4 * 512L) partial.complete(event)
            }) { report ->
                pin.pin("acct", vault, slow, { true }, { true }, report)
            }
        }
        try {
            val stalled = withTimeout(10_000) { partial.await() }
            assertEquals(624, stalled.total)
            assertEquals(620 * 4L + 4 * 1024L, stalled.totalBytes)
            assertTrue(store.load("acct").entries.isNotEmpty())
            assertFalse(store.load("acct").hasPinnedTargets)
        } finally {
            release.complete(Unit)
        }
        assertEquals(FolderPinResult(624, false), download.await())
        assertEquals(624, updates.last().completed)
        assertEquals(updates.last().totalBytes, updates.last().bytes)
        assertEquals(624, store.load("acct").entries.size)
        assertTrue(cacheDir.list().orEmpty().isEmpty())
    }

    @Test
    fun interruptedVaultCheckpointsCompletedFilesAndResumesWithoutOverwritingLocalEdits() = runBlocking {
        val vault = "Second Brain"
        val repo = InMemoryTailDriveRepository().apply {
            putFolder(vault)
            repeat(10) { putFile("$vault/$it.md", "Note $it") }
        }
        val attempts = AtomicInteger()
        val interrupted = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) {
                if (attempts.incrementAndGet() == 5) throw DriveFailure("ERR_NETWORK", "Disconnected", retryable = true)
                repo.download(path, destination, progress)
            }
        }
        val coordinator = TransferCoordinator(maxDownloads = 1)
        val initial = OfflineStore(metadataDir) { sharedMirrorDir }
        val pin = OfflineFolderPin(initial, coordinator, cacheDir)
        val failure = runCatching { pin.pin("acct", vault, interrupted, { true }, { true }) { } }.exceptionOrNull()
        assertTrue(failure is DriveFailure && failure.retryable)
        assertTrue(cacheDir.list().orEmpty().isEmpty())

        val restored = OfflineStore(metadataDir) { sharedMirrorDir }
        val partial = restored.load("acct")
        assertEquals(4, partial.entries.size)
        assertFalse(partial.hasPinnedTargets)
        assertTrue(partial.pinnedFolders.isEmpty())
        assertTrue(partial.pinnedFiles.isEmpty())
        assertTrue(restored.listOfflineItems("acct", "").isEmpty())
        val note = partial.entries.values.first()
        File(note.localPath).writeText("Local edit")
        val resumed = OfflineFolderPin(restored, coordinator, cacheDir)
        val result = resumed.pin("acct", vault, interrupted, { true }, { true }) { }
        assertEquals(FolderPinResult(10, true), result)
        assertEquals(11, attempts.get())
        assertEquals("Local edit", File(note.localPath).readText())
        OfflineSyncEngine(restored, cacheDir).syncAccount("acct", repo, onlyFolder = vault)
        assertEquals("Local edit", repo.readText(note.item.path))
        assertEquals(10, restored.load("acct").entries.size)
    }

    @Test
    fun vaultPinPreservesNotesCreatedDuringDownloadAndCleansUpOnCancellation() = runBlocking {
        val vault = "Second Brain"
        val path = "$vault/Note.md"
        val repo = InMemoryTailDriveRepository().apply {
            putFolder(vault)
            putFile(path, "remote")
        }
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val pin = OfflineFolderPin(store, TransferCoordinator(), cacheDir)
        var active = true
        val cancelled = pin.pin("acct", vault, repo, { active }, { true }) {
            if (it.completed > 0) active = false
        }
        assertNull(cancelled)
        assertTrue(cacheDir.list().orEmpty().isEmpty())
        assertFalse(store.load("acct").hasPinnedTargets)
        assertFalse(File(sharedMirrorDir, path).exists())

        val result = pin.pin("acct", vault, repo, { true }, { true }) {
            if (it.completed > 0) File(sharedMirrorDir, path).writeText("mine")
        }
        assertEquals(FolderPinResult(1, true), result)
        assertEquals("mine", File(sharedMirrorDir, path).readText())
        assertFalse(path in store.load("acct").syncedFiles)
        assertTrue(cacheDir.list().orEmpty().isEmpty())
    }

    @Test
    fun offlineStoreMirrorsHierarchySupportsOfflineBrowsingMigrationAndSafeUnpin() {
        var useShared = false
        val store = OfflineStore(metadataDir) { if (useShared) sharedMirrorDir else null }
        val acct = "acct-obsidian"

        // Pin while in private storage first.
        store.markFolderPinned(acct, "SecondBrain")
        val noteContent = "# Initial note\n"
        val noteSha = sha256(noteContent.byteInputStream()).hex
        val noteItem = fileItem("SecondBrain/Daily/today.md", noteContent, noteSha)
        val stage1 = File(cacheDir, "s1.tmp").apply { writeText(noteContent) }
        val privateInstalled = store.installPinnedFile(acct, noteItem, stage1, explicitPin = false)
        assertTrue(privateInstalled.isFile)
        assertTrue(LocalMirrorAccess.isInsideDirectory(metadataDir, privateInstalled))

        // Standalone pinned file outside SecondBrain.
        val standaloneText = "Standalone content"
        val standaloneSha = sha256(standaloneText.byteInputStream()).hex
        val standaloneItem = fileItem("Books/guide.md", standaloneText, standaloneSha)
        val stage2 = File(cacheDir, "s2.tmp").apply { writeText(standaloneText) }
        store.installPinnedFile(acct, standaloneItem, stage2, explicitPin = true)

        // Grant shared storage access -> migrate cleanly into Documents/TailDrive.
        useShared = true
        val migrated = store.migrateToActiveMirrorIfNeeded(acct)
        assertEquals(2, migrated)
        val mirroredNote = File(sharedMirrorDir, "SecondBrain/Daily/today.md")
        val mirroredStandalone = File(sharedMirrorDir, "Books/guide.md")
        assertTrue(mirroredNote.isFile)
        assertEquals(noteContent, mirroredNote.readText())
        assertTrue(mirroredStandalone.isFile)
        assertFalse("Private mirror copy should be cleaned up", privateInstalled.exists())

        // Simulate user creating a brand-new note in Obsidian while offline!
        val offlineCreated = File(sharedMirrorDir, "SecondBrain/Daily/obsidian-draft.md")
        offlineCreated.writeText("# Draft written offline")

        // In-app offline browsing: root shows SecondBrain folder + standalone file (not nested files).
        val rootOffline = store.listOfflineItems(acct, "")
        assertEquals(setOf("SecondBrain", "Books/guide.md"), rootOffline.map { it.path }.toSet())
        val sbFolder = rootOffline.first { it.path == "SecondBrain" }
        assertTrue(sbFolder.isFolder)
        assertEquals(2L, sbFolder.folderFileCount)

        // Browsing into SecondBrain -> Daily shows both synced and newly created Obsidian draft!
        val sbChildren = store.listOfflineItems(acct, "SecondBrain")
        assertEquals(listOf("SecondBrain/Daily"), sbChildren.map { it.path })
        assertTrue(store.load(acct).isPinned(sbChildren.first()))
        assertEquals("SecondBrain", store.load(acct).pinnedAncestorOf("SecondBrain/Daily"))

        val dailyChildren = store.listOfflineItems(acct, "SecondBrain/Daily")
        assertEquals(
            setOf("SecondBrain/Daily/today.md", "SecondBrain/Daily/obsidian-draft.md"),
            dailyChildren.map { it.path }.toSet(),
        )
        val draftItem = dailyChildren.first { it.path == "SecondBrain/Daily/obsidian-draft.md" }
        assertTrue(store.load(acct).isPinned(draftItem))
        assertEquals(offlineCreated.canonicalPath, store.localFileAnyVersion(acct, draftItem.path)?.canonicalPath)

        // Safe unpin: modify today.md locally too -> unpinning SecondBrain must KEEP both modified & new notes!
        mirroredNote.writeText("# Edited in Obsidian!\n")
        val unpinResult = store.unpinFolder(acct, "SecondBrain")
        assertEquals(0, unpinResult.removedFiles)
        assertEquals(2, unpinResult.keptModifiedFiles)
        assertTrue("Edited note must not be destroyed on unpin", mirroredNote.isFile)
        assertTrue("Brand-new local Obsidian note must not be destroyed on unpin", offlineCreated.isFile)
        assertFalse(store.load(acct).pinnedFolders.contains("SecondBrain"))

        // Unpinning unmodified standalone file deletes it cleanly.
        val standaloneUnpin = store.unpinFile(acct, "Books/guide.md")
        assertEquals(1, standaloneUnpin.removedFiles)
        assertEquals(0, standaloneUnpin.keptModifiedFiles)
        assertFalse(mirroredStandalone.exists())
    }

    @Test
    fun twoWaySyncHandlesObsidianVaultEditsAddsDeletesConflictsAndGuards() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("SecondBrain")
        repo.putFolder("SecondBrain/.obsidian")
        repo.putFolder("SecondBrain/Daily")
        repo.putFile("SecondBrain/.obsidian/app.json", """{"livePreview":true}""")
        repo.putFile("SecondBrain/README.md", "# SecondBrain v1")
        repo.putFile("SecondBrain/Daily/2026-12-13.md", "Old journal")
        repo.putFile("SecondBrain/Scratch.md", "Delete me locally")
        repo.putFile("SecondBrain/RemoteRemove.md", "Will be deleted on Mac")

        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val now = AtomicLong(1_700_000_000_000L)
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        val acct = "acct-sync"

        // 1. Initial pin & sync pulls the entire vault including `.obsidian/`.
        store.markFolderPinned(acct, "SecondBrain")
        val initial = engine.syncAccount(acct, repo)
        assertEquals(5, initial.downloaded)
        assertEquals(0, initial.uploaded)
        assertEquals("""{"livePreview":true}""", File(sharedMirrorDir, "SecondBrain/.obsidian/app.json").readText())
        assertEquals("# SecondBrain v1", File(sharedMirrorDir, "SecondBrain/README.md").readText())

        // Fixed point: re-syncing immediately does zero work.
        now.addAndGet(10_000L)
        val noop = engine.syncAccount(acct, repo)
        assertEquals(0, noop.totalChanges)

        // 2. Simulate Obsidian on Android editing, creating, and deleting + Mac editing & deleting remotely!
        now.addAndGet(10_000L)
        // Android Obsidian edits Daily note and creates a brand-new folder + note + workspace-mobile.json
        File(sharedMirrorDir, "SecondBrain/Daily/2026-12-13.md").writeText("Old journal\n+ Added on Android")
        File(sharedMirrorDir, "SecondBrain/Ideas").mkdirs()
        File(sharedMirrorDir, "SecondBrain/Ideas/new-idea.md").writeText("# New mobile idea")
        File(sharedMirrorDir, "SecondBrain/.obsidian/workspace-mobile.json").writeText("""{"main":{}}""")
        // Android Obsidian deletes Scratch.md
        assertTrue(File(sharedMirrorDir, "SecondBrain/Scratch.md").delete())

        // Meanwhile on Mac: edit README.md, add Projects/spec.md, delete RemoteRemove.md
        repo.putFile("SecondBrain/README.md", "# SecondBrain v2 from Mac")
        repo.putFolder("SecondBrain/Projects")
        repo.putFile("SecondBrain/Projects/spec.md", "Mac spec")
        repo.remove("SecondBrain/RemoteRemove.md")

        val sync2 = engine.syncAccount(acct, repo)
        assertEquals(3, sync2.uploaded) // Daily edit + Ideas/new-idea.md + workspace-mobile.json
        assertEquals(2, sync2.downloaded) // README.md + Projects/spec.md
        assertEquals(1, sync2.deletedRemote) // Scratch.md
        assertEquals(1, sync2.deletedLocal) // RemoteRemove.md
        assertEquals(0, sync2.conflicts)

        // Verify remote has Android's edits & deletes.
        assertEquals("Old journal\n+ Added on Android", repo.readText("SecondBrain/Daily/2026-12-13.md"))
        assertEquals("# New mobile idea", repo.readText("SecondBrain/Ideas/new-idea.md"))
        assertEquals("""{"main":{}}""", repo.readText("SecondBrain/.obsidian/workspace-mobile.json"))
        assertFalse(repo.exists("SecondBrain/Scratch.md"))

        // Verify local has Mac's edits & deletes.
        assertEquals("# SecondBrain v2 from Mac", File(sharedMirrorDir, "SecondBrain/README.md").readText())
        assertEquals("Mac spec", File(sharedMirrorDir, "SecondBrain/Projects/spec.md").readText())
        assertFalse(File(sharedMirrorDir, "SecondBrain/RemoteRemove.md").exists())

        // 3. True two-way conflict: BOTH Android Obsidian AND Mac edit README.md!
        now.addAndGet(10_000L)
        File(sharedMirrorDir, "SecondBrain/README.md").writeText("# Android edit")
        repo.putFile("SecondBrain/README.md", "# Mac concurrent edit")

        val sync3 = engine.syncAccount(acct, repo)
        assertEquals(1, sync3.conflicts)
        assertEquals(1, sync3.downloaded) // Canonical Mac version pulled
        assertEquals(1, sync3.uploaded) // Android conflict copy pushed on automatic follow-up pass!
        assertEquals("# Mac concurrent edit", File(sharedMirrorDir, "SecondBrain/README.md").readText())
        val conflictLocal = File(sharedMirrorDir, "SecondBrain")
            .listFiles().orEmpty()
            .firstOrNull { it.name.startsWith("README (conflict android-") && it.name.endsWith(").md") }
        assertNotNull("Expected conflict copy preserved locally", conflictLocal)
        assertEquals("# Android edit", conflictLocal!!.readText())
        assertEquals("# Android edit", repo.readText("SecondBrain/${conflictLocal.name}"))

        // 4. SAFETY GUARD: If entire pinned root directory disappears locally, NEVER wipe remote!
        now.addAndGet(10_000L)
        File(sharedMirrorDir, "SecondBrain").deleteRecursively()
        assertFalse(File(sharedMirrorDir, "SecondBrain").exists())

        val sync4 = engine.syncAccount(acct, repo)
        assertEquals(0, sync4.deletedRemote)
        assertTrue("Remote vault must still be intact", repo.exists("SecondBrain/README.md"))
        assertTrue("Local vault must be re-hydrated", File(sharedMirrorDir, "SecondBrain/README.md").isFile)
        assertEquals("# Mac concurrent edit", File(sharedMirrorDir, "SecondBrain/README.md").readText())
    }

    @Test
    fun concurrentIfMatch409PreservesLocalConflictCopy() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("SecondBrain")
        repo.putFile("SecondBrain/note.md", "v1")

        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val now = AtomicLong(1_700_000_000_000L)
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        val acct = "acct-409"

        store.markFolderPinned(acct, "SecondBrain")
        engine.syncAccount(acct, repo)

        // Android edits note.md; simulate Mac racing right before PUT by injecting a one-shot ETag bump!
        now.addAndGet(10_000L)
        File(sharedMirrorDir, "SecondBrain/note.md").writeText("android-racing-edit")
        repo.onBeforeUpload = { path ->
            if (path == "SecondBrain/note.md") {
                repo.putFile("SecondBrain/note.md", "mac-winner")
            }
        }

        val summary = engine.syncAccount(acct, repo)
        assertEquals(1, summary.conflicts)
        assertEquals("mac-winner", File(sharedMirrorDir, "SecondBrain/note.md").readText())
        val conflictFiles = File(sharedMirrorDir, "SecondBrain")
            .listFiles().orEmpty()
            .filter { it.name.startsWith("note (conflict android-") }
        assertEquals(1, conflictFiles.size)
        assertEquals("android-racing-edit", conflictFiles.first().readText())
        assertEquals("android-racing-edit", repo.readText("SecondBrain/${conflictFiles.first().name}"))
    }

    private fun conflictCopies(folder: String, prefix: String): List<File> =
        File(sharedMirrorDir, folder).listFiles().orEmpty().filter { it.name.startsWith("$prefix (conflict android-") }

    @Test
    fun remoteDeleteKeepsVersionUploadedAfterTheSnapshot() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        repo.putFolder("Vault/Daily")
        repo.putFile("Vault/Daily/note.md", "v1")
        repo.putFile("Vault/other.md", "other")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        store.markFolderPinned("acct", "Vault")
        engine.syncAccount("acct", repo)

        now.addAndGet(10_000L)
        assertTrue(File(sharedMirrorDir, "Vault/Daily").deleteRecursively())
        var raced = false
        repo.onBeforeDelete = { path ->
            if (path == "Vault/Daily/note.md" && !raced) {
                raced = true
                repo.putFile(path, "edited on the Mac")
            }
        }

        val summary = engine.syncAccount("acct", repo)
        assertTrue(raced)
        assertEquals("edited on the Mac", repo.readText("Vault/Daily/note.md"))
        // The follow-up pass restores the edit on this device.
        assertEquals(0, summary.deletedRemote)
        assertEquals(1, summary.downloaded)
        assertEquals("edited on the Mac", File(sharedMirrorDir, "Vault/Daily/note.md").readText())
    }

    @Test
    fun remoteFolderDeleteKeepsFileThatReplacedTheFolder() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        repo.putFolder("Vault/Ideas")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        store.markFolderPinned("acct", "Vault")
        engine.syncAccount("acct", repo)

        now.addAndGet(10_000L)
        assertTrue(File(sharedMirrorDir, "Vault/Ideas").delete())
        var raced = false
        repo.onBeforeDelete = { path ->
            if (path == "Vault/Ideas" && !raced) {
                raced = true
                repo.remove(path)
                repo.putFile(path, "now a file")
            }
        }

        engine.syncAccount("acct", repo)
        assertTrue(raced)
        assertEquals("now a file", repo.readText("Vault/Ideas"))
        assertEquals("now a file", File(sharedMirrorDir, "Vault/Ideas").readText())
    }

    @Test
    fun newFileUploadKeepsBothVersionsWhenAnotherDeviceCreatesThePathFirst() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        store.markFolderPinned("acct", "Vault")
        engine.syncAccount("acct", repo)

        now.addAndGet(10_000L)
        File(sharedMirrorDir, "Vault/new.md").writeText("from android")
        repo.onBeforeUpload = { path -> repo.putFile(path, "from the Mac") }

        val summary = engine.syncAccount("acct", repo)
        assertEquals("from the Mac", repo.readText("Vault/new.md"))
        assertEquals("from the Mac", File(sharedMirrorDir, "Vault/new.md").readText())
        assertEquals(1, summary.conflicts)
        val copy = conflictCopies("Vault", "new").single()
        assertEquals("from android", copy.readText())
        assertEquals("from android", repo.readText("Vault/${copy.name}"))
    }

    @Test
    fun sameContentCreatedOnTwoDevicesMakesNoConflictCopy() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        store.markFolderPinned("acct", "Vault")
        engine.syncAccount("acct", repo)

        now.addAndGet(10_000L)
        File(sharedMirrorDir, "Vault/same.md").writeText("same bytes")
        var winner: String? = null
        repo.onBeforeUpload = { path ->
            repo.putFile(path, "same bytes")
            winner = repo.etag(path)
        }

        val summary = engine.syncAccount("acct", repo)
        assertEquals(0, summary.conflicts)
        assertEquals(0, summary.uploaded)
        assertEquals(winner, repo.etag("Vault/same.md"))
        assertTrue(conflictCopies("Vault", "same").isEmpty())
        assertEquals(0, engine.syncAccount("acct", repo).totalChanges)
    }

    @Test
    fun standaloneFileRecreatedOnTwoDevicesKeepsBothVersions() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Docs")
        repo.putFile("Docs/todo.md", "item 1")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        val staged = File(cacheDir, "todo.tmp").apply { writeText("item 1") }
        val remote = repo.listAll("Docs").single()
        val localFile = store.installPinnedFile("acct", remote, staged, explicitPin = true)

        now.addAndGet(10_000L)
        localFile.writeText("edited on android")
        repo.remove("Docs/todo.md")
        repo.onBeforeUpload = { path -> repo.putFile(path, "recreated on the Mac") }

        val summary = engine.syncAccount("acct", repo)
        assertEquals("recreated on the Mac", repo.readText("Docs/todo.md"))
        assertEquals("recreated on the Mac", localFile.readText())
        assertEquals(1, summary.conflicts)
        val copy = conflictCopies("Docs", "todo").single()
        assertEquals("edited on android", copy.readText())
        assertEquals("edited on android", repo.readText("Docs/${copy.name}"))
    }

    private fun refuse(): Nothing =
        throw DriveFailure("ERR_CONFLICT", "another resumable upload exists for this path", 409)

    /** The server refuses the upload of an edited file, but there are no two versions to keep. */
    private fun refusedEdit(folderPinned: Boolean, race: (InMemoryTailDriveRepository) -> Unit) = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        repo.putFile("Vault/note.md", "v1")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        if (folderPinned) {
            store.markFolderPinned("acct", "Vault")
        } else {
            val staged = File(cacheDir, "note.tmp").apply { writeText("v1") }
            store.installPinnedFile("acct", repo.listAll("Vault").single(), staged, explicitPin = true)
        }
        engine.syncAccount("acct", repo)

        now.addAndGet(10_000L)
        val note = File(sharedMirrorDir, "Vault/note.md")
        note.writeText("edited on android")
        repo.onBeforeUpload = { race(repo) }
        assertEquals(0, engine.syncAccount("acct", repo).conflicts)
        assertEquals("edited on android", note.readText())

        assertEquals(0, engine.syncAccount("acct", repo).conflicts)
        assertEquals(listOf("note.md"), File(sharedMirrorDir, "Vault").list().orEmpty().filterNot(::isIgnoredMirrorName))
        assertEquals("edited on android", note.readText())
        assertEquals(listOf("Vault/note.md"), repo.listAll("Vault").map { it.path })
        assertEquals("edited on android", repo.readText("Vault/note.md"))
    }

    @Test
    fun refusedEditWaitsWhileAnotherUploadIsInProgress() = refusedEdit(folderPinned = true) { refuse() }

    @Test
    fun refusedStandaloneEditWaitsWhileAnotherUploadIsInProgress() = refusedEdit(folderPinned = false) { refuse() }

    @Test
    fun refusedEditRecreatesAFileDeletedDuringTheSync() =
        refusedEdit(folderPinned = true) { it.remove("Vault/note.md") }

    @Test
    fun refusedStandaloneEditRecreatesAFileDeletedDuringTheSync() =
        refusedEdit(folderPinned = false) { it.remove("Vault/note.md") }

    @Test
    fun refusedEditMatchingTheOtherDevicesEditMakesNoConflictCopy() =
        refusedEdit(folderPinned = true) { it.putFile("Vault/note.md", "edited on android") }

    /** What a large upload gets when another one to the same path finished first. */
    private fun endedSession(): Nothing = throw DriveFailure("ERR_NOT_FOUND", "no such upload", 404)

    @Test
    fun aLargeUploadIsRepeatedAfterItsSessionEnded() = refusedEdit(folderPinned = true) { endedSession() }

    @Test
    fun aLargeStandaloneUploadIsRepeatedAfterItsSessionEnded() = refusedEdit(folderPinned = false) { endedSession() }

    private fun keepsBothWhenAnotherUploadEndsTheSession(folderPinned: Boolean) = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        repo.putFile("Vault/note.md", "v1")
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir)
        if (folderPinned) {
            store.markFolderPinned("acct", "Vault")
        } else {
            val staged = File(cacheDir, "note.tmp").apply { writeText("v1") }
            store.installPinnedFile("acct", repo.listAll("Vault").single(), staged, explicitPin = true)
        }
        engine.syncAccount("acct", repo)
        val note = File(sharedMirrorDir, "Vault/note.md").apply { writeText("edited on android") }
        repo.onBeforeUpload = { path -> repo.putFile(path, "edited on the Mac"); endedSession() }

        assertEquals(1, engine.syncAccount("acct", repo).conflicts)
        assertEquals("edited on the Mac", note.readText())
        assertEquals("edited on the Mac", repo.readText("Vault/note.md"))
        assertEquals("edited on android", repo.readText("Vault/${conflictCopies("Vault", "note").single().name}"))
    }

    @Test
    fun keepsBothVersionsWhenAnotherUploadEndsTheSession() = keepsBothWhenAnotherUploadEndsTheSession(folderPinned = true)

    @Test
    fun keepsBothVersionsOfAStandaloneFileWhenAnotherUploadEndsTheSession() =
        keepsBothWhenAnotherUploadEndsTheSession(folderPinned = false)

    @Test
    fun newFileUploadKeepsBothWhenAnotherDeviceCreatesAFolderThere() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        store.markFolderPinned("acct", "Vault")
        engine.syncAccount("acct", repo)

        now.addAndGet(10_000L)
        File(sharedMirrorDir, "Vault/item").writeText("from android")
        repo.onBeforeUpload = { path -> repo.putFolder(path) }

        assertEquals(1, engine.syncAccount("acct", repo).conflicts)
        assertTrue(File(sharedMirrorDir, "Vault/item").isDirectory)
        assertEquals("from android", repo.readText("Vault/${conflictCopies("Vault", "item").single().name}"))
    }

    @Test
    fun syncStoppedDuringAConflictMoveNeverDeletesTheServerVersion() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        repo.putFile("Vault/item", "on the server")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        store.markFolderPinned("acct", "Vault")
        OfflineSyncEngine(store, cacheDir, clockMs = { now.get() }).syncAccount("acct", repo)

        // The user puts a folder where the file was. The app stops before it can save its index again.
        now.addAndGet(10_000L)
        val item = File(sharedMirrorDir, "Vault/item")
        assertTrue(item.delete())
        File(item, "child.md").apply { parentFile!!.mkdirs() }.writeText("inside")
        val blocker = File(metadataDir, "acct/pins.json.tmp").apply { assertTrue(mkdirs()) }
        runCatching { OfflineSyncEngine(store, cacheDir, clockMs = { now.get() }).syncAccount("acct", repo) }
        assertTrue(blocker.delete())

        now.addAndGet(10_000L)
        val restarted = OfflineStore(metadataDir) { sharedMirrorDir }
        val summary = OfflineSyncEngine(restarted, cacheDir, clockMs = { now.get() }).syncAccount("acct", repo)
        assertEquals(0, summary.deletedRemote)
        assertEquals("on the server", repo.readText("Vault/item"))
        assertEquals("on the server", item.readText())
        assertEquals("inside", repo.readText("Vault/${conflictCopies("Vault", "item").single().name}/child.md"))
    }

    @Test
    fun folderSetAsideForgetsEverythingInIt() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Vault")
        repo.putFolder("Vault/docs")
        repo.putFile("Vault/docs/child.md", "v1")
        repo.putFolder("Vault/docs-other")
        repo.putFile("Vault/docs-other/keep.md", "keep")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        store.markFolderPinned("acct", "Vault")
        engine.syncAccount("acct", repo)

        now.addAndGet(10_000L)
        val child = File(sharedMirrorDir, "Vault/docs/child.md")
        child.writeText("v2")
        repo.remove("Vault/docs/child.md")
        repo.putFile("Vault/docs", "a file now")
        // The other device puts the folder back before this one lists the files again.
        var listed = 0
        repo.onBeforeList = { path ->
            if (path == "Vault" && ++listed == 2) {
                repo.remove("Vault/docs")
                repo.putFolder("Vault/docs")
                repo.putFile("Vault/docs/child.md", "v1")
            }
        }
        val summary = engine.syncAccount("acct", repo)

        assertTrue(listed >= 2)
        assertEquals(0, summary.deletedRemote)
        assertEquals("v1", repo.readText("Vault/docs/child.md"))
        assertEquals("v1", child.readText())
        assertEquals("v2", repo.readText("Vault/${conflictCopies("Vault", "docs").single().name}/child.md"))
    }

    @Test
    fun standaloneConflictCopyIsUploadedLaterWhenItsFirstUploadFails() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Docs")
        repo.putFile("Docs/todo.md", "v1")
        val now = AtomicLong(1_700_000_000_000L)
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        val staged = File(cacheDir, "todo.tmp").apply { writeText("v1") }
        val localFile = store.installPinnedFile("acct", repo.listAll("Docs").single(), staged, explicitPin = true)

        now.addAndGet(10_000L)
        localFile.writeText("edited on android")
        repo.onBeforeUpload = { path ->
            repo.putFile(path, "edited on the Mac")
            repo.onBeforeUpload = { throw DriveFailure("ERR_QUOTA_EXCEEDED", "Storage limit reached.", 507) }
        }
        engine.syncAccount("acct", repo)
        assertEquals("edited on the Mac", localFile.readText())
        val copy = conflictCopies("Docs", "todo").single()
        assertEquals("edited on android", copy.readText())
        assertFalse(repo.exists("Docs/${copy.name}"))

        now.addAndGet(10_000L)
        engine.syncAccount("acct", repo)
        assertEquals("edited on android", repo.readText("Docs/${copy.name}"))
        assertEquals("edited on android", copy.readText())
        assertEquals("edited on the Mac", repo.readText("Docs/todo.md"))
    }

    @Test
    fun manualUploadPicksAnotherNameWhenThePathIsTakenDuringTheUpload() = manualUploadToATakenPath { }

    @Test
    fun aLargeManualUploadPicksAnotherNameWhenAnotherUploadEndsItsSession() =
        manualUploadToATakenPath { endedSession() }

    private fun manualUploadToATakenPath(refuse: () -> Unit) = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Camera Uploads")
        val file = File(cacheDir, "photo.jpg").apply { writeText("android photo") }
        val source = UploadSource(file, sha256(file.inputStream()), "image/jpeg")
        repo.onBeforeUpload = { path ->
            repo.putFile(path, "photo from another phone")
            refuse()
        }

        val item = uploadToDrive(
            repo, "Camera Uploads/photo.jpg", source, "tag", {}, coordinator = TransferCoordinator(),
        )
        assertEquals("photo from another phone", repo.readText("Camera Uploads/photo.jpg"))
        assertEquals(DrivePaths.conflict("Camera Uploads/photo.jpg", "android", "tag"), item.path)
        assertEquals("android photo", repo.readText(item.path))
    }

    @Test
    fun standalonePinnedFileSyncsTwoWayAndNeverDeletesRemoteIfRemovedLocally() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Docs")
        repo.putFile("Docs/todo.md", "item 1")

        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val now = AtomicLong(1_700_000_000_000L)
        val engine = OfflineSyncEngine(store, cacheDir, clockMs = { now.get() })
        val acct = "acct-single"

        val remoteItem = repo.listAll("Docs").first { it.path == "Docs/todo.md" }
        val staged = File(cacheDir, "todo.tmp").apply { writeText("item 1") }
        val localFile = store.installPinnedFile(acct, remoteItem, staged, explicitPin = true)
        assertEquals(File(sharedMirrorDir, "Docs/todo.md").canonicalPath, localFile.canonicalPath)

        // Local edit uploads cleanly.
        now.addAndGet(10_000L)
        localFile.writeText("item 1\nitem 2")
        val up = engine.syncAccount(acct, repo)
        assertEquals(1, up.uploaded)
        assertEquals("item 1\nitem 2", repo.readText("Docs/todo.md"))

        // Deleting local copy of standalone pinned file re-downloads instead of deleting server file.
        now.addAndGet(10_000L)
        assertTrue(localFile.delete())
        val restored = engine.syncAccount(acct, repo)
        assertEquals(0, restored.deletedRemote)
        assertEquals(1, restored.downloaded)
        assertEquals("item 1\nitem 2", localFile.readText())
    }

    @Test
    fun threeWayPlannerMatchesRustContractForFolderDeletesAndKindConflicts() {
        val h1 = "a".repeat(64)
        val h2 = "b".repeat(64)

        // Deleting a non-empty folder locally emits bottom-up remote deletes (deepest children before parents).
        val actions = ThreeWaySyncPlanner.plan(
            localEntries = emptyList(),
            remoteEntries = listOf(
                SyncNode("Vault", SyncNodeKind.Folder),
                SyncNode("Vault/sub", SyncNodeKind.Folder),
                SyncNode("Vault/sub/a.md", SyncNodeKind.File, h1),
                SyncNode("Vault/b.md", SyncNodeKind.File, h2),
            ),
            baselineEntries = listOf(
                SyncNode("Vault", SyncNodeKind.Folder),
                SyncNode("Vault/sub", SyncNodeKind.Folder),
                SyncNode("Vault/sub/a.md", SyncNodeKind.File, h1),
                SyncNode("Vault/b.md", SyncNodeKind.File, h2),
            ),
        )
        assertEquals(
            listOf(
                SyncPlanAction.DeleteRemote("Vault/sub/a.md"),
                SyncPlanAction.DeleteRemote("Vault/b.md"),
                SyncPlanAction.DeleteRemote("Vault/sub"),
                SyncPlanAction.DeleteRemote("Vault"),
            ),
            actions,
        )

        // Kind conflict skips descendants safely.
        val kindConflict = ThreeWaySyncPlanner.plan(
            localEntries = listOf(
                SyncNode("Vault/item", SyncNodeKind.Folder),
                SyncNode("Vault/item/child.md", SyncNodeKind.File, h1),
            ),
            remoteEntries = listOf(
                SyncNode("Vault/item", SyncNodeKind.File, h2),
            ),
            baselineEntries = emptyList(),
        )
        assertEquals(listOf(SyncPlanAction.Conflict("Vault/item")), kindConflict)
    }

    @Test
    fun legacyPinsJsonUpgradesCleanlyAndMigratesToSharedMirror() {
        val acct = "legacy01"
        val acctDir = File(metadataDir, acct).apply { mkdirs() }
        val legacyBlobDir = File(acctDir, "deadbeef").apply { mkdirs() }
        val legacyFile = File(legacyBlobDir, "readme.md").apply { writeText("# Legacy note") }
        val sha = sha256(legacyFile.inputStream()).hex
        File(acctDir, "pins.json").writeText(
            """
            {
              "entries": {
                "SecondBrain/readme.md": {
                  "item": {
                    "id": "f_1",
                    "name": "readme.md",
                    "path": "SecondBrain/readme.md",
                    "type": "file",
                    "size_bytes": ${legacyFile.length()},
                    "mime": "text/markdown",
                    "sha256": "$sha",
                    "updated_at": "2026-12-07T00:00:00Z"
                  },
                  "localPath": "${legacyFile.absolutePath.replace("\\", "\\\\")}",
                  "pinnedAt": 1700000000000
                }
              },
              "pinnedFolders": ["SecondBrain"]
            }
            """.trimIndent(),
        )

        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val loaded = store.load(acct)
        assertTrue(loaded.pinnedFolders.contains("SecondBrain"))
        assertTrue(loaded.syncedFolders.contains("SecondBrain"))
        assertEquals(sha, loaded.syncedFiles["SecondBrain/readme.md"]?.sha256)

        val migrated = store.migrateToActiveMirrorIfNeeded(acct)
        assertEquals(1, migrated)
        val expectedMirrored = File(sharedMirrorDir, "SecondBrain/readme.md")
        assertTrue(expectedMirrored.isFile)
        assertEquals("# Legacy note", expectedMirrored.readText())
        assertFalse(legacyFile.exists())
    }

    @Test
    fun trashRenamePropagatesDeletionWithoutUploadingAndroidMetadata() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Docs")
        repo.putFile("Docs/note.md", "original")
        repo.putFile("Docs/other.md", "other")
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir)
        store.markFolderPinned("acct", "Docs")
        engine.syncAccount("acct", repo)
        val dir = File(sharedMirrorDir, "Docs")
        val trash = File(dir, ".trashed-1800000000-note.md")
        assertTrue(File(dir, "note.md").renameTo(trash))
        File(dir, ".nomedia").createNewFile()
        File(dir, ".thumbnails").mkdir()
        File(dir, ".thumbnails/preview.jpg").writeText("preview")
        val result = engine.syncAccount("acct", repo)
        assertFalse(repo.exists("Docs/note.md"))
        assertEquals(1, result.deletedRemote)
        assertEquals(listOf("other.md"), repo.listAll("Docs").map { it.name })
        assertTrue(trash.exists())
        store.unpinFolder("acct", "Docs")
        assertEquals("original", trash.readText())
    }

    @Test
    fun standalonePinKeepsConcurrentEditDuringDownload() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Docs")
        repo.putFile("Docs/note.md", "original")
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir)
        val staged = File(cacheDir, "note.tmp").apply { writeText("original") }
        val local = store.installPinnedFile("acct", repo.listAll("Docs").single(), staged, explicitPin = true)
        repo.putFile("Docs/note.md", "remote")
        val racing = object : TailDriveRepository by repo {
            override suspend fun download(path: String, destination: File, progress: (TransferProgress) -> Unit) {
                repo.download(path, destination, progress)
                local.writeText("edit")
            }
        }
        val result = engine.syncAccount("acct", racing)
        assertEquals("edit", local.readText())
        assertEquals(1, result.skippedErrors)
        assertEquals(1, engine.syncAccount("acct", repo).conflicts)
        assertEquals("remote", local.readText())
    }

    @Test
    fun unreadableFolderDoesNotDeleteRemoteChildren() = runBlocking {
        val repo = InMemoryTailDriveRepository()
        repo.putFolder("Docs")
        repo.putFile("Docs/note.md", "original")
        val store = OfflineStore(metadataDir) { sharedMirrorDir }
        val engine = OfflineSyncEngine(store, cacheDir)
        store.markFolderPinned("acct", "Docs")
        engine.syncAccount("acct", repo)
        val dir = File(sharedMirrorDir, "Docs")
        try {
            assertTrue(dir.setReadable(false, false))
            assertTrue(dir.setExecutable(false, false))
            org.junit.Assume.assumeTrue(dir.listFiles() == null)
            val result = engine.syncAccount("acct", repo)
            assertTrue(repo.exists("Docs/note.md"))
            assertEquals(0, result.deletedRemote)
            assertTrue(result.problemMessage().orEmpty(), result.problemMessage().orEmpty().contains("Docs"))
        } finally {
            dir.setExecutable(true, true)
            dir.setReadable(true, true)
        }
    }

    private fun fileItem(path: String, content: String, sha: String): DriveItem = DriveItem(
        id = "id:$path",
        name = path.substringAfterLast('/'),
        path = path,
        type = "file",
        sizeBytes = content.toByteArray().size.toLong(),
        mime = "text/markdown",
        sha256 = sha,
        updatedAt = "2026-12-14T00:00:00Z",
        etag = "\"$sha\"",
    )

    internal class InMemoryTailDriveRepository : TailDriveRepository {
        private data class Node(
            val isFolder: Boolean,
            val bytes: ByteArray = ByteArray(0),
            val sha256: String? = null,
            val etag: String? = null,
            val mime: String? = null,
        )

        private val nodes = ConcurrentHashMap<String, Node>()
        private val seq = AtomicInteger(1)
        var onBeforeUpload: ((String) -> Unit)? = null
        var onBeforeDelete: ((String) -> Unit)? = null
        var onBeforeList: ((String) -> Unit)? = null

        fun putFolder(path: String) {
            val normalized = DrivePaths.normalize(path)
            nodes[normalized] = Node(isFolder = true)
        }

        fun putFile(path: String, text: String, mime: String? = "text/markdown") {
            val normalized = DrivePaths.normalize(path)
            val bytes = text.toByteArray()
            val sha = sha256(bytes.inputStream()).hex
            nodes[normalized] = Node(
                isFolder = false,
                bytes = bytes,
                sha256 = sha,
                etag = "\"v${seq.getAndIncrement()}-$sha\"",
                mime = mime,
            )
        }

        fun remove(path: String) {
            nodes.remove(DrivePaths.normalize(path))
        }

        fun etag(path: String): String? = nodes[DrivePaths.normalize(path)]?.etag

        fun exists(path: String): Boolean = nodes.containsKey(DrivePaths.normalize(path))

        fun readText(path: String): String = checkNotNull(nodes[DrivePaths.normalize(path)]).bytes.decodeToString()

        private fun quota(): Quota {
            val used = nodes.values.sumOf { it.bytes.size.toLong() }
            val limit = 500L * 1024 * 1024
            return Quota(used, limit, (limit - used).coerceAtLeast(0L), "ok")
        }

        override suspend fun health(): Health = Health("test-node", quota())

        override suspend fun list(path: String, cursor: String?): FilePage {
            val normalized = DrivePaths.normalize(path, allowRoot = true)
            onBeforeList?.invoke(normalized)
            if (normalized.isNotEmpty() && nodes[normalized]?.isFolder != true) {
                throw DriveFailure("ERR_NOT_FOUND", "Not found", 404)
            }
            val items = nodes.entries.mapNotNull { (p, node) ->
                val parent = p.substringBeforeLast('/', "")
                if (parent != normalized) return@mapNotNull null
                DriveItem(
                    id = if (node.isFolder) "folder:$p" else "item:$p",
                    name = p.substringAfterLast('/'),
                    path = p,
                    type = if (node.isFolder) "folder" else "file",
                    sizeBytes = node.bytes.size.toLong(),
                    mime = node.mime,
                    sha256 = node.sha256,
                    updatedAt = "2026-12-14T00:00:00Z",
                    etag = node.etag,
                )
            }.sortedBy { it.path }
            return FilePage(items, null)
        }

        override suspend fun createFolder(path: String): DriveItem {
            val normalized = DrivePaths.normalize(path)
            if (nodes.containsKey(normalized)) {
                throw DriveFailure("ERR_ALREADY_EXISTS", "Already exists", 409)
            }
            nodes[normalized] = Node(isFolder = true)
            return DriveItem("folder:$normalized", normalized.substringAfterLast('/'), normalized, "folder", 0L, updatedAt = "2026-12-14T00:00:00Z")
        }

        override suspend fun delete(path: String, recursive: Boolean): Quota = remove(path, recursive) { true }

        override suspend fun deleteUnchanged(item: DriveItem): Quota = remove(item.path, recursive = false) { node ->
            if (node.isFolder) item.id == "folder:${item.path}" else node.etag == item.etag
        }

        private fun remove(path: String, recursive: Boolean, matches: (Node) -> Boolean): Quota {
            val normalized = DrivePaths.normalize(path)
            onBeforeDelete?.invoke(normalized)
            val node = nodes[normalized] ?: throw DriveFailure("ERR_NOT_FOUND", "Not found", 404)
            if (!matches(node)) throw DriveFailure("ERR_CONFLICT", "ETag mismatch", 409)
            if (node.isFolder && !recursive) {
                val prefix = "$normalized/"
                if (nodes.keys.any { it.startsWith(prefix) }) {
                    throw DriveFailure("ERR_NOT_EMPTY", "Folder not empty", 409)
                }
            }
            nodes.remove(normalized)
            return quota()
        }

        override suspend fun share(path: String): ShareLink = error("unused")

        override suspend fun upload(
            path: String,
            source: UploadSource,
            progress: (TransferProgress) -> Unit,
            ifMatch: String?,
        ): UploadResult {
            val normalized = DrivePaths.normalize(path)
            val hook = onBeforeUpload
            onBeforeUpload = null
            hook?.invoke(normalized)
            val existing = nodes[normalized]
            if (existing?.etag != ifMatch || existing?.isFolder == true) {
                throw DriveFailure("ERR_CONFLICT", "ETag mismatch", 409)
            }
            val bytes = source.file.readBytes()
            val sha = sha256(bytes.inputStream()).hex
            val etag = "\"v${seq.getAndIncrement()}-$sha\""
            nodes[normalized] = Node(false, bytes, sha, etag, source.mime)
            val item = DriveItem(
                id = "item:$normalized",
                name = normalized.substringAfterLast('/'),
                path = normalized,
                type = "file",
                sizeBytes = bytes.size.toLong(),
                mime = source.mime,
                sha256 = sha,
                updatedAt = "2026-12-14T00:00:00Z",
                etag = etag,
            )
            return UploadResult(item, quota())
        }

        override suspend fun download(
            path: String,
            destination: File,
            progress: (TransferProgress) -> Unit,
        ) {
            val normalized = DrivePaths.normalize(path)
            val node = nodes[normalized] ?: throw DriveFailure("ERR_NOT_FOUND", "Not found", 404)
            destination.writeBytes(node.bytes)
        }
    }
}
