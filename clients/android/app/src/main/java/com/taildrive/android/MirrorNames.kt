package com.taildrive.android

import java.io.File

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
        if (isStorable(name) || exact.isFile || exact.list()?.isNotEmpty() == true) return exact
        return File(dir, safeName(name))
    }

    /** Maps "parent drive path/safe local name" back to the drive path, for the items in [drivePaths]. */
    fun aliases(drivePaths: Iterable<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (path in drivePaths) {
            if (path.split('/').all(::isStorable)) continue
            for (item in ancestorsOf(path) + path) {
                val name = item.substringAfterLast('/')
                if (!isStorable(name)) out[item.removeSuffix(name) + safeName(name)] = item
            }
        }
        return out
    }

    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size

    private fun String.takeUtf8(budget: Int): String {
        var end = length
        while (substring(0, end).utf8Size() > budget) end = offsetByCodePoints(end, -1)
        return substring(0, end)
    }
}
