package com.taildrive.android

import com.taildrive.android.OfflineMirrorAndSyncTest.InMemoryTailDriveRepository
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before

/** One phone with a shared mirror in [shared] and an in-memory server in [repo]. */
abstract class OfflineSyncTestCase {
    protected lateinit var tempRoot: File
    protected lateinit var metadataDir: File
    protected lateinit var shared: File
    protected lateinit var cacheDir: File
    internal lateinit var repo: InMemoryTailDriveRepository
    internal lateinit var store: OfflineStore
    protected var sharedAccess = true

    /** How far the phone's clock has moved on since the test started. */
    @Volatile protected var elapsedMs = 0L

    /** Runs whenever the app asks where the mirror is, which it does at several points of every sync. */
    protected var onMirrorLookup: () -> Unit = {}

    @Before
    fun setUp() {
        onMirrorLookup = {}
        elapsedMs = 0L
        tempRoot = Files.createTempDirectory("td-sync-safety").toFile()
        metadataDir = File(tempRoot, "app/offline").apply { mkdirs() }
        shared = File(tempRoot, "storage/Documents/TailDrive").apply { mkdirs() }
        cacheDir = File(tempRoot, "cache").apply { mkdirs() }
        repo = InMemoryTailDriveRepository()
        store = openStore()
    }

    @After
    fun tearDown() {
        tempRoot.walkTopDown().forEach { it.setReadable(true); it.setWritable(true); it.setExecutable(true) }
        tempRoot.deleteRecursively()
    }

    internal fun openStore() = OfflineStore(metadataDir) {
        onMirrorLookup()
        if (sharedAccess) shared else null
    }

    internal suspend fun pin(folder: String, from: TailDriveRepository = repo): FolderPinResult? =
        OfflineFolderPin(store, TransferCoordinator(), cacheDir).pin("acct", folder, from, { true }, { true }) { }

    internal suspend fun sync(from: TailDriveRepository = repo): OfflineSyncSummary =
        OfflineSyncEngine(store, cacheDir, clockMs = ::now).syncAccount("acct", from)

    protected fun now(): Long = System.currentTimeMillis() + elapsedMs

    protected fun seedNotes() {
        repo.putFolder("Notes")
        repo.putFolder("Notes/Empty")
        repo.putFolder("Notes/Daily")
        repeat(3) { repo.putFile("Notes/Daily/$it.md", "Note $it") }
        repo.putFile("Notes/top.md", "Top")
    }

    protected fun assertServerIntact() {
        assertTrue(repo.exists("Notes/Empty"))
        repeat(3) { assertEquals("Note $it", repo.readText("Notes/Daily/$it.md")) }
        assertEquals("Top", repo.readText("Notes/top.md"))
    }
}
