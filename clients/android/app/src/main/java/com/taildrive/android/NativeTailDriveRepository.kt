package com.taildrive.android

import android.content.Context
import com.taildrive.ffi.FfiException
import com.taildrive.ffi.FileItem
import com.taildrive.ffi.FileType
import com.taildrive.ffi.QuotaInfo
import com.taildrive.ffi.SyncMode
import com.taildrive.ffi.TailDriveFfiClient
import com.taildrive.ffi.TransferObserver
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

internal class Repositories(private val clients: FfiClientCache) {
    suspend fun open(connection: Connection): TailDriveRepository = withContext(Dispatchers.IO) {
        clients.ensureLoaded()
        NativeTailDriveRepository(connection, clients.sessions)
    }
}

internal object NativeTls {
    @JvmStatic external fun initialize(context: Context)
}

internal class NativeTailDriveRepository(
    private val connection: Connection,
    private val clients: ConnectionSessions<TailDriveFfiClient>,
) : TailDriveRepository {
    override suspend fun health(): Health = retryRead {
        call { health().let { Health(it.node, it.quota.model(), it.latestBuildNumber?.toLong()) } }
    }

    override suspend fun list(path: String, cursor: String?): FilePage = retryRead {
        call {
            val page = listFiles(DrivePaths.normalize(path, allowRoot = true), cursor, 100u)
            FilePage(page.items.map { it.model() }, page.nextCursor)
        }
    }

    override suspend fun createFolder(path: String): DriveItem = call {
        createFolder(DrivePaths.normalize(path)).model()
    }

    override suspend fun delete(path: String, recursive: Boolean): Quota = call {
        deletePath(DrivePaths.normalize(path), recursive).quota.model()
    }

    override suspend fun deleteUnchanged(item: DriveItem): Quota = call {
        deleteUnchanged(DrivePaths.normalize(item.path), item.id, item.etag).quota.model()
    }

    override suspend fun share(path: String): ShareLink = call {
        val share = createShare(DrivePaths.normalize(path), 86400uL)
        ShareLink(share.url, share.expiresAt).absolute(connection.url.toHttpUrl())
    }

    override suspend fun upload(
        path: String,
        source: UploadSource,
        progress: (TransferProgress) -> Unit,
        ifMatch: String?,
    ): UploadResult {
        val observer = observer(progress)
        return uploadWithRetries(path, source, progress) {
            callKeepingResult {
                val result = uploadWithProgress(DrivePaths.normalize(path), source.file.absolutePath, ifMatch, observer)
                UploadResult(result.item.model(), result.quota.model())
            }
        }
    }

    override suspend fun download(
        path: String,
        destination: File,
        progress: (TransferProgress) -> Unit,
    ) {
        val observer = observer(progress)
        retryTransfer(progress) {
            call { downloadWithProgress(DrivePaths.normalize(path), destination.absolutePath, observer) }
        }
    }

    override suspend fun fetchThumbnail(path: String, size: Int): ByteArray = retryRead {
        call {
            fetchThumbnail(DrivePaths.normalize(path), size.coerceIn(64, 1600).toUInt())
        }
    }

    override suspend fun createMediaTicket(path: String, ttlSeconds: Long): MediaTicket = retryRead {
        call {
            val res = createMediaTicket(DrivePaths.normalize(path), ttlSeconds.coerceIn(60L, 3600L).toULong())
            MediaTicket(res.ticket, res.contentUrl, res.previewUrl, res.expiresAt)
                .absolute(connection.url.toHttpUrl())
        }
    }

    override suspend fun setSyncMode(path: String, onlineOnly: Boolean): DriveItem = call {
        val mode = if (onlineOnly) SyncMode.ONLINE_ONLY else SyncMode.OFFLINE
        setSyncMode(DrivePaths.normalize(path), mode).item.model()
    }

    private suspend fun observer(callback: (TransferProgress) -> Unit): TransferObserver {
        val job = currentCoroutineContext()[Job]
        return object : TransferObserver {
            override fun progress(bytes: ULong, total: ULong): Boolean {
                if (job?.isActive == false) return false
                callback(TransferProgress.Bytes(bytes.toLong(), total.toLong()))
                return true
            }
        }
    }

    private suspend fun <T> retryRead(action: suspend () -> T): T {
        return try {
            action()
        } catch (failure: DriveFailure) {
            if (!failure.retryable) throw failure
            delay(250L)
            action()
        }
    }

    /**
     * Returns the result even if the caller was cancelled meanwhile, because the server may have saved
     * the file. [withContext] drops the result of a cancelled caller, also on the way back from another
     * dispatcher, so [NonCancellable] has to be around the whole [call]. This does not delay a cancel:
     * nothing can interrupt a native call, and [observer] ends it early.
     */
    private suspend fun <T> callKeepingResult(action: TailDriveFfiClient.() -> T): T {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        return withContext(NonCancellable) {
            call {
                caller.ensureActive()
                action()
            }
        }
    }

    private suspend fun <T> call(action: TailDriveFfiClient.() -> T): T = withContext(Dispatchers.IO) {
        ensureActive()
        try {
            clients.withSession(connection, action)
        } catch (failure: FfiException) {
            ensureActive()
            throw when (failure) {
                is FfiException.Http -> {
                    val status = failure.status.toInt()
                    DriveFailure(failure.code, failure.message.orEmpty(), status, status != 507 &&
                        (failure.retryable || status == 429 || status in 500..599))
                }
                is FfiException.Transport ->
                    DriveFailure("ERR_NETWORK", failure.message.orEmpty(), retryable = failure.retryable)
                is FfiException.Integrity ->
                    DriveFailure("ERR_DOWNLOAD_INTEGRITY", failure.message.orEmpty())
                is FfiException.InvalidPath -> DriveFailure("ERR_INVALID_PATH", failure.message.orEmpty())
                is FfiException.Cancelled -> CancellationException("Transfer cancelled")
                else -> DriveFailure("ERR_NATIVE", failure.message.orEmpty())
            }
        }
    }
}

private fun FileItem.model() = DriveItem(
    id = id,
    name = name,
    path = path,
    type = if (kind == FileType.FOLDER) "folder" else "file",
    sizeBytes = sizeBytes.toLong(),
    mime = mime,
    sha256 = sha256,
    etag = etag,
    updatedAt = updatedAt,
    syncMode = if (syncMode == SyncMode.ONLINE_ONLY) "online_only" else "offline",
    syncModeInherited = syncModeInherited,
    folderBytes = folderBytes?.toLong(),
    folderFileCount = folderFileCount?.toLong(),
)

private fun QuotaInfo.model() = Quota(
    usedBytes.toLong(), limitBytes.toLong(), remainingBytes.toLong(), status.name.lowercase(),
)
