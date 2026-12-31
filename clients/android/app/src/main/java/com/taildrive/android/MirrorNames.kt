package com.taildrive.android

import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * Local names for drive items that Android's shared storage cannot hold.
 *
 * Since Android 11 an app may not create a file whose own name, or any parent folder's name,
 * contains one of [REFUSED] ("Operation not permitted"), and no name may exceed 255 bytes. The
 * drive allows both. Such an item is mirrored under a safe name; the hash of the drive name keeps
 * two items from sharing one local name and lets a scan recognise the file again.
 */
internal object MirrorNames {
    private const val REFUSED = "\"*:<>?|"
    private const val MAX_NAME_BYTES = 255
    private const val MAX_EXTENSION = 16

    fun isStorable(name: String): Boolean =
        name.none { it in REFUSED } && (name.length <= MAX_NAME_BYTES / 4 || name.utf8Size() <= MAX_NAME_BYTES)

    fun safeName(name: String): String {
        if (isStorable(name)) return name
        val dot = name.lastIndexOf('.')
        val extension = name.substring(if (dot > 0) dot else name.length).takeIf { ext ->
            ext.length in 2..MAX_EXTENSION && ext.drop(1).all(Char::isLetterOrDigit)
        }.orEmpty()
        val suffix = "~${sha256(name.byteInputStream()).hex.take(8)}$extension"
        val stem = name.removeSuffix(extension).map { if (it in REFUSED) '_' else it }.joinToString("")
        return stem.takeUtf8(MAX_NAME_BYTES - suffix.utf8Size()) + suffix
    }

    /** Where [name] lives inside [dir]. Private storage and Android 10 may already hold the exact name. */
    fun resolve(dir: File, name: String): File {
        val exact = File(dir, name)
        // Android lets an app create folders with a refused name, but no file below them. Older
        // versions left such folders behind, so only one that holds files is really in use.
        if (isStorable(name) || exact.isFile || exact.isDirectory && holdsFiles(exact)) return exact
        return File(dir, safeName(name))
    }

    /** Whether there is anything besides folders below [dir]. True as well if that cannot be read. */
    fun holdsFiles(dir: File): Boolean {
        val children = listStrictly(dir) ?: return true
        return children.any { child ->
            !isIgnoredMirrorName(child.name) &&
                (Files.isSymbolicLink(child.toPath()) || !child.isDirectory || holdsFiles(child))
        }
    }

    /** Moves a tree without files from [from] to [to]. Returns false if a folder could not be created there. */
    fun moveFolders(from: File, to: File): Boolean {
        if (!to.isDirectory && !to.mkdirs()) return false
        val moved = listStrictly(from).orEmpty().filter { it.isDirectory && !isIgnoredMirrorName(it.name) }
            .map { moveFolders(it, resolve(to, it.name)) }.all { it }
        // Fails while something is left in it, such as Android's own files.
        if (moved) from.delete()
        return moved
    }

    /**
     * Which of the offline [paths] would share a folder or file on the phone with an earlier one, and
     * with which. Synced both, the files of one would be uploaded into the other.
     */
    fun clashes(paths: Collection<String>, ignoresCase: Boolean = true): Map<String, String> {
        val taken = HashMap<String, String>()
        val clashes = LinkedHashMap<String, String>()
        for (path in paths) {
            val places = (ancestorsOf(path) + path).associateBy { item ->
                val name = safeName(item.substringAfterLast('/'))
                item.substringBeforeLast('/', "") + "/" + if (ignoresCase) name.lowercase(Locale.ROOT) else name
            }
            val other = places.firstNotNullOfOrNull { (place, item) -> taken[place]?.takeIf { it != item } }
            if (other != null) clashes[path] = other else taken += places
        }
        return clashes
    }

    /** Whether [root] has one file for two spellings of its name, as shared storage does. */
    fun ignoresCase(root: File): Boolean = runCatching {
        val name = root.name.map { if (it.isUpperCase()) it.lowercaseChar() else it.uppercaseChar() }.joinToString("")
        Files.isSameFile(root.toPath(), File(root.parentFile, name).toPath())
    }.getOrDefault(false)

    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

    private fun String.takeUtf8(budget: Int): String {
        var end = length
        while (substring(0, end).utf8Size() > budget) end = offsetByCodePoints(end, -1)
        return substring(0, end)
    }
}
