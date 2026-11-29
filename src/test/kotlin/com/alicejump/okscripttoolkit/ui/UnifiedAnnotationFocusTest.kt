package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.RuntimeTemplateSources
import com.alicejump.okscripttoolkit.core.parseCocoText
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedAnnotationFocusTest {
    @Test
    fun `Split focus preserves the second same-name source annotation despite editor rounding`() {
        val root = TestTmp.create("split-annotation-focus").toPath()
        val source = Files.createDirectories(root.resolve("ok_templates"))
        val originalImage = source.resolve("original.png")
        assertTrue(ImageIO.write(BufferedImage(20, 12, BufferedImage.TYPE_INT_RGB), "png", originalImage.toFile()))
        val text = """{
            "images":[{"id":1,"file_name":"original.png","width":20,"height":12}],
            "categories":[{"id":1,"name":"button"}],
            "annotations":[
                {"id":11,"image_id":1,"category_id":1,"bbox":[7,3,4,2]},
                {"id":29,"image_id":1,"category_id":1,"bbox":[2.5,3.5,3,5]}
            ]
        }"""
        val authoring = Files.writeString(source.resolve("coco_annotations.json"), text)
        val splitFolder = Files.createDirectories(root.resolve("assets/templates"))
        assertTrue(ImageIO.write(BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "png",
            splitFolder.resolve("button_20x12_2_4.png").toFile()))
        val runtime = RuntimeTemplateSources.loadSplit(splitFolder, root).getValue("button")
        val original = assertNotNull(RuntimeTemplateSources.originalForSplit(runtime, listOf(authoring)))
        assertEquals(29, original.annotationId)
        val navigation = assertNotNull(RuntimeTemplateSources.originalNavigation(
            original.imagePath, listOf(originalImage), original.annotationId, original.sourceAnnotationFile, authoring))
        assertEquals(0, navigation.annotationIndex)

        val editorData = parseCocoText(text)
        assertTrue(editorData.errors.isEmpty())
        val names = editorData.data.categories.associate { it.id to it.name }
        val shapes = editorData.data.annotations.map {
            UnifiedShape(it.id, names.getValue(it.categoryId), it.bbox[0], it.bbox[1], it.bbox[2], it.bbox[3])
        }
        assertNotEquals(original.bbox.toList(), editorData.data.annotations[1].bbox.toList(),
            "Split geometry cannot identify the editor row by its individually rounded bbox")
        assertEquals(29, annotationFocusShape(shapes, "button", navigation.focusAnnotationId)?.id)
        assertEquals(11, annotationFocusShape(shapes, "button")?.id,
            "callers without a Split annotation id retain their first-name focus behavior")
    }

    @Test
    fun `missing or renamed exact annotation never falls back to another same-name shape`() {
        val first = UnifiedShape(11, "button", 7, 3, 4, 2)
        assertNull(annotationFocusShape(listOf(first), "button", 29))
        val renamed = UnifiedShape(29, "renamed", 3, 4, 3, 5)
        assertNull(annotationFocusShape(listOf(first, renamed), "button", 29))
        assertEquals(first, annotationFocusShape(listOf(first, renamed), "button"))
    }
}
