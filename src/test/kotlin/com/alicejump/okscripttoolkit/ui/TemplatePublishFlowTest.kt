package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.CocoAnnotation
import com.alicejump.okscripttoolkit.core.CocoAnnotationData
import com.alicejump.okscripttoolkit.core.CocoCategory
import com.alicejump.okscripttoolkit.core.CocoData
import com.alicejump.okscripttoolkit.core.CocoImage
import com.alicejump.okscripttoolkit.core.RuntimeTemplateSources
import com.alicejump.okscripttoolkit.core.TemplateAssetDataService
import com.alicejump.okscripttoolkit.core.TemplateExportFormat
import com.alicejump.okscripttoolkit.core.TemplateEnumRevisionChangedException
import com.alicejump.okscripttoolkit.core.TemplatePublishPolicy
import com.alicejump.okscripttoolkit.core.TestTemplateRenderer
import com.alicejump.okscripttoolkit.core.WindowConfig
import com.alicejump.okscripttoolkit.core.readTemplateFileRevision
import com.alicejump.okscripttoolkit.core.readTemplateFileSnapshot
import com.intellij.openapi.project.Project
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TemplatePublishFlowTest {
    @Test fun `resuming after a project root change discards the old enum path and confirmations`() {
        val root = TestTmp.create("publish-original-root").toPath()
        val otherRoot = TestTmp.create("publish-changed-root").toPath()
        val plan = TemplatePublishPlan(root, "assets", root.resolve("labels.py").toString(), TemplateExportFormat.PACKED, "authoring",
            setOf(TemplatePublishPolicy.PackedWarning.ActiveSplit(root)))
        assertSame(plan, plan.reuseFor(root.resolve(".")))
        assertNull(plan.reuseFor(otherRoot), "cross-root paths must not reach relativize or reuse a prior warning acknowledgement")
    }

    @Test fun `final validation checks the project root both before and after probing configuration`() {
        val root = TestTmp.create("publish-root-probe").toPath()
        val otherRoot = TestTmp.create("publish-root-probe-changed").toPath()
        val plan = TemplatePublishPlan(root, "assets", null, TemplateExportFormat.SPLIT, "authoring")
        var reads = 0
        assertEquals(TemplatePublishPolicy.Validation.ProjectChanged,
            plan.validateBeforeWrite({ otherRoot }, { reads++; WindowConfig() }))
        assertEquals(0, reads, "an old root must not even be probed after the project changes")
        var currentRoot = root
        assertEquals(TemplatePublishPolicy.Validation.ProjectChanged,
            plan.validateBeforeWrite({ currentRoot }, { currentRoot = otherRoot; reads++; WindowConfig() }))
        assertEquals(1, reads)
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            plan.validateBeforeWrite({ root }, { WindowConfig() }))
    }

    @Test fun `enum review uses the snapshot bytes and revision together across an ABA edit`() {
        val root = TestTmp.create("publish-enum-review-version").toPath()
        val file = Files.writeString(root.resolve("Labels.py"), "class OldLabels:\n    pass\n")
        val original = readTemplateFileRevision(file)
        val modified = Files.getLastModifiedTime(file)
        var reads = 0
        val review = readTemplateEnumForReview(file, "ApprovedLabels") { current ->
            reads++
            Files.writeString(current, "class ExternalLabels:\n    pass\n")
            val snapshot = readTemplateFileSnapshot(current)
            Files.writeString(current, "class OldLabels:\n    pass\n")
            Files.setLastModifiedTime(current, modified)
            snapshot
        }
        assertEquals(1, reads, "displayed text and expected revision must come from one read")
        assertEquals(original, readTemplateFileRevision(file), "the external file returned to its original version")
        assertEquals("class ExternalLabels:\n    pass\n", review.text)
        assertTrue(review.revision != original, "the version must describe the displayed snapshot, not the later path contents")
        assertEquals("ApprovedLabels", review.className)
        val plan = TemplatePublishPlan(root, "assets", file.toString(), TemplateExportFormat.SPLIT, "authoring",
            expectedEnumRevision = review.revision, enumClassName = review.className, enumPhysicalPath = review.physicalPath)
        assertIs<TemplatePublishPolicy.Validation.EnumChanged>(plan.validateBeforeWrite({ root }, { WindowConfig() }))
    }

    @Test fun `retrying a stale plan shows both formats with the old format only as the default`() {
        for (previous in TemplateExportFormat.entries) {
            var shown = false
            val changed = chooseTemplateExportFormat(previous) { initial ->
                shown = true
                assertEquals(if (previous == TemplateExportFormat.PACKED) 1 else 0, initial)
                if (previous == TemplateExportFormat.PACKED) 0 else 1
            }
            assertTrue(shown)
            assertEquals(if (previous == TemplateExportFormat.PACKED) TemplateExportFormat.SPLIT else TemplateExportFormat.PACKED, changed)
            assertNull(chooseTemplateExportFormat(previous) { null }, "cancel must not silently reuse the invalid format")
        }
    }

    @Test fun `an initially unavailable Split target can return to format selection without losing enum options`() {
        val root = TestTmp.create("publish-initial-format-change").toPath()
        val choices = TemplatePublishChoices(TemplateExportFormat.SPLIT, "labels/ApprovedLabels.py", true)
        val config = WindowConfig(templateFolderDeclared = true)
        assertIs<TemplatePublishPolicy.Validation.SplitUnavailable>(TemplatePublishPolicy.validate(root, "assets", choices.format,
            config, enumFile = root.resolve(choices.enumPath)))
        choices.changeFormat { prior -> chooseTemplateExportFormat(prior) { initial -> assertEquals(0, initial); 1 } }
        assertEquals(TemplateExportFormat.PACKED, choices.format)
        assertEquals("labels/ApprovedLabels.py", choices.enumPath)
        assertTrue(choices.enumPathDecided)
        assertEquals(TemplatePublishPolicy.Validation.Ready, TemplatePublishPolicy.validate(root, "assets", choices.format,
            config, enumFile = root.resolve(choices.enumPath)))
        choices.changeFormat { null }
        assertEquals(TemplateExportFormat.PACKED, choices.format, "cancelling the format dialog returns to the same options")
        assertEquals("labels/ApprovedLabels.py", choices.enumPath)
        assertTrue(choices.enumPathDecided)
    }

    @Test fun `enum confirmation binds the physical target even when both versions compare equal`() {
        for (present in listOf(false, true)) {
            val root = TestTmp.create("publish-enum-physical-$present").toPath()
            val first = Files.createDirectories(root.resolve("first"))
            val second = Files.createDirectories(root.resolve("second"))
            val alias = runCatching { Files.createSymbolicLink(root.resolve("alias"), first) }.getOrNull() ?: return
            if (present) {
                Files.writeString(first.resolve("Labels.py"), "class ApprovedLabels:\n    pass\n")
                Files.createLink(second.resolve("Labels.py"), first.resolve("Labels.py"))
            }
            val file = alias.resolve("Labels.py")
            val review = readTemplateEnumForReview(file, "ApprovedLabels")
            val plan = TemplatePublishPlan(root, "assets", file.toString(), TemplateExportFormat.SPLIT, "authoring",
                expectedEnumRevision = review.revision, enumClassName = review.className, enumPhysicalPath = review.physicalPath)
            assertEquals(first.resolve("Labels.py"), review.physicalPath)
            assertTrue(templateEnumRevisionMatches(file, review.revision, review.physicalPath))
            assertEquals(TemplatePublishPolicy.Validation.Ready, plan.validateBeforeWrite({ root }, { WindowConfig() }))
            Files.delete(alias)
            Files.createSymbolicLink(alias, second)
            assertEquals(review.revision, readTemplateFileRevision(file), "Missing or hard-linked contents are the same reviewed version")
            assertFalse(templateEnumRevisionMatches(file, review.revision, review.physicalPath), "the reviewed destination itself changed")
            assertIs<TemplatePublishPolicy.Validation.EnumChanged>(plan.validateBeforeWrite({ root }, { WindowConfig() }))
            assertEquals(file.toString(), plan.enumFile, "keep the logical path so core can also check alias changes during rendering")
        }
    }

    @Test fun `retargeting the enum directory during its snapshot cannot approve a different missing destination`() {
        val root = TestTmp.create("publish-enum-read-retarget").toPath()
        val first = Files.createDirectories(root.resolve("first"))
        val second = Files.createDirectories(root.resolve("second"))
        val alias = runCatching { Files.createSymbolicLink(root.resolve("alias"), first) }.getOrNull() ?: return
        val file = alias.resolve("Labels.py")
        val error = assertFailsWith<TemplateEnumRevisionChangedException> {
            readTemplateEnumForReview(file, "ApprovedLabels") { pinned ->
                assertEquals(first.resolve("Labels.py"), pinned)
                val snapshot = readTemplateFileSnapshot(pinned)
                Files.delete(alias)
                Files.createSymbolicLink(alias, second)
                snapshot
            }
        }
        assertEquals(file, error.file)
        assertFalse(Files.exists(first.resolve("Labels.py")))
        assertFalse(Files.exists(second.resolve("Labels.py")))
    }

    @Test fun `final validation rejects enum creation deletion or editing after either format was reviewed`() {
        for (format in TemplateExportFormat.entries) for (change in listOf("create", "delete", "edit")) {
            val root = TestTmp.create("publish-enum-$format-$change").toPath()
            val file = root.resolve("Labels.py")
            if (change != "create") Files.writeString(file, "class ApprovedLabels:\n    pass\n")
            val review = readTemplateEnumForReview(file, "ApprovedLabels")
            val plan = TemplatePublishPlan(root, "assets", file.toString(), format, "authoring",
                expectedEnumRevision = review.revision, enumClassName = review.className, enumPhysicalPath = review.physicalPath)
            assertEquals(TemplatePublishPolicy.Validation.Ready, plan.validateBeforeWrite({ root }, { WindowConfig() }))
            val validation = plan.validateBeforeWrite({ root }, {
                if (change == "delete") Files.delete(file) else Files.writeString(file, "class ExternalLabels:\n    pass\n")
                WindowConfig()
            })
            assertIs<TemplatePublishPolicy.Validation.EnumChanged>(validation)
            assertEquals(change != "delete", Files.exists(file))
            if (change != "delete") assertEquals("class ExternalLabels:\n    pass\n", Files.readString(file))
        }
    }

    @Test fun `final validation catches configuration that activates the reviewed enum directory`() {
        val root = TestTmp.create("publish-enum-active-after-review").toPath()
        val file = Files.writeString(Files.createDirectories(root.resolve("labels")).resolve("Labels.py"), "class Labels:\n    pass\n")
        val review = readTemplateEnumForReview(file, "Labels")
        val plan = TemplatePublishPlan(root, "assets", file.toString(), TemplateExportFormat.PACKED, "authoring",
            expectedEnumRevision = review.revision, enumClassName = review.className, enumPhysicalPath = review.physicalPath)
        assertEquals(TemplatePublishPolicy.Validation.Ready,
            plan.validateBeforeWrite({ root }, { WindowConfig(templateFolderDeclared = true) }))
        assertIs<TemplatePublishPolicy.Validation.EnumSplitConflict>(
            plan.validateBeforeWrite({ root }, { WindowConfig(templateFolder = "labels", templateFolderDeclared = true) }))
    }

    @Test fun `publishing owns the configured source even when a late shared load switches projects`() {
        val root = TestTmp.create("publish-owned-source").toPath()
        val otherRoot = TestTmp.create("publish-other-source").toPath()
        val directory = "source-images"
        fun source(projectRoot: Path, label: String) {
            val folder = Files.createDirectories(projectRoot.resolve(directory))
            assertTrue(ImageIO.write(BufferedImage(20, 12, BufferedImage.TYPE_INT_RGB), "png", folder.resolve("original.png").toFile()))
            val coco = CocoData(mutableListOf(CocoImage(1, "original.png", 20, 12)),
                mutableListOf(CocoAnnotation(1, 1, 1, intArrayOf(2, 3, 4, 2), 8)), mutableListOf(CocoCategory(1, label)))
            Files.writeString(folder.resolve("coco_annotations.json"), CocoAnnotationData.serializeCoco(coco).toString())
        }
        source(root, "from_plan")
        source(otherRoot, "from_late_load")
        val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
        val shared = TemplateAssetDataService(project)
        shared.load(otherRoot.toString(), directory)
        for (format in TemplateExportFormat.entries) {
            val enumFile = root.resolve("${format.name}Labels.py")
            val review = readTemplateEnumForReview(enumFile, "ApprovedLabels")
            val plan = TemplatePublishPlan(root, "assets", enumFile.toString(), format, directory,
                expectedEnumRevision = review.revision, enumClassName = review.className, enumPhysicalPath = review.physicalPath)
            val owned = plan.loadData(project).also { it.templateRenderer = TestTemplateRenderer }
            assertEquals(root.resolve(directory).resolve("coco_annotations.json"), owned.annotationFile)
            var switched = false
            owned.saveToAssets(plan.target.toString(), true, plan.enumFile, format,
                expectedEnumRevision = plan.expectedEnumRevision, enumClassName = plan.enumClassName) { _, _ ->
                if (!switched) {
                    shared.load(otherRoot.toString(), directory)
                    switched = true
                }
            }
            assertTrue(switched)
            val published = if (format == TemplateExportFormat.SPLIT)
                RuntimeTemplateSources.loadSplit(plan.target.resolve("templates"), root)
            else RuntimeTemplateSources.loadCoco(plan.target.resolve("coco_annotations.json"), root)
            assertEquals(setOf("from_plan"), published.keys)
            assertTrue(Files.readString(enumFile).contains("class ApprovedLabels(str, Enum):"),
                "the writer uses the reviewed class name without consulting later project settings")
            assertEquals(otherRoot.resolve(directory).resolve("coco_annotations.json"), shared.annotationFile)
        }
    }

    @Test fun `commit probe rejects configuration root or enum changes after staging without replacing old outputs`() {
        for (scenario in listOf("split moved", "split disabled", "Packed destructive", "Packed new warning", "Packed unknown", "root", "enum")) {
            val root = TestTmp.create("publish-commit-probe").toPath()
            val folder = Files.createDirectories(root.resolve("authoring"))
            assertTrue(ImageIO.write(BufferedImage(20, 12, BufferedImage.TYPE_INT_RGB), "png", folder.resolve("original.png").toFile()))
            val coco = CocoData(mutableListOf(CocoImage(1, "original.png", 20, 12)),
                mutableListOf(CocoAnnotation(1, 1, 1, intArrayOf(2, 3, 4, 2), 8)), mutableListOf(CocoCategory(1, "new_button")))
            Files.writeString(folder.resolve("coco_annotations.json"), CocoAnnotationData.serializeCoco(coco).toString())
            val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
            val enumFile = Files.writeString(root.resolve("Labels.py"), "class ApprovedLabels:\n    pass\n")
            val review = readTemplateEnumForReview(enumFile, "ApprovedLabels")
            val format = if (scenario.startsWith("Packed")) TemplateExportFormat.PACKED else TemplateExportFormat.SPLIT
            val plan = TemplatePublishPlan(root, "assets", enumFile.toString(), format, "authoring",
                expectedEnumRevision = review.revision, enumClassName = review.className, enumPhysicalPath = review.physicalPath)
            val assets = Files.createDirectories(plan.target)
            val images = Files.createDirectories(assets.resolve("images"))
            val oldImage = Files.writeString(images.resolve("old.png"), "old packed image")
            val oldCoco = Files.writeString(assets.resolve("coco_annotations.json"), "old packed annotations")
            val runtime = when (scenario) {
                "Packed destructive" -> images.resolve("runtime")
                "Packed new warning", "Packed unknown" -> root.resolve("other-runtime")
                else -> assets.resolve("templates")
            }
            Files.createDirectories(runtime)
            val crop = runtime.resolve("old_20x12_0_0.png")
            assertTrue(ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "png", crop.toFile()))
            val cropBytes = Files.readAllBytes(crop)
            var currentRoot = root
            var config: WindowConfig? = WindowConfig()
            assertEquals(TemplatePublishPolicy.Validation.Ready, plan.validateBeforeWrite({ currentRoot }, { config }))
            fun stageDirectory(): Path? {
                val parent = if (format == TemplateExportFormat.SPLIT) assets.resolve("templates") else assets
                val prefix = if (format == TemplateExportFormat.SPLIT) ".ok-toolkit-split-" else ".ok-toolkit-export-"
                return if (!Files.isDirectory(parent)) null else Files.list(parent).use { entries ->
                    entries.filter { it.fileName.toString().startsWith(prefix) }.findFirst().orElse(null)
                }
            }
            var stagingStarted = false
            var checkedCommit = false
            val error = assertFailsWith<TemplatePublishValidationException> {
                plan.loadData(project).also { it.templateRenderer = TestTemplateRenderer }
                    .saveToAssets(assets.toString(), true, enumFile.toString(), format,
                    expectedEnumRevision = plan.expectedEnumRevision, enumClassName = plan.enumClassName,
                    beforeCommit = {
                        checkedCommit = true
                        assertTrue(stagingStarted)
                        assertTrue(Files.walk(checkNotNull(stageDirectory())).use { entries ->
                            entries.anyMatch { Files.isRegularFile(it) && it.fileName.toString().endsWith(".png") }
                        }, "the final configuration probe runs after rendering")
                        plan.requireBeforeCommit({ currentRoot }, {
                            if (scenario == "enum") Files.writeString(enumFile, "external enum")
                            config
                        })
                    }) { _, _ ->
                    if (!stagingStarted && stageDirectory() != null) {
                        stagingStarted = true
                        when (scenario) {
                            "split moved", "Packed new warning" -> config = WindowConfig(templateFolder = "other-runtime", templateFolderDeclared = true)
                            "split disabled" -> config = WindowConfig(templateFolderDeclared = true)
                            "Packed destructive" -> config = WindowConfig(templateFolder = "assets/images/runtime", templateFolderDeclared = true)
                            "Packed unknown" -> config = null
                            "root" -> currentRoot = root.resolve("other-project")
                            "enum" -> Unit // Exercise the UI revision check after the final configuration probe.
                        }
                    }
                }
            }
            assertTrue(checkedCommit)
            when (scenario) {
                "Packed destructive" -> assertIs<TemplatePublishPolicy.Validation.PackedSplitConflict>(error.validation)
                "Packed new warning" -> assertIs<TemplatePublishPolicy.Validation.ConfirmPacked>(error.validation)
                "Packed unknown" -> assertEquals(TemplatePublishPolicy.Validation.PackedConfigUnavailable, error.validation)
                "root" -> assertEquals(TemplatePublishPolicy.Validation.ProjectChanged, error.validation)
                "enum" -> assertIs<TemplatePublishPolicy.Validation.EnumChanged>(error.validation)
                else -> assertIs<TemplatePublishPolicy.Validation.SplitUnavailable>(error.validation)
            }
            assertEquals("old packed image", Files.readString(oldImage))
            assertEquals("old packed annotations", Files.readString(oldCoco))
            assertContentEquals(cropBytes, Files.readAllBytes(crop))
            assertEquals(if (scenario == "enum") "external enum" else review.text, Files.readString(enumFile))
            assertTrue(!Files.exists(assets.resolve("templates/new_button_20x12_2_3.png")))
            assertNull(stageDirectory(), "a rejected commit must release its rendered staging directory")
            assertTrue(Files.list(root).use { entries -> entries.noneMatch { it.fileName.toString().startsWith(".ok-toolkit-") } },
                "the separately staged enum must also be cleaned")
        }
    }

    @Test fun `rename checks scan project imports and exclude dependency copies`() {
        val root = TestTmp.create("ok-enum-refs").toPath()
        fun write(file: String, text: String) {
            val target = root.resolve(file)
            java.nio.file.Files.createDirectories(target.parent)
            java.nio.file.Files.writeString(target, text)
        }
        write("src/task.py", "from src.labels import OldLabels as fL")
        write("src/unrelated.py", "from src.labels import OtherLabels")
        write(".venv/lib/dependency.py", "from src.labels import OldLabels")
        write("node_modules/sample.py", "from src.labels import OldLabels")
        assertEquals(listOf("src/task.py"), scanEnumReferences(root, "OldLabels"))
        assertEquals(emptyList(), scanEnumReferences(root, ""))
    }
}
