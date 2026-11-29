package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.TestFileLinks
import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TemplatePublishPolicyTest {
    private fun png(file: Path, width: Int = 3, height: Int = 2) {
        Files.createDirectories(file.parent)
        assertTrue(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", file.toFile()))
    }

    @Test
    fun `Split target must match enabled runtime folder and custom remains available`() {
        val root = TestTmp.create("template-publish-target").toPath()
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "assets", WindowConfig()))
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "assets",
            WindowConfig(templateFolder = root.resolve("assets/../assets/templates").toString(), templateFolderDeclared = true)))
        for (folder in listOf(null, "", "features", root.resolve("outside").toString())) {
            val config = WindowConfig(templateFolder = folder, templateFolderDeclared = true)
            assertFalse(TemplatePublishPolicy.acceptsSplit(root, "assets", config), folder)
            assertTrue(TemplatePublishPolicy.acceptsSplit(root, "ok_tasks/assets", config), folder)
        }
    }

    @Test
    fun `failed probe blocks every Packed target while custom Split remains available`() {
        val root = TestTmp.create("template-publish-unknown").toPath()
        png(root.resolve("assets/templates/button_20x12_2_3.png"))
        assertFalse(TemplatePublishPolicy.acceptsSplit(root, "assets", null))
        assertNull(TemplatePublishPolicy.splitFolder(root, "assets", null))
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "ok_tasks/assets", null))
        for (target in listOf("assets", "ok_tasks/assets")) {
            assertEquals(TemplatePublishPolicy.Validation.PackedConfigUnavailable,
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED, null,
                    setOf(TemplatePublishPolicy.PackedWarning.ActiveSplit(root.resolve("assets/templates")))))
        }
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, null))
        assertNull(TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", WindowConfig()))
        png(root.resolve("ok_tasks/assets/templates/button_20x12_2_3.png"))
        assertIs<TemplatePublishPolicy.PackedWarning.ActiveSplit>(
            TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", WindowConfig()))
        assertEquals(TemplatePublishPolicy.Validation.PackedConfigUnavailable,
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.PACKED, null),
            "a fixed custom target cannot establish where the unknown main Split source lives")
    }

    @Test
    fun `unknown main configuration permits custom Split only without an enum`() {
        val root = TestTmp.create("template-custom-unknown-enum").toPath()
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, null))
        assertEquals(TemplatePublishPolicy.Validation.EnumConfigUnavailable,
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, null,
                enumFile = root.resolve("reviewed/Labels.py")))
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, WindowConfig(),
                enumFile = root.resolve("reviewed/Labels.py")))
    }

    @Test
    fun `unresolved template paths block dependent publications instead of assuming a default source`() {
        val root = TestTmp.create("template-unresolved-source").toPath()
        val unknown = WindowConfig(templateFolderDeclared = true, templateFolderResolved = false)
        assertNull(TemplatePublishPolicy.splitFolder(root, "assets", unknown))
        assertEquals(listOf(root.resolve("ok_tasks/assets/templates")), TemplatePublishPolicy.protectedSplitFolders(root, unknown))
        assertEquals(listOf(root.resolve("ok_tasks/assets/templates")), TemplatePublishPolicy.protectedSplitFolders(root, null))
        for (target in listOf("assets", "ok_tasks/assets")) {
            assertEquals(TemplatePublishPolicy.Validation.PackedConfigUnavailable,
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED, unknown))
            assertEquals(TemplatePublishPolicy.Validation.EnumConfigUnavailable,
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.SPLIT, unknown,
                    enumFile = root.resolve("reviewed/Labels.py")))
        }
        assertEquals(TemplatePublishPolicy.Validation.SplitUnavailable(null, unknownConfig = true),
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.SPLIT, unknown))
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, unknown))
        assertEquals(TemplatePublishPolicy.Validation.PositionConfigUnavailable,
            TemplatePublishPolicy.validatePositionOutputs(root, listOf(root.resolve("generated/positions.json")), unknown))
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validatePositionOutputs(root, emptyList(), unknown))

        assertEquals(root.resolve("assets/templates"), TemplatePublishPolicy.splitFolder(root, "assets", WindowConfig()),
            "an absent declaration is resolved and retains the framework default")
        val disabled = WindowConfig(templateFolderDeclared = true)
        assertNull(TemplatePublishPolicy.splitFolder(root, "assets", disabled))
        assertFalse(TemplatePublishPolicy.unknownConfig("assets", disabled), "explicit None is resolved, not unknown")
    }

    @Test
    fun `combined position files cannot overlap either active Split source and unknown config blocks the group`() {
        val root = TestTmp.create("template-position-source-conflict").toPath()
        for (source in listOf("assets/templates", "ok_tasks/assets/templates")) {
            val conflict = assertIs<TemplatePublishPolicy.Validation.PositionSplitConflict>(
                TemplatePublishPolicy.validatePositionOutputs(root, listOf(root.resolve(source).resolve("positions.json")), WindowConfig()))
            assertEquals(root.resolve(source), conflict.folder)
        }
        assertIs<TemplatePublishPolicy.Validation.PositionSplitConflict>(TemplatePublishPolicy.validatePositionOutputs(root,
            listOf(root.resolve("data/positions.json")), WindowConfig(templateFolder = "data/positions.json/templates", templateFolderDeclared = true)),
            "a position file cannot replace an ancestor of the active folder")
        assertEquals(TemplatePublishPolicy.Validation.PositionConfigUnavailable,
            TemplatePublishPolicy.validatePositionOutputs(root, listOf(root.resolve("positions.json")), null))
        assertEquals(TemplatePublishPolicy.Validation.Ready, TemplatePublishPolicy.validatePositionOutputs(root, emptyList(), null),
            "a standalone template without position outputs retains its existing configuration policy")
    }

    @Test
    fun `position protection resolves physical aliases`() {
        val root = TestTmp.create("template-position-source-alias").toPath()
        val runtime = Files.createDirectories(root.resolve("runtime"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("alias"), runtime)
        val config = WindowConfig(templateFolder = "runtime", templateFolderDeclared = true)
        assertIs<TemplatePublishPolicy.Validation.PositionSplitConflict>(TemplatePublishPolicy.validatePositionOutputs(root,
            listOf(alias.resolve("missing/positions.json")), config))
        assertIs<TemplatePublishPolicy.Validation.PositionSplitConflict>(TemplatePublishPolicy.validatePositionOutputs(root,
            listOf(runtime.resolve("ScreenRatio.py"), runtime.resolve("PositionMap.py")),
            WindowConfig(templateFolder = "alias", templateFolderDeclared = true)))
    }

    @Test
    fun `ordinary position siblings remain valid independently of symbolic link support`() {
        val root = TestTmp.create("template-position-source-siblings").toPath()
        val config = WindowConfig(templateFolder = "runtime", templateFolderDeclared = true)
        assertEquals(TemplatePublishPolicy.Validation.Ready, TemplatePublishPolicy.validatePositionOutputs(root,
            listOf(root.resolve("ScreenRatio.py"), root.resolve("PositionMap.py")), config),
            "sibling position files do not replace a nested active directory")
        assertEquals(TemplatePublishPolicy.Validation.Ready, TemplatePublishPolicy.validatePositionOutputs(root,
            listOf(root.resolve("runtime-other/positions.json")), config))
    }

    @Test
    fun `Packed warning uses actual enabled folder for the selected source without changing it`() {
        val root = TestTmp.create("template-publish-shadow").toPath()
        val main = root.resolve("features")
        val custom = root.resolve("ok_tasks/assets/templates")
        png(main.resolve("button_20x12_2_3.png"))
        val before = Files.readAllBytes(main.resolve("button_20x12_2_3.png"))
        val configured = WindowConfig(templateFolder = "features", templateFolderDeclared = true)
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(main), TemplatePublishPolicy.packedWarning(root, "assets", configured))
        assertNull(TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", configured))
        png(custom.resolve("button_20x12_2_3.png"))
        val disabled = WindowConfig(templateFolderDeclared = true)
        assertNull(TemplatePublishPolicy.packedWarning(root, "assets", disabled))
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(custom), TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", disabled))
        assertTrue(before.contentEquals(Files.readAllBytes(main.resolve("button_20x12_2_3.png"))))
    }

    @Test
    fun `Packed is blocked by an invalid Split source until every ordinary file is repaired`() {
        val root = TestTmp.create("template-publish-invalid").toPath()
        val folder = Files.createDirectories(root.resolve("assets/templates"))
        val config = WindowConfig()
        assertNull(TemplatePublishPolicy.packedWarning(root, "assets", config))
        Files.createDirectories(folder.resolve("directory_20x12_2_3.png"))
        Files.writeString(folder.resolve("broken_20x12_2_3.png"), "broken")
        Files.writeString(folder.resolve(".DS_Store"), "unknown")
        png(folder.resolve("outside_20x12_19_3.png"))
        png(folder.resolve("valid_20x12_2_3.png"))
        val warning = assertIs<TemplatePublishPolicy.PackedWarning.InvalidSplit>(TemplatePublishPolicy.packedWarning(root, "assets", config))
        assertEquals(folder, warning.folder)
        assertTrue(warning.reason.isNotBlank())
        for (name in listOf("broken_20x12_2_3.png", ".DS_Store", "outside_20x12_19_3.png")) Files.delete(folder.resolve(name))
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(folder), TemplatePublishPolicy.packedWarning(root, "assets", config))
    }

    @Test
    fun `Packed priority uses the same readable crop formats as the runtime`() {
        val root = TestTmp.create("template-publish-readable").toPath()
        val folder = Files.createDirectories(root.resolve("assets/templates"))
        assertTrue(ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "jpeg", folder.resolve("image_20x12_2_3.png").toFile()))
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(folder), TemplatePublishPolicy.packedWarning(root, "assets", WindowConfig()))
    }

    @Test
    fun `fresh validation rejects a previously accepted main Split target after configuration changes`() {
        val root = TestTmp.create("template-publish-recheck-split").toPath()
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.SPLIT, WindowConfig()))
        for (config in listOf(null, WindowConfig(templateFolderDeclared = true),
            WindowConfig(templateFolder = "elsewhere", templateFolderDeclared = true))) {
            val rejected = assertIs<TemplatePublishPolicy.Validation.SplitUnavailable>(
                TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.SPLIT, config))
            assertEquals(config == null, rejected.unknownConfig)
            assertEquals(TemplatePublishPolicy.Validation.Ready,
                TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, config),
                "reselecting the fixed custom target does not depend on stale main configuration")
        }
    }

    @Test
    fun `fresh Packed validation confirms a changed source but does not repeat the same warning`() {
        val root = TestTmp.create("template-publish-recheck-packed").toPath()
        val main = root.resolve("assets/templates")
        val other = root.resolve("other-templates")
        val mainConfig = WindowConfig()
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, mainConfig))
        png(main.resolve("button_20x12_2_3.png"))
        val first = assertIs<TemplatePublishPolicy.Validation.ConfirmPacked>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, mainConfig))
        val confirmed = setOf(first.warning)
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, mainConfig, confirmed))
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED,
                WindowConfig(templateFolder = "assets/../assets/templates", templateFolderDeclared = true), confirmed),
            "an equivalent path does not repeat the accepted warning")

        png(other.resolve("button_20x12_2_3.png"))
        val changedConfig = WindowConfig(templateFolder = "other-templates", templateFolderDeclared = true)
        val changed = assertIs<TemplatePublishPolicy.Validation.ConfirmPacked>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, changedConfig, confirmed))
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(other), changed.warning)
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, changedConfig, confirmed + changed.warning))
        assertEquals(TemplatePublishPolicy.Validation.PackedConfigUnavailable,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, null, confirmed),
            "past source confirmations cannot authorize a failed configuration probe")

        Files.writeString(main.resolve(".DS_Store"), "added while another dialog was open")
        assertIs<TemplatePublishPolicy.Validation.InvalidPackedSource>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, mainConfig, confirmed),
            "an accepted warning cannot bypass a newly invalid source")
    }

    @Test
    fun `Packed confirmations retain physical source identity when a symlink is retargeted`() {
        val root = TestTmp.create("template-publish-source-retarget").toPath()
        val first = root.resolve("first")
        val second = root.resolve("second")
        png(first.resolve("button_20x12_2_3.png"))
        png(second.resolve("button_20x12_2_3.png"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("active"), first)
        val config = WindowConfig(templateFolder = "active", templateFolderDeclared = true)
        val initial = assertIs<TemplatePublishPolicy.Validation.ConfirmPacked>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, config))
        val confirmed = setOf(initial.warning)
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, config, confirmed))
        Files.delete(alias)
        Files.createSymbolicLink(alias, second)
        val changed = assertIs<TemplatePublishPolicy.Validation.ConfirmPacked>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, config, confirmed))
        assertEquals(first.toRealPath(), assertIs<TemplatePublishPolicy.PackedWarning.ActiveSplit>(initial.warning).identity)
        assertEquals(second.toRealPath(), assertIs<TemplatePublishPolicy.PackedWarning.ActiveSplit>(changed.warning).identity)
    }

    @Test
    fun `enum outputs cannot overlap either active Split source in either export format`() {
        val root = TestTmp.create("template-publish-enum-source-conflict").toPath()
        for (format in TemplateExportFormat.entries) for (target in listOf("assets", "ok_tasks/assets")) {
            for (source in listOf("assets/templates", "ok_tasks/assets/templates")) {
                val rejected = assertIs<TemplatePublishPolicy.Validation.EnumSplitConflict>(
                    TemplatePublishPolicy.validate(root, target, format, WindowConfig(),
                        enumFile = root.resolve(source).resolve("Labels.py")))
                assertEquals(root.resolve(source), rejected.folder)
            }
        }
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, WindowConfig(templateFolderDeclared = true),
                enumFile = root.resolve("assets/templates/Labels.py")), "an explicitly disabled main directory is not active")
        assertIs<TemplatePublishPolicy.Validation.EnumConfigUnavailable>(
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, null,
                enumFile = root.resolve("ok_tasks/assets/templates/Labels.py")), "an unknown main source may overlap this otherwise fixed custom target")
        assertIs<TemplatePublishPolicy.Validation.EnumConfigUnavailable>(
            TemplatePublishPolicy.validate(root, "ok_tasks/assets", TemplateExportFormat.SPLIT, null,
                enumFile = root.resolve("assets/templates/Labels.py")), "unknown configuration cannot approve any enum output")
        assertIs<TemplatePublishPolicy.Validation.EnumSplitConflict>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED,
                WindowConfig(templateFolder = "Labels.py/templates", templateFolderDeclared = true), enumFile = root.resolve("Labels.py")),
            "an enum file must not become an ancestor of the active folder")
    }

    @Test
    fun `enum conflict checks resolve aliases of both the enum and configured source`() {
        val root = TestTmp.create("template-publish-enum-alias").toPath()
        val actual = Files.createDirectories(root.resolve("runtime"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("alias"), actual)
        val config = WindowConfig(templateFolder = "runtime", templateFolderDeclared = true)
        assertIs<TemplatePublishPolicy.Validation.EnumSplitConflict>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, config,
                enumFile = alias.resolve("missing/Labels.py")), "missing descendants must still resolve the existing alias")
        assertIs<TemplatePublishPolicy.Validation.EnumSplitConflict>(
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED,
                WindowConfig(templateFolder = "alias", templateFolderDeclared = true), enumFile = actual.resolve("Labels.py")))
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.PACKED, config,
                enumFile = root.resolve("runtime-other/Labels.py")), "similar text prefixes are separate paths")
    }

    @Test
    fun `Packed cannot replace any enabled Split directory even after a priority warning was accepted`() {
        val root = TestTmp.create("template-packed-destructive-source").toPath()
        for (target in listOf("assets", "ok_tasks/assets")) {
            for (folder in listOf("$target/images/runtime", "$target/images", "$target/coco_annotations.json/runtime",
                "$target/coco_annotations.json", target)) {
                val config = WindowConfig(templateFolder = folder, templateFolderDeclared = true)
                val rejected = assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(
                    TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED, config,
                        confirmed = setOf(TemplatePublishPolicy.PackedWarning.ActiveSplit(root))))
                assertEquals(root.resolve(folder), rejected.folder)
            }
            assertEquals(TemplatePublishPolicy.Validation.Ready,
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED, WindowConfig()),
                "the default templates sibling is not inside the replaced images directory")
        }
    }

    @Test
    fun `Packed source protection resolves aliases of the output and sources`() {
        val root = TestTmp.create("template-packed-source-alias").toPath()
        val runtime = Files.createDirectories(root.resolve("runtime"))
        Files.createDirectories(root.resolve("assets"))
        val images = TestFileLinks.createSymbolicLink(root.resolve("assets/images"), runtime)
        assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(TemplatePublishPolicy.validate(root, "assets",
            TemplateExportFormat.PACKED, WindowConfig(templateFolder = "runtime", templateFolderDeclared = true)))
        assertEquals(TemplatePublishPolicy.Validation.Ready, TemplatePublishPolicy.validate(root, "assets",
            TemplateExportFormat.PACKED, WindowConfig(templateFolder = "runtime-other", templateFolderDeclared = true)))
        Files.delete(images)
        Files.createDirectories(images)
        val custom = root.resolve("ok_tasks/assets/templates")
        Files.createDirectories(custom.parent)
        Files.createSymbolicLink(custom, images.resolve("runtime").also { Files.createDirectories(it) })
        assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(TemplatePublishPolicy.validate(root, "assets",
            TemplateExportFormat.PACKED, WindowConfig(templateFolderDeclared = true)),
            "a main Packed export must protect the custom source too")
    }

    @Test
    fun `Packed COCO output aliases cannot replace main or custom Split source content`() {
        val root = TestTmp.create("template-packed-coco-alias").toPath()
        val runtime = Files.createDirectories(root.resolve("runtime"))
        val referenced = Files.writeString(runtime.resolve("existing.json"), "existing source content")
        Files.createDirectories(root.resolve("assets"))
        val coco = TestFileLinks.createSymbolicLink(root.resolve("assets/coco_annotations.json"), referenced)
        assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(TemplatePublishPolicy.validate(root, "assets",
            TemplateExportFormat.PACKED, WindowConfig(templateFolder = "runtime", templateFolderDeclared = true)),
            "COCO output inside an active folder must be checked even when images is elsewhere")
        Files.delete(coco)
        Files.createDirectories(coco)
        val custom = root.resolve("ok_tasks/assets/templates")
        Files.createDirectories(custom.parent)
        Files.createSymbolicLink(custom, coco)
        assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(TemplatePublishPolicy.validate(root, "assets",
            TemplateExportFormat.PACKED, WindowConfig(templateFolderDeclared = true)),
            "the fixed custom source may also alias the Packed COCO output directory")
        assertEquals("existing source content", Files.readString(referenced))
    }

    @Test
    fun `Packed protects configured source links inside replaced outputs even when their data is elsewhere`() {
        for (target in listOf("assets", "ok_tasks/assets")) for (entry in listOf("images", "coco_annotations.json")) {
            val root = TestTmp.create("template-packed-lexical-source").toPath()
            val safe = Files.createDirectories(root.resolve("shared-templates"))
            png(safe.resolve("button_20x12_2_3.png"))
            val replaced = Files.createDirectories(root.resolve(target).resolve(entry))
            val source = TestFileLinks.createSymbolicLink(replaced.resolve("runtime"), safe)
            val outsideAlias = TestFileLinks.createSymbolicLink(root.resolve("outside-alias"), source)
            for (configured in listOf(source, outsideAlias)) {
                val validation = assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(
                    TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED,
                        WindowConfig(templateFolder = configured.toString(), templateFolderDeclared = true),
                        setOf(TemplatePublishPolicy.PackedWarning.ActiveSplit(safe))))
                assertEquals(configured, validation.folder)
            }
            assertTrue(Files.isSymbolicLink(source))
            assertTrue(Files.isRegularFile(safe.resolve("button_20x12_2_3.png")))
        }
    }

    @Test
    fun `Packed protects the replaced link entry in a multi hop source path with parent traversal`() {
        for (target in listOf("assets", "ok_tasks/assets")) for (name in listOf("images", "coco_annotations.json")) {
            val root = TestTmp.create("template-packed-replaced-link-entry").toPath()
            val pages = Files.createDirectories(root.resolve("store/pages"))
            val source = Files.createDirectories(root.resolve("store/templates"))
            val crop = source.resolve("button_20x12_2_3.png")
            png(crop)
            val original = Files.readAllBytes(crop)
            val destination = Files.createDirectories(root.resolve(target))
            val replaced = TestFileLinks.createSymbolicLink(destination.resolve(name), pages)
            val hop = TestFileLinks.createSymbolicLink(root.resolve("source-hop"), replaced.resolve("../templates"))
            val runtime = TestFileLinks.createSymbolicLink(root.resolve("runtime"), hop)
            assertEquals(source.toRealPath(), runtime.toRealPath(), "the source depends on the linked leaf before resolving ..")
            val accepted = setOf(TemplatePublishPolicy.PackedWarning.ActiveSplit(source))
            val rejected = assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED,
                    WindowConfig(templateFolder = "runtime", templateFolderDeclared = true), accepted))
            assertEquals(runtime, rejected.folder)
            assertEquals(TemplatePublishPolicy.Validation.Ready,
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED,
                    WindowConfig(templateFolder = source.toString(), templateFolderDeclared = true), accepted),
                "a direct source does not depend on the entry Packed replaces")
            assertTrue(Files.isSymbolicLink(replaced))
            assertEquals(pages.toRealPath(), replaced.toRealPath())
            assertTrue(original.contentEquals(Files.readAllBytes(crop)))
        }
    }

    @Test
    fun `Packed rejects opaque source chains even when their final real path is outside replaced outputs`() {
        for (target in listOf("assets", "ok_tasks/assets")) for (entry in listOf("images", "coco_annotations.json")) {
            val root = TestTmp.create("template-packed-opaque-source").toPath()
            val safe = Files.createDirectories(root.resolve("shared-templates"))
            val crop = safe.resolve("button_20x12_2_3.png")
            png(crop)
            val original = Files.readAllBytes(crop)
            val replaced = Files.createDirectories(root.resolve(target).resolve(entry))
            val internal = TestFileLinks.createSymbolicLink(replaced.resolve("runtime"), safe)
            val opaque = TestFileLinks.createSymbolicLink(root.resolve("opaque-source"), internal)
            val config = WindowConfig(templateFolder = opaque.toString(), templateFolderDeclared = true)
            val accepted = setOf(TemplatePublishPolicy.PackedWarning.ActiveSplit(safe))
            assertEquals(safe.toRealPath(), opaque.toRealPath(), "the final target hides the entry that Packed would remove")

            // Only model NIO's opaque-entry classification. The chain and physical paths are real.
            val rejected = assertIs<TemplatePublishPolicy.Validation.InvalidPackedSource>(
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED, config, accepted,
                    inspectLink = { file, directory -> templatePathLinkInside(file, directory, isOpaqueDirectoryLink = { it.isSymbolicLink }) }))
            assertEquals(opaque, rejected.warning.folder)
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportUnverifiableSourceLink",
                opaque.parent.toRealPath().resolve(opaque.fileName)), rejected.warning.reason)

            assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED, config, accepted),
                "an inspectable chain identifies the actual intermediate conflict")
            assertEquals(TemplatePublishPolicy.Validation.Ready,
                TemplatePublishPolicy.validate(root, target, TemplateExportFormat.PACKED,
                    WindowConfig(templateFolder = safe.toString(), templateFolderDeclared = true), accepted),
                "selecting the actual source directory makes the layout verifiable")
            assertTrue(Files.isSymbolicLink(internal))
            assertTrue(Files.isSymbolicLink(opaque))
            assertTrue(original.contentEquals(Files.readAllBytes(crop)))
        }
    }

    @Test
    fun `opaque project roots require an actual path for Packed and combined position checks`() {
        val root = TestTmp.create("template-publish-opaque-root").toPath()
        val actual = Files.createDirectories(root.resolve("actual-project"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("project"), actual)
        val inspect: (Path, Path) -> Path? = { file, directory ->
            templatePathLinkInside(file, directory, isOpaqueDirectoryLink = { it.isSymbolicLink })
        }
        val reason = OkScriptToolkitBundle.message("templateAsset.exportUnverifiableSourceLink",
            alias.parent.toRealPath().resolve(alias.fileName))
        val packed = assertIs<TemplatePublishPolicy.Validation.InvalidPackedSource>(TemplatePublishPolicy.validate(alias,
            "assets", TemplateExportFormat.PACKED, WindowConfig(), inspectLink = inspect))
        assertEquals(reason, packed.warning.reason)
        val positions = alias.resolve("positions.json")
        val combined = assertIs<TemplatePublishPolicy.Validation.InvalidPositionPath>(TemplatePublishPolicy.validatePositionPaths(
            listOf(TemplatePublishPolicy.outputPath(positions)), listOf(alias.resolve("assets/templates")),
            listOf(alias.resolve("assets/images")), inspectLink = inspect))
        assertEquals(positions, combined.file)
        assertEquals(reason, combined.reason)
        assertFalse(Files.exists(actual.resolve("positions.json")))
        assertEquals(TemplatePublishPolicy.Validation.Ready, TemplatePublishPolicy.validate(actual,
            "assets", TemplateExportFormat.PACKED, WindowConfig(), inspectLink = inspect))
    }

    @Test
    fun `standalone Split keeps directory aliases without declaring opaque chains safe for Packed`() {
        val root = TestTmp.create("template-split-output-link").toPath()
        val actual = Files.createDirectories(root.resolve("actual-templates"))
        Files.createDirectories(root.resolve("assets"))
        val output = TestFileLinks.createSymbolicLink(root.resolve("assets/templates"), actual)
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validate(root, "assets", TemplateExportFormat.SPLIT, WindowConfig(),
                inspectLink = { _, _ -> error("standalone Split does not replace a parent of its output directory") }))
        assertEquals(actual.toRealPath(), output.toRealPath())
    }

    @Test
    fun `combined output checks include enum and both Packed outputs but allow distinct sibling files`() {
        val root = TestTmp.create("template-position-output-set").toPath()
        val images = root.resolve("assets/images")
        val coco = root.resolve("assets/coco_annotations.json")
        val packedOutputs = listOf(images, coco)
        for (file in listOf(coco, images.resolve("positions.json"), images.resolve("ScreenRatio.py"), images.resolve("PositionMap.py"))) {
            val rejected = assertIs<TemplatePublishPolicy.Validation.PositionOutputConflict>(
                TemplatePublishPolicy.validatePositionOutputs(root, listOf(file), WindowConfig(), packedOutputs))
            assertEquals(file, rejected.file)
            assertEquals(if (file == coco) coco else images, rejected.templateOutput)
        }
        for (name in listOf("positions.json", "ScreenRatio.py", "PositionMap.py")) {
            val file = root.resolve("output").resolve(name)
            assertIs<TemplatePublishPolicy.Validation.PositionOutputConflict>(
                TemplatePublishPolicy.validatePositionOutputs(root, listOf(file), WindowConfig(), listOf(file)))
        }
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validatePositionOutputs(root,
                listOf(root.resolve("output/ScreenRatio.py"), root.resolve("output/PositionMap.py")), WindowConfig(),
                packedOutputs + listOf(root.resolve("output/Labels.py"))))
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            TemplatePublishPolicy.validatePositionOutputs(root, listOf(root.resolve("assets/positions.json")), WindowConfig(), packedOutputs))
    }

    @Test
    fun `combined output conflicts resolve aliases of JSON and both Python destinations and intermediate links`() {
        val root = TestTmp.create("template-position-output-alias").toPath()
        val shared = Files.createDirectories(root.resolve("shared"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("output"), shared)
        for (name in listOf("positions.json", "ScreenRatio.py", "PositionMap.py")) {
            assertIs<TemplatePublishPolicy.Validation.PositionOutputConflict>(
                TemplatePublishPolicy.validatePositionOutputs(root, listOf(alias.resolve(name)), WindowConfig(), listOf(shared.resolve(name))))
        }
        val images = Files.createDirectories(root.resolve("assets/images"))
        val internal = TestFileLinks.createSymbolicLink(images.resolve("runtime"), shared)
        val outside = TestFileLinks.createSymbolicLink(root.resolve("outside"), internal)
        assertIs<TemplatePublishPolicy.Validation.PositionOutputConflict>(
            TemplatePublishPolicy.validatePositionOutputs(root, listOf(outside.resolve("positions.json")), WindowConfig(), listOf(images)),
            "a safe final destination is still lost to the user when Packed removes a visible intermediate output link")
    }
}
