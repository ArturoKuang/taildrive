package com.taildrive.android

import java.util.TreeMap

internal enum class SyncNodeKind { File, Folder }

internal data class SyncNode(
    val path: String,
    val kind: SyncNodeKind,
    val sha256: String? = null,
)

internal sealed interface SyncPlanAction {
    val path: String
    data class Upload(override val path: String) : SyncPlanAction
    data class Download(override val path: String) : SyncPlanAction
    data class CreateRemoteFolder(override val path: String) : SyncPlanAction
    data class CreateLocalFolder(override val path: String) : SyncPlanAction
    data class DeleteRemote(override val path: String) : SyncPlanAction
    data class DeleteLocal(override val path: String) : SyncPlanAction
    data class Conflict(override val path: String) : SyncPlanAction
}

/**
 * Pure 3-way folder sync planner matching `crates/taildrive-ffi/src/sync.rs::plan_folder_sync`.
 *
 * Guarantees:
 * - Kind mismatches emit `Conflict` and skip descendants.
 * - Both-sides-modified files emit `Conflict` (never silently overwriting edits).
 * - Folder deletes only happen bottom-up when no descendant on that side is retained.
 * - Forward actions run top-down; delete actions run bottom-up.
 */
internal object ThreeWaySyncPlanner {
    fun plan(
        localEntries: List<SyncNode>,
        remoteEntries: List<SyncNode>,
        baselineEntries: List<SyncNode>,
    ): List<SyncPlanAction> {
        val local = index(localEntries)
        val remote = index(remoteEntries)
        val baseline = index(baselineEntries)

        val allPaths = LinkedHashSet<String>().apply {
            addAll(local.keys)
            addAll(remote.keys)
            addAll(baseline.keys)
        }.sortedWith(compareBy<String> { pathDepth(it) }.thenBy { it })

        // Pass 1 (top-down): identify kind conflicts so their descendants are skipped.
        val conflicts = HashSet<String>()
        val activePaths = ArrayList<String>(allPaths.size)
        for (path in allPaths) {
            if (ancestorsOf(path).any { it in conflicts }) continue
            val l = local[path]
            val r = remote[path]
            if (l != null && r != null && l.kind != r.kind) {
                conflicts += path
            }
            activePaths += path
        }

        // Pass 2 (bottom-up): decide each path's action so folder deletes only happen when empty.
        activePaths.sortWith(compareByDescending<String> { pathDepth(it) }.thenBy { it })

        val keepRemoteFolders = HashSet<String>()
        val keepLocalFolders = HashSet<String>()
        val forwardActions = TreeMap<String, SyncPlanAction>(compareBy<String> { pathDepth(it) }.thenBy { it })
        val deleteActions = ArrayList<SyncPlanAction>()

        for (path in activePaths) {
            val l = local[path]
            val r = remote[path]
            val b = baseline[path]

            val action: SyncPlanAction? = when {
                l != null && r != null && l.kind != r.kind -> SyncPlanAction.Conflict(path)
                l != null && r != null -> {
                    if (shaEquals(l.sha256, r.sha256)) {
                        null
                    } else {
                        val baseHash = b?.takeIf { it.kind == SyncNodeKind.File }?.sha256
                        when {
                            baseHash != null && shaEquals(baseHash, r.sha256) -> SyncPlanAction.Upload(path)
                            baseHash != null && shaEquals(baseHash, l.sha256) -> SyncPlanAction.Download(path)
                            else -> SyncPlanAction.Conflict(path)
                        }
                    }
                }
                l != null && r == null && b == null -> when (l.kind) {
                    SyncNodeKind.File -> SyncPlanAction.Upload(path)
                    SyncNodeKind.Folder -> SyncPlanAction.CreateRemoteFolder(path)
                }
                l == null && r != null && b == null -> when (r.kind) {
                    SyncNodeKind.File -> SyncPlanAction.Download(path)
                    SyncNodeKind.Folder -> SyncPlanAction.CreateLocalFolder(path)
                }
                l == null && r != null && b != null -> when (r.kind) {
                    SyncNodeKind.File -> {
                        if (b.kind == SyncNodeKind.File && shaEquals(b.sha256, r.sha256)) {
                            SyncPlanAction.DeleteRemote(path)
                        } else {
                            // Remote modified since baseline: keep remote edit.
                            SyncPlanAction.Download(path)
                        }
                    }
                    SyncNodeKind.Folder -> {
                        if (b.kind == SyncNodeKind.Folder && path !in keepRemoteFolders) {
                            SyncPlanAction.DeleteRemote(path)
                        } else {
                            SyncPlanAction.CreateLocalFolder(path)
                        }
                    }
                }
                l != null && r == null && b != null -> when (l.kind) {
                    SyncNodeKind.File -> {
                        if (b.kind == SyncNodeKind.File && shaEquals(b.sha256, l.sha256)) {
                            SyncPlanAction.DeleteLocal(path)
                        } else {
                            // Local modified since baseline: preserve local edit.
                            SyncPlanAction.Upload(path)
                        }
                    }
                    SyncNodeKind.Folder -> {
                        if (b.kind == SyncNodeKind.Folder && path !in keepLocalFolders) {
                            SyncPlanAction.DeleteLocal(path)
                        } else {
                            SyncPlanAction.CreateRemoteFolder(path)
                        }
                    }
                }
                else -> null
            }

            val isDeleteRemote = action is SyncPlanAction.DeleteRemote
            val isDeleteLocal = action is SyncPlanAction.DeleteLocal

            if (r != null && !isDeleteRemote) {
                keepRemoteFolders += ancestorsOf(path)
            }
            if (l != null && !isDeleteLocal) {
                keepLocalFolders += ancestorsOf(path)
            }

            if (action != null) {
                if (isDeleteRemote || isDeleteLocal) {
                    deleteActions += action
                } else {
                    forwardActions[path] = action
                }
            }
        }

        val out = ArrayList<SyncPlanAction>(forwardActions.size + deleteActions.size)
        out.addAll(forwardActions.values)
        out.addAll(deleteActions)
        return out
    }

    private fun index(entries: List<SyncNode>): Map<String, SyncNode> {
        val map = LinkedHashMap<String, SyncNode>(entries.size)
        for (entry in entries) {
            val normalized = DrivePaths.normalize(entry.path)
            require((entry.kind == SyncNodeKind.File) == (entry.sha256 != null)) {
                "Expected SHA-256 for files only: $normalized"
            }
            require(normalized !in map) { "Duplicate sync path: $normalized" }
            map[normalized] = entry.copy(path = normalized)
        }
        return map
    }

    private fun shaEquals(left: String?, right: String?): Boolean =
        when {
            left == null && right == null -> true
            left == null || right == null -> false
            else -> left == right || (left.length == 64 &&
                left.all { it in "0123456789abcdefABCDEF" } && left.equals(right, ignoreCase = true))
        }
}

internal fun pathDepth(path: String): Int = path.count { it == '/' }

internal fun ancestorsOf(path: String): List<String> {
    if ('/' !in path) return emptyList()
    val out = ArrayList<String>()
    var idx = path.indexOf('/')
    while (idx > 0) {
        out += path.substring(0, idx)
        idx = path.indexOf('/', idx + 1)
    }
    return out
}
