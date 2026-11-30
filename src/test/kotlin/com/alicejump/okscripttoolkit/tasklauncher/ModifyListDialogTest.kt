package com.alicejump.okscripttoolkit.tasklauncher

import kotlin.test.Test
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
}
