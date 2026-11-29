package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.TemplateEnumRevisionChangedException
import com.alicejump.okscripttoolkit.core.TemplateExportRolledBackException
import com.alicejump.okscripttoolkit.core.TemplatePublishPolicy
import com.alicejump.okscripttoolkit.core.TemplateRollbackCapture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TemplatePublishFailureTest {
    @Test fun `completed enum rollback reports captures before independent retry and stops a combined publish`() {
        val root = TestTmp.create("publish-enum-rollback-ui").toPath()
        val file = root.resolve("Labels.py")
        val captured = root.resolve("retained/Labels.py")
        val error = TemplateExportRolledBackException(listOf(TemplateRollbackCapture(file, captured)),
            TemplateEnumRevisionChangedException(file))
        for (positionsPublished in listOf(false, true)) {
            val effects = mutableListOf<String>()
            assertTrue(handleTemplatePublishFailure(error, positionsPublished,
                { message -> assertTrue(message.contains(captured.toString())); effects += "report captures" },
                { assertEquals(file, assertIs<TemplatePublishPolicy.Validation.EnumChanged>(it).file); effects += "blocked" },
                { assertEquals(file, assertIs<TemplatePublishPolicy.Validation.EnumChanged>(it).file); effects += "retry" },
                { effects += "positions only" }))
            assertEquals(if (positionsPublished) listOf("report captures", "blocked", "positions only")
                else listOf("report captures", "retry"), effects)
        }
    }

    @Test fun `incomplete or unrelated rollback failures do not offer an enum retry`() {
        val root = TestTmp.create("publish-enum-incomplete-ui").toPath()
        val file = root.resolve("Labels.py")
        val errors = listOf(
            IllegalStateException("rollback incomplete", TemplateEnumRevisionChangedException(file)),
            TemplateExportRolledBackException(listOf(TemplateRollbackCapture(file, root.resolve("retained/Labels.py"))),
                IllegalStateException("unrelated failure")),
        )
        for (error in errors) {
            val effects = mutableListOf<String>()
            assertFalse(handleTemplatePublishFailure(error, false,
                { effects += "report" }, { effects += "blocked" }, { effects += "retry" }, { effects += "positions only" }))
            assertTrue(effects.isEmpty(), "the ordinary failure path must retain the full error instead of restarting")
        }
    }
}
