package com.alicejump.okscripttoolkit.tasklauncher

import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModifyListDialogTest {
    @Test
    fun `matchesOptionFilter searches both raw value and localized option label`() {
        assertTrue(ModifyListDialog.matchesOptionFilter("stage_01", "第一章·主线", ""))
        assertTrue(ModifyListDialog.matchesOptionFilter("stage_01", "第一章·主线", "STAGE"))
        assertTrue(ModifyListDialog.matchesOptionFilter("stage_01", "第一章·主线", "主线"))
        assertFalse(ModifyListDialog.matchesOptionFilter("stage_01", "第一章·主线", "支线"))
    }

    @Test
    fun `option filter matches Greek sigma regardless of word position`() {
        assertTrue(ModifyListDialog.matchesOptionFilter("stage", "ΟΣ", "Σ"))
        assertTrue(ModifyListDialog.matchesOptionFilter("ΟΣ", "stage", "σ"))
        assertTrue(ModifyListDialog.matchesOptionFilter("stage", "ος", "Σ"))
    }

    @Test
    fun `duplicate values retain every label button for filtering and enabled state`() {
        SwingUtilities.invokeAndWait {
            val available = List(19) { "stage_$it" } + listOf("same", "same")
            val labels = List(19) { "关卡$it" } + listOf("甲", "乙")
            val selected = mutableListOf<Any?>()
            val buttons = ModifyListDialog.createOptionButtons(available, labels) { selected += it }
            assertEquals(available.size, buttons.size)
            assertEquals(listOf("甲", "乙"), buttons.takeLast(2).map { it.second.text })

            ModifyListDialog.filterOptionButtons(buttons, "乙")
            assertEquals(listOf("乙"), buttons.filter { it.second.isVisible }.map { it.second.text })

            ModifyListDialog.syncOptionButtonStates(buttons, listOf("same"), allowDup = false)
            assertTrue(buttons.takeLast(2).all { !it.second.isEnabled })
            assertTrue(buttons.dropLast(2).all { it.second.isEnabled })

            ModifyListDialog.filterOptionButtons(buttons, "")
            ModifyListDialog.syncOptionButtonStates(buttons, emptyList(), allowDup = false)
            assertTrue(buttons.all { it.second.isVisible && it.second.isEnabled })
            buttons.takeLast(2).forEach { it.second.doClick(0) }
            assertEquals(listOf<Any?>("same", "same"), selected)
        }
    }
}
