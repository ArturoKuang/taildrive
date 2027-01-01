package com.taildrive.android

import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsModifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FileSelectionTest {
    @Test fun selectionAddsCheckboxStateWithoutOverridingRowText() {
        for (checked in listOf(false, true)) {
            val modifier = Modifier.fileSelection(selecting = true, checked = checked)
            val config = (modifier as SemanticsModifier).semanticsConfiguration
            assertEquals(Role.Checkbox, config[SemanticsProperties.Role])
            assertEquals(ToggleableState(checked), config[SemanticsProperties.ToggleableState])
            assertFalse(SemanticsProperties.ContentDescription in config)
        }
    }
}
