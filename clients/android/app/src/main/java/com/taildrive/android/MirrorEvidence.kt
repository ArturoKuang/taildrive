package com.taildrive.android

import java.io.File
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/** A hidden file in every offline folder. It proves that the folder is the one the index describes. */
internal const val MIRROR_MARK_NAME = ".taildrive-folder"

/**
 * A file that is missing on the phone counts as deleted by the user only if its folder is still the
 * same one. Storage can also be cleared, unmounted, restored from a copy or hidden from the app.
 */
internal enum class MirrorIdentity {
    /** The folder TailDrive filled. What is missing was removed here. */
    Same,

    /** Perhaps a copy. The files that are here can be trusted, but missing ones say nothing. */
    Unproven,

    /** Missing, recreated, or replaced by an older copy. The index says nothing about what is here now. */
    Replaced,
}

/**
 * The mark holds an ID that changes with the baseline, so an older copy of the folder has an older ID.
 * A complete copy has the right ID, but the system stamps a new change time on it that no app can set.
 * Inode numbers prove nothing: Android gives a recreated folder and its files the old ones again.
 */
internal object MirrorMark {
    fun identify(folder: File, recorded: String?): MirrorIdentity {
        if (recorded == null) return MirrorIdentity.Unproven
        val mark = File(folder, MIRROR_MARK_NAME)
        val id = try {
            mark.readText()
        } catch (_: IOException) {
            return if (Files.notExists(mark.toPath())) MirrorIdentity.Replaced else MirrorIdentity.Unproven
        }
        val changedAt = changeTime(mark)
        val recordedAt = recorded.substringAfter(':').toLongOrNull()
        return when {
            id != recorded.substringBefore(':') -> MirrorIdentity.Replaced
            changedAt == null || recordedAt == null || abs(changedAt - recordedAt) > CLOCK_SLACK_MS -> MirrorIdentity.Unproven
            else -> MirrorIdentity.Same
        }
    }

    /** Marks [folder] with a new ID and returns what to record for it, or null when the phone refuses the file. */
    fun write(folder: File): String? {
        val id = UUID.randomUUID().toString()
        val mark = File(folder, MIRROR_MARK_NAME)
        return runCatching {
            mark.outputStream().use {
                it.write(id.toByteArray())
                it.fd.sync()
            }
            "$id:${changeTime(mark)}"
        }.getOrNull()
    }

    private fun changeTime(file: File): Long? =
        runCatching { (Files.getAttribute(file.toPath(), "unix:ctime") as FileTime).toMillis() }.getOrNull()

    private const val CLOCK_SLACK_MS = 1000L
}

/** Lists [dir], or returns null if any part of it could not be read. [File.listFiles] hides some errors. */
internal fun listStrictly(dir: File): List<File>? = try {
    Files.newDirectoryStream(dir.toPath()).use { stream -> stream.map { it.toFile() } }
} catch (_: IOException) {
    null
} catch (_: DirectoryIteratorException) {
    null
}

/** Finds which of the [known] drive paths a local file belongs to. Earlier paths win. */
internal class MirrorPaths(known: Collection<String>) {
    private val exact = known.toHashSet()
    private val aliases = MirrorNames.aliases(exact)
    private val ignoringCase by lazy { known.groupBy { it.lowercase(Locale.ROOT) } }

    /** The drive path of [child], or null when TailDrive does not allow its name. */
    fun of(parentPath: String, child: File, siblingNames: Set<String>): String? {
        val path = aliases["$parentPath/${child.name}"]
            ?: runCatching { DrivePaths.child(parentPath, child.name) }.getOrNull()
            ?: return null
        if (path in exact) return path
        // Shared storage ignores case. After a rename from Note.md to note.md, both names open the same
        // file. Taken for two files, one would be uploaded as new and the other deleted.
        return ignoringCase[path.lowercase(Locale.ROOT)].orEmpty().firstOrNull { other ->
            val name = other.substringAfterLast('/')
            other.substringBeforeLast('/', "") == parentPath && name !in siblingNames &&
                runCatching { Files.isSameFile(File(child.parentFile, name).toPath(), child.toPath()) }.getOrDefault(false)
        } ?: path
    }
}

/**
 * The name an app will give its file once it is complete. Android stores it as
 * `.pending-<expiry>-<name>` until then.
 */
internal fun pendingMirrorName(name: String): String? = PENDING_NAME.matchEntire(name)?.groupValues?.get(1)

private val PENDING_NAME = Regex("\\.pending-\\d+-(.+)")
