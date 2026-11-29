package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.alicejump.okscripttoolkit.TestTmp
import com.intellij.openapi.project.Project
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TemplateAssetDataServicePublishRevisionTest {
    private data class Fixture(val root: Path, val assets: Path, val service: TemplateAssetDataService)

    private fun fixture(): Fixture {
        val root = TestTmp.create("publish-reviewed-enum").toPath()
        val source = Files.createDirectories(root.resolve("ok_templates"))
        assertTrue(ImageIO.write(BufferedImage(20, 12, BufferedImage.TYPE_INT_RGB), "png", source.resolve("original.png").toFile()))
        val data = CocoData(mutableListOf(CocoImage(1, "original.png", 20, 12)),
            mutableListOf(CocoAnnotation(1, 1, 1, intArrayOf(2, 3, 4, 2), 8)), mutableListOf(CocoCategory(1, "button")))
        Files.writeString(source.resolve("coco_annotations.json"), CocoAnnotationData.serializeCoco(data).toString())
        val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
        val service = TemplateAssetDataService(project).also { it.load(root.toString(), "ok_templates") }
        val assets = Files.createDirectories(root.resolve("assets"))
        Files.writeString(Files.createDirectories(assets.resolve("images")).resolve("old.png"), "old packed image")
        Files.writeString(Files.createDirectories(assets.resolve("templates")).resolve("old_20x12_0_0.png"), "old Split crop")
        Files.writeString(assets.resolve("coco_annotations.json"), "old packed annotations")
        return Fixture(root, assets, service)
    }

    private fun assertOriginalOutputs(f: Fixture) {
        assertEquals("old packed image", Files.readString(f.assets.resolve("images/old.png")))
        assertEquals("old Split crop", Files.readString(f.assets.resolve("templates/old_20x12_0_0.png")))
        assertEquals("old packed annotations", Files.readString(f.assets.resolve("coco_annotations.json")))
    }

    @Test
    fun `both formats reject changed reviewed enums before touching published output`() {
        for (format in TemplateExportFormat.entries) for (change in listOf("created", "edited", "deleted")) {
            val f = fixture()
            val enumFile = f.root.resolve("Labels.py")
            if (change != "created") Files.writeString(enumFile, "class ReviewedLabels:\n    pass\n")
            val reviewed = readTemplateFileRevision(enumFile)
            if (change == "deleted") Files.delete(enumFile)
            else Files.writeString(enumFile, "class ExternalLabels:\n    pass\n")
            assertFailsWith<TemplateEnumRevisionChangedException> {
                f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), format,
                    expectedEnumRevision = reviewed, enumClassName = "ApprovedFeatures") { _, _ -> }
            }
            assertOriginalOutputs(f)
            assertEquals(change != "deleted", Files.exists(enumFile))
            if (change != "deleted") assertEquals("class ExternalLabels:\n    pass\n", Files.readString(enumFile))
        }
    }

    @Test
    fun `both formats generate the reviewed class without reading a later project setting`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val enumFile = f.root.resolve("Labels.py")
            f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), format,
                expectedEnumRevision = TemplateFileRevision.Missing, enumClassName = "ApprovedFeatures") { _, _ -> }
            val content = Files.readString(enumFile)
            assertTrue(content.contains("class ApprovedFeatures(str, Enum):"))
            assertTrue(content.contains("button"))
        }
    }

    @Test
    fun `Packed enum directory aliases into images work for both existing and missing files`() {
        for (existing in listOf(false, true)) {
            val f = fixture()
            val images = f.assets.resolve("images")
            val alias = runCatching { Files.createSymbolicLink(f.root.resolve("images-alias"), images) }.getOrNull() ?: return
            val enumFile = alias.resolve("Labels.py")
            if (existing) Files.writeString(enumFile, "old enum")
            val reviewed = readTemplateFileRevision(enumFile)
            f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), TemplateExportFormat.PACKED,
                expectedEnumRevision = reviewed, enumClassName = "ApprovedFeatures") { _, _ -> }
            val publishedEnum = Files.readString(images.resolve("Labels.py"))
            assertTrue(publishedEnum.contains("class ApprovedFeatures(str, Enum):"))
            assertTrue(publishedEnum.contains("button"))
            assertEquals(publishedEnum, Files.readString(enumFile))
            assertEquals(setOf("button"), RuntimeTemplateSources.loadCoco(f.assets.resolve("coco_annotations.json"), f.root).keys)
        }
    }

    @Test
    fun `Packed rejects enums physically inside linked images before staging any output`() {
        for (independentAlias in listOf(false, true)) {
            val f = fixture()
            val images = f.assets.resolve("images")
            val physicalImages = Files.move(images, f.root.resolve("physical-images"))
            if (runCatching { Files.createSymbolicLink(images, physicalImages) }.isFailure) return
            val enumParent = if (independentAlias)
                Files.createSymbolicLink(f.root.resolve("enum-alias"), physicalImages) else images
            val enumFile = Files.writeString(enumParent.resolve("Labels.py"), "original enum")
            val reviewed = readTemplateFileRevision(enumFile)
            var progressCalls = 0
            val error = assertFailsWith<IllegalArgumentException> {
                f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), TemplateExportFormat.PACKED,
                    expectedEnumRevision = reviewed, enumClassName = "ApprovedFeatures") { _, _ -> progressCalls++ }
            }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportLinkedImagesEnum", images), error.message)
            assertEquals(0, progressCalls, "an unsupported linked output must be rejected before staging")
            assertTrue(Files.isSymbolicLink(images))
            assertEquals(physicalImages, Files.readSymbolicLink(images))
            assertEquals("original enum", Files.readString(enumFile))
            assertOriginalOutputs(f)
            assertEquals(null, exportStage(f.assets))
        }
    }

    @Test
    fun `Packed enum edited in images during staging preserves the external version and old outputs`() {
        val f = fixture()
        val enumFile = Files.writeString(f.assets.resolve("images/Labels.py"), "old enum")
        val reviewed = readTemplateFileRevision(enumFile)
        var injected = false
        assertFailsWith<TemplateEnumRevisionChangedException> {
            f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), TemplateExportFormat.PACKED,
                expectedEnumRevision = reviewed, enumClassName = "ApprovedFeatures") { done, total ->
                val stage = exportStage(f.assets)
                if (!injected && done == total && stage != null && Files.exists(stage.resolve("coco_annotations.json"))) {
                    Files.writeString(enumFile, "external enum")
                    injected = true
                }
            }
        }
        assertTrue(injected)
        assertOriginalOutputs(f)
        assertEquals("external enum", Files.readString(enumFile))
        assertEquals(null, exportStage(f.assets))
    }

    @Test
    fun `Packed rollback preserves changed installed enum and restores the original public images`() {
        val f = fixture()
        val enumFile = Files.writeString(f.assets.resolve("images/Labels.py"), "old enum")
        val reviewed = readTemplateFileRevision(enumFile)
        var injected = false
        assertFailsWith<IllegalStateException> {
            f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), TemplateExportFormat.PACKED,
                expectedEnumRevision = reviewed, enumClassName = "ApprovedFeatures") { done, total ->
                val stage = exportStage(f.assets)
                if (!injected && done == total && stage != null && Files.exists(stage.resolve("coco_annotations.json"))) {
                    Files.writeString(stage.resolve("images/Labels.py"), "external version after rendering")
                    Files.delete(stage.resolve("coco_annotations.json"))
                    injected = true
                }
            }
        }
        assertTrue(injected)
        val stage = checkNotNull(exportStage(f.assets))
        assertEquals("external version after rendering", Files.readString(stage.resolve("images/Labels.py")))
        assertEquals("old enum", Files.readString(f.assets.resolve("images/Labels.py")))
        assertEquals("old packed image", Files.readString(f.assets.resolve("images/old.png")))
        assertEquals("old packed annotations", Files.readString(f.assets.resolve("coco_annotations.json")))
        assertFalse(Files.exists(stage.resolve("old-images")), "the original images must return to their public runtime path")
    }

    private fun exportStage(assets: Path): Path? = Files.list(assets).use { entries ->
        entries.filter { it.fileName.toString().startsWith(".ok-toolkit-export-") }.findFirst().orElse(null)
    }
}
