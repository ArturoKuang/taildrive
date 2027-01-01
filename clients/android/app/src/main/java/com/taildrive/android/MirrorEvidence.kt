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

/**
 * Decides which drive path each file below [root] belongs to.
 *
 * Two drive paths can share one place on the phone: names that differ only by case, and a name that
 * equals the safe name of another. One of them owns the place and the others are [homeless].
 */
internal class MirrorPaths(
    private val root: File,
    private val synced: Set<String>,
    private val server: Set<String> = emptySet(),
    localNames: Set<String> = emptySet(),
    private val place: (String) -> File?,
) {
    private val byPlace: Map<String, List<String>> = (synced + server + localNames).groupBy(::key)

    /** Server paths that cannot be on the phone, with the path that owns their place. */
    val homeless = LinkedHashMap<String, String>()

    /** Synced paths that share a place. An older version mixed them up, so their baselines prove nothing. */
    val mixedUp = HashSet<String>()

    init {
        val shared = byPlace.values.filter { it.size > 1 }
        val ignoresCase = shared.isNotEmpty() && MirrorNames.ignoresCase(root)
        for (paths in shared.sortedBy { it.first().count { char -> char == '/' } }) {
            val sharing = paths.groupBy { path -> place(path)?.path?.let { if (ignoresCase) it.lowercase(Locale.ROOT) else it } }
            for ((where, group) in sharing) if (where != null && group.size > 1) assignPlace(group)
        }
    }

    private fun assignPlace(group: List<String>) {
        val known = group.filter { it in synced }
        if (known.size > 1) mixedUp += known
        val candidates = group.filter { it in server && !isHomeless(it) }
        val owner = known.singleOrNull { it in candidates }
            ?: candidates.minWithOrNull(compareBy({ !it.split('/').all(MirrorNames::isStorable) }, { it }))
        for (path in candidates) if (path != owner) homeless[path] = checkNotNull(owner)
    }

    fun isHomeless(path: String): Boolean =
        homeless.isNotEmpty() && (path in homeless || ancestorsOf(path).any { it in homeless })

    /** Equal for paths that may share a place on the phone. */
    fun key(path: String): String = path.split('/').joinToString("/", transform = MirrorNames::safeName).lowercase(Locale.ROOT)

    /**
     * The missing drive paths that [hidden] in [parentPath] may be about to become. An app is still writing
     * that file, and Android calls it `.pending-<expiry>-<name>` until it is done. Nothing shows yet which of
     * several spellings it will be. Android also cuts the middle out of a name that gets too long like this.
     */
    fun awaiting(parentPath: String, hidden: String): List<String> {
        val name = PENDING_NAME.matchEntire(hidden)?.groupValues?.get(1) ?: return emptyList()
        val prefix = hidden.removeSuffix(name)
        fun isCut(path: String) = path.substringBeforeLast('/', "") == parentPath &&
            !MirrorNames.isStorable(prefix + MirrorNames.safeName(path.substringAfterLast('/')))
        val cut = if ("..." in name) byPlace.values.flatten().filter(::isCut) else emptyList()
        return (byPlace[key("$parentPath/$name")].orEmpty() + cut).filter { place(it)?.exists() != true }
    }

    /** The drive path of [child], or null when TailDrive does not allow its name. */
    fun of(parentPath: String, child: File): String? {
        val exact = runCatching { DrivePaths.child(parentPath, child.name) }.getOrNull()
        val similar = byPlace[key("$parentPath/${child.name}")] ?: return exact
        if (similar.singleOrNull() == exact && MirrorNames.isStorable(child.name)) return exact
        val siblings = similar.filter { it.substringBeforeLast('/', "") == parentPath }
        fun isHere(path: String): Boolean {
            val file = MirrorNames.resolve(child.absoluteFile.parentFile!!, path.substringAfterLast('/'))
            // Shared storage ignores case. After a rename from Note.md to note.md, both names open the same
            // file. Taken for two files, one would be uploaded as new and the other deleted.
            return file.name == child.name ||
                runCatching { Files.isSameFile(file.toPath(), child.toPath()) }.getOrDefault(false)
        }
        return siblings.filter(::isHere).minWithOrNull(compareBy({ isHomeless(it) }, { it !in synced }, { it !in server }, { it }))
            ?: exact?.takeIf { it in siblings }
            // The safe name of an item that is stored under its real name.
            ?: siblings.firstOrNull { MirrorNames.safeName(it.substringAfterLast('/')) == child.name }
            ?: exact
    }
}

internal fun sameNameHere(owner: String) =
    "Android cannot tell its name from ${owner.substringAfterLast('/')}. Rename one of them to sync both."

private val PENDING_NAME = Regex("\\.pending-\\d+-(.+)")
