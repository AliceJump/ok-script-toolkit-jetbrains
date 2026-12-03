package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.alicejump.okscripttoolkit.TestFileLinks
import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.assertNoTemplateStaging
import com.alicejump.okscripttoolkit.ui.TemplatePublishPlan
import com.alicejump.okscripttoolkit.ui.TemplatePublishReservationHolder
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.project.Project
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        for (failure in listOf("shape", "reference", "dimensions", "empty", "annotation", "image-id", "annotation-id", "category")) {
            val f = fixture()
            var committed = false
            f.service.templateRenderer = TemplateRenderer { request ->
                val source = request.data.deepCopy()
                val images = source.path("images")
                (images[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("file_name",
                    if (failure == "reference") "images/missing.png" else "images/0.png")
                if (failure == "dimensions") (images[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("width", 11)
                if (failure == "image-id") {
                    (images[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("id", 77)
                    (source.path("annotations")[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("image_id", 77)
                }
                if (failure == "annotation-id") (source.path("annotations")[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("id", 99)
                if (failure == "category") (source.path("categories")[0] as com.fasterxml.jackson.databind.node.ObjectNode).put("name", "wrong_label")
                if (failure == "annotation") source.withArray("annotations").removeAll()
                if (failure == "empty") {
                    for (name in listOf("images", "annotations", "categories")) source.withArray(name).removeAll()
                    Files.createDirectories(request.outputDirectory)
                    Files.writeString(request.outputDirectory.resolve("coco_annotations.json"), source.toString())
                    return@TemplateRenderer listOf("coco_annotations.json")
                }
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
        val expected = f.service.annotationSnapshot().data
        expected.images += CocoImage(10, "another.png", 12, 10)
        expected.annotations += CocoAnnotation(11, 10, 8, intArrayOf(0, 0, 1, 1), 1)
        val native = readNativePackedData(output, listOf("coco_annotations.json", "images/0.png"), expected)
        assertEquals(listOf(7, 10), native.images.map { it.id })
        assertEquals(listOf(9, 11), native.annotations.map { it.id })
        assertTrue(parseCocoText(text).errors.isNotEmpty(), "authoring validation still rejects duplicate source filenames")
    }

    @Test
    fun `Packed accepts a deliberately empty annotation request`() {
        val f = fixture()
        f.service.data.annotations.clear()
        f.service.templateRenderer = TestTemplateRenderer
        f.service.saveToAssets(f.assets.toString(), false, null, TemplateExportFormat.PACKED) { _, _ -> }
        val output = parseCocoText(Files.readString(f.assets.resolve("coco_annotations.json")), allowSharedImageFiles = true)
        assertTrue(output.errors.isEmpty())
        assertTrue(output.data.images.isEmpty())
        assertTrue(output.data.annotations.isEmpty())
        assertTrue(Files.list(f.assets.resolve("images")).use { it.findAny().isEmpty })
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `Packed rebuilds historical COCO truncated inside a UTF8 character`() {
        val f = fixture()
        val sourceCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
        val sourceImage = Files.readAllBytes(f.source.resolve("original.png"))
        val historical = f.assets.resolve("coco_annotations.json")
        Files.write(historical, "{\"note\":\"中".toByteArray(Charsets.UTF_8).dropLast(1).toByteArray())
        assertFailsWith<CharacterCodingException> { Files.readString(historical) }
        var rendered = false
        f.service.templateRenderer = TemplateRenderer { request ->
            rendered = true
            assertNull(request.previousCoco)
            TestTemplateRenderer.render(request)
        }
        f.service.saveToAssets(f.assets.toString(), false, null, TemplateExportFormat.PACKED) { _, _ -> }
        assertTrue(rendered)
        val published = parseCocoText(Files.readString(historical), allowSharedImageFiles = true)
        assertTrue(published.errors.isEmpty())
        assertEquals(listOf(9), published.data.annotations.map { it.id })
        assertContentEquals(sourceImage, Files.readAllBytes(f.assets.resolve("images/0.png")))
        assertContentEquals(sourceImage, Files.readAllBytes(f.source.resolve("original.png")))
        assertContentEquals(sourceCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `Packed child target renders outside the source and cleans native workspace on success and failure`() {
        for (fail in listOf(false, true)) {
            val f = fixture()
            val target = Files.createDirectories(f.source.resolve("runtime"))
            Files.writeString(Files.createDirectories(target.resolve("images")).resolve("old.png"), "old packed")
            Files.writeString(target.resolve("coco_annotations.json"), "old coco")
            val originalImage = Files.readAllBytes(f.source.resolve("original.png"))
            val originalCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            var nativeWorkspace: Path? = null
            var nativeCoco: ByteArray? = null
            f.service.templateRenderer = TemplateRenderer { request ->
                assertFalse(request.outputDirectory.startsWith(f.source))
                assertFalse(f.source.startsWith(request.outputDirectory))
                nativeWorkspace = request.outputDirectory.parent
                val files = TestTemplateRenderer.render(request)
                nativeCoco = Files.readAllBytes(request.outputDirectory.resolve("coco_annotations.json"))
                if (fail) error("native rejected the request")
                files
            }
            val publish = { f.service.saveToAssets(target.toString(), false, null, TemplateExportFormat.PACKED) { _, _ -> } }
            if (fail) {
                assertFailsWith<IllegalStateException> { publish() }
                assertEquals("old packed", Files.readString(target.resolve("images/old.png")))
                assertEquals("old coco", Files.readString(target.resolve("coco_annotations.json")))
            } else {
                publish()
                assertContentEquals(originalImage, Files.readAllBytes(target.resolve("images/0.png")))
                assertContentEquals(checkNotNull(nativeCoco), Files.readAllBytes(target.resolve("coco_annotations.json")))
            }
            assertContentEquals(originalImage, Files.readAllBytes(f.source.resolve("original.png")))
            assertContentEquals(originalCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
            assertFalse(Files.exists(checkNotNull(nativeWorkspace)))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `Packed refuses destinations that replace authoring images COCO or enum source files`() {
        for (overlap in listOf("coco", "image", "enum")) {
            val f = fixture()
            var target = f.assets
            var enum: Path? = null
            if (overlap == "coco") target = f.source
            if (overlap == "enum") enum = f.source.resolve("original.png")
            if (overlap == "image") {
                target = Files.createDirectories(f.source.resolve("runtime"))
                Files.copy(f.source.resolve("original.png"), Files.createDirectories(target.resolve("images")).resolve("original.png"))
                f.service.data.images[0] = f.service.data.images[0].copy(fileName = "runtime/images/original.png")
            }
            val originalImage = Files.readAllBytes(f.source.resolve("original.png"))
            val originalCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            f.service.templateRenderer = TemplateRenderer { error("overlap must fail before native rendering") }
            assertFailsWith<IllegalArgumentException>(overlap) {
                f.service.saveToAssets(target.toString(), enum != null, enum?.toString(), TemplateExportFormat.PACKED) { _, _ -> }
            }
            assertContentEquals(originalImage, Files.readAllBytes(f.source.resolve("original.png")))
            assertContentEquals(originalCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
            if (overlap == "image") assertContentEquals(originalImage, Files.readAllBytes(target.resolve("images/original.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `authoring COCO changed during rendering or final callback preserves newly registered source images`() {
        for (format in TemplateExportFormat.entries) for (phase in listOf("render", "commit")) {
            val f = fixture()
            val target = if (format == TemplateExportFormat.PACKED) Files.createDirectories(f.source.resolve("runtime")) else f.assets
            val images = Files.createDirectories(target.resolve("images"))
            val oldImage = Files.writeString(images.resolve("old.png"), "old packed")
            val oldCoco = Files.writeString(target.resolve("coco_annotations.json"), "old coco")
            val oldSplit = Files.writeString(Files.createDirectories(target.resolve("templates")).resolve("old_12x10_0_0.png"), "old split")
            val enum = Files.writeString(f.root.resolve("Labels.py"), "old enum")
            val originalImage = Files.readAllBytes(f.source.resolve("original.png"))
            val authoring = f.source.resolve("coco_annotations.json")
            val newImage = if (format == TemplateExportFormat.PACKED) images.resolve("new-source.png") else f.source.resolve("new-source.png")
            var updatedAuthoring: String? = null
            var nativeWorkspace: Path? = null
            fun addSourceImage() {
                Files.write(newImage, originalImage)
                val current = json.readTree(Files.readString(authoring)) as com.fasterxml.jackson.databind.node.ObjectNode
                current.withArray("images").add(json.createObjectNode().put("id", 17)
                    .put("file_name", f.source.relativize(newImage).toString().replace('\\', '/')).put("width", 12).put("height", 10))
                val annotation = json.createObjectNode().put("id", 18).put("image_id", 17).put("category_id", 8)
                annotation.set<JsonNode>("bbox", json.createArrayNode().add(1).add(1).add(2).add(2))
                current.withArray("annotations").add(annotation)
                updatedAuthoring = current.toString()
                Files.writeString(authoring, checkNotNull(updatedAuthoring))
            }
            f.service.templateRenderer = TemplateRenderer { request ->
                nativeWorkspace = request.outputDirectory.parent
                TestTemplateRenderer.render(request).also { if (phase == "render") addSourceImage() }
            }
            val error = assertFailsWith<IllegalStateException>("$format/$phase") {
                f.service.saveToAssets(target.toString(), true, enum.toString(), format,
                    expectedEnumRevision = readTemplateFileRevision(enum), enumClassName = "Labels",
                    beforeCommit = { if (phase == "commit") addSourceImage() }) { _, _ -> }
            }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportSourceChanged"), error.message)
            assertEquals(checkNotNull(updatedAuthoring), Files.readString(authoring))
            assertContentEquals(originalImage, Files.readAllBytes(newImage))
            assertContentEquals(originalImage, Files.readAllBytes(f.source.resolve("original.png")))
            assertEquals("old packed", Files.readString(oldImage))
            assertEquals("old coco", Files.readString(oldCoco))
            assertEquals("old split", Files.readString(oldSplit))
            assertEquals("old enum", Files.readString(enum))
            assertFalse(Files.exists(checkNotNull(nativeWorkspace)))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `in-memory source registration during rendering or final callback preserves the new source image`() {
        for (format in TemplateExportFormat.entries) for (phase in listOf("render", "commit")) {
            val f = fixture()
            val target = if (format == TemplateExportFormat.PACKED) Files.createDirectories(f.source.resolve("runtime")) else f.assets
            val images = Files.createDirectories(target.resolve("images"))
            val oldImage = Files.writeString(images.resolve("old.png"), "old packed")
            val oldCoco = Files.writeString(target.resolve("coco_annotations.json"), "old coco")
            val oldSplit = Files.writeString(Files.createDirectories(target.resolve("templates")).resolve("old_12x10_0_0.png"), "old split")
            val sourceCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            val sourceImage = Files.readAllBytes(f.source.resolve("original.png"))
            val enum = Files.writeString(f.root.resolve("Labels.py"), "old enum")
            val newImage = if (format == TemplateExportFormat.PACKED) images.resolve("new-source.png") else f.source.resolve("new-source.png")
            fun addSourceImage() {
                Files.write(newImage, sourceImage)
                f.service.data.images += CocoImage(17, f.source.relativize(newImage).toString().replace('\\', '/'), 12, 10)
                f.service.data.annotations += CocoAnnotation(18, 17, 8, intArrayOf(1, 1, 2, 2), 4)
            }
            f.service.templateRenderer = TemplateRenderer { request ->
                TestTemplateRenderer.render(request).also { if (phase == "render") addSourceImage() }
            }
            val error = assertFailsWith<IllegalStateException>("$format/$phase") {
                f.service.saveToAssets(target.toString(), true, enum.toString(), format,
                    expectedEnumRevision = readTemplateFileRevision(enum), enumClassName = "Labels",
                    beforeCommit = { if (phase == "commit") addSourceImage() }) { _, _ -> }
            }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportSourceChanged"), error.message)
            assertEquals(17, f.service.data.images.last().id)
            assertContentEquals(sourceImage, Files.readAllBytes(newImage))
            assertEquals("old packed", Files.readString(oldImage))
            assertEquals("old coco", Files.readString(oldCoco))
            assertEquals("old split", Files.readString(oldSplit))
            assertEquals("old enum", Files.readString(enum))
            assertContentEquals(sourceCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
            assertContentEquals(sourceImage, Files.readAllBytes(f.source.resolve("original.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `both formats preserve the frozen source when progress reloads the shared service from another project`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val sourceCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            val sourceImage = Files.readAllBytes(f.source.resolve("original.png"))
            val otherRoot = Files.createDirectories(f.root.resolve("other-project"))
            val otherSource = Files.createDirectories(otherRoot.resolve("ok_templates"))
            Files.write(otherSource.resolve("original.png"), sourceImage)
            Files.writeString(otherSource.resolve("coco_annotations.json"), sourceCoco.toString(Charsets.UTF_8).replace("button", "other"))
            var switched = false
            f.service.templateRendererFactory = { projectDirectory ->
                assertEquals(f.root.toString(), projectDirectory)
                TemplateRenderer { request ->
                    assertEquals(f.root.toString(), projectDirectory, "the renderer keeps the project that selected its interpreter and working directory")
                    assertEquals(f.source, request.sourceDirectory)
                    assertEquals("button", request.data.path("categories")[0].path("name").asText())
                    TestTemplateRenderer.render(request)
                }
            }
            f.service.saveToAssets(f.assets.toString(), false, null, format) { _, _ ->
                if (!switched) {
                    switched = true
                    f.service.load(otherRoot.toString(), "ok_templates")
                }
            }
            assertTrue(switched)
            assertEquals("other", f.service.data.categories.single().name)
            if (format == TemplateExportFormat.PACKED) {
                val output = json.readTree(Files.readString(f.assets.resolve("coco_annotations.json")))
                assertEquals("button", output.path("categories")[0].path("name").asText())
                assertContentEquals(sourceImage, Files.readAllBytes(f.assets.resolve("images/0.png")))
            } else {
                assertTrue(Files.isRegularFile(f.assets.resolve("templates/button_12x10_2_3.png")))
                assertFalse(Files.exists(f.assets.resolve("templates/other_12x10_2_3.png")))
            }
            assertContentEquals(sourceCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
            assertContentEquals(sourceImage, Files.readAllBytes(f.source.resolve("original.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `concurrent project load cannot mix identical authoring JSON with another projects image or renderer`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val originalImage = Files.readAllBytes(f.source.resolve("original.png"))
            val originalCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            val otherRoot = Files.createDirectories(f.root.resolve("other-project"))
            val otherSource = Files.createDirectories(otherRoot.resolve("ok_templates"))
            Files.write(otherSource.resolve("coco_annotations.json"), originalCoco)
            val otherImage = BufferedImage(12, 10, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until otherImage.height) for (x in 0 until otherImage.width) otherImage.setRGB(x, y, 0x654321)
            try { assertTrue(ImageIO.write(otherImage, "png", otherSource.resolve("original.png").toFile())) }
            finally { otherImage.flush() }

            val capturedSnapshot = CountDownLatch(1)
            val finishCapture = CountDownLatch(1)
            val loadStarted = CountDownLatch(1)
            val loadFinished = CountDownLatch(1)
            f.service.templateRendererFactory = { projectDirectory ->
                // The factory runs after the data snapshot and before its paths are captured.
                assertTrue(Thread.holdsLock(f.service), "snapshot and source paths must share load's monitor")
                assertEquals(f.root.toString(), projectDirectory)
                capturedSnapshot.countDown()
                check(finishCapture.await(10, TimeUnit.SECONDS))
                TemplateRenderer { request ->
                    assertEquals(f.root.toString(), projectDirectory)
                    assertEquals(f.source, request.sourceDirectory)
                    assertEquals(mapOf("7" to templateSourceHash(originalImage)), request.sourceHashes)
                    TestTemplateRenderer.render(request)
                }
            }
            val export = CompletableFuture.runAsync {
                f.service.saveToAssets(f.assets.toString(), false, null, format) { _, _ ->
                    check(loadFinished.await(10, TimeUnit.SECONDS))
                }
            }
            var reload: CompletableFuture<Void>? = null
            try {
                assertTrue(capturedSnapshot.await(10, TimeUnit.SECONDS))
                reload = CompletableFuture.runAsync {
                    loadStarted.countDown()
                    try { f.service.load(otherRoot.toString(), "ok_templates") }
                    finally { loadFinished.countDown() }
                }
                assertTrue(loadStarted.await(10, TimeUnit.SECONDS))
            } finally { finishCapture.countDown() }
            export.get(10, TimeUnit.SECONDS)
            checkNotNull(reload).get(10, TimeUnit.SECONDS)

            assertEquals(otherSource.resolve("coco_annotations.json"), f.service.annotationFile)
            if (format == TemplateExportFormat.PACKED) {
                assertContentEquals(originalImage, Files.readAllBytes(f.assets.resolve("images/0.png")))
            } else {
                val output = ImageIO.read(f.assets.resolve("templates/button_12x10_2_3.png").toFile())
                val original = ImageIO.read(f.source.resolve("original.png").toFile())
                try { assertEquals(original.getRGB(2, 3), output.getRGB(0, 0)) }
                finally { output.flush(); original.flush() }
            }
            assertContentEquals(originalCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
            assertContentEquals(originalImage, Files.readAllBytes(f.source.resolve("original.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `source revision guards accept a stable authoring COCO symlink`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val authoring = f.source.resolve("coco_annotations.json")
            val backing = Files.move(authoring, f.root.resolve("authoring.json"))
            val original = Files.readAllBytes(backing)
            TestFileLinks.createSymbolicLink(authoring, backing)
            f.service.load(f.root.toString(), "ok_templates")
            f.service.templateRenderer = TestTemplateRenderer
            f.service.saveToAssets(f.assets.toString(), false, null, format) { _, _ -> }
            assertTrue(Files.isSymbolicLink(authoring))
            assertContentEquals(original, Files.readAllBytes(backing))
            val output = if (format == TemplateExportFormat.PACKED) "images/0.png" else "templates/button_12x10_2_3.png"
            assertTrue(Files.isRegularFile(f.assets.resolve(output)))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `other authoring services cannot write reserved Packed images and can retry after commit or rollback`() {
        for (rollback in listOf(false, true)) {
            val f = fixture()
            val target = Files.createDirectories(f.source.resolve("runtime"))
            val images = Files.createDirectories(target.resolve("images"))
            Files.writeString(images.resolve("old.png"), "old packed")
            Files.writeString(target.resolve("coco_annotations.json"), "old coco")
            val originalImage = Files.readAllBytes(f.source.resolve("original.png"))
            val originalCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
            // The UI can switch authoring directories while the publisher owns its original service.
            val switched = TemplateAssetDataService(project).also {
                it.load(f.root.toString(), f.root.relativize(images).toString())
            }
            val original = TemplateAssetDataService(project).also { it.load(f.root.toString(), "ok_templates") }
            val input = f.source.resolve("original.png").toFile()
            val edit = CocoAnnotationEdit("1.png", 12 to 10, listOf("new" to intArrayOf(1, 1, 2, 2)))
            val nestedEdit = edit.copy(fileName = "runtime/images/late.png")
            var checked = false
            var nativeWorkspace: Path? = null
            f.service.templateRenderer = TemplateRenderer { request ->
                nativeWorkspace = request.outputDirectory.parent
                TestTemplateRenderer.render(request)
            }
            fun publish() = f.service.saveToAssets(target.toString(), false, null, TemplateExportFormat.PACKED,
                expectedEnumRevision = null, beforeCommit = {
                    checked = true
                    assertEquals(0, switched.importImages(listOf(input), images.toFile()))
                    assertFalse(switched.saveAnnotationEdits(listOf(edit)))
                    assertFalse(switched.save())
                    assertFailsWith<IllegalStateException> { switched.addImageEntry("1.png", 12, 10) }
                    assertTrue(switched.data.images.isEmpty())
                    assertFalse(Files.exists(images.resolve("1.png")))
                    assertFalse(Files.exists(images.resolve("coco_annotations.json")))
                    assertFalse(original.saveAnnotationEdits(listOf(nestedEdit)))
                    assertFailsWith<IllegalStateException> { original.addImageEntry("runtime/images/late.png", 12, 10) }
                    assertEquals(listOf("original.png"), original.data.images.map { it.fileName })
                    assertContentEquals(originalCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
                    var captured = false
                    assertFailsWith<IllegalStateException> {
                        TemplateExportLocks.withResources(images.resolve("capture.png")) { captured = true }
                    }
                    assertFalse(captured, "the screenshot writer must not start inside a reserved output")
                    assertEquals(1, original.importImages(listOf(input), f.source.toFile()),
                        "ordinary source imports remain possible beside a nested export")
                    if (rollback) {
                        val stage = Files.list(target).use { files ->
                            files.filter { it.fileName.toString().startsWith(".ok-toolkit-export-") }.findFirst().orElseThrow()
                        }
                        Files.delete(stage.resolve("native/coco_annotations.json"))
                    }
                }) { _, _ -> }
            if (rollback) {
                assertFailsWith<java.nio.file.NoSuchFileException> { publish() }
                assertEquals("old packed", Files.readString(images.resolve("old.png")))
                assertEquals("old coco", Files.readString(target.resolve("coco_annotations.json")))
            } else {
                publish()
                assertContentEquals(originalImage, Files.readAllBytes(images.resolve("0.png")))
            }
            assertTrue(checked)
            assertFalse(Files.exists(checkNotNull(nativeWorkspace)))
            assertContentEquals(originalImage, Files.readAllBytes(f.source.resolve("1.png")))
            assertContentEquals(originalCoco, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
            assertEquals(1, switched.importImages(listOf(input), images.toFile()))
            switched.addImageEntry("1.png", 12, 10)
            assertTrue(switched.saveAnnotationEdits(listOf(edit)))
            assertTrue(switched.save())
            TemplateExportLocks.withResources(images.resolve("capture.png")) {
                Files.write(images.resolve("capture.png"), originalImage)
            }
            assertContentEquals(originalImage, Files.readAllBytes(images.resolve("1.png")))
            assertContentEquals(originalImage, Files.readAllBytes(images.resolve("capture.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `retargeted source directory sharing the same COCO cannot change native input or published assets`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val sourceImage = Files.readAllBytes(f.source.resolve("original.png"))
            val sourceCoco = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            val authoring = Files.move(f.source.resolve("coco_annotations.json"), f.root.resolve("shared-coco.json"))
            val originalSource = Files.move(f.source, f.root.resolve("source-a"))
            val otherSource = Files.createDirectories(f.root.resolve("source-b"))
            val otherImage = BufferedImage(12, 10, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until otherImage.height) for (x in 0 until otherImage.width) otherImage.setRGB(x, y, 0x654321)
            try { assertTrue(ImageIO.write(otherImage, "png", otherSource.resolve("original.png").toFile())) }
            finally { otherImage.flush() }
            val otherBytes = Files.readAllBytes(otherSource.resolve("original.png"))
            TestFileLinks.createSymbolicLink(originalSource.resolve("coco_annotations.json"), authoring)
            TestFileLinks.createSymbolicLink(otherSource.resolve("coco_annotations.json"), authoring)
            TestFileLinks.createSymbolicLink(f.source, originalSource)
            assertTrue(Files.isSameFile(originalSource.resolve("coco_annotations.json"), otherSource.resolve("coco_annotations.json")))
            f.service.load(f.root.toString(), "ok_templates")
            var switched = false
            var rendered = false
            f.service.templateRenderer = TemplateRenderer { request ->
                rendered = true
                assertEquals(originalSource.toRealPath(), request.sourceDirectory)
                assertEquals(mapOf("7" to templateSourceHash(sourceImage)), request.sourceHashes)
                TestTemplateRenderer.render(request)
            }
            val error = assertFailsWith<IllegalStateException>(format.name) {
                f.service.saveToAssets(f.assets.toString(), false, null, format) { _, _ ->
                    if (!switched) {
                        switched = true
                        Files.delete(f.source)
                        TestFileLinks.createSymbolicLink(f.source, otherSource)
                    }
                }
            }
            assertTrue(switched)
            assertTrue(rendered, "the native input stays bound to the original image directory")
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportSourceChanged"), error.message)
            assertEquals(otherSource.toRealPath(), f.source.toRealPath())
            assertEquals("old packed", Files.readString(f.assets.resolve("images/old.png")))
            assertEquals("old coco", Files.readString(f.assets.resolve("coco_annotations.json")))
            assertEquals("old split", Files.readString(f.assets.resolve("templates/old_12x10_0_0.png")))
            assertContentEquals(sourceCoco, Files.readAllBytes(authoring))
            assertContentEquals(sourceImage, Files.readAllBytes(originalSource.resolve("original.png")))
            assertContentEquals(otherBytes, Files.readAllBytes(otherSource.resolve("original.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `Packed direct and UI reservations protect linked images without deleting shared files during cleanup`() {
        for (preReserved in listOf(false, true)) {
            val f = fixture()
            val input = f.source.resolve("original.png").toFile()
            val sourceImage = Files.readAllBytes(input.toPath())
            val shared = Files.move(f.assets.resolve("images"), f.root.resolve("shared-images"))
            Files.writeString(shared.resolve("notes.txt"), "shared data")
            TestFileLinks.createSymbolicLink(f.assets.resolve("images"), shared)
            val importer = CocoAnnotationData()
            val holder = TemplatePublishReservationHolder()
            var reservation: TemplateExportReservation? = null
            var checked = false
            f.service.templateRenderer = TestTemplateRenderer
            try {
                if (preReserved) {
                    val plan = TemplatePublishPlan(f.root, "assets", null, TemplateExportFormat.PACKED, "ok_templates")
                    holder.reserve(plan)
                    assertTrue(holder.covers(plan))
                    assertEquals(0, importer.importImages(listOf(input), shared.toFile()), "UI preparation reserves the physical images directory")
                    reservation = holder.take()
                }
                f.service.saveToAssets(f.assets.toString(), false, null, TemplateExportFormat.PACKED,
                    expectedEnumRevision = null, reservation = reservation, beforeCommit = {
                        checked = true
                        assertEquals(0, importer.importImages(listOf(input), shared.toFile()))
                        assertFalse(Files.exists(shared.resolve("1.png")))
                        assertEquals(1, importer.importImages(listOf(input), f.source.toFile()), "a sibling source directory remains writable")
                    }) { _, _ -> }
            } finally {
                reservation?.close()
                holder.close()
            }
            assertTrue(checked)
            assertTrue(Files.isDirectory(f.assets.resolve("images"), NOFOLLOW_LINKS))
            assertFalse(Files.isSymbolicLink(f.assets.resolve("images")))
            assertContentEquals(sourceImage, Files.readAllBytes(f.assets.resolve("images/0.png")))
            assertEquals("old packed", Files.readString(shared.resolve("old.png")))
            assertEquals("shared data", Files.readString(shared.resolve("notes.txt")))
            assertContentEquals(sourceImage, Files.readAllBytes(f.source.resolve("1.png")))
            assertEquals(1, importer.importImages(listOf(input), shared.toFile()), "the physical reservation is released after cleanup")
            assertContentEquals(sourceImage, Files.readAllBytes(shared.resolve("1.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `both formats check rendered source bytes after the final callback and accept identical replacements`() {
        for (format in TemplateExportFormat.entries) for (replacement in listOf("changed", "same", "directory")) {
            val f = fixture()
            val original = f.source.resolve("original.png")
            val sourceBytes = Files.readAllBytes(original)
            val authoring = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
            val alternate = BufferedImage(12, 10, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until alternate.height) for (x in 0 until alternate.width) alternate.setRGB(x, y, 0x654321)
            val alternateFile = f.root.resolve("replacement.png")
            try { assertTrue(ImageIO.write(alternate, "png", alternateFile.toFile())) }
            finally { alternate.flush() }
            val alternateBytes = Files.readAllBytes(alternateFile)
            val enum = Files.writeString(f.root.resolve("Labels.py"), "old enum")
            var nativeName = ""
            var nativeBytes = byteArrayOf()
            var changed = false
            f.service.templateRenderer = TemplateRenderer { request ->
                TestTemplateRenderer.render(request).also { files ->
                    nativeName = files.single { it.endsWith(".png") }
                    nativeBytes = Files.readAllBytes(request.outputDirectory.resolve(nativeName))
                }
            }
            fun publish() = f.service.saveToAssets(f.assets.toString(), true, enum.toString(), format,
                expectedEnumRevision = readTemplateFileRevision(enum), enumClassName = "Labels", beforeCommit = {
                    changed = true
                    if (replacement == "directory") {
                        Files.delete(original)
                        Files.createDirectory(original)
                    } else Files.write(original, if (replacement == "changed") alternateBytes else sourceBytes)
                }) { _, _ -> }
            if (replacement == "same") {
                publish()
                val output = if (format == TemplateExportFormat.PACKED) nativeName else "templates/$nativeName"
                assertContentEquals(nativeBytes, Files.readAllBytes(f.assets.resolve(output)))
            } else {
                val error = assertFailsWith<IllegalStateException>("$format/$replacement") { publish() }
                assertEquals(OkScriptToolkitBundle.message("templateAsset.exportSourceChanged"), error.message)
                assertEquals("old packed", Files.readString(f.assets.resolve("images/old.png")))
                assertEquals("old coco", Files.readString(f.assets.resolve("coco_annotations.json")))
                assertEquals("old split", Files.readString(f.assets.resolve("templates/old_12x10_0_0.png")))
                assertEquals("old enum", Files.readString(enum))
            }
            assertTrue(changed)
            if (replacement == "directory") assertTrue(Files.isDirectory(original))
            else assertContentEquals(if (replacement == "changed") alternateBytes else sourceBytes, Files.readAllBytes(original))
            assertContentEquals(authoring, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `unchanged Split output still checks source content after the final callback`() {
        val f = fixture()
        f.service.templateRenderer = TestTemplateRenderer
        f.service.saveToAssets(f.assets.toString(), false, null, TemplateExportFormat.SPLIT) { _, _ -> }
        val crop = f.assets.resolve("templates/button_12x10_2_3.png")
        val retained = readTemplateFileRevision(crop)
        val source = f.source.resolve("original.png")
        val modified = Files.getLastModifiedTime(source)
        val external = Files.readAllBytes(source).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        var callbacks = 0
        val failure = assertFailsWith<IllegalStateException> {
            f.service.saveToAssets(f.assets.toString(), false, null, TemplateExportFormat.SPLIT,
                expectedEnumRevision = null, beforeCommit = {
                    callbacks++
                    Files.walk(f.root).use { paths ->
                        assertFalse(paths.anyMatch { it.fileName.toString().startsWith(".ok-toolkit-publish-") })
                    }
                    Files.write(source, external)
                    Files.setLastModifiedTime(source, modified)
                }) { _, _ -> }
        }
        assertEquals(OkScriptToolkitBundle.message("templateAsset.exportSourceChanged"), failure.message)
        assertEquals(1, callbacks)
        assertEquals(retained, readTemplateFileRevision(crop))
        assertContentEquals(external, Files.readAllBytes(source))
        assertEquals(modified, Files.getLastModifiedTime(source))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `loading another image directory sharing the same physical COCO keeps the original export snapshot`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val original = Files.readAllBytes(f.source.resolve("original.png"))
            val authoring = Files.move(f.source.resolve("coco_annotations.json"), f.root.resolve("shared-coco.json"))
            val authoringBytes = Files.readAllBytes(authoring)
            val otherRoot = Files.createDirectories(f.root.resolve("other-project"))
            val otherSource = Files.createDirectories(otherRoot.resolve("ok_templates"))
            Files.write(otherSource.resolve("original.png"), original)
            Files.write(otherSource.resolve("b-only.png"), original)
            TestFileLinks.createSymbolicLink(f.source.resolve("coco_annotations.json"), authoring)
            TestFileLinks.createSymbolicLink(otherSource.resolve("coco_annotations.json"), authoring)
            assertTrue(Files.isSameFile(f.source.resolve("coco_annotations.json"), otherSource.resolve("coco_annotations.json")))
            f.service.load(f.root.toString(), "ok_templates")
            f.service.templateRenderer = TestTemplateRenderer
            var switched = false
            f.service.saveToAssets(f.assets.toString(), false, null, format) { _, _ ->
                if (!switched) {
                    switched = true
                    f.service.load(otherRoot.toString(), "ok_templates")
                    f.service.addImageEntry("b-only.png", 12, 10)
                }
            }
            assertTrue(switched)
            assertEquals(otherSource.resolve("coco_annotations.json"), f.service.annotationFile)
            assertEquals(listOf("original.png", "b-only.png"), f.service.data.images.map { it.fileName })
            if (format == TemplateExportFormat.PACKED) assertContentEquals(original, Files.readAllBytes(f.assets.resolve("images/0.png")))
            else assertTrue(Files.isRegularFile(f.assets.resolve("templates/button_12x10_2_3.png")))
            assertContentEquals(authoringBytes, Files.readAllBytes(authoring))
            assertContentEquals(original, Files.readAllBytes(f.source.resolve("original.png")))
            assertContentEquals(original, Files.readAllBytes(otherSource.resolve("b-only.png")))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `native BMP and JPEG files named png cannot replace either published format or enums`() {
        for (format in TemplateExportFormat.entries) for (encoding in listOf("BMP", "JPEG")) {
            val f = fixture()
            val sourceImage = Files.readAllBytes(f.source.resolve("original.png"))
            val enum = Files.writeString(f.root.resolve("Labels.py"), "old enum")
            var beforeCommit = false
            f.service.templateRenderer = TemplateRenderer { request ->
                TestTemplateRenderer.render(request).also { files ->
                    for (name in files.filter { it.endsWith(".png") }) {
                        val file = request.outputDirectory.resolve(name).toFile()
                        val image = checkNotNull(ImageIO.read(file))
                        try { assertTrue(ImageIO.write(image, encoding, file)) } finally { image.flush() }
                    }
                }
            }
            assertFailsWith<IllegalArgumentException>("$format/$encoding") {
                f.service.saveToAssets(f.assets.toString(), true, enum.toString(), format,
                    expectedEnumRevision = readTemplateFileRevision(enum), beforeCommit = { beforeCommit = true }) { _, _ -> }
            }
            assertFalse(beforeCommit)
            assertEquals("old packed", Files.readString(f.assets.resolve("images/old.png")))
            assertEquals("old coco", Files.readString(f.assets.resolve("coco_annotations.json")))
            assertEquals("old split", Files.readString(f.assets.resolve("templates/old_12x10_0_0.png")))
            assertEquals("old enum", Files.readString(enum))
            assertContentEquals(sourceImage, Files.readAllBytes(f.source.resolve("original.png")))
            assertNoTemplateStaging(f.root)
        }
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
            assertFalse(Files.exists(request.outputDirectory.parent.resolve("validation")))
            assertEquals(emptyList(), Files.list(request.outputDirectory.parent).use { it.toList() },
                "only the native renderer should create crop files")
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

    @Test
    fun `Split annotation reference edits use the same normalized bbox in validation and native input`() {
        for (change in listOf("category", "image")) {
            val f = fixture()
            val text = Files.readString(f.source.resolve("coco_annotations.json")).replace("[2,3,4,2]", "[0.5,1,2,2]")
            val data = CocoAnnotationData.parseCoco(json.readTree(text))
            val name = if (change == "category") {
                data.categories += CocoCategory(10, "renamed")
                data.annotations[0] = data.annotations[0].copy(categoryId = 10)
                "renamed"
            } else {
                Files.copy(f.source.resolve("original.png"), f.source.resolve("alternate.png"))
                data.images += CocoImage(11, "alternate.png", 12, 10)
                data.annotations[0] = data.annotations[0].copy(imageId = 11)
                "button"
            }
            var rendered = false
            SplitTemplateExport.export(data, f.source, f.assets, sourceText = text, renderer = TemplateRenderer { request ->
                rendered = true
                assertEquals(listOf(1, 1, 2, 2), request.data.path("annotations")[0].path("bbox").map { it.asInt() })
                assertTrue(request.data.path("annotations")[0].path("bbox").all { it.isIntegralNumber })
                TestTemplateRenderer.render(request)
            })
            assertTrue(rendered)
            assertTrue(Files.isRegularFile(f.assets.resolve("templates/${name}_12x10_1_1.png")))
            assertNoTemplateStaging(f.root)
        }
    }
}
