package com.taildrive.android

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderSyncContractTest {
    @Serializable
    private data class Case(
        val name: String,
        val local: Map<String, String?>,
        val remote: Map<String, String?>,
        val baseline: Map<String, String?>,
        val expected: List<String>,
    )

    private fun nodes(tree: Map<String, String?>) = tree.map { (path, digit) ->
        if (digit == null) SyncNode(path, SyncNodeKind.Folder)
        else SyncNode(path, SyncNodeKind.File, digit.repeat(64))
    }

    @Test
    fun sharedFolderSyncContract() {
        val data = checkNotNull(javaClass.getResource("/folder-sync.json")).readText()
        val cases = Json.decodeFromString<List<Case>>(data)
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val actions = ThreeWaySyncPlanner.plan(nodes(case.local), nodes(case.remote), nodes(case.baseline))
            assertEquals(case.name, case.expected, actions.map { "${it.javaClass.simpleName} ${it.path}" })
        }
    }
}
