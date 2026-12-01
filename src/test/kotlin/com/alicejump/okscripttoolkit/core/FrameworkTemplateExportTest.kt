package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.assertNoTemplateStaging
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.project.Project
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FrameworkTemplateExportTest {
    private val json = ObjectMapper()
    private data class Fixture(val root: Path, val source: Path, val assets: Path, val service: TemplateAssetDataService)

    private fun fixture(): Fixture {
        val root = TestTmp.create("native-template-export").toPath()
        val source = Files.createDirectories(root.resolve("ok_templates"))
        val image = BufferedImage(12, 10, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until image.height) for (x in 0 until image.width) image.setRGB(x, y, 0x120000 + x + (y shl 8))
        check(ImageIO.write(image, "png", source.resolve("original.png").toFile()))
        Files.writeString(source.resolve("coco_annotations.json"), """{
          "info":{"description":"keep source metadata"},
          "images":[{"id":7,"file_name":"original.png","width":12,"height":10,"date_captured":"unchanged"}],
          "categories":[{"id":8,"name":"button","custom":"category metadata"}],
          "annotations":[{"id":9,"image_id":7,"category_id":8,"bbox":[2,3,4,2],"custom":"annotation metadata"}]
        }""")
        val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
        val service = TemplateAssetDataService(project).also { it.load(root.toString(), "ok_templates") }
        val assets = Files.createDirectories(root.resolve("assets"))
        Files.writeString(Files.createDirectories(assets.resolve("images")).resolve("old.png"), "old packed")
        Files.writeString(Files.createDirectories(assets.resolve("templates")).resolve("old_12x10_0_0.png"), "old split")
        Files.writeString(assets.resolve("coco_annotations.json"), "old coco")
        return Fixture(root, source, assets, service)
    }

    @Test
    fun `Packed publishes native file names metadata and exact bytes without host reserialization`() {
        val f = fixture()
        val previous = """{"images":[{"id":7,"file_name":"images/42.png","width":12,"height":10}]}"""
        Files.writeString(f.assets.resolve("coco_annotations.json"), previous)
        val nativeCoco = """{ "images": [ { "id": 7, "file_name": "images/42.png", "width": 12, "height": 10 } ], "annotations": [ { "id": 9, "image_id": 7, "category_id": 8, "bbox": [2, 3, 4, 2] } ], "categories": [ { "id": 8, "name": "button" }, { "id": 99, "name": "unused_label" } ], "native_metadata": true }"""
        val nativePng = Files.readAllBytes(f.source.resolve("original.png"))
        var calls = 0
        f.service.templateRenderer = TemplateRenderer { request ->
            calls++
            assertEquals(TemplateExportFormat.PACKED, request.format)
            assertEquals(f.source, request.sourceDirectory)
            assertEquals(previous, request.previousCoco)
            assertFalse(Files.exists(request.outputDirectory))
            assertTrue(request.outputDirectory.startsWith(f.assets))
            assertTrue(request.outputDirectory != f.assets)
            assertEquals("unchanged", request.data.path("images")[0].path("date_captured").asText())
            assertEquals(9, request.data.path("annotations")[0].path("id").asInt())
            assertEquals("annotation metadata", request.data.path("annotations")[0].path("custom").asText())
            // Exercise the real bridge serialization, not just the renderer seam.
            FrameworkTemplateExport.run(request) { requestFile ->
                val body = json.readTree(Files.readString(requestFile))
                assertEquals(setOf("7"), body.path("sourceHashes").fieldNames().asSequence().toSet())
                assertEquals(templateSourceHash(nativePng), body.path("sourceHashes").path("7").asText())
                assertEquals(previous, body.path("previousCoco").asText())
                Files.write(Files.createDirectories(request.outputDirectory.resolve("images")).resolve("42.png"), nativePng)
                Files.writeString(request.outputDirectory.resolve("coco_annotations.json"), nativeCoco)
                ScriptProcessOutput("""{"success":true,"format":"packed","files":["coco_annotations.json","images/42.png"]}""", "", 0, false)
            }
        }
        val enum = f.root.resolve("Labels.py")
        f.service.saveToAssets(f.assets.toString(), true, enum.toString(), TemplateExportFormat.PACKED,
            expectedEnumRevision = TemplateFileRevision.Missing, enumClassName = "Labels") { _, _ -> }
        assertEquals(1, calls)
        assertEquals(nativeCoco, Files.readString(f.assets.resolve("coco_annotations.json")))
        assertContentEquals(nativePng, Files.readAllBytes(f.assets.resolve("images/42.png")))
        assertFalse(Files.exists(f.assets.resolve("images/old.png")))
        assertEquals("old split", Files.readString(f.assets.resolve("templates/old_12x10_0_0.png")))
        assertTrue(Files.readString(enum).contains("button"))
        assertFalse(Files.readString(enum).contains("unused_label"))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `Packed rejects malformed COCO and missing or mismatched referenced images before publication`() {
        for (failure in listOf("shape", "reference", "dimensions")) {
            val f = fixture()
            var committed = false
            f.service.templateRenderer = TemplateRenderer { request ->
                val source = request.data.deepCopy()
                val images = source.path("images")
                (images[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("file_name",
                    if (failure == "reference") "images/missing.png" else "images/0.png")
                if (failure == "dimensions") (images[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("width", 11)
                Files.copy(f.source.resolve("original.png"), Files.createDirectories(request.outputDirectory.resolve("images")).resolve("0.png"))
                Files.writeString(request.outputDirectory.resolve("coco_annotations.json"),
                    if (failure == "shape") "{}" else source.toString())
                listOf("coco_annotations.json", "images/0.png")
            }
            assertFailsWith<IllegalArgumentException>(failure) {
                f.service.saveToAssets(f.assets.toString(), false, null, TemplateExportFormat.PACKED,
                    expectedEnumRevision = null, beforeCommit = { committed = true }) { _, _ -> }
            }
            assertFalse(committed)
            assertEquals("old packed", Files.readString(f.assets.resolve("images/old.png")))
            assertEquals("old coco", Files.readString(f.assets.resolve("coco_annotations.json")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `Packed native validation permits preserved source IDs sharing one page`() {
        val f = fixture()
        val output = Files.createDirectories(f.root.resolve("native-output"))
        Files.copy(f.source.resolve("original.png"), Files.createDirectories(output.resolve("images")).resolve("0.png"))
        val text = """{"images":[{"id":7,"file_name":"images/0.png","width":12,"height":10},{"id":10,"file_name":"images/0.png","width":12,"height":10}],"categories":[{"id":8,"name":"button"}],"annotations":[{"id":9,"image_id":7,"category_id":8,"bbox":[2,3,4,2]},{"id":11,"image_id":10,"category_id":8,"bbox":[0,0,1,1]}]}"""
        Files.writeString(output.resolve("coco_annotations.json"), text)
        val native = readNativePackedData(output, listOf("coco_annotations.json", "images/0.png"))
        assertEquals(listOf(7, 10), native.images.map { it.id })
        assertEquals(listOf(9, 11), native.annotations.map { it.id })
        assertTrue(parseCocoText(text).errors.isNotEmpty(), "authoring validation still rejects duplicate source filenames")
    }

    @Test
    fun `Split binds validated source bytes but publishes the native pixel and byte representation`() {
        val f = fixture()
        val original = Files.readAllBytes(f.source.resolve("original.png"))
        var nativePng = byteArrayOf()
        f.service.templateRenderer = TemplateRenderer { request ->
            assertEquals(TemplateExportFormat.SPLIT, request.format)
            assertEquals(mapOf("7" to templateSourceHash(original)), request.sourceHashes)
            assertFalse(Files.exists(request.outputDirectory))
            assertTrue(request.validationDirectory != request.outputDirectory)
            val image = BufferedImage(4, 2, BufferedImage.TYPE_INT_RGB)
            for (y in 0..1) for (x in 0..3) image.setRGB(x, y, 0x010203)
            val output = Files.createDirectories(request.outputDirectory).resolve("button_12x10_2_3.png")
            check(ImageIO.write(image, "png", output.toFile()))
            nativePng = Files.readAllBytes(output)
            listOf(output.fileName.toString())
        }
        f.service.saveToAssets(f.assets.toString(), false, null, TemplateExportFormat.SPLIT) { _, _ -> }
        assertContentEquals(nativePng, Files.readAllBytes(f.assets.resolve("templates/button_12x10_2_3.png")))
        assertContentEquals(original, Files.readAllBytes(f.source.resolve("original.png")))
        assertEquals("old packed", Files.readString(f.assets.resolve("images/old.png")))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `native failure and incomplete manifests leave both old formats and enums untouched`() {
        for (format in TemplateExportFormat.entries) for (failure in listOf("process", "manifest")) {
            val f = fixture()
            val enum = Files.writeString(f.root.resolve("Labels.py"), "old enum")
            var committed = false
            f.service.templateRenderer = TemplateRenderer { request ->
                if (failure == "process") error("native dependency unavailable")
                Files.createDirectories(request.outputDirectory)
                listOf("missing.png")
            }
            assertFailsWith<RuntimeException> {
                f.service.saveToAssets(f.assets.toString(), true, enum.toString(), format,
                    expectedEnumRevision = readTemplateFileRevision(enum), beforeCommit = { committed = true }) { _, _ -> }
            }
            assertFalse(committed)
            assertEquals("old packed", Files.readString(f.assets.resolve("images/old.png")))
            assertEquals("old split", Files.readString(f.assets.resolve("templates/old_12x10_0_0.png")))
            assertEquals("old coco", Files.readString(f.assets.resolve("coco_annotations.json")))
            assertEquals("old enum", Files.readString(enum))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `native request file is separate from output and removed on success timeout or malformed reply`() {
        for (replyKind in listOf("success", "timeout", "failure", "malformed", "wrong-format")) {
            val root = TestTmp.create("native-renderer-protocol").toPath()
            val output = root.resolve("output")
            val source = Files.createDirectories(root.resolve("source"))
            val request = TemplateRenderRequest(TemplateExportFormat.PACKED, source, output,
                CocoAnnotationData.serializeCoco(CocoData()), previousCoco = "previous raw text")
            var requestFile: Path? = null
            var calls = 0
            val execute = { file: Path ->
                requestFile = file
                calls++
                val body = json.readTree(Files.readString(file))
                assertEquals(source.toString(), body.path("sourceDirectory").asText())
                assertEquals(output.toString(), body.path("outputDirectory").asText())
                assertEquals("previous raw text", body.path("previousCoco").asText())
                assertFalse(file.startsWith(output))
                assertFalse(body.has("validationDirectory"))
                Files.writeString(Files.createDirectories(output).resolve("coco_annotations.json"), "{}")
                val reply = when (replyKind) {
                    "malformed" -> "not json"
                    "failure" -> """{"success":false,"error":"missing generate_templates"}"""
                    "wrong-format" -> """{"success":true,"format":"split","files":["coco_annotations.json"]}"""
                    else -> """{"success":true,"format":"packed","files":["coco_annotations.json"]}"""
                }
                ScriptProcessOutput(reply, "", if (replyKind == "failure") 1 else 0, replyKind == "timeout")
            }
            if (replyKind == "success") assertEquals(listOf("coco_annotations.json"), FrameworkTemplateExport.run(request, execute))
            else assertFailsWith<RuntimeException>(replyKind) { FrameworkTemplateExport.run(request, execute) }
            assertEquals(1, calls, "failed native exports never retry with an old encoder")
            assertFalse(Files.exists(checkNotNull(requestFile)))
        }
    }

    @Test
    fun `accepted source fields survive while actual edited fields override them`() {
        val text = """{"info":{"key":"keep"},"images":[{"id":7,"file_name":"a.png","width":12,"height":10,"license":5}],"categories":[{"id":8,"name":"original","custom":"keep"}],"annotations":[{"id":9,"image_id":7,"category_id":8,"bbox":[2.5,3.5,2.5,2.5],"custom":"keep"}]}"""
        val raw = json.readTree(text)
        val data = CocoAnnotationData.parseCoco(raw)
        assertEquals(raw, frameworkExportData(data, text))
        data.categories[0] = data.categories[0].copy(name = "edited")
        val changed = frameworkExportData(data, text)
        assertEquals("edited", changed.path("categories")[0].path("name").asText())
        assertEquals("keep", changed.path("categories")[0].path("custom").asText())
        assertEquals(raw.path("annotations"), changed.path("annotations"))
        assertEquals(raw.path("info"), changed.path("info"))
        assertEquals(raw.path("images"), changed.path("images"))
    }
}
