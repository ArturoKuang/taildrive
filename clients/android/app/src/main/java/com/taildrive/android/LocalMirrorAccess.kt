package com.taildrive.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.net.URLEncoder

internal data class ObsidianVaultTarget(
    val vaultName: String,
    val vaultDir: File,
    val relativeFilePath: String? = null,
)

internal sealed interface LocalOpenOutcome {
    data object Opened : LocalOpenOutcome
    data class Failed(val message: String) : LocalOpenOutcome
}

internal object LocalMirrorAccess {
    const val SHARED_MIRROR_RELATIVE_PATH = "Documents/TailDrive"
    const val OBSIDIAN_PACKAGE = "md.obsidian"
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
    private const val SAMSUNG_MY_FILES_PACKAGE = "com.sec.android.app.myfiles"
    private const val GOOGLE_DOCUMENTS_UI_PACKAGE = "com.google.android.documentsui"
    private const val AOSP_DOCUMENTS_UI_PACKAGE = "com.android.documentsui"

    /** What Android calls the permission: "All files access" exists only from Android 11. */
    val permissionName: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "\"All files access\"" else "storage access"

    private val EXTENSION_MIME_MAP = mapOf(
        "md" to "text/markdown",
        "markdown" to "text/markdown",
        "txt" to "text/plain",
        "log" to "text/plain",
        "csv" to "text/csv",
        "json" to "application/json",
        "canvas" to "application/json",
        "yaml" to "text/plain",
        "yml" to "text/plain",
        "toml" to "text/plain",
        "xml" to "application/xml",
        "html" to "text/html",
        "htm" to "text/html",
        "pdf" to "application/pdf",
        "epub" to "application/epub+zip",
        "m4b" to "audio/mp4",
        "m4a" to "audio/mp4",
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "flac" to "audio/flac",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        "mp4" to "video/mp4",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "svg" to "image/svg+xml",
        "zip" to "application/zip",
    )

    fun externalStorageRoot(): File = Environment.getExternalStorageDirectory()

    fun sharedMirrorRoot(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "TailDrive")

    fun legacyStoragePermissions(): Array<String> = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE,
    )

    fun hasSharedStorageAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            legacyStoragePermissions().all {
                context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
            }
        }

    fun openAllFilesAccessSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val appIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(appIntent) }.isSuccess) return true
        val globalIntent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(globalIntent) }.isSuccess
    }

    /** Once Android stops showing the permission dialog, app settings are the only way to allow access. */
    fun openAppSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    fun isObsidianInstalled(context: Context): Boolean =
        runCatching { context.packageManager.getLaunchIntentForPackage(OBSIDIAN_PACKAGE) != null }
            .getOrDefault(false)

    fun displayPath(target: File): String = displayLocalPath(target, externalStorageRoot())

    fun displayLocalPath(target: File, storageRoot: File): String =
        relativePathUnderStorage(storageRoot, target) ?: target.absolutePath

    fun isInsideDirectory(parent: File, child: File): Boolean {
        val parentPath = runCatching { parent.canonicalFile.path }.getOrElse { parent.absolutePath }
        val childPath = runCatching { child.canonicalFile.path }.getOrElse { child.absolutePath }
        return childPath == parentPath || childPath.startsWith("$parentPath${File.separator}")
    }

    fun relativePathUnderStorage(storageRoot: File, target: File): String? {
        val rootPath = runCatching { storageRoot.canonicalFile.path }.getOrElse { storageRoot.absolutePath }
        val targetPath = runCatching { target.canonicalFile.path }.getOrElse { target.absolutePath }
        if (targetPath == rootPath) return ""
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else "$rootPath${File.separator}"
        if (!targetPath.startsWith(prefix)) return null
        return targetPath.removePrefix(prefix).replace(File.separatorChar, '/').trim('/')
    }

    fun findObsidianVault(mirrorRoot: File, target: File): ObsidianVaultTarget? {
        val canonicalRoot = runCatching { mirrorRoot.canonicalFile }.getOrElse { mirrorRoot.absoluteFile }
        val canonicalTarget = runCatching { target.canonicalFile }.getOrElse { target.absoluteFile }
        if (!isInsideDirectory(canonicalRoot, canonicalTarget)) return null

        var cursor: File? = if (canonicalTarget.isDirectory) canonicalTarget else canonicalTarget.parentFile
        while (cursor != null && isInsideDirectory(canonicalRoot, cursor)) {
            if (cursor != canonicalRoot && File(cursor, ".obsidian").isDirectory) {
                val relFile = if (canonicalTarget.isFile) {
                    relativePathUnderStorage(cursor, canonicalTarget)?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
                return ObsidianVaultTarget(
                    vaultName = cursor.name,
                    vaultDir = cursor,
                    relativeFilePath = relFile,
                )
            }
            if (cursor == canonicalRoot) break
            cursor = cursor.parentFile
        }
        return null
    }

    fun buildObsidianUri(target: ObsidianVaultTarget): String {
        val encodedVault = encodeQueryComponent(target.vaultName)
        val relFile = target.relativeFilePath?.takeIf { it.isNotBlank() }
        return if (relFile != null) {
            "obsidian://open?vault=$encodedVault&file=${encodeQueryComponent(relFile)}"
        } else {
            "obsidian://open?vault=$encodedVault"
        }
    }

    fun inferMimeType(
        name: String,
        explicitMime: String?,
        androidLookup: (String) -> String? = { null },
    ): String {
        val cleaned = explicitMime?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("application/octet-stream", ignoreCase = true)
        }
        if (cleaned != null) return cleaned
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isEmpty() || ext == name.lowercase()) return "*/*"
        return EXTENSION_MIME_MAP[ext] ?: androidLookup(ext)?.takeIf { it.isNotBlank() } ?: "*/*"
    }

    fun openFolderLocally(context: Context, dir: File): LocalOpenOutcome {
        if (!dir.exists() && !dir.mkdirs()) {
            return LocalOpenOutcome.Failed("Local folder is unavailable: ${displayPath(dir)}")
        }
        val relPath = relativePathUnderStorage(externalStorageRoot(), dir)
        if (relPath != null) {
            val docId = "primary:$relPath"
            val docUri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)
            val treeUri = DocumentsContract.buildTreeDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)

            val candidates = buildList {
                if (runCatching { context.packageManager.getLaunchIntentForPackage(SAMSUNG_MY_FILES_PACKAGE) != null }
                        .getOrDefault(false)
                ) {
                    add(
                        Intent("samsung.myfiles.intent.action.LAUNCH_MY_FILES").apply {
                            setPackage(SAMSUNG_MY_FILES_PACKAGE)
                            putExtra("samsung.myfiles.intent.extra.START_PATH", dir.absolutePath)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        },
                    )
                }
                add(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
                add(
                    Intent(Intent.ACTION_VIEW).apply {
                        setPackage(GOOGLE_DOCUMENTS_UI_PACKAGE)
                        setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
                add(
                    Intent(Intent.ACTION_VIEW).apply {
                        setPackage(AOSP_DOCUMENTS_UI_PACKAGE)
                        setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
                add(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(treeUri, DocumentsContract.Document.MIME_TYPE_DIR)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
                add(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(docUri, "resource/folder")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                )
            }

            for (intent in candidates) {
                if (runCatching { context.startActivity(intent) }.isSuccess) {
                    return LocalOpenOutcome.Opened
                }
            }
        }

        val pretty = displayPath(dir)
        runCatching {
            context.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("TailDrive local folder", pretty))
        }
        return LocalOpenOutcome.Failed("No file manager could open $pretty directly (path copied).")
    }

    fun openFileLocally(
        context: Context,
        file: File,
        item: DriveItem,
        grantWrite: Boolean,
    ): LocalOpenOutcome {
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val resolvedMime = inferMimeType(item.name, item.mime) { ext ->
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }
            var mime = resolvedMime
            var intent = buildViewFileIntent(uri, mime, grantWrite)
            if (mime == "text/markdown" && context.packageManager.resolveActivity(intent, 0) == null) {
                mime = "text/plain"
                intent = buildViewFileIntent(uri, mime, grantWrite)
            }
            context.startActivity(Intent.createChooser(intent, "Open ${item.name} with"))
            LocalOpenOutcome.Opened
        } catch (_: ActivityNotFoundException) {
            LocalOpenOutcome.Failed("No installed app can open ${item.name}.")
        } catch (failure: Exception) {
            LocalOpenOutcome.Failed(failure.message ?: "Could not open ${item.name}.")
        }
    }

    fun openInObsidian(context: Context, target: ObsidianVaultTarget): LocalOpenOutcome {
        val uri = Uri.parse(buildObsidianUri(target))
        val direct = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(OBSIDIAN_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(direct) }.isSuccess) return LocalOpenOutcome.Opened
        val fallback = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(fallback) }.isSuccess) return LocalOpenOutcome.Opened
        return LocalOpenOutcome.Failed("Install Obsidian and open ${displayPath(target.vaultDir)} as a vault.")
    }

    private fun buildViewFileIntent(uri: Uri, mime: String, grantWrite: Boolean): Intent =
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (grantWrite) addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }

    private fun encodeQueryComponent(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}
