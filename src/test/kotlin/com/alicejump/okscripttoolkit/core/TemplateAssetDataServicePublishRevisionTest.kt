package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.alicejump.okscripttoolkit.TestTmp
import com.intellij.openapi.project.Project
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.FileSystemException
import org.junit.jupiter.api.Assumptions.assumeTrue
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TemplateAssetDataServicePublishRevisionTest {
    private fun symbolicLink(link: Path, target: Path): Path = try { Files.createSymbolicLink(link, target) }
    catch (error: UnsupportedOperationException) { assumeTrue(false, "symbolic links are not supported: $error"); throw error }
    catch (error: FileSystemException) {
        val reason = error.reason.orEmpty().lowercase()
        if (reason.contains("not supported") || (System.getProperty("os.name").startsWith("Windows") && reason.contains("privilege"))) {
            assumeTrue(false, "symbolic links are unavailable: $error")
        }
        throw error
    }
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
    fun `Packed supports stable external directory aliases for existing and missing enum files`() {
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
        val f = fixture()
        val directory = Files.createDirectories(f.root.resolve("enum-directory"))
        val actualParent = Files.createDirectories(directory.resolve("sub"))
        val alias = runCatching { Files.createSymbolicLink(f.root.resolve("enum-alias"), directory) }.getOrNull() ?: return
        Files.createSymbolicLink(directory.resolve("again"), Path.of("../enum-alias/sub"))
        val enumFile = alias.resolve("again/NewLabels.py")
        assertEquals(TemplateFileRevision.Missing, readTemplateFileRevision(enumFile))
        f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), TemplateExportFormat.PACKED,
            expectedEnumRevision = TemplateFileRevision.Missing, enumClassName = "ApprovedFeatures") { _, _ -> }
        assertTrue(Files.readString(enumFile).contains("class ApprovedFeatures(str, Enum):"))
        assertEquals(Files.readString(enumFile), Files.readString(actualParent.resolve("NewLabels.py")),
            "revisiting a stable directory link in a finite path is not a missing-file error or a cycle")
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
    fun `Packed rejects enum paths whose directory alias is inside the replaced images tree`() {
        for (existing in listOf(false, true)) {
            val f = fixture()
            val images = f.assets.resolve("images")
            val actualParent = Files.createDirectories(images.resolve("real"))
            val alias = runCatching { Files.createSymbolicLink(images.resolve("alias"), actualParent) }.getOrNull() ?: return
            val enumFile = alias.resolve("Labels.py")
            if (existing) Files.writeString(enumFile, "original enum")
            val reviewed = readTemplateFileRevision(enumFile)
            var progressCalls = 0
            val error = assertFailsWith<IllegalArgumentException> {
                f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), TemplateExportFormat.PACKED,
                    expectedEnumRevision = reviewed, enumClassName = "ApprovedFeatures") { _, _ -> progressCalls++ }
            }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportEnumInternalLink", alias), error.message)
            assertEquals(0, progressCalls, "an alias removed with the old images cannot locate the committed enum")
            assertTrue(Files.isSymbolicLink(alias))
            assertEquals(actualParent, Files.readSymbolicLink(alias))
            assertEquals(existing, Files.exists(enumFile))
            if (existing) assertEquals("original enum", Files.readString(enumFile))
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
        val error = assertFailsWith<TemplateExportRolledBackException> {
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
        assertTrue(error.captures.any { it.file == enumFile && it.captured == stage.resolve("images/Labels.py") })
        assertTrue(error.message.orEmpty().contains(stage.resolve("images/Labels.py").toString()),
            "a complete rollback reports retained external files without calling restoration incomplete")
        assertTrue(error.cause != null, "the original commit failure remains available for diagnosis")
        assertEquals("external version after rendering", Files.readString(stage.resolve("images/Labels.py")))
        assertEquals("old enum", Files.readString(f.assets.resolve("images/Labels.py")))
        assertEquals("old packed image", Files.readString(f.assets.resolve("images/old.png")))
        assertEquals("old packed annotations", Files.readString(f.assets.resolve("coco_annotations.json")))
        assertFalse(Files.exists(stage.resolve("old-images")), "the original images must return to their public runtime path")
    }

    private fun exportStage(assets: Path): Path? = Files.list(assets).use { entries ->
        entries.filter { it.fileName.toString().startsWith(".ok-toolkit-export-") }.findFirst().orElse(null)
    }

    @Test
    fun `both formats reject final callback enum alias redirects even between missing files`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val first = Files.createDirectories(f.assets.resolve("images/a"))
            val second = Files.createDirectories(f.assets.resolve("images/b"))
            val alias = symbolicLink(f.root.resolve("labels"), first)
            val enumFile = alias.resolve("Labels.py")
            var validated = false
            assertFailsWith<TemplateEnumRevisionChangedException> {
                f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), format,
                    expectedEnumRevision = TemplateFileRevision.Missing, enumClassName = "ApprovedLabels", beforeCommit = {
                        assertTrue(exportStage(f.assets) != null || Files.list(f.assets.resolve("templates")).use { entries ->
                            entries.anyMatch { it.fileName.toString().startsWith(".ok-toolkit-split-") }
                        })
                        Files.delete(alias)
                        Files.createSymbolicLink(alias, second)
                        validated = true
                    }) { _, _ -> }
            }
            assertTrue(validated)
            assertOriginalOutputs(f)
            for (directory in listOf(first, second)) assertEquals(emptyList(), Files.list(directory).use { it.toList() },
                "neither alias target may receive an enum or orphaned staging")
            assertEquals(null, exportStage(f.assets))
        }
    }

    @Test
    fun `both formats reject target folder aliases redirected after all staging`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val other = Files.createDirectories(f.root.resolve("other-assets"))
            Files.writeString(other.resolve("keep.txt"), "external target")
            val alias = symbolicLink(f.root.resolve("publish-assets"), f.assets)
            val enumFile = f.root.resolve("Labels.py")
            val error = assertFailsWith<IllegalStateException> {
                f.service.saveToAssets(alias.toString(), true, enumFile.toString(), format,
                    expectedEnumRevision = TemplateFileRevision.Missing, enumClassName = "ApprovedLabels", beforeCommit = {
                        Files.delete(alias)
                        Files.createSymbolicLink(alias, other)
                    }) { _, _ -> }
            }
            assertEquals(OkScriptToolkitBundle.message(if (format == TemplateExportFormat.SPLIT)
                "templateAsset.splitOutputChanged" else "templateAsset.exportOptionsChanged"), error.message)
            assertOriginalOutputs(f)
            assertFalse(Files.exists(enumFile))
            assertEquals(listOf("keep.txt"), Files.list(other).use { entries -> entries.map { it.fileName.toString() }.toList() })
            assertEquals("external target", Files.readString(other.resolve("keep.txt")))
            assertFalse(Files.walk(f.assets).use { entries -> entries.anyMatch { it.fileName.toString().startsWith(".ok-toolkit-") } })
        }
    }

    @Test
    fun `Split templates and Packed images aliases stay bound through the final callback`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val name = if (format == TemplateExportFormat.SPLIT) "templates" else "images"
            val requested = f.assets.resolve(name)
            val original = Files.move(requested, f.root.resolve("original-$name"))
            val replacement = Files.createDirectories(f.root.resolve("replacement-$name"))
            Files.writeString(replacement.resolve("keep.txt"), "external replacement")
            symbolicLink(requested, original)
            val enumFile = f.root.resolve("Labels.py")
            val error = assertFailsWith<IllegalStateException> {
                f.service.saveToAssets(f.assets.toString(), true, enumFile.toString(), format,
                    expectedEnumRevision = TemplateFileRevision.Missing, enumClassName = "ApprovedLabels", beforeCommit = {
                        Files.delete(requested)
                        Files.createSymbolicLink(requested, replacement)
                    }) { _, _ -> }
            }
            assertEquals(OkScriptToolkitBundle.message(if (format == TemplateExportFormat.SPLIT)
                "templateAsset.splitOutputChanged" else "templateAsset.exportOptionsChanged"), error.message)
            val oldName = if (format == TemplateExportFormat.SPLIT) "old_20x12_0_0.png" else "old.png"
            assertEquals(listOf(oldName), Files.list(original).use { entries -> entries.map { it.fileName.toString() }.toList() })
            assertEquals(if (format == TemplateExportFormat.SPLIT) "old Split crop" else "old packed image", Files.readString(original.resolve(oldName)))
            assertEquals("old packed annotations", Files.readString(f.assets.resolve("coco_annotations.json")))
            assertEquals(listOf("keep.txt"), Files.list(replacement).use { entries -> entries.map { it.fileName.toString() }.toList() })
            assertFalse(Files.exists(enumFile))
            assertEquals(null, exportStage(f.assets))
        }
    }
}
