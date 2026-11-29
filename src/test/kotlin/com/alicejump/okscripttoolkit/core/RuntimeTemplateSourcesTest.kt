package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        assertEquals(root.resolve("ok_templates/original.png"), original.first)
        assertEquals(listOf(2, 4, 4, 4), original.second.toList())
    }

    @Test
    fun `main authoring exported to custom target still resolves its original and current box`() {
        val root = TestTmp.create("runtime-split-origin").toPath()
        val authoring = source(root)
        val folder = root.resolve("ok_tasks/assets/templates")
        png(folder.resolve("button_20x12_2_3.png"), 4, 2)
        val template = RuntimeTemplateSources.loadSplit(folder, root.resolve("ok_tasks")).getValue("button")
        val original = assertNotNull(RuntimeTemplateSources.originalForSplit(template, listOf(authoring)))
        assertEquals(root.resolve("ok_templates/original.png"), original.first)
        assertEquals(listOf(2, 3, 4, 2), original.second.toList())
        source(root, x = 7) // The user moved the authoring box after publishing.
        val edited = assertNotNull(RuntimeTemplateSources.originalForSplit(template, listOf(authoring)))
        assertEquals(listOf(7, 3, 4, 2), edited.second.toList())
        Files.delete(root.resolve("ok_templates/original.png"))
        assertNull(RuntimeTemplateSources.originalForSplit(template, listOf(authoring)))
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
        assertEquals(root.resolve("ok_tasks/ok_templates/original.png"), selected.first)
        val viewOnly = assertNotNull(RuntimeTemplateSources.originalNavigation(selected.first,
            listOf(root.resolve("ok_templates/original.png"))))
        assertEquals(selected.first.toAbsolutePath(), viewOnly.image)
        assertNull(viewOnly.annotationIndex, "a custom original must not enter the main project's annotation services")
        val editable = assertNotNull(RuntimeTemplateSources.originalNavigation(selected.first, listOf(selected.first)))
        assertEquals(0, editable.annotationIndex)
        source(root, x = 7)
        assertNull(RuntimeTemplateSources.originalForSplit(template, listOf(main, custom)))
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
}
