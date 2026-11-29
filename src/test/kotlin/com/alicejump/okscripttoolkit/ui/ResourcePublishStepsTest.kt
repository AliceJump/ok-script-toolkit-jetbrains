package com.alicejump.okscripttoolkit.ui

import kotlin.test.Test
import kotlin.test.assertEquals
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
                        { overwrite -> if (overwrite) effects += "write positions"; !overwrite },
                        { it },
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
}
