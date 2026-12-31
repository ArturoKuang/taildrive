package com.taildrive.android

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.webkit.MimeTypeMap
import androidx.work.WorkManager
import com.taildrive.ffi.TailDriveFfiClient
import com.taildrive.ffi.uniffiEnsureInitialized
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

internal class TailDriveApplication : Application() {
    val drive by lazy { DriveServices(this) }
}

internal val Context.drive: DriveServices
    get() = (applicationContext as TailDriveApplication).drive

internal class DriveServices(val context: Context) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val credentials = CredentialStore(context)
    val network = TailnetMonitor(context)
    val ffiClients = FfiClientCache(context)
    val repositories = Repositories(ffiClients)
    val transfers = TransferStore(context)
    val backup = BackupStore(context)
    val cache = DirectoryCache(context)
    val offline = OfflineStore(context)
    val offlinePins = OfflinePinStore(context)
    val mediaCache = MediaCache(context)
    val uiPrefs = BrowserPreferences(context)
    val work by lazy { WorkManager.getInstance(context) }
    val transfersCoordinator = TransferCoordinator()
    val offlineSync = OfflineSyncEngine(offline, context.cacheDir, transfersCoordinator)

    init {
        BackgroundNotifications.ensureChannel(context)
        appScope.launch {
            var previous = network.state.value
            network.state.collect { status ->
                if (status != previous) {
                    if (status == NetworkState.Connected) {
                        runCatching { activeConnection() }.getOrNull()?.let { connection ->
                            resumePendingWork(connection, reconnecting = true)
                        }
                    }
                    previous = status
                }
            }
        }
    }

    suspend fun activeConnection(): Connection? = withContext(Dispatchers.IO) { credentials.load() }

    fun resumePendingWork(connection: Connection, reconnecting: Boolean = false) {
        val account = connection.accountKey
        transfers.entries.value.filter { it.account == account && it.pending }.forEach {
            schedule(it, replace = reconnecting && it.phase == TransferPhase.Queued)
        }
        offlinePins.jobs.value.filter { it.account == account && it.active }.forEach {
            scheduleOfflinePin(it, replace = reconnecting && it.phase == OfflinePinPhase.Queued)
        }
        if (backup.states.value[account]?.enabled == true) {
            scheduleBackup(connection, runNow = false)
        }
        if (offline.load(account).hasPinnedTargets) {
            scheduleOfflineSync(connection, runNow = false)
        }
    }
}

// TailDriveFfiClient methods block on a multi-thread Tokio runtime, so calls from
// different threads may overlap. This lock only borrows, replaces, and closes clients.
internal class ConnectionSessions<T : AutoCloseable>(private val open: (Connection) -> T) {
    private val lock = Any()
    private var current: Connection? = null
    private val slots = HashMap<Connection, Slot<T>>()

    private class Slot<T : AutoCloseable>(val session: T, var users: Int = 0)

    fun <R> withSession(connection: Connection, action: (T) -> R): R {
        val session = synchronized(lock) { borrow(connection) }
        var failure: Throwable? = null
        try {
            return action(session)
        } catch (thrown: Throwable) {
            failure = thrown
            throw thrown
        } finally {
            try {
                synchronized(lock) { release(connection) }
            } catch (closeFailure: Throwable) {
                if (failure == null) throw closeFailure
                failure.addSuppressed(closeFailure)
            }
        }
    }

    private fun borrow(connection: Connection): T {
        val slot = slots.getOrPut(connection) { Slot(open(connection)) }
        slot.users += 1
        current = connection
        try {
            closeIdle()
        } catch (failure: Throwable) {
            slot.users -= 1
            throw failure
        }
        return slot.session
    }

    private fun release(connection: Connection) {
        val slot = slots[connection] ?: return
        check(slot.users > 0) { "TailDrive session was released too many times." }
        slot.users -= 1
        closeIdle()
    }

    private fun closeIdle() {
        val idle = slots.filter { (connection, slot) -> connection != current && slot.users == 0 }.keys.toList()
        for (connection in idle) {
            val slot = slots.remove(connection) ?: continue
            slot.session.close()
        }
    }
}

internal class FfiClientCache(private val context: Context) {
    private val loadLock = Any()
    @Volatile private var loaded = false
    private val sessions = ConnectionSessions<TailDriveFfiClient> { connection ->
        ensureLoaded()
        TailDriveFfiClient(connection.url, connection.token)
    }

    fun ensureLoaded() {
        if (loaded) return
        synchronized(loadLock) {
            if (loaded) return
            try {
                System.loadLibrary("taildrive_ffi")
                NativeTls.initialize(context)
                uniffiEnsureInitialized()
                loaded = true
            } catch (failure: LinkageError) {
                throw nativeLibraryFailure(failure)
            } catch (failure: RuntimeException) {
                throw nativeLibraryFailure(failure)
            }
        }
    }

    fun <T> withClient(connection: Connection, action: TailDriveFfiClient.() -> T): T =
        sessions.withSession(connection) { client -> client.action() }

    private fun nativeLibraryFailure(failure: Throwable) = DriveFailure(
        "ERR_NATIVE",
        "TailDrive native library failed to load: ${failure.message ?: failure.javaClass.simpleName}",
        cause = failure,
    )
}

internal class CredentialStore(context: Context) {
    private val prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
    private val vault by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }
    private val keyAlias = "taildrive-connection-v1"

    @Synchronized
    fun load(): Connection? {
        val ciphertext = prefs.getString("ciphertext", null) ?: return null
        val nonce = Base64.decode(prefs.getString("nonce", null), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val key = vault.getKey(keyAlias, null) as? SecretKey ?: throw IOException("Stored credentials are unavailable.")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
        val stored = driveJson.decodeFromString<StoredConnection>(
            cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP)).decodeToString(),
        )
        return Connection.parse(stored.url, stored.token)
    }

    @Synchronized
    fun save(connection: Connection) {
        val key = vault.getKey(keyAlias, null) as? SecretKey ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build())
                generateKey()
            }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val stored = driveJson.encodeToString(StoredConnection(connection.url, connection.token))
        val ciphertext = Base64.encodeToString(cipher.doFinal(stored.encodeToByteArray()), Base64.NO_WRAP)
        if (!prefs.edit().putString("ciphertext", ciphertext)
                .putString("nonce", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).commit()) {
            throw IOException("The connection could not be saved.")
        }
    }

    @Serializable private data class StoredConnection(val url: String, val token: String)
}

internal enum class NetworkState { Offline, Disconnected, Connected }

internal class TailnetMonitor(context: Context) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val observed = MutableStateFlow(current())
    val state = observed.asStateFlow()

    init {
        manager.registerDefaultNetworkCallback(callback())
        val vpns = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN).build()
        manager.registerNetworkCallback(vpns, callback())
    }

    @Suppress("DEPRECATION")
    fun current(): NetworkState {
        if (manager.activeNetwork == null) return NetworkState.Offline
        val vpn = manager.allNetworks.any { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                manager.getLinkProperties(network)?.linkAddresses?.any { address ->
                    val bytes = address.address.address
                    (bytes.size == 4 && bytes[0] == 100.toByte() && (bytes[1].toInt() and 255) in 64..127) ||
                        bytes.take(6).toByteArray().contentEquals(TAILSCALE_V6_PREFIX)
                } == true
        }
        return if (vpn) NetworkState.Connected else NetworkState.Disconnected
    }

    fun update() { observed.value = current() }

    private fun callback() = object : ConnectivityManager.NetworkCallback() {
        private fun changed() { handler.post(::update) }
        override fun onAvailable(network: Network) = changed()
        override fun onLost(network: Network) = changed()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = changed()
        override fun onLinkPropertiesChanged(network: Network, properties: android.net.LinkProperties) = changed()
    }

    private companion object {
        val TAILSCALE_V6_PREFIX = byteArrayOf(0xfd.toByte(), 0x7a, 0x11, 0x5c, 0xa1.toByte(), 0xe0.toByte())
    }
}

internal data class PendingUploadSpec(
    val uri: String,
    val path: String,
    val mime: String?,
    val size: Long,
    val permissionUri: String? = null,
    val stagedSource: Boolean = false,
)

internal data class PendingDownloadSpec(
    val path: String,
    val mime: String?,
    val size: Long,
    val downloadTarget: DownloadTargetKind,
    val uri: String = "",
    val relativeDestination: String? = null,
    val permissionUri: String? = null,
)

internal interface TransferPlatform {
    fun takePermission(uri: String, flags: Int): Boolean
    fun releasePermission(uri: String, flags: Int)
    fun stageUpload(uri: String, id: String): String
    fun deleteStagedFile(uri: String)
}

internal class AndroidTransferPlatform(private val context: Context) : TransferPlatform {
    private val resolver = context.contentResolver
    private val stagingDir get() = File(context.filesDir, "pending-uploads").apply { mkdirs() }

    override fun takePermission(uri: String, flags: Int): Boolean = try {
        resolver.takePersistableUriPermission(Uri.parse(uri), flags)
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    }

    override fun releasePermission(uri: String, flags: Int) {
        runCatching { resolver.releasePersistableUriPermission(Uri.parse(uri), flags) }
    }

    override fun stageUpload(uri: String, id: String): String {
        val target = File(stagingDir, "$id.stage")
        try {
            resolver.openInputStream(Uri.parse(uri))?.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            } ?: throw IOException("The source file could not be opened.")
            return Uri.fromFile(target).toString()
        } catch (failure: Throwable) {
            target.delete()
            throw failure
        }
    }

    override fun deleteStagedFile(uri: String) {
        runCatching {
            val parsed = Uri.parse(uri)
            if (parsed.scheme == "file") parsed.path?.let(::File)?.delete()
        }
    }
}

internal class TransferStore(
    private val prefs: SharedPreferences,
    private val platform: TransferPlatform,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idFactory: () -> String = { UUID.randomUUID().toString() },
) {
    constructor(context: Context) : this(
        context.getSharedPreferences("transfers", Context.MODE_PRIVATE),
        AndroidTransferPlatform(context),
    )

    private val lock = Any()
    private val mutable = MutableStateFlow(
        prefs.getString("queue", null)?.let { driveJson.decodeFromString<List<Transfer>>(it) }.orEmpty(),
    )
    val entries = mutable.asStateFlow()

    fun add(connection: Connection, uri: Uri, path: String, mime: String?, kind: TransferKind, size: Long): Transfer =
        if (kind == TransferKind.Upload) {
            addUploads(connection, listOf(PendingUploadSpec(uri.toString(), path, mime, size))).single()
        } else {
            addDownloads(
                connection,
                listOf(PendingDownloadSpec(path, mime, size, DownloadTargetKind.DocumentUri, uri = uri.toString())),
            ).single()
        }

    fun addUploads(connection: Connection, specs: List<PendingUploadSpec>): List<Transfer> {
        if (specs.isEmpty()) return emptyList()
        val now = clock()
        val created = mutableListOf<Transfer>()
        val grantedPermissions = mutableSetOf<String>()
        try {
            for ((index, spec) in specs.withIndex()) {
                val id = idFactory()
                val resolvedUri: String
                val staged: Boolean
                val permUri: String?
                if (spec.stagedSource) {
                    resolvedUri = spec.uri
                    staged = true
                    permUri = null
                } else {
                    val candidateGrant = spec.permissionUri ?: spec.uri
                    val hasGrant = candidateGrant in grantedPermissions ||
                        platform.takePermission(candidateGrant, GRANT_READ)
                    if (hasGrant) {
                        grantedPermissions += candidateGrant
                        resolvedUri = spec.uri
                        staged = false
                        permUri = candidateGrant
                    } else {
                        resolvedUri = platform.stageUpload(spec.uri, id)
                        staged = true
                        permUri = null
                    }
                }
                created += Transfer(
                    id = id,
                    account = connection.accountKey,
                    uri = resolvedUri,
                    path = spec.path,
                    mime = spec.mime,
                    kind = TransferKind.Upload,
                    size = spec.size,
                    createdAt = now + index,
                    stagedSource = staged,
                    permissionUri = permUri,
                )
            }
            synchronized(lock) {
                save(created.reversed() + mutable.value)
            }
            return created
        } catch (failure: Throwable) {
            val current = synchronized(lock) { mutable.value }
            for (task in created) releaseIfUnreferenced(task, current)
            throw failure
        }
    }

    fun addDownloads(connection: Connection, specs: List<PendingDownloadSpec>): List<Transfer> {
        if (specs.isEmpty()) return emptyList()
        val now = clock()
        val created = mutableListOf<Transfer>()
        val grantedPermissions = mutableSetOf<String>()
        try {
            for ((index, spec) in specs.withIndex()) {
                val id = idFactory()
                val permUri: String? = when (spec.downloadTarget) {
                    DownloadTargetKind.PublicDownloads -> null
                    DownloadTargetKind.DocumentUri -> {
                        val target = spec.permissionUri ?: spec.uri
                        if (target !in grantedPermissions) {
                            if (!platform.takePermission(target, GRANT_WRITE)) {
                                throw IOException("Cannot persist write permission for the chosen file.")
                            }
                            grantedPermissions += target
                        }
                        target
                    }
                    DownloadTargetKind.DocumentTree -> {
                        val tree = spec.permissionUri ?: spec.uri
                        if (tree !in grantedPermissions) {
                            if (!platform.takePermission(tree, GRANT_READ or GRANT_WRITE)) {
                                throw IOException("Cannot persist access to the chosen download folder.")
                            }
                            grantedPermissions += tree
                        }
                        tree
                    }
                }
                created += Transfer(
                    id = id,
                    account = connection.accountKey,
                    uri = spec.uri,
                    path = spec.path,
                    mime = spec.mime,
                    kind = TransferKind.Download,
                    size = spec.size,
                    createdAt = now + index,
                    downloadTarget = spec.downloadTarget,
                    relativeDestination = spec.relativeDestination,
                    permissionUri = permUri,
                )
            }
            synchronized(lock) {
                save(created.reversed() + mutable.value)
            }
            return created
        } catch (failure: Throwable) {
            val current = synchronized(lock) { mutable.value }
            for (task in created) releaseIfUnreferenced(task, current)
            throw failure
        }
    }

    fun update(id: String, event: TransferEvent): Transfer? = synchronized(lock) {
        val previous = mutable.value.firstOrNull { it.id == id } ?: return@synchronized null
        val next = previous.advance(event)
        if (next == previous) return@synchronized next
        val entries = mutable.value.map { if (it.id == id) next else it }
        if (event is TransferEvent.Update && event.progress is TransferProgress.Bytes &&
            previous.phase == next.phase) {
            mutable.value = entries
        } else {
            save(entries)
        }
        if (next.phase == TransferPhase.Done) releaseIfUnreferenced(next, mutable.value)
        next
    }

    fun cancel(id: String): Transfer? = synchronized(lock) {
        val entry = mutable.value.firstOrNull { it.id == id && it.pending } ?: return@synchronized null
        val remaining = mutable.value.filterNot { it.id == id }
        save(remaining)
        releaseIfUnreferenced(entry, remaining)
        entry
    }

    fun cancelAllPending(account: String): List<Transfer> = synchronized(lock) {
        val cancelled = mutable.value.filter { it.account == account && it.pending }
        if (cancelled.isEmpty()) return@synchronized emptyList()
        val ids = cancelled.mapTo(mutableSetOf()) { it.id }
        val remaining = mutable.value.filterNot { it.id in ids }
        save(remaining)
        cancelled.forEach { releaseIfUnreferenced(it, remaining) }
        cancelled
    }

    fun retryAllFailed(account: String): List<Transfer> = synchronized(lock) {
        val requeued = mutableListOf<Transfer>()
        val updated = mutable.value.map { entry ->
            if (entry.account == account && entry.phase == TransferPhase.Failed) {
                entry.advance(TransferEvent.Retry).also { requeued += it }
            } else {
                entry
            }
        }
        if (requeued.isEmpty()) return@synchronized emptyList()
        save(updated)
        requeued
    }

    fun clearCompleted(account: String): Int = synchronized(lock) {
        val removed = mutable.value.count { it.account == account && it.phase == TransferPhase.Done }
        if (removed == 0) return@synchronized 0
        save(mutable.value.filterNot { it.account == account && it.phase == TransferPhase.Done })
        removed
    }

    fun dismiss(id: String) = synchronized(lock) {
        val entry = mutable.value.firstOrNull { it.id == id && !it.pending } ?: return@synchronized
        val remaining = mutable.value.filterNot { it.id == id }
        save(remaining)
        if (entry.phase == TransferPhase.Failed) releaseIfUnreferenced(entry, remaining)
    }

    private fun save(entries: List<Transfer>) {
        if (!prefs.edit().putString("queue", driveJson.encodeToString(entries)).commit()) {
            throw IOException("The transfer queue could not be saved.")
        }
        mutable.value = entries
    }

    private fun releaseIfUnreferenced(entry: Transfer, activeEntries: List<Transfer>) {
        if (entry.stagedSource && activeEntries.none {
                it.id != entry.id && it.stagedSource && it.uri == entry.uri && it.phase != TransferPhase.Done
            }
        ) {
            platform.deleteStagedFile(entry.uri)
        }
        val permUri = entry.effectivePermissionUri ?: return
        val flags = entry.releaseGrantFlags()
        val stillNeeded = activeEntries.any { other ->
            other.id != entry.id &&
                other.phase != TransferPhase.Done &&
                other.effectivePermissionUri == permUri &&
                (other.releaseGrantFlags() and flags) != 0
        }
        if (!stillNeeded) {
            platform.releasePermission(permUri, flags)
        }
    }

    private fun Transfer.releaseGrantFlags(): Int = when {
        kind == TransferKind.Upload -> GRANT_READ
        downloadTarget == DownloadTargetKind.DocumentTree -> GRANT_READ or GRANT_WRITE
        else -> GRANT_WRITE
    }

    companion object {
        const val GRANT_READ: Int = Intent.FLAG_GRANT_READ_URI_PERMISSION
        const val GRANT_WRITE: Int = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}

@Serializable
internal data class CachedFolder(val items: List<DriveItem>, val health: Health?)

internal class DirectoryCache(context: Context) {
    private val prefs = context.getSharedPreferences("offline-folders", Context.MODE_PRIVATE)

    fun read(connection: Connection, path: String): CachedFolder? =
        prefs.getString(key(connection, path), null)?.let { driveJson.decodeFromString<CachedFolder>(it) }

    @Synchronized
    fun save(connection: Connection, path: String, folder: CachedFolder) {
        val key = key(connection, path)
        val recent = prefs.getString("recent", "").orEmpty().split(',').filter { it.isNotEmpty() }
        val order = listOf(key) + recent.filterNot { it == key }
        val edit = prefs.edit().putString(key, driveJson.encodeToString(folder))
            .putString("recent", order.take(32).joinToString(","))
        order.drop(32).forEach(edit::remove)
        edit.apply()
    }

    private fun key(connection: Connection, path: String) =
        "${connection.accountKey}:${sha256(path.byteInputStream()).hex}"
}

internal class BrowserPreferences(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))

    var gridView: Boolean
        get() = prefs.getBoolean(KEY_GRID_VIEW, false)
        set(value) {
            prefs.edit().putBoolean(KEY_GRID_VIEW, value).apply()
        }

    /** The user chose to keep offline files inside TailDrive, so pinning stops asking for file access. */
    var declinedSharedStorage: Boolean
        get() = prefs.getBoolean(KEY_DECLINED_SHARED_STORAGE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DECLINED_SHARED_STORAGE, value).apply()
        }

    private companion object {
        const val PREFS_NAME = "browser-ui"
        const val KEY_DECLINED_SHARED_STORAGE = "declined_shared_storage"
        const val KEY_GRID_VIEW = "grid_view"
    }
}

internal data class DocumentInfo(val name: String, val mime: String?, val size: Long)

internal data class StagedSharedFile(
    val stagedUri: String,
    val name: String,
    val mime: String?,
    val size: Long,
)

internal data class TreeUploadFile(
    val uri: Uri,
    val relativePath: String,
    val mime: String?,
    val size: Long,
)

internal data class TreeUploadPlan(
    val rootFolderName: String,
    val files: List<TreeUploadFile>,
    val emptyFolders: List<String>,
)

internal fun ContentResolver.documentInfo(uri: Uri): DocumentInfo {
    val type = getType(uri)
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val name = cursor.getString(0)?.takeIf { it.isNotBlank() }
            val size = if (cursor.isNull(1)) -1L else cursor.getLong(1)
            if (name != null) return DocumentInfo(sanitizeFileSegment(name).ifEmpty { "file" }, type, size)
        }
    }
    val rawLeaf = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
    var fallback = rawLeaf?.let(::sanitizeFileSegment).orEmpty()
    if (fallback.isEmpty()) fallback = "shared-file"
    if ('.' !in fallback && type != null) {
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(type)
        if (!ext.isNullOrBlank()) fallback = "$fallback.$ext"
    }
    return DocumentInfo(fallback, type, -1L)
}

internal fun Context.stageIncomingShare(uri: Uri): StagedSharedFile {
    val info = contentResolver.documentInfo(uri)
    val stagingDir = File(filesDir, "pending-uploads").apply { mkdirs() }
    val target = File(stagingDir, "share-${UUID.randomUUID()}.stage")
    var bytes = 0L
    try {
        contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    bytes += count
                }
            }
        } ?: throw IOException("Could not read shared file.")
        return StagedSharedFile(
            stagedUri = Uri.fromFile(target).toString(),
            name = info.name,
            mime = info.mime,
            size = if (bytes > 0 || info.size < 0) bytes else info.size,
        )
    } catch (failure: Throwable) {
        target.delete()
        throw failure
    }
}

internal fun deleteStagedUploadUri(uri: String) {
    runCatching {
        val parsed = Uri.parse(uri)
        if (parsed.scheme == "file") parsed.path?.let(::File)?.delete()
    }
}

internal fun Context.collectDocumentTreeUploads(treeUri: Uri): TreeUploadPlan {
    val resolver = contentResolver
    val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
    val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
    var rootName = ""
    resolver.query(rootDocUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) rootName = sanitizeFileSegment(c.getString(0).orEmpty())
    }
    if (rootName.isEmpty()) {
        rootName = sanitizeFileSegment(rootDocId.substringAfterLast(':').substringAfterLast('/')).ifEmpty { "Folder" }
    }

    val files = mutableListOf<TreeUploadFile>()
    val emptyFolders = mutableListOf<String>()
    val visited = mutableSetOf(rootDocId)
    val projection = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
    )

    fun walk(dirDocId: String, relativeDir: String, depth: Int) {
        if (depth > 64) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
        var childCount = 0
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val childId = cursor.getString(0) ?: continue
                val rawName = cursor.getString(1) ?: continue
                val safeName = sanitizeFileSegment(rawName)
                if (safeName.isEmpty()) continue
                val mime = cursor.getString(2)
                val size = if (cursor.isNull(3)) -1L else cursor.getLong(3)
                childCount++
                val relPath = "$relativeDir/$safeName"
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (visited.add(childId)) {
                        walk(childId, relPath, depth + 1)
                    }
                } else {
                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    files += TreeUploadFile(fileUri, relPath, mime, size)
                }
            }
        }
        if (childCount == 0) emptyFolders += relativeDir
    }

    walk(rootDocId, rootName, 0)
    return TreeUploadPlan(rootFolderName = rootName, files = files, emptyFolders = emptyFolders)
}

internal suspend fun <T> Context.withStagedUpload(
    uri: Uri,
    mime: String?,
    action: suspend (UploadSource) -> T,
): T = withContext(Dispatchers.IO) {
    if (uri.scheme == "file") {
        val localFile = uri.path?.let(::File)?.takeIf { it.isFile }
            ?: throw IOException("The staged source file is no longer available.")
        val digest = localFile.inputStream().use { input ->
            sha256(input) { ensureActive() }
        }
        return@withContext action(UploadSource(localFile, digest, mime))
    }
    val staged = File.createTempFile("upload-", ".stage", cacheDir)
    try {
        val digest = contentResolver.openInputStream(uri)?.use { input ->
            staged.outputStream().use { output ->
                digestStream(input, write = { bytes, count -> output.write(bytes, 0, count) }) { ensureActive() }
            }
        } ?: throw IOException("The source file could not be opened.")
        action(UploadSource(staged, digest, mime))
    } finally {
        staged.delete()
    }
}
