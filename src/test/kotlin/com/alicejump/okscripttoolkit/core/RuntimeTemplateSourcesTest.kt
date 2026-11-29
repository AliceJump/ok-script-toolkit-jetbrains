package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RuntimeTemplateSourcesTest {
    private fun png(file: Path, width: Int, height: Int) {
        Files.createDirectories(file.parent)
        assertTrue(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", file.toFile()))
    }

    private fun source(root: Path, name: String = "button", x: Int = 2): Path {
        val folder = Files.createDirectories(root.resolve("ok_templates"))
        png(folder.resolve("original.png"), 20, 12)
        val data = CocoData(mutableListOf(CocoImage(1, "original.png", 20, 12)),
            mutableListOf(CocoAnnotation(1, 1, 1, intArrayOf(x, 3, 4, 2), 8)),
            mutableListOf(CocoCategory(1, name)))
        return Files.writeString(folder.resolve("coco_annotations.json"), CocoAnnotationData.serializeCoco(data).toPrettyString())
    }

    @Test
    fun `Split previews use crop-local coordinates and preserve original reference geometry`() {
        val root = TestTmp.create("runtime-split-preview").toPath()
        val folder = root.resolve("assets/templates")
        png(folder.resolve("保存_20x12_2_3.png"), 4, 2)
        val template = RuntimeTemplateSources.loadSplit(folder, root).getValue("保存")
        assertEquals(listOf(0, 0, 4, 2), template.bbox.toList())
        assertEquals(SplitTemplateFormat.Geometry("保存", 20, 12, 2, 3), template.referenceGeometry)
        assertEquals(4 to 2, template.width to template.height)
    }

    @Test
    fun `same-source Split overrides COCO and main project overrides custom scripts`() {
        val root = TestTmp.create("runtime-split-precedence").toPath()
        val mainCoco = source(root)
        val custom = root.resolve("ok_tasks")
        val customCoco = source(custom)
        png(root.resolve("assets/templates/button_20x12_2_3.png"), 4, 2)
        png(custom.resolve("assets/templates/button_20x12_5_3.png"), 3, 2)
        png(custom.resolve("assets/templates/custom_only_20x12_5_3.png"), 3, 2)
        val sources = listOf(RuntimeTemplateSources.Source(root, listOf(mainCoco), root.resolve("assets/templates")),
            RuntimeTemplateSources.Source(custom, listOf(customCoco), custom.resolve("assets/templates")))
        val features = RuntimeTemplateSources.load(sources)
        assertEquals(root.resolve("assets/templates/button_20x12_2_3.png"), features.getValue("button").imagePath)
        assertEquals(listOf(0, 0, 4, 2), features.getValue("button").bbox.toList())
        assertEquals(custom, features.getValue("custom_only").sourceRoot)
    }

    @Test
    fun `configured folder and explicit disable are respected while custom source remains available`() {
        val root = TestTmp.create("runtime-split-paths").toPath()
        assertEquals(root.resolve("assets/templates"), RuntimeTemplateSources.resolve(root, emptyList(), null, false)[0].splitFolder)
        assertEquals(root.resolve("features"), RuntimeTemplateSources.resolve(root, emptyList(), "features", true)[0].splitFolder)
        assertEquals(root.resolve(" "), RuntimeTemplateSources.resolve(root, emptyList(), " ", true)[0].splitFolder)
        val disabled = RuntimeTemplateSources.resolve(root, emptyList(), null, true)
        assertNull(disabled[0].splitFolder)
        assertNull(RuntimeTemplateSources.resolve(root, emptyList(), "", true)[0].splitFolder)
        assertEquals(root.resolve("ok_tasks/assets/templates"), disabled[1].splitFolder)
    }

    @Test
    fun `legacy original lookup retains the first matching annotation`() {
        val root = TestTmp.create("runtime-packed-origin").toPath()
        val authoring = source(root)
        val data = CocoData(mutableListOf(CocoImage(1, "original.png", 20, 12)),
            mutableListOf(CocoAnnotation(1, 1, 1, intArrayOf(2, 3, 4, 2), 8),
                CocoAnnotation(2, 1, 1, intArrayOf(7, 3, 4, 2), 8)),
            mutableListOf(CocoCategory(1, "button")))
        Files.writeString(authoring, CocoAnnotationData.serializeCoco(data).toPrettyString())
        val original = assertNotNull(RuntimeTemplateSources.original("button", root, "ok_templates"))
        assertEquals(root.resolve("ok_templates/original.png"), original.first)
        assertEquals(listOf(2, 3, 4, 2), original.second.toList())
    }

    @Test
    fun `packed fractional boxes retain truncation while Split originals use rounded endpoints`() {
        val root = TestTmp.create("runtime-fractional-origin").toPath()
        val authoring = source(root)
        Files.writeString(authoring, """{
            "images":[{"id":1,"file_name":"original.png","width":20,"height":12}],
            "categories":[{"id":1,"name":"button"}],
            "annotations":[{"id":1,"image_id":1,"category_id":1,"bbox":[2.5,3.5,3,5]}]
        }""")
        assertEquals(listOf(2, 3, 3, 5), RuntimeTemplateSources.loadCoco(authoring, root).getValue("button").bbox.toList())
        assertEquals(listOf(2, 3, 3, 5), assertNotNull(RuntimeTemplateSources.original("button", root, "ok_templates")).second.toList())
        val custom = source(root.resolve("ok_tasks"), x = 7)
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_20x12_2_4.png"), 4, 4)
        val split = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        val original = assertNotNull(RuntimeTemplateSources.originalForSplit(split, listOf(authoring, custom)))
        assertEquals(root.resolve("ok_templates/original.png"), original.imagePath)
        assertEquals(listOf(2, 4, 4, 4), original.bbox.toList())
    }

    @Test
    fun `changed authoring box requires re-export before Split original lookup matches again`() {
        val root = TestTmp.create("runtime-split-origin").toPath()
        val authoring = source(root)
        val folder = root.resolve("ok_tasks/assets/templates")
        png(folder.resolve("button_20x12_2_3.png"), 4, 2)
        val template = RuntimeTemplateSources.loadSplit(folder, root.resolve("ok_tasks")).getValue("button")
        val original = assertNotNull(RuntimeTemplateSources.originalForSplit(template, listOf(authoring)))
        assertEquals(root.resolve("ok_templates/original.png"), original.imagePath)
        assertEquals(listOf(2, 3, 4, 2), original.bbox.toList())
        source(root, x = 7) // The user moved the authoring box after publishing.
        assertNull(RuntimeTemplateSources.originalForSplit(template, listOf(authoring)))
        assertEquals(listOf(7, 3, 4, 2), assertNotNull(RuntimeTemplateSources.original("button", root, "ok_templates")).second.toList(),
            "direct authoring lookup remains available after editing")
        Files.delete(template.imagePath)
        png(folder.resolve("button_20x12_7_3.png"), 4, 2)
        val republished = RuntimeTemplateSources.loadSplit(folder, root.resolve("ok_tasks")).getValue("button")
        val edited = assertNotNull(RuntimeTemplateSources.originalForSplit(republished, listOf(authoring)))
        assertEquals(listOf(7, 3, 4, 2), edited.bbox.toList())
        png(root.resolve("ok_templates/original.png"), 24, 16)
        assertNull(RuntimeTemplateSources.originalForSplit(republished, listOf(authoring)),
            "even the only candidate must match the actual reference image dimensions")
        png(root.resolve("ok_templates/original.png"), 20, 12)
        png(republished.imagePath, 4, 3)
        val resized = RuntimeTemplateSources.loadSplit(folder, root.resolve("ok_tasks")).getValue("button")
        assertNull(RuntimeTemplateSources.originalForSplit(resized, listOf(authoring)),
            "even the only candidate must match the actual crop dimensions")
        Files.delete(root.resolve("ok_templates/original.png"))
        assertNull(RuntimeTemplateSources.originalForSplit(republished, listOf(authoring)))
    }

    @Test
    fun `deleting the matching original never redirects Split lookup to a different surviving name`() {
        val root = TestTmp.create("runtime-split-deleted-origin").toPath()
        val main = source(root, x = 2)
        val custom = source(root.resolve("ok_tasks"), x = 7)
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_20x12_2_3.png"), 4, 2)
        val feature = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        assertEquals(root.resolve("ok_templates/original.png"),
            assertNotNull(RuntimeTemplateSources.originalForSplit(feature, listOf(main, custom))).imagePath)
        Files.delete(root.resolve("ok_templates/original.png"))
        assertNull(RuntimeTemplateSources.originalForSplit(feature, listOf(main, custom)),
            "the only surviving image has a different box and must not be guessed")
        Files.delete(main)
        assertNull(RuntimeTemplateSources.originalForSplit(feature, listOf(main, custom)),
            "removing the original annotations cannot turn the other image into a match")
    }

    @Test
    fun `distinct authoring rows remain ambiguous even when their image raw box and id are equal`() {
        val root = TestTmp.create("runtime-split-duplicate-origin").toPath()
        val authoring = source(root)
        val data = CocoData(mutableListOf(CocoImage(1, "original.png", 20, 12)),
            mutableListOf(CocoAnnotation(1, 1, 1, intArrayOf(2, 3, 4, 2), 8),
                CocoAnnotation(2, 1, 1, intArrayOf(2, 3, 4, 2), 8)),
            mutableListOf(CocoCategory(1, "button")))
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_20x12_2_3.png"), 4, 2)
        val feature = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        for (id in listOf(2, 1)) {
            data.annotations[1] = CocoAnnotation(id, 1, 1, intArrayOf(2, 3, 4, 2), 8)
            Files.writeString(authoring, CocoAnnotationData.serializeCoco(data).toPrettyString())
            assertNull(RuntimeTemplateSources.originalForSplit(feature, listOf(authoring)),
                "a crop cannot distinguish separate source rows, including reused annotation IDs")
        }
    }

    @Test
    fun `different fractional boxes with the same rounded crop remain ambiguous in either order`() {
        val root = TestTmp.create("runtime-split-rounded-row-ambiguity").toPath()
        val authoring = source(root)
        png(root.resolve("ok_templates/original.png"), 100, 80)
        val originalRow = """{"id":73,"image_id":1,"category_id":1,"bbox":[10.2,20,4,5]}"""
        val insertedRow = """{"id":11,"image_id":1,"category_id":1,"bbox":[10.1,20,4,5]}"""
        fun writeRows(rows: String) {
            Files.writeString(authoring, """{
                "images":[{"id":1,"file_name":"original.png","width":100,"height":80}],
                "categories":[{"id":1,"name":"button"}],
                "annotations":[$rows]
            }""")
        }
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_100x80_10_20.png"), 4, 5)
        val feature = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        writeRows(originalRow)
        assertEquals(73, assertNotNull(RuntimeTemplateSources.originalForSplit(feature, listOf(authoring))).annotationId)
        for (rows in listOf("$insertedRow,$originalRow", "$originalRow,$insertedRow")) {
            writeRows(rows)
            assertNull(RuntimeTemplateSources.originalForSplit(feature, listOf(authoring)),
                "inserting another fractional box with the same crop must not select either annotation")
        }
    }

    @Test
    fun `duplicate names use reference geometry and ambiguous originals are never guessed`() {
        val root = TestTmp.create("runtime-split-origin-ambiguity").toPath()
        val main = source(root, x = 2)
        val custom = source(root.resolve("ok_tasks"), x = 7)
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_20x12_7_3.png"), 4, 2)
        val template = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        val selected = assertNotNull(RuntimeTemplateSources.originalForSplit(template, listOf(main, custom)))
        assertEquals(root.resolve("ok_tasks/ok_templates/original.png"), selected.imagePath)
        val viewOnly = assertNotNull(RuntimeTemplateSources.originalNavigation(selected.imagePath,
            listOf(root.resolve("ok_templates/original.png")), selected.annotationId, selected.sourceAnnotationFile, main))
        assertEquals(selected.imagePath.toAbsolutePath(), viewOnly.image)
        assertNull(viewOnly.annotationIndex, "a custom original must not enter the main project's annotation services")
        val editable = assertNotNull(RuntimeTemplateSources.originalNavigation(selected.imagePath, listOf(selected.imagePath),
            selected.annotationId, selected.sourceAnnotationFile, custom))
        assertEquals(0, editable.annotationIndex)
        source(root, x = 7)
        assertNull(RuntimeTemplateSources.originalForSplit(template, listOf(main, custom)))
    }

    @Test
    fun `a custom annotation sharing the main image and id remains view only`() {
        val root = TestTmp.create("runtime-split-shared-image").toPath()
        val main = source(root, x = 7)
        val image = root.resolve("ok_templates/original.png")
        val customFolder = Files.createDirectories(root.resolve("ok_tasks/ok_templates"))
        val custom = Files.writeString(customFolder.resolve("coco_annotations.json"), """{
            "images":[{"id":1,"file_name":"../../ok_templates/original.png","width":20,"height":12}],
            "categories":[{"id":1,"name":"button"}],
            "annotations":[{"id":1,"image_id":1,"category_id":1,"bbox":[2,3,4,2]}]
        }""")
        val folder = root.resolve("assets/templates")
        val crop = folder.resolve("button_20x12_2_3.png")
        png(crop, 4, 2)
        val runtime = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        val selected = assertNotNull(RuntimeTemplateSources.originalForSplit(runtime, listOf(main, custom)))
        assertEquals(image, selected.imagePath)
        assertEquals(1, selected.annotationId)
        assertEquals(custom.toRealPath(), selected.sourceAnnotationFile)
        val viewOnly = assertNotNull(RuntimeTemplateSources.originalNavigation(image, listOf(image),
            selected.annotationId, selected.sourceAnnotationFile, main))
        assertNull(viewOnly.annotationIndex, "sharing an image does not make another COCO's annotation editable")
        assertNull(viewOnly.focusAnnotationId)
        assertNull(assertNotNull(RuntimeTemplateSources.originalNavigation(image, listOf(image),
            selected.annotationId, editableAnnotationFile = main)).annotationIndex,
            "exact focus without source ownership must fail closed")

        Files.delete(crop)
        png(folder.resolve("button_20x12_7_3.png"), 4, 2)
        val mainRuntime = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        val mainOriginal = assertNotNull(RuntimeTemplateSources.originalForSplit(mainRuntime, listOf(main, custom)))
        val editable = assertNotNull(RuntimeTemplateSources.originalNavigation(image, listOf(image),
            mainOriginal.annotationId, mainOriginal.sourceAnnotationFile, main))
        assertEquals(0, editable.annotationIndex)
        assertEquals(1, editable.focusAnnotationId)
        assertEquals(0, assertNotNull(RuntimeTemplateSources.originalNavigation(image, listOf(image))).annotationIndex,
            "legacy name-only navigation retains its image-based behavior")
    }

    @Test
    fun `matching rows in different COCO files remain ambiguous even when they share an image`() {
        val root = TestTmp.create("runtime-split-shared-image-ambiguity").toPath()
        val main = source(root)
        val customFolder = Files.createDirectories(root.resolve("ok_tasks/ok_templates"))
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_20x12_2_3.png"), 4, 2)
        val runtime = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        for (id in listOf(1, 29)) {
            val custom = Files.writeString(customFolder.resolve("coco_annotations.json"), """{
                "images":[{"id":1,"file_name":"../../ok_templates/original.png","width":20,"height":12}],
                "categories":[{"id":1,"name":"button"}],
                "annotations":[{"id":$id,"image_id":1,"category_id":1,"bbox":[2,3,4,2]}]
            }""")
            assertNull(RuntimeTemplateSources.originalForSplit(runtime, listOf(main, custom)),
                "equal image and geometry cannot identify which COCO owns annotation $id")
        }
    }

    @Test
    fun `aliases of the same authoring COCO retain one editable source`() {
        val root = TestTmp.create("runtime-split-source-alias").toPath()
        val authoring = source(root)
        val alias = runCatching {
            Files.createSymbolicLink(authoring.resolveSibling("coco_alias.json"), authoring)
        }.getOrElse { authoring.parent.resolve("../ok_templates/coco_annotations.json") }
        val directoryAlias = runCatching {
            Files.createSymbolicLink(root.resolve("templates_alias"), authoring.parent).resolve("coco_annotations.json")
        }.getOrNull()
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_20x12_2_3.png"), 4, 2)
        val runtime = RuntimeTemplateSources.loadSplit(folder, root).getValue("button")
        val original = assertNotNull(RuntimeTemplateSources.originalForSplit(runtime, listOfNotNull(authoring, alias, directoryAlias)))
        assertEquals(authoring.toRealPath(), original.sourceAnnotationFile)
        val editable = assertNotNull(RuntimeTemplateSources.originalNavigation(original.imagePath, listOf(original.imagePath),
            original.annotationId, original.sourceAnnotationFile, alias))
        assertEquals(0, editable.annotationIndex)
        assertEquals(1, editable.focusAnnotationId)
    }

    @Test
    fun `unknown runtime file and out-of-bounds crop cannot produce misleading previews`() {
        val root = TestTmp.create("runtime-split-invalid").toPath()
        val folder = Files.createDirectories(root.resolve("assets/templates"))
        Files.writeString(folder.resolve("annotation.json"), "{}")
        assertFailsWith<IllegalArgumentException> { RuntimeTemplateSources.loadSplit(folder, root) }
        Files.delete(folder.resolve("annotation.json"))
        png(folder.resolve("button_20x12_19_3.png"), 4, 2)
        assertFailsWith<IllegalArgumentException> { RuntimeTemplateSources.loadSplit(folder, root) }
    }

    @Test
    fun `invalid Split source reports a diagnostic and shares strict Packed detection rules`() {
        val root = TestTmp.create("runtime-split-diagnostics").toPath()
        val authoring = source(root)
        val customRoot = root.resolve("ok_tasks")
        val custom = source(customRoot, name = "custom_only")
        val folder = root.resolve("assets/templates")
        png(folder.resolve("button_20x12_2_3.png"), 4, 2)
        png(folder.resolve("main_only_20x12_2_3.png"), 4, 2)
        val sources = listOf(RuntimeTemplateSources.Source(root, listOf(authoring), folder),
            RuntimeTemplateSources.Source(customRoot, listOf(custom), null))
        val errors = mutableListOf<Pair<Path, Throwable>>()
        val metadata = Files.writeString(folder.resolve(".DS_Store"), "desktop metadata")
        val fallback = RuntimeTemplateSources.load(sources) { file, error -> errors += file to error }
        assertEquals(root.resolve("ok_templates/original.png"), fallback.getValue("button").imagePath,
            "invalid Split retains the source's COCO fallback")
        assertFalse("main_only" in fallback, "no partial entries escape an invalid Split source")
        assertTrue("custom_only" in fallback, "another valid source remains available")
        assertEquals(1, errors.size)
        assertEquals(folder, errors.single().first)
        assertTrue(errors.single().second.message.orEmpty().contains(".DS_Store"))
        assertFailsWith<IllegalArgumentException> { RuntimeTemplateSources.hasSplitTemplates(folder) }
        assertFalse(RuntimeTemplateSources.hasSplitTemplates(root.resolve("missing")))
        assertFalse(RuntimeTemplateSources.hasSplitTemplates(Files.createDirectories(root.resolve("empty"))))
        Files.delete(metadata)
        assertTrue(RuntimeTemplateSources.hasSplitTemplates(folder))
        errors.clear()
        assertTrue("main_only" in RuntimeTemplateSources.load(sources) { file, error -> errors += file to error })
        assertTrue(errors.isEmpty(), "repairing the source removes its diagnostic")
        val nested = Files.createDirectories(folder.resolve("nested"))
        Files.writeString(nested.resolve("README.txt"), "nested directories are not ordinary template files")
        assertTrue(RuntimeTemplateSources.hasSplitTemplates(folder))
        val duplicate = folder.resolve("button_20x12_7_3.png")
        png(duplicate, 4, 2)
        assertFailsWith<IllegalArgumentException> { RuntimeTemplateSources.loadSplit(folder, root) }
        assertFailsWith<IllegalArgumentException> { RuntimeTemplateSources.hasSplitTemplates(folder) }
    }
}
