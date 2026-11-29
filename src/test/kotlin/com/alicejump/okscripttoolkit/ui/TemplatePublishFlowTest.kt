package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.CocoAnnotation
import com.alicejump.okscripttoolkit.core.CocoAnnotationData
import com.alicejump.okscripttoolkit.core.CocoCategory
import com.alicejump.okscripttoolkit.core.CocoData
import com.alicejump.okscripttoolkit.core.CocoImage
import com.alicejump.okscripttoolkit.core.RuntimeTemplateSources
import com.alicejump.okscripttoolkit.core.TemplateAssetDataService
import com.alicejump.okscripttoolkit.core.TemplateEnumRevisionChangedException
import com.alicejump.okscripttoolkit.core.TemplateExportFormat
import com.alicejump.okscripttoolkit.core.TemplatePublishPolicy
import com.alicejump.okscripttoolkit.core.WindowConfig
import com.alicejump.okscripttoolkit.core.readTemplateFileRevision
import com.intellij.openapi.project.Project
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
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
            setOf(TemplatePublishPolicy.PackedWarning.UnknownConfig))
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

    @Test fun `enum review never pairs displayed content with a different file version`() {
        val root = TestTmp.create("publish-enum-review-version").toPath()
        val file = Files.writeString(root.resolve("Labels.py"), "class OldLabels:\n    pass\n")
        assertFailsWith<TemplateEnumRevisionChangedException> {
            readTemplateEnumForReview(file, "ApprovedLabels") { current ->
                val shown = Files.readString(current)
                Files.writeString(current, "class ExternalLabels:\n    pass\n")
                shown
            }
        }
        val review = readTemplateEnumForReview(file, "ApprovedLabels")
        assertEquals("class ExternalLabels:\n    pass\n", review.text)
        assertEquals(readTemplateFileRevision(file), review.revision)
        assertEquals("ApprovedLabels", review.className)
    }

    @Test fun `final validation rejects enum creation deletion or editing after either format was reviewed`() {
        for (format in TemplateExportFormat.entries) for (change in listOf("create", "delete", "edit")) {
            val root = TestTmp.create("publish-enum-$format-$change").toPath()
            val file = root.resolve("Labels.py")
            if (change != "create") Files.writeString(file, "class ApprovedLabels:\n    pass\n")
            val review = readTemplateEnumForReview(file, "ApprovedLabels")
            val plan = TemplatePublishPlan(root, "assets", file.toString(), format, "authoring",
                expectedEnumRevision = review.revision, enumClassName = review.className)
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
            expectedEnumRevision = review.revision, enumClassName = review.className)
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
                expectedEnumRevision = review.revision, enumClassName = review.className)
            val owned = plan.loadData(project)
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
