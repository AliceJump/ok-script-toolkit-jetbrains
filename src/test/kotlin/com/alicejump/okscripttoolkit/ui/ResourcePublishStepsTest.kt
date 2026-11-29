package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.PositionPublisherService
import com.alicejump.okscripttoolkit.core.TemplateExportFormat
import com.alicejump.okscripttoolkit.core.TemplateExportLocks
import com.alicejump.okscripttoolkit.core.TemplateExportReservation
import com.alicejump.okscripttoolkit.core.TemplatePublishPolicy
import com.alicejump.okscripttoolkit.core.WindowConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import java.nio.file.Path

class ResourcePublishStepsTest {
    private fun run(template: Boolean = true, positions: Boolean = true,
                    templatePlan: String? = "template", positionPlan: String? = "positions",
                    positionResult: Boolean = true): List<String> {
        val effects = mutableListOf<String>()
        publishSelectedResources(template, positions,
            { effects += "configure template"; templatePlan },
            { effects += "configure positions"; positionPlan },
            { _, beforeWrite -> if (beforeWrite()) { effects += "write positions"; positionResult } else false },
            { effects += "write template" },
            { effects += "complete" })
        return effects
    }

    @Test fun `cancelling either configuration writes neither resource`() {
        assertEquals(listOf("configure template"), run(templatePlan = null))
        assertEquals(listOf("configure template", "configure positions"), run(positionPlan = null))
    }
    @Test fun `refusing overwrite or failing positions never starts template write`() {
        assertEquals(listOf("configure template", "configure positions", "write positions"), run(positionResult = false))
    }
    @Test fun `both decisions precede writes and selected resources alone are published`() {
        assertEquals(listOf("configure template", "configure positions", "write positions", "write template"), run())
        assertEquals(listOf("configure positions", "write positions", "complete"), run(template = false))
        assertEquals(listOf("configure template", "write template"), run(positions = false))
    }

    @Test fun `a root change during the second configuration cancels the whole group before either write`() {
        val first = Path.of("project-a").toAbsolutePath()
        val second = Path.of("project-b").toAbsolutePath()
        var current = first
        val effects = mutableListOf<String>()
        publishSelectedResources(true, true,
            { effects += "configure template"; first },
            { effects += "configure positions"; current = second; first },
            { _, _ -> effects += "write positions"; true },
            { effects += "write template" },
            { effects += "complete" },
            preparePlans = { plans -> plans.takeIf { publishRootsMatch(first, current, it.template, it.positions) } })
        assertEquals(listOf("configure template", "configure positions"), effects)
    }

    @Test fun `stale template options cancel before positions and rechecked decisions reach the template writer`() {
        for (ready in listOf(false, true)) {
            val effects = mutableListOf<String>()
            publishSelectedResources(true, true,
                { "original template plan" }, { "positions" },
                { _, beforeWrite -> if (beforeWrite()) { effects += "write positions"; true } else false },
                { effects += "write $it" }, { effects += "complete" },
                preparePlans = { plans -> if (ready) plans.copy(template = "reviewed template plan") else null })
            assertEquals(if (ready) listOf("write positions", "write reviewed template plan") else emptyList(), effects)
        }
    }

    @Test fun `root and template options are checked again after position overwrite confirmation`() {
        val root = Path.of("project-a").toAbsolutePath()
        for (changeRoot in listOf(false, true)) {
            var current = root
            var optionsReady = true
            val effects = mutableListOf<String>()
            publishSelectedResources(true, true, { root }, { root },
                { _, beforeWrite ->
                    publishPositionsWithConfirmation(beforeWrite,
                        { approved -> if (approved.isNotEmpty()) effects += "write positions"; approved.isEmpty() },
                        { conflict -> if (conflict) listOf(root.resolve("positions.json")) else emptyList() },
                        {
                            effects += "confirm overwrite"
                            if (changeRoot) current = Path.of("project-b").toAbsolutePath() else optionsReady = false
                            true
                        }) != null
                }, { effects += "write template" }, { effects += "complete" },
                preparePlans = { plans -> plans.takeIf { optionsReady && publishRootsMatch(root, current, it.template, it.positions) } })
            assertEquals(listOf("confirm overwrite"), effects)
        }
    }

    @Test fun `combined Split protection uses actual position paths before the first write and after overwrite confirmation`() {
        val root = TestTmp.create("combined-position-split-source").toPath()
        for (format in PositionPublisherService.Format.entries) for (changedDuringConfirm in listOf(false, true)) {
            val template = TemplatePublishPlan(root, "ok_tasks/assets", null, TemplateExportFormat.SPLIT, "authoring")
            val positions = PositionPublishPlan(format, if (format == PositionPublisherService.Format.JSON) "output/positions.json" else "output", root)
            assertEquals(if (format == PositionPublisherService.Format.JSON) listOf(root.resolve("output/positions.json"))
                else listOf(root.resolve("output/ScreenRatio.py"), root.resolve("output/PositionMap.py")), positions.outputFiles())
            var config = if (changedDuringConfirm) WindowConfig() else WindowConfig(templateFolder = "output", templateFolderDeclared = true)
            val effects = mutableListOf<String>()
            publishSelectedResources(true, true, { template }, { positions },
                { _, beforeWrite -> publishPositionsWithConfirmation(beforeWrite,
                    { approved -> if (approved.isNotEmpty()) effects += "write positions"; approved.isEmpty() },
                    { conflict -> if (conflict) positions.outputFiles() else emptyList() }, {
                        effects += "confirm overwrite"
                        config = WindowConfig(templateFolder = "output", templateFolderDeclared = true)
                        true
                    }) != null },
                { effects += "write template" }, { effects += "complete" },
                preparePlans = { plans -> plans.takeIf {
                    template.validateBeforeWrite({ root }, { config }, positions.outputFiles()) == TemplatePublishPolicy.Validation.Ready
                } })
            assertEquals(if (changedDuringConfirm) listOf("confirm overwrite") else emptyList(), effects)
        }
    }

    @Test fun `combined template reservation is acquired before positions and handed to the asynchronous worker`() {
        val root = TestTmp.create("combined-template-reservation").toPath()
        val plan = TemplatePublishPlan(root, "assets", root.resolve("Labels.py").toString(), TemplateExportFormat.SPLIT, "authoring")
        val holder = TemplatePublishReservationHolder()
        var workerReservation: TemplateExportReservation? = null
        val effects = mutableListOf<String>()
        try {
            publishSelectedResources(true, true, { plan }, { "positions" },
                { _, beforeWrite ->
                    assertFailsWith<IllegalStateException> { TemplateExportLocks.reserve(plan.target).close() }
                    assertTrue(beforeWrite(), "confirmation-time preparation must reuse this group's reservation")
                    effects += "write positions"
                    true
                },
                { workerReservation = holder.take(); effects += "schedule template" }, {},
                preparePlans = { plans -> holder.reserve(checkNotNull(plans.template)); plans })
        } finally { holder.close() }
        assertEquals(listOf("write positions", "schedule template"), effects)
        val reservation = assertNotNull(workerReservation)
        try {
            assertFailsWith<IllegalStateException> { TemplateExportLocks.reserve(plan.target).close() }
            TemplateExportLocks.withResources(plan.target, Path.of(checkNotNull(plan.enumFile)),
                listOf(plan.target.resolve("templates")), reservation) { effects += "write template" }
            assertFailsWith<IllegalStateException> { TemplateExportLocks.reserve(plan.target).close() }
        } finally { reservation.close() }
        TemplateExportLocks.reserve(plan.target).close()
        assertEquals(listOf("write positions", "schedule template", "write template"), effects)
    }

    @Test fun `busy combined template or cancelled position publishing releases the group without starting template work`() {
        val root = TestTmp.create("combined-template-reservation-cancel").toPath()
        val plan = TemplatePublishPlan(root, "assets", null, TemplateExportFormat.SPLIT, "authoring")
        for (busy in listOf(false, true)) {
            val otherOwner = if (busy) TemplateExportLocks.reserve(plan.target) else null
            val holder = TemplatePublishReservationHolder()
            val effects = mutableListOf<String>()
            try {
                publishSelectedResources(true, true, { plan }, { "positions" },
                    { _, beforeWrite ->
                        assertTrue(beforeWrite())
                        effects += "cancel positions"
                        false
                    }, { effects += "write template" }, {},
                    preparePlans = { plans -> runCatching { holder.reserve(checkNotNull(plans.template)); plans }.getOrNull() })
                assertEquals(if (busy) emptyList() else listOf("cancel positions"), effects)
            } finally { holder.close(); otherOwner?.close() }
            TemplateExportLocks.reserve(plan.target).close()
        }
    }
}
