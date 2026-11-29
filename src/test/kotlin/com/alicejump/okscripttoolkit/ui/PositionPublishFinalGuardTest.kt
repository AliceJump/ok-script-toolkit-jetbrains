package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestFileLinks
import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.ConfigurablePositionPublisher
import com.alicejump.okscripttoolkit.core.PositionPublisherService
import com.alicejump.okscripttoolkit.core.PositionResource
import com.alicejump.okscripttoolkit.core.TemplateExportFormat
import com.alicejump.okscripttoolkit.core.TemplatePublishPolicy
import com.alicejump.okscripttoolkit.core.WindowConfig
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PositionPublishFinalGuardTest {
    private fun template(root: Path, format: TemplateExportFormat = TemplateExportFormat.PACKED, enumPath: String? = null): TemplatePublishPlan {
        val file = enumPath?.let(root::resolve)
        val review = file?.let { readTemplateEnumForReview(it, "ApprovedLabels") }
        return TemplatePublishPlan(root, "assets", file?.toString(), format, "authoring",
            expectedEnumRevision = review?.revision, enumClassName = review?.className, enumPhysicalPath = review?.physicalPath)
    }

    private fun approve(plan: TemplatePublishPlan, files: List<Path>): TemplatePublishPlan {
        var approved = plan
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            plan.validateBeforeWrite({ plan.root }, { WindowConfig() }, files) { outputs, sources ->
                approved = plan.copy(approvedPositionOutputs = outputs, approvedSplitFolders = sources)
            })
        return approved
    }

    private fun positions() = PositionResource.PublishResult(
        listOf(PositionResource.RuntimePosition("button", listOf(0.1, 0.2))), emptyList())

    private fun requireReady(validation: TemplatePublishPolicy.Validation) {
        if (validation != TemplatePublishPolicy.Validation.Ready) throw TemplatePublishValidationException(validation)
    }

    @Test
    fun `combined preflight rejects every Packed and enum collision before either writer`() {
        data class Scenario(val positionFormat: PositionPublisherService.Format, val target: String,
                            val templateFormat: TemplateExportFormat = TemplateExportFormat.PACKED, val enumPath: String? = null)
        val scenarios = mutableListOf(
            Scenario(PositionPublisherService.Format.JSON, "assets/coco_annotations.json"),
            Scenario(PositionPublisherService.Format.JSON, "assets/images/positions.json"),
            Scenario(PositionPublisherService.Format.PYTHON, "assets/images"),
        )
        for (format in TemplateExportFormat.entries) {
            scenarios += Scenario(PositionPublisherService.Format.JSON, "output/Labels.py", format, "output/Labels.py")
            scenarios += Scenario(PositionPublisherService.Format.PYTHON, "output", format, "output/ScreenRatio.py")
            scenarios += Scenario(PositionPublisherService.Format.PYTHON, "output", format, "output/PositionMap.py")
        }
        for (scenario in scenarios) {
            val root = TestTmp.create("combined-output-conflict").toPath()
            val selected = template(root, scenario.templateFormat, scenario.enumPath)
            val positionPlan = PositionPublishPlan(scenario.positionFormat, scenario.target, root)
            val effects = mutableListOf<String>()
            var rejected: TemplatePublishPolicy.Validation? = null
            publishSelectedResources(true, true, { selected }, { positionPlan },
                { _, _ -> effects += "write positions"; true },
                { effects += "write templates" }, { effects += "complete" },
                preparePlans = { plans ->
                    rejected = selected.validateBeforeWrite({ root }, { WindowConfig() }, positionPlan.outputFiles())
                    plans.takeIf { rejected == TemplatePublishPolicy.Validation.Ready }
                })
            assertIs<TemplatePublishPolicy.Validation.PositionOutputConflict>(rejected, scenario.toString())
            assertEquals(emptyList(), effects, scenario.toString())
            positionPlan.outputFiles().forEach { assertFalse(Files.exists(it)) }
        }
    }

    @Test
    fun `JSON and Python positions can write distinct files beside the reviewed enum`() {
        for (format in PositionPublisherService.Format.entries) {
            val root = TestTmp.create("combined-output-siblings").toPath()
            val positionPlan = PositionPublishPlan(format,
                if (format == PositionPublisherService.Format.JSON) "output/positions.json" else "output", root)
            val selected = approve(template(root, enumPath = "output/Labels.py"), positionPlan.outputFiles())
            val holder = TemplatePublishReservationHolder()
            try {
                holder.reserve(selected)
                var checks = 0
                var collections = 0
                var probes = 0
                val result = ConfigurablePositionPublisher.publish(format, positionPlan.target, false, { collections++; positions() }, { root }) { actual ->
                    checks++
                    requireReady(selected.validatePositionWrite({ root }, {
                        probes++
                        assertEquals(1, collections, "the fresh probe follows the one collection used by this writer")
                        WindowConfig()
                    }, actual) { holder.covers(selected) })
                }
                assertEquals(1, checks)
                assertEquals(1, collections)
                assertEquals(1, probes)
                assertEquals(emptyList(), result.errors)
                assertEquals(emptyList(), result.conflicts)
                assertEquals(positionPlan.outputFiles(), result.written)
                result.written.forEach { assertTrue(Files.isRegularFile(it)) }
                assertFalse(Files.exists(root.resolve("output/Labels.py")))
                assertEquals(TemplatePublishPolicy.Validation.Ready, selected.validateBeforeWrite({ root }, { WindowConfig() }))
            } finally { holder.close() }
        }
    }

    @Test
    fun `a configuration probe cannot freeze a position alias that moved into an active Split source`() {
        val root = TestTmp.create("combined-probe-alias").toPath()
        val safe = Files.createDirectories(root.resolve("safe"))
        val runtime = Files.createDirectories(root.resolve("assets/templates"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("out"), safe)
        val selected = template(root)
        var approved = false
        val validation = selected.validateBeforeWrite({ root }, {
            Files.delete(alias)
            Files.createSymbolicLink(alias, runtime)
            WindowConfig()
        }, listOf(alias.resolve("positions.json"))) { _, _ -> approved = true }
        assertIs<TemplatePublishPolicy.Validation.PositionSplitConflict>(validation)
        assertFalse(approved)
        assertFalse(Files.exists(runtime.resolve("positions.json")))
    }

    @Test
    fun `the actual writer rechecks JSON and both Python paths after collect or the fresh probe retargets an alias`() {
        for (format in PositionPublisherService.Format.entries) for (duringProbe in listOf(false, true)) {
            val root = TestTmp.create("combined-collect-alias").toPath()
            val safe = Files.createDirectories(root.resolve("safe"))
            val runtime = Files.createDirectories(root.resolve("assets/templates"))
            val alias = TestFileLinks.createSymbolicLink(root.resolve("out"), safe)
            fun retarget() {
                Files.delete(alias)
                Files.createSymbolicLink(alias, runtime)
            }
            val positionPlan = PositionPublishPlan(format,
                if (format == PositionPublisherService.Format.JSON) "out/positions.json" else "out", root)
            val selected = approve(template(root), positionPlan.outputFiles())
            val holder = TemplatePublishReservationHolder()
            try {
                holder.reserve(selected)
                var collected = false
                var checkedActualFiles = false
                val error = assertFailsWith<TemplatePublishValidationException> {
                    ConfigurablePositionPublisher.publish(format, positionPlan.target, false, {
                        collected = true
                        if (!duringProbe) retarget()
                        positions()
                    }, { root }) { actual ->
                        checkedActualFiles = true
                        assertTrue(collected)
                        assertEquals(positionPlan.outputFiles(), actual)
                        requireReady(selected.validatePositionWrite({ root }, {
                            if (duringProbe) retarget()
                            WindowConfig()
                        }, actual) { holder.covers(selected) })
                    }
                }
                assertTrue(checkedActualFiles)
                assertEquals(TemplatePublishPolicy.Validation.PositionOutputsChanged, error.validation)
                for (file in positionPlan.outputFiles()) {
                    assertFalse(Files.exists(safe.resolve(file.fileName)))
                    assertFalse(Files.exists(runtime.resolve(file.fileName)))
                }
            } finally { holder.close() }
        }
    }

    @Test
    fun `overwrite confirmation cannot replace the first approved output set with another safe directory`() {
        for (format in PositionPublisherService.Format.entries) {
            val root = TestTmp.create("combined-confirm-alias").toPath()
            val first = Files.createDirectories(root.resolve("first"))
            val second = Files.createDirectories(root.resolve("second"))
            val alias = TestFileLinks.createSymbolicLink(root.resolve("out"), first)
            val positionPlan = PositionPublishPlan(format,
                if (format == PositionPublisherService.Format.JSON) "out/positions.json" else "out", root)
            for (file in positionPlan.outputFiles()) {
                Files.writeString(first.resolve(file.fileName), "manual first")
                Files.writeString(second.resolve(file.fileName), "manual second")
            }
            var selected = approve(template(root), positionPlan.outputFiles())
            var lastValidation: TemplatePublishPolicy.Validation = TemplatePublishPolicy.Validation.Ready
            var collections = 0
            var confirmations = 0
            val result = publishPositionsWithConfirmation({
                lastValidation = selected.validateBeforeWrite({ root }, { WindowConfig() }, positionPlan.outputFiles()) { outputs, sources ->
                    selected = selected.copy(approvedPositionOutputs = outputs, approvedSplitFolders = sources)
                }
                lastValidation == TemplatePublishPolicy.Validation.Ready
            }, { overwrite ->
                ConfigurablePositionPublisher.publish(format, positionPlan.target, overwrite,
                    { collections++; positions() }, { root }) { error("no write is approved in this scenario") }
            }, { it.conflicts.isNotEmpty() }, {
                confirmations++
                Files.delete(alias)
                Files.createSymbolicLink(alias, second)
                true
            })
            assertNull(result)
            assertEquals(1, collections)
            assertEquals(1, confirmations)
            assertEquals(TemplatePublishPolicy.Validation.PositionOutputsChanged, lastValidation)
            for (file in positionPlan.outputFiles()) {
                assertEquals("manual first", Files.readString(first.resolve(file.fileName)))
                assertEquals("manual second", Files.readString(second.resolve(file.fileName)))
            }
        }
    }

    @Test
    fun `the final guard also rechecks the project enum and reservation after collection or the fresh probe`() {
        for (change in listOf("project", "enum", "reservation")) for (duringProbe in listOf(false, true)) {
            val root = TestTmp.create("combined-collect-state").toPath()
            val other = TestTmp.create("combined-collect-other").toPath()
            var currentRoot = root
            val positionPlan = PositionPublishPlan(PositionPublisherService.Format.JSON, "output/positions.json", root)
            val selected = approve(template(root, enumPath = "Labels.py"), positionPlan.outputFiles())
            val holder = TemplatePublishReservationHolder()
            try {
                holder.reserve(selected)
                fun changeState() {
                    when (change) {
                        "project" -> currentRoot = other
                        "enum" -> Files.writeString(root.resolve("Labels.py"), "external enum")
                        else -> holder.close()
                    }
                }
                val error = assertFailsWith<TemplatePublishValidationException> {
                    ConfigurablePositionPublisher.publish(positionPlan.format, positionPlan.target, false, {
                        if (!duringProbe) changeState()
                        positions()
                    }, { currentRoot }) { actual ->
                        requireReady(selected.validatePositionWrite({ currentRoot }, {
                            if (duringProbe) changeState()
                            WindowConfig()
                        }, actual) { holder.covers(selected) })
                    }
                }
                when (change) {
                    "project" -> assertEquals(TemplatePublishPolicy.Validation.ProjectChanged, error.validation)
                    "enum" -> {
                        assertIs<TemplatePublishPolicy.Validation.EnumChanged>(error.validation)
                        assertEquals("external enum", Files.readString(root.resolve("Labels.py")))
                    }
                    else -> assertEquals(TemplatePublishPolicy.Validation.PositionOutputsChanged, error.validation)
                }
                assertFalse(Files.exists(root.resolve(positionPlan.target)))
                assertFalse(Files.exists(other.resolve(positionPlan.target)))
            } finally { holder.close() }
        }
    }

    @Test
    fun `template worker and commit checks retain the position output set after positions were written`() {
        for (format in PositionPublisherService.Format.entries) {
            val root = TestTmp.create("combined-template-after-position").toPath()
            val images = Files.createDirectories(root.resolve("assets/images"))
            val positionPlan = PositionPublishPlan(format,
                if (format == PositionPublisherService.Format.JSON) "assets/output/positions.json" else "assets/output", root)
            val selected = approve(template(root), positionPlan.outputFiles())
            val result = ConfigurablePositionPublisher.publish(format, positionPlan.target, false, ::positions, { root })
            assertEquals(positionPlan.outputFiles(), result.written)
            val original = result.written.associateWith(Files::readString)
            Files.delete(images)
            TestFileLinks.createSymbolicLink(images, root.resolve("assets/output"))
            assertIs<TemplatePublishPolicy.Validation.PositionOutputConflict>(selected.validateBeforeWrite({ root }, { WindowConfig() }),
                "the template worker must carry the group's original outputs even without an explicit position argument")
            val error = assertFailsWith<TemplatePublishValidationException> { selected.requireBeforeCommit({ root }, { WindowConfig() }) }
            assertIs<TemplatePublishPolicy.Validation.PositionOutputConflict>(error.validation)
            for ((file, text) in original) assertEquals(text, Files.readString(file))
        }
    }

    @Test
    fun `collect cannot redirect an active Split source onto unchanged position paths within an existing reservation`() {
        for (target in listOf("assets", "ok_tasks/assets")) for (format in PositionPublisherService.Format.entries)
            for (duringProbe in listOf(false, true)) {
            val root = TestTmp.create("combined-collect-source-alias").toPath()
            val originalRuntime = Files.createDirectories(root.resolve("original-runtime"))
            Files.createDirectories(root.resolve("assets"))
            val source = TestFileLinks.createSymbolicLink(root.resolve("assets/templates"), originalRuntime)
            val output = Files.createDirectories(root.resolve("assets/positions"))
            fun retarget() {
                Files.delete(source)
                Files.createSymbolicLink(source, output)
            }
            val positionPlan = PositionPublishPlan(format,
                if (format == PositionPublisherService.Format.JSON) "assets/positions/positions.json" else "assets/positions", root)
            val selected = approve(template(root, TemplateExportFormat.SPLIT).copy(targetName = target), positionPlan.outputFiles())
            val holder = TemplatePublishReservationHolder()
            try {
                holder.reserve(selected)
                val error = assertFailsWith<TemplatePublishValidationException> {
                    ConfigurablePositionPublisher.publish(format, positionPlan.target, false, {
                        if (!duringProbe) retarget()
                        positions()
                    }, { root }) { actual ->
                        assertTrue(TemplatePublishPolicy.outputPathsMatch(selected.approvedPositionOutputs, actual),
                            "the position paths themselves did not move")
                        assertTrue(holder.covers(selected), "the existing reservation alone cannot detect this source collision")
                        requireReady(selected.validatePositionWrite({ root }, {
                            if (duringProbe) retarget()
                            WindowConfig()
                        }, actual) { holder.covers(selected) })
                    }
                }
                assertEquals(source, assertIs<TemplatePublishPolicy.Validation.PositionSplitConflict>(error.validation).folder)
                positionPlan.outputFiles().forEach { assertFalse(Files.exists(it)) }
                assertTrue(Files.list(output).use { !it.findAny().isPresent })
            } finally { holder.close() }
        }
    }

    @Test
    fun `fresh configuration after collection rejects changed sources and failed probes before any position write`() {
        for (format in PositionPublisherService.Format.entries) for (change in listOf("colliding", "safe", "disabled", "unknown", "unresolved")) {
            val root = TestTmp.create("combined-collect-config").toPath()
            val configFile = Files.writeString(root.resolve("config.py"), "# configuration can depend on imported modules or the environment\n")
            val configText = Files.readString(configFile)
            val positionPlan = PositionPublishPlan(format,
                if (format == PositionPublisherService.Format.JSON) "generated/positions.json" else "generated", root)
            val selected = approve(template(root), positionPlan.outputFiles())
            var currentConfig: WindowConfig? = WindowConfig()
            var collections = 0
            var probes = 0
            val holder = TemplatePublishReservationHolder()
            try {
                holder.reserve(selected)
                val error = assertFailsWith<TemplatePublishValidationException> {
                    ConfigurablePositionPublisher.publish(format, positionPlan.target, false, {
                        collections++
                        currentConfig = when (change) {
                            "colliding" -> WindowConfig(templateFolder = "generated", templateFolderDeclared = true)
                            "safe" -> WindowConfig(templateFolder = "another-source", templateFolderDeclared = true)
                            "disabled" -> WindowConfig(templateFolderDeclared = true)
                            "unresolved" -> WindowConfig(title = "Game", cocoFeatureJson = "features.json", templateFolderResolved = false)
                            else -> null
                        }
                        positions()
                    }, { root }) { actual ->
                        requireReady(selected.validatePositionWrite({ root }, {
                            probes++
                            assertEquals(1, collections)
                            currentConfig
                        }, actual) { holder.covers(selected) })
                    }
                }
                assertEquals(if (change in listOf("unknown", "unresolved")) TemplatePublishPolicy.Validation.PositionConfigUnavailable
                    else TemplatePublishPolicy.Validation.PositionOutputsChanged, error.validation)
                assertEquals(1, collections)
                assertEquals(1, probes)
                assertEquals(configText, Files.readString(configFile), "the fresh probe also detects changes not present in config.py bytes")
                positionPlan.outputFiles().forEach { assertFalse(Files.exists(it)) }
            } finally { holder.close() }
        }
    }

    @Test
    fun `source changes during overwrite confirmation cannot replace the first approved source set`() {
        for (format in PositionPublisherService.Format.entries) for (source in listOf("generated", "another-source")) {
            val root = TestTmp.create("combined-confirm-config").toPath()
            Files.createDirectories(root.resolve("generated"))
            val positionPlan = PositionPublishPlan(format,
                if (format == PositionPublisherService.Format.JSON) "generated/positions.json" else "generated", root)
            positionPlan.outputFiles().forEach { Files.writeString(it, "manual position content") }
            val selected = approve(template(root), positionPlan.outputFiles())
            var config = WindowConfig()
            var validation: TemplatePublishPolicy.Validation = TemplatePublishPolicy.Validation.Ready
            var collections = 0
            var probes = 0
            var confirmations = 0
            val result = publishPositionsWithConfirmation({
                validation = selected.validateBeforeWrite({ root }, { probes++; config }, positionPlan.outputFiles())
                validation == TemplatePublishPolicy.Validation.Ready
            }, { overwrite ->
                ConfigurablePositionPublisher.publish(format, positionPlan.target, overwrite,
                    { collections++; positions() }, { root }) { error("the source change must stop preparation before this write") }
            }, { it.conflicts.isNotEmpty() }, {
                confirmations++
                config = WindowConfig(templateFolder = source, templateFolderDeclared = true)
                true
            })
            assertNull(result)
            assertEquals(TemplatePublishPolicy.Validation.PositionOutputsChanged, validation)
            assertEquals(1, collections)
            assertEquals(2, probes)
            assertEquals(1, confirmations)
            positionPlan.outputFiles().forEach { assertEquals("manual position content", Files.readString(it)) }
        }
    }

    @Test
    fun `Packed source warnings are rechecked after collect and probe before either position format writes`() {
        for (format in PositionPublisherService.Format.entries) for (targetName in listOf("assets", "ok_tasks/assets"))
            for (duringProbe in listOf(false, true)) for (state in listOf("new", "invalid", "confirmed")) {
                val root = TestTmp.create("combined-packed-final-warning").toPath()
                val folder = root.resolve(targetName).resolve("templates")
                fun addCrop(name: String) {
                    Files.createDirectories(folder)
                    assertTrue(ImageIO.write(BufferedImage(4, 2, BufferedImage.TYPE_INT_RGB), "png",
                        folder.resolve("${name}_20x12_2_3.png").toFile()))
                }
                var selected = template(root).copy(targetName = targetName)
                if (state == "confirmed") {
                    addCrop("approved")
                    selected = selected.copy(confirmedPackedWarnings = setOf(TemplatePublishPolicy.PackedWarning.ActiveSplit(folder)))
                }
                val positionPlan = PositionPublishPlan(format,
                    if (format == PositionPublisherService.Format.JSON) "generated/positions.json" else "generated", root)
                selected = approve(selected, positionPlan.outputFiles())
                fun changeSource() {
                    if (state == "invalid") {
                        Files.createDirectories(folder)
                        Files.writeString(folder.resolve("unexpected.json"), "{}")
                    } else addCrop("new_crop")
                }
                val holder = TemplatePublishReservationHolder()
                var collections = 0
                var probes = 0
                var validation: TemplatePublishPolicy.Validation? = null
                try {
                    holder.reserve(selected)
                    fun publish() = ConfigurablePositionPublisher.publish(format, positionPlan.target, false, {
                        collections++
                        if (!duringProbe) changeSource()
                        positions()
                    }, { root }) { actual ->
                        validation = selected.validatePositionWrite({ root }, {
                            probes++
                            if (duringProbe) changeSource()
                            WindowConfig()
                        }, actual) { holder.covers(selected) }
                        requireReady(checkNotNull(validation))
                    }
                    if (state == "confirmed") {
                        assertEquals(positionPlan.outputFiles(), publish().written,
                            "the same already-approved physical Split source must not ask again")
                        assertEquals(TemplatePublishPolicy.Validation.Ready, validation)
                    } else {
                        assertFailsWith<TemplatePublishValidationException> { publish() }
                        if (state == "new") assertIs<TemplatePublishPolicy.Validation.ConfirmPacked>(validation)
                        else assertIs<TemplatePublishPolicy.Validation.InvalidPackedSource>(validation)
                        positionPlan.outputFiles().forEach { assertFalse(Files.exists(it)) }
                    }
                    assertEquals(1, collections)
                    assertEquals(1, probes)
                } finally { holder.close() }
            }
    }

    @Test
    fun `handwritten position files created by the final probe require confirmation before any output is replaced`() {
        for (format in PositionPublisherService.Format.entries) {
            val createdNames = if (format == PositionPublisherService.Format.JSON) listOf("positions.json")
                else listOf("ScreenRatio.py", "PositionMap.py")
            for (createdName in createdNames) for (accept in listOf(false, true)) {
                val root = TestTmp.create("combined-probe-manual-file").toPath()
                val positionPlan = PositionPublishPlan(format,
                    if (format == PositionPublisherService.Format.JSON) "generated/positions.json" else "generated", root)
                val selected = approve(template(root), positionPlan.outputFiles())
                val created = root.resolve("generated").resolve(createdName)
                val holder = TemplatePublishReservationHolder()
                var probes = 0
                var collections = 0
                var confirmations = 0
                try {
                    holder.reserve(selected)
                    val result = publishPositionsWithConfirmation({ true }, { overwrite ->
                        ConfigurablePositionPublisher.publish(format, positionPlan.target, overwrite,
                            { collections++; positions() }, { root }) { actual ->
                            requireReady(selected.validatePositionWrite({ root }, {
                                probes++
                                if (probes == 1) {
                                    Files.createDirectories(created.parent)
                                    Files.writeString(created, "manual content created during probe")
                                }
                                WindowConfig()
                            }, actual) { holder.covers(selected) })
                        }
                    }, { it.conflicts.isNotEmpty() }, { conflict ->
                        confirmations++
                        assertEquals(listOf(created), conflict.conflicts)
                        assertTrue(conflict.written.isEmpty())
                        assertEquals("manual content created during probe", Files.readString(created))
                        positionPlan.outputFiles().filter { it != created }.forEach { assertFalse(Files.exists(it)) }
                        accept
                    })
                    assertEquals(1, confirmations)
                    assertEquals(if (accept) 2 else 1, probes)
                    assertEquals(probes, collections, "each attempt writes exactly the data it collected before its probe")
                    if (accept) {
                        assertEquals(positionPlan.outputFiles(), checkNotNull(result).written)
                        assertTrue(result.conflicts.isEmpty())
                        assertFalse(Files.readString(created).contains("manual content"))
                    } else {
                        assertNull(result)
                        assertEquals("manual content created during probe", Files.readString(created))
                        positionPlan.outputFiles().filter { it != created }.forEach { assertFalse(Files.exists(it)) }
                    }
                } finally { holder.close() }
            }
        }
    }
}
