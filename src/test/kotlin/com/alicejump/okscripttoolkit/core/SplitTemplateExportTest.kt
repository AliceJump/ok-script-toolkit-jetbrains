package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.TestFileLinks.createSymbolicLink as symbolicLink
import com.alicejump.okscripttoolkit.TestJpegImages
import com.alicejump.okscripttoolkit.assertNoTemplateStaging
import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.intellij.openapi.project.Project
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SplitTemplateExportTest {
    private data class Fixture(val root: Path, val source: Path, val assets: Path, val data: CocoData, val image: BufferedImage)

    private fun fixture(): Fixture {
        val root = TestTmp.create("split-export").toPath()
        val source = Files.createDirectories(root.resolve("ok_templates"))
        val image = BufferedImage(12, 10, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 10) for (x in 0 until 12) image.setRGB(x, y, (80 shl 24) or (x * 17 shl 16) or (y * 21 shl 8) or 73)
        ImageIO.write(image, "png", source.resolve("source.png").toFile())
        val data = CocoData(mutableListOf(CocoImage(1, "source.png", 100, 100)),
            mutableListOf(CocoAnnotation(1, 1, 1, intArrayOf(2, 3, 4, 2), 8)),
            mutableListOf(CocoCategory(1, "保存_1920x1080_按钮")))
        Files.writeString(source.resolve("coco_annotations.json"), CocoAnnotationData.serializeCoco(data).toPrettyString())
        return Fixture(root, source, root.resolve("assets"), data, image)
    }

    private fun changeSourceCrop(f: Fixture) {
        f.image.setRGB(2, 3, 0xffef3210.toInt())
        check(ImageIO.write(f.image, "png", f.source.resolve("source.png").toFile()))
    }

    private fun pngChunk(type: String, content: ByteArray): ByteArray = ByteArrayOutputStream().use { bytes ->
        val body = type.toByteArray(Charsets.US_ASCII) + content
        val checksum = CRC32().also { it.update(body) }
        DataOutputStream(bytes).use { output ->
            output.writeInt(content.size)
            output.write(body)
            output.writeInt(checksum.value.toInt())
        }
        bytes.toByteArray()
    }

    @Test
    fun `JPEG pixel corruption stops Split export while harmless warnings preserve the original pixels`() {
        val f = fixture()
        val enumFile = f.assets.resolve("Labels.py")
        val writeEnum: (Path, List<String>) -> Unit = { file, _ -> Files.writeString(file, "generated enum"); Unit }
        SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile, writeEnum = writeEnum, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val oldCrop = Files.list(output).use { it.toList().single() }
        val oldBytes = Files.readAllBytes(oldCrop)
        val source = f.source.resolve("source.jpg")
        val valid = TestJpegImages.valid()
        f.data.images[0] = CocoImage(1, "source.jpg", TestJpegImages.WIDTH, TestJpegImages.HEIGHT)
        for ((case, bytes) in TestJpegImages.damaged(valid)) {
            // ImageIO returns a BufferedImage despite these pixel/marker failures.
            val permissive = assertNotNull(ImageIO.read(ByteArrayInputStream(bytes)), case)
            permissive.flush()
            Files.write(source, bytes)
            val error = assertFailsWith<IllegalArgumentException>(case) {
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile, writeEnum = writeEnum, renderer = TestTemplateRenderer)
            }
            assertTrue(error.message.orEmpty().contains("Corrupt JPEG data:"), "keep the concrete JPEG diagnostic visible: $case")
            assertContentEquals(oldBytes, Files.readAllBytes(oldCrop), case)
            assertEquals(listOf(oldCrop), Files.list(output).use { it.toList() }, case)
            assertEquals("generated enum", Files.readString(enumFile), case)
            assertContentEquals(bytes, Files.readAllBytes(source), case)
            assertNoTemplateStaging(f.root)
        }
        val expected = assertNotNull(ImageIO.read(ByteArrayInputStream(valid)))
        try {
            for ((case, bytes) in TestJpegImages.accepted(valid)) {
                Files.write(source, bytes)
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile, writeEnum = writeEnum, renderer = TestTemplateRenderer)
                val crop = assertNotNull(ImageIO.read(output.resolve("保存_1920x1080_按钮_64x48_2_3.png").toFile()))
                try {
                    assertEquals(4 to 2, crop.width to crop.height, case)
                    assertContentEquals(expected.getRGB(2, 3, 4, 2, null, 0, 4), crop.getRGB(0, 0, 4, 2, null, 0, 4), case)
                } finally { crop.flush() }
                assertNoTemplateStaging(f.root)
            }
        } finally { expected.flush() }
    }

    private fun samplePng(color: Int, depth: Int, pixels: List<IntArray>, transparent: IntArray? = null, palette: IntArray? = null): ByteArray {
        val header = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(pixels.size); output.writeInt(1)
                output.write(byteArrayOf(depth.toByte(), color.toByte(), 0, 0, 0))
            }
            bytes.toByteArray()
        }
        val compressed = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(DeflaterOutputStream(bytes)).use { output ->
                output.writeByte(0)
                for (pixel in pixels) for (sample in pixel) {
                    if (depth == 16) output.writeShort(sample) else output.writeByte(sample)
                }
            }
            bytes.toByteArray()
        }
        val transparency = transparent?.let { samples ->
            ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { output ->
                    for (sample in samples) if (color == 3) output.writeByte(sample) else output.writeShort(sample)
                }
                pngChunk("tRNS", bytes.toByteArray())
            }
        } ?: byteArrayOf()
        return byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10) + pngChunk("IHDR", header) +
            (palette?.let { pngChunk("PLTE", it.map(Int::toByte).toByteArray()) } ?: byteArrayOf()) +
            transparency + pngChunk("IDAT", compressed) + pngChunk("IEND", byteArrayOf())
    }

    @Test
    fun `split RGB pixels match cv2 for grayscale sixteen-bit and transparent PNG sources`() {
        data class Sample(val name: String, val color: Int, val depth: Int, val pixels: List<IntArray>, val expected: List<Int>,
            val transparent: IntArray? = null, val palette: IntArray? = null)
        val gray8 = listOf(0, 1, 16, 64, 128, 192, 255)
        val gray16 = listOf(0, 128, 129, 255, 256, 4096, 16384, 32768, 49152, 65535)
        val rgb8 = listOf(intArrayOf(12, 34, 56), intArrayOf(64, 128, 192), intArrayOf(255, 1, 129))
        val rgb16 = listOf(intArrayOf(129, 255, 32768), intArrayOf(4096, 16384, 49152), intArrayOf(65535, 256, 128))
        val expectedRgb8 = listOf(0x0c2238, 0x4080c0, 0xff0181)
        val expectedRgb16 = listOf(0x000080, 0x1040c0, 0xff0100)
        // Expected channel values were independently checked with cv2.imread(IMREAD_COLOR).
        val samples = listOf(
            Sample("gray8", 0, 8, gray8.map { intArrayOf(it) }, listOf(0, 0x010101, 0x101010, 0x404040, 0x808080, 0xc0c0c0, 0xffffff)),
            Sample("gray16", 0, 16, gray16.map { intArrayOf(it) }, listOf(0, 0, 0, 0, 0x010101, 0x101010, 0x404040, 0x808080, 0xc0c0c0, 0xffffff)),
            Sample("rgb16", 2, 16, rgb16, expectedRgb16),
            Sample("rgb8_trns", 2, 8, rgb8, expectedRgb8, rgb8.first()),
            Sample("rgb16_trns", 2, 16, rgb16, expectedRgb16, rgb16.first()),
            Sample("gray8_trns", 0, 8, listOf(intArrayOf(64), intArrayOf(128), intArrayOf(192)),
                listOf(0x404040, 0x808080, 0xc0c0c0), intArrayOf(64)),
            Sample("gray16_trns", 0, 16, listOf(intArrayOf(16384), intArrayOf(129), intArrayOf(49152)),
                listOf(0x404040, 0, 0xc0c0c0), intArrayOf(16384)),
            Sample("palette_trns", 3, 8, listOf(intArrayOf(0), intArrayOf(1), intArrayOf(2)), expectedRgb8,
                intArrayOf(0, 127, 255), rgb8.flatMap { it.toList() }.toIntArray()),
            Sample("rgba16", 6, 16, rgb16.mapIndexed { index, values -> values + intArrayOf(listOf(0, 32768, 65535)[index]) }, expectedRgb16),
        )
        for (sample in samples) {
            val f = fixture()
            Files.write(f.source.resolve("source.png"), samplePng(sample.color, sample.depth, sample.pixels, sample.transparent, sample.palette))
            f.data.categories[0] = CocoCategory(1, sample.name)
            f.data.annotations[0] = CocoAnnotation(1, 1, 1, intArrayOf(0, 0, sample.pixels.size, 1), sample.pixels.size)
            SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
            val output = f.assets.resolve("templates/${sample.name}_${sample.pixels.size}x1_0_0.png")
            val crop = ImageIO.read(output.toFile())
            assertEquals(sample.expected, (0 until crop.width).map { crop.getRGB(it, 0) and 0xffffff }, sample.name)
        }
    }

    @Test
    fun `damaged source pixels cannot be republished or replace old Split output and enum`() {
        for (fault in listOf("crc", "zlib", "trailer")) {
            val f = fixture()
            val source = f.source.resolve("source.png")
            val valid = Files.readAllBytes(source)
            val idat = valid.indices.first { index -> index + 4 <= valid.size &&
                valid.copyOfRange(index, index + 4).contentEquals("IDAT".toByteArray()) }
            val length = ByteBuffer.wrap(valid, idat - 4, 4).int
            val payload = valid.copyOfRange(idat + 4, idat + 4 + length)
            val damaged = when (fault) {
                "crc" -> valid.copyOf().also { it[idat + 4 + length] = (it[idat + 4 + length].toInt() xor 1).toByte() }
                else -> valid.copyOfRange(0, idat - 4) + pngChunk("IDAT",
                    if (fault == "trailer") payload.copyOf(payload.size - 4) else payload.also { it[0] = 0 }) +
                    valid.copyOfRange(idat + 8 + length, valid.size)
            }
            Files.write(source, damaged)
            val output = Files.createDirectories(f.assets.resolve("templates"))
            val old = Files.writeString(output.resolve("old_12x10_0_0.png"), "old crop")
            val enum = Files.writeString(f.assets.resolve("Labels.py"), "old enum")
            var enumWritten = false
            var committing = false
            val error = assertFailsWith<IllegalArgumentException>(fault) {
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enum,
                    writeEnum = { _, _ -> enumWritten = true }, expectedEnumRevision = readTemplateFileRevision(enum),
                    beforeCommit = { committing = true }, renderer = TestTemplateRenderer)
            }
            assertTrue(error.message.orEmpty().contains("source.png"), fault)
            assertFalse(enumWritten, fault)
            assertFalse(committing, fault)
            assertEquals("old crop", Files.readString(old), fault)
            assertEquals("old enum", Files.readString(enum), fault)
            assertEquals(listOf(old), Files.list(output).use { it.toList() }, fault)
            assertContentEquals(damaged, Files.readAllBytes(source), fault)
            Files.write(source, valid)
            SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
            assertFalse(Files.exists(old), "a rejected source releases the publication lock")
        }
    }

    @Test
    fun `split produces original-name crops with actual dimensions and keeps authoring and packed assets`() {
        val f = fixture()
        val sourceBytes = Files.readAllBytes(f.source.resolve("coco_annotations.json"))
        Files.createDirectories(f.assets.resolve("images"))
        Files.writeString(f.assets.resolve("coco_annotations.json"), "old packed source")
        Files.writeString(f.assets.resolve("images/1.png"), "old atlas")
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val png = f.assets.resolve("templates/保存_1920x1080_按钮_12x10_2_3.png")
        assertTrue(Files.isRegularFile(png))
        val crop = ImageIO.read(png.toFile())
        assertEquals(4 to 2, crop.width to crop.height)
        for (y in 0 until 2) for (x in 0 until 4) assertEquals(f.image.getRGB(x + 2, y + 3) and 0xffffff, crop.getRGB(x, y) and 0xffffff)
        assertContentEquals(sourceBytes, Files.readAllBytes(f.source.resolve("coco_annotations.json")))
        assertEquals("old packed source", Files.readString(f.assets.resolve("coco_annotations.json")))
        assertEquals("old atlas", Files.readString(f.assets.resolve("images/1.png")))
        assertEquals(1L, Files.list(f.assets.resolve("templates")).use { it.count() })
    }

    @Test
    fun `decimal coordinates use Python ties-to-even at both endpoints`() {
        val f = fixture()
        f.data.annotations[0] = CocoAnnotation(1, 1, 1, intArrayOf(3, 4, 3, 3), 9)
        val source = """{"annotations":[{"id":1,"image_id":1,"category_id":1,"bbox":[2.5,3.5,2.5,2.5]}]}"""
        SplitTemplateExport.export(f.data, f.source, f.assets, source, renderer = TestTemplateRenderer)
        val crop = ImageIO.read(f.assets.resolve("templates/保存_1920x1080_按钮_12x10_2_4.png").toFile())
        assertEquals(3 to 2, crop.width to crop.height)
    }

    @Test
    fun `box features are white and identical repeated annotations are deduplicated`() {
        val f = fixture()
        f.data.categories[0] = CocoCategory(1, "box_area")
        f.data.annotations += f.data.annotations.first().copy(id = 2)
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val files = Files.list(f.assets.resolve("templates")).use { it.toList() }
        assertEquals(1, files.size)
        val crop = ImageIO.read(files.single().toFile())
        for (y in 0 until crop.height) for (x in 0 until crop.width) assertEquals(0xffffff, crop.getRGB(x, y) and 0xffffff)
    }

    @Test
    fun `duplicate RGB validation ignores alpha but rejects changed pixels and dimensions without replacing output`() {
        val f = fixture()
        // Warm dimension-only validation before this source needs actual pixels for duplicate comparison.
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val other = BufferedImage(12, 10, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until 10) for (x in 0 until 12) other.setRGB(x, y, (200 shl 24) or (f.image.getRGB(x, y) and 0xffffff))
        val otherSource = f.source.resolve("other.png")
        ImageIO.write(other, "png", otherSource.toFile())
        f.data.images += CocoImage(2, "other.png", 12, 10)
        f.data.annotations += f.data.annotations.first().copy(id = 2, imageId = 2)
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val file = Files.list(output).use { it.toList().single() }
        val original = Files.readAllBytes(file)
        other.setRGB(2, 3, other.getRGB(2, 3) xor 1)
        ImageIO.write(other, "png", otherSource.toFile())
        assertFailsWith<IllegalArgumentException> {
            SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        }
        assertContentEquals(original, Files.readAllBytes(file))
        f.data.categories[0] = CocoCategory(1, "box_area")
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val box = output.resolve("box_area_12x10_2_3.png")
        val boxBytes = Files.readAllBytes(box)
        f.data.annotations[1] = f.data.annotations[1].copy(bbox = intArrayOf(2, 3, 5, 2))
        assertFailsWith<IllegalArgumentException> {
            SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        }
        assertContentEquals(boxBytes, Files.readAllBytes(box))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `invalid names geometry duplicates and casefold collisions leave old output untouched`() {
        for (fault in listOf("name", "geometry", "duplicate", "casefold")) {
            val f = fixture()
            val output = Files.createDirectories(f.assets.resolve("templates"))
            val old = output.resolve("old_12x10_0_0.png")
            Files.writeString(old, "old contents")
            when (fault) {
                "name" -> f.data.categories[0] = CocoCategory(1, "CON.label")
                "geometry" -> f.data.annotations[0] = f.data.annotations[0].copy(bbox = intArrayOf(11, 1, 5, 1))
                "duplicate" -> f.data.annotations += f.data.annotations.first().copy(id = 2, bbox = intArrayOf(1, 1, 2, 2))
                "casefold" -> {
                    f.data.categories[0] = CocoCategory(1, "ß")
                    f.data.categories += CocoCategory(2, "ss")
                    f.data.annotations += f.data.annotations.first().copy(id = 2, categoryId = 2)
                }
            }
            assertFailsWith<IllegalArgumentException>(fault) { SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer) }
            assertEquals("old contents", Files.readString(old), fault)
            assertEquals(1L, Files.list(output).use { it.count() }, fault)
        }
    }

    @Test
    fun `unknown files are refused while subdirectories survive a successful replacement`() {
        val f = fixture()
        val output = Files.createDirectories(f.assets.resolve("templates"))
        Files.createDirectories(output.resolve("notes"))
        Files.writeString(output.resolve("notes/keep.txt"), "keep")
        Files.writeString(output.resolve("old_12x10_0_0.png"), "old")
        val unknown = Files.writeString(output.resolve("README.txt"), "do not delete")
        assertFailsWith<IllegalArgumentException> { SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer) }
        assertEquals("do not delete", Files.readString(unknown))
        Files.delete(unknown)
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        assertEquals("keep", Files.readString(output.resolve("notes/keep.txt")))
        assertFalse(Files.exists(output.resolve("old_12x10_0_0.png")))
    }

    @Test
    fun `identical Split output skips installation but still runs rendering final callbacks and cancellation`() {
        for (cancel in listOf(false, true)) {
            val f = fixture()
            SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
            val crop = f.assets.resolve("templates/保存_1920x1080_按钮_12x10_2_3.png")
            val original = readTemplateFileRevision(crop)
            val cancelled = IllegalStateException("cancel unchanged export")
            var renders = 0
            var callbacks = 0
            var commits = 0
            val publish = {
                SplitTemplateExport.export(f.data, f.source, f.assets, expectedEnumRevision = null,
                    beforeCommit = {
                        callbacks++
                        Files.walk(f.root).use { paths ->
                            assertFalse(paths.anyMatch { it.fileName.toString().startsWith(".ok-toolkit-publish-") }, "unchanged crops need no installation workspace")
                        }
                        if (cancel) throw cancelled
                    },
                    fileOperations = SplitTemplateFileOperations(commit = { move, workspace ->
                        commits++
                        commitTemplateFile(move, workspace)
                    }), renderer = TemplateRenderer { request ->
                        renders++
                        TestTemplateRenderer.render(request)
                    })
            }
            if (cancel) assertTrue(assertFailsWith<IllegalStateException>(block = publish) === cancelled)
            else publish()
            assertEquals(1, renders)
            assertEquals(1, callbacks)
            assertEquals(0, commits)
            assertEquals(original, readTemplateFileRevision(crop), "retain the original identity, timestamp and exact bytes")
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `mixed Split export installs only changed crops and still removes stale files`() {
        val f = fixture()
        f.data.categories += CocoCategory(2, "box_region")
        f.data.annotations += CocoAnnotation(2, 1, 2, intArrayOf(2, 3, 4, 2), 8)
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val changedCrop = output.resolve("保存_1920x1080_按钮_12x10_2_3.png")
        val unchangedCrop = output.resolve("box_region_12x10_2_3.png")
        val original = readTemplateFileRevision(changedCrop)
        val retained = readTemplateFileRevision(unchangedCrop)
        val stale = Files.writeString(output.resolve("stale_12x10_0_0.png"), "stale crop")
        changeSourceCrop(f)
        val committed = mutableListOf<Path>()
        SplitTemplateExport.export(f.data, f.source, f.assets, expectedEnumRevision = null,
            fileOperations = SplitTemplateFileOperations(commit = { move, workspace ->
                committed.add(move.destination)
                commitTemplateFile(move, workspace)
            }), renderer = TestTemplateRenderer)
        assertEquals(setOf(changedCrop, stale), committed.toSet())
        assertTrue(readTemplateFileRevision(changedCrop) != original)
        assertEquals(retained, readTemplateFileRevision(unchangedCrop))
        assertFalse(Files.exists(stale))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `unchanged Split crops do not skip independent enum generation and installation`() {
        val f = fixture()
        val enum = f.root.resolve("Labels.py")
        SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enum,
            writeEnum = { file, _ -> Files.writeString(file, "old enum"); Unit }, renderer = TestTemplateRenderer)
        val crop = f.assets.resolve("templates/保存_1920x1080_按钮_12x10_2_3.png")
        val retained = readTemplateFileRevision(crop)
        val committed = mutableListOf<Path>()
        var generated = false
        SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enum,
            writeEnum = { file, names ->
                generated = true
                assertEquals(listOf("保存_1920x1080_按钮"), names)
                Files.writeString(file, "new enum")
                Unit
            }, expectedEnumRevision = readTemplateFileRevision(enum),
            fileOperations = SplitTemplateFileOperations(commit = { move, workspace ->
                committed.add(move.destination)
                commitTemplateFile(move, workspace)
            }), renderer = TestTemplateRenderer)
        assertTrue(generated)
        assertEquals(listOf(enum), committed)
        assertEquals("new enum", Files.readString(enum))
        assertEquals(retained, readTemplateFileRevision(crop))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `unchanged Split crops reject final callback edits with unchanged size and timestamp or replacement identity`() {
        for (replace in listOf(false, true)) {
            val f = fixture()
            SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
            val crop = f.assets.resolve("templates/保存_1920x1080_按钮_12x10_2_3.png")
            val original = Files.readAllBytes(crop)
            val modified = Files.getLastModifiedTime(crop)
            val external = if (replace) original else original.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            var callbacks = 0
            val error = assertFailsWith<IllegalStateException> {
                SplitTemplateExport.export(f.data, f.source, f.assets, expectedEnumRevision = null,
                    beforeCommit = {
                        callbacks++
                        if (replace) {
                            val replacement = Files.write(f.root.resolve("external.png"), external)
                            Files.setLastModifiedTime(replacement, modified)
                            Files.move(replacement, crop, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                        } else {
                            Files.write(crop, external)
                            Files.setLastModifiedTime(crop, modified)
                        }
                    }, fileOperations = SplitTemplateFileOperations(commit = { _, _ -> error("unchanged export must not install files") }),
                    renderer = TestTemplateRenderer)
            }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.splitOutputChanged"), error.message)
            assertEquals(1, callbacks)
            assertContentEquals(external, Files.readAllBytes(crop))
            assertEquals(modified, Files.getLastModifiedTime(crop))
            assertNoTemplateStaging(f.root)
        }
    }

    @Test
    fun `mixed Split commit rejects changed skipped files while preserving external edits and rolling back installed files`() {
        val f = fixture()
        f.data.categories += CocoCategory(2, "box_region")
        f.data.annotations += CocoAnnotation(2, 1, 2, intArrayOf(2, 3, 4, 2), 8)
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val changedCrop = output.resolve("保存_1920x1080_按钮_12x10_2_3.png")
        val unchangedCrop = output.resolve("box_region_12x10_2_3.png")
        val original = Files.readAllBytes(changedCrop)
        val unchanged = Files.readAllBytes(unchangedCrop)
        val modified = Files.getLastModifiedTime(unchangedCrop)
        val external = unchanged.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        changeSourceCrop(f)
        val committed = mutableListOf<Path>()
        val rolledBack = mutableListOf<Path>()
        val failure = assertFailsWith<TemplateExportRolledBackException> {
            SplitTemplateExport.export(f.data, f.source, f.assets, expectedEnumRevision = null,
                fileOperations = SplitTemplateFileOperations(commit = { move, workspace ->
                    committed.add(move.destination)
                    commitTemplateFile(move, workspace)
                    Files.write(unchangedCrop, external)
                    Files.setLastModifiedTime(unchangedCrop, modified)
                }, rollback = { move, workspace ->
                    rolledBack.add(move.destination)
                    rollbackTemplateFile(move, workspace)
                }), renderer = TestTemplateRenderer)
        }
        assertEquals(OkScriptToolkitBundle.message("templateAsset.splitOutputChanged"), failure.cause?.message)
        assertEquals(listOf(changedCrop), committed)
        assertEquals(listOf(changedCrop), rolledBack)
        assertContentEquals(original, Files.readAllBytes(changedCrop))
        assertContentEquals(external, Files.readAllBytes(unchangedCrop))
        assertEquals(modified, Files.getLastModifiedTime(unchangedCrop))
        assertEquals(listOf(changedCrop), failure.captures.map { it.file })
    }

    @Test
    fun `cancellation and enum commit failure preserve published templates`() {
        for (fault in listOf("cancel", "enum")) {
            val f = fixture()
            val output = Files.createDirectories(f.assets.resolve("templates"))
            val old = Files.writeString(output.resolve("old_12x10_0_0.png"), "old")
            val enum = f.assets.resolve("LabelEnum.py")
            if (fault == "cancel") Files.writeString(enum, "old enum")
            assertFailsWith<RuntimeException> {
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enum,
                    writeEnum = { file, labels -> Files.writeString(file, labels.joinToString("\n")) },
                    onProgress = { done, total ->
                        if (done == total) {
                            if (fault == "cancel") error("cancelled")
                            Files.createDirectory(enum)
                        }
                    }, renderer = TestTemplateRenderer)
            }
            assertEquals("old", Files.readString(old))
            assertEquals(listOf(old), Files.list(output).use { it.toList() })
            if (fault == "enum") assertTrue(Files.isDirectory(enum))
            else assertEquals("old enum", Files.readString(enum))
            SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
            assertFalse(Files.exists(old), "failure and cancellation must release the publication lock")
        }
    }

    @Test
    fun `enum creation removal and editing during staging preserve all external changes`() {
        for (fault in listOf("created", "removed", "edited")) {
            val f = fixture()
            val output = Files.createDirectories(f.assets.resolve("templates"))
            val old = Files.writeString(output.resolve("old_12x10_0_0.png"), "old crop")
            val enum = f.assets.resolve("Labels.py")
            if (fault != "created") Files.writeString(enum, "old enum")
            val failure = assertFailsWith<TemplateEnumRevisionChangedException> {
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enum, writeEnum = { file, _ ->
                    Files.writeString(file, "new generated enum")
                    if (fault == "removed") Files.delete(enum) else Files.writeString(enum, "external $fault enum")
                }, renderer = TestTemplateRenderer)
            }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportEnumChanged", enum), failure.message, fault)
            assertEquals("old crop", Files.readString(old), fault)
            assertEquals(listOf(old), Files.list(output).use { it.toList() }, fault)
            if (fault == "removed") assertFalse(Files.exists(enum))
            else assertEquals("external $fault enum", Files.readString(enum))
            assertNoTemplateStaging(f.root)
            SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enum,
                writeEnum = { file, _ -> Files.writeString(file, "recovered enum") }, renderer = TestTemplateRenderer)
            assertEquals("recovered enum", Files.readString(enum), "failed validation must release every publication resource")
        }
    }

    @Test
    fun `exclusive installs and restores preserve competing files and their backup sources`() {
        val f = fixture()
        val output = Files.createDirectories(f.assets.resolve("templates"))
        val staged = Files.writeString(output.resolve(".staged.tmp"), "completed new crop")
        val destination = output.resolve("new_12x10_0_0.png")
        assertFalse(Files.exists(destination))
        Files.writeString(destination, "external file after validation")
        assertFailsWith<IllegalStateException> { linkSplitFileWithoutReplacing(staged, destination) }
        assertEquals("external file after validation", Files.readString(destination))
        assertEquals("completed new crop", Files.readString(staged))
        val backup = Files.writeString(output.resolve(".backup.tmp"), "original crop")
        assertFailsWith<IllegalStateException> { linkSplitFileWithoutReplacing(backup, destination) }
        assertEquals("external file after validation", Files.readString(destination))
        assertEquals("original crop", Files.readString(backup), "failed restoration must keep the original recoverable")
        Files.delete(destination)
        linkSplitFileWithoutReplacing(staged, destination)
        assertEquals("completed new crop", Files.readString(destination))
    }

    @Test
    fun `backup rechecks the version actually captured and preserves any competing public entry`() {
        for (competingEntry in listOf(false, true)) {
            val f = fixture()
            val output = Files.createDirectories(f.assets.resolve("templates"))
            val destination = Files.writeString(output.resolve("old_12x10_0_0.png"), "original")
            val stage = Files.createDirectory(f.assets.resolve("stage"))
            val backup = stage.resolve("old.png")
            val staged = Files.writeString(stage.resolve("new.png"), "generated")
            val workspace = prepareTemplateFileWorkspace(output)
            val move = TemplateFileMove(destination, staged, backup, readTemplateFileRevision(destination), { IllegalStateException("changed") })
            assertFailsWith<IllegalStateException> {
                commitTemplateFile(move, workspace) { from, to ->
                    Files.writeString(from, "external version before backup")
                    Files.move(from, to)
                    if (competingEntry) Files.writeString(from, "another public version")
                }
            }
            assertTrue(move.hadOriginal)
            assertNull(move.installed)
            if (competingEntry) {
                assertFailsWith<IllegalStateException> { rollbackTemplateFile(move, workspace) }
                assertEquals("another public version", Files.readString(destination))
                assertEquals("external version before backup", Files.readString(backup))
            } else {
                rollbackTemplateFile(move, workspace)
                assertEquals("external version before backup", Files.readString(destination))
                assertFalse(Files.exists(backup))
            }
        }
    }

    @Test
    fun `rollback checks a quarantined entry and never unlinks a newer public replacement`() {
        for (beforeCapture in listOf(true, false)) {
            val f = fixture()
            val output = Files.createDirectories(f.assets.resolve("templates"))
            val destination = Files.writeString(output.resolve("old_12x10_0_0.png"), "original")
            val stage = Files.createDirectory(f.assets.resolve("stage"))
            val backup = stage.resolve("old.png")
            val staged = Files.writeString(stage.resolve("new.png"), "generated")
            val workspace = prepareTemplateFileWorkspace(output)
            val move = TemplateFileMove(destination, staged, backup, readTemplateFileRevision(destination), { IllegalStateException("changed") })
            commitTemplateFile(move, workspace)
            assertFailsWith<IllegalStateException> {
                rollbackTemplateFile(move, workspace) { from, to ->
                    if (beforeCapture) Files.writeString(from, "external rollback content")
                    Files.move(from, to)
                    if (!beforeCapture) Files.writeString(from, "external rollback content")
                }
            }
            assertEquals("external rollback content", Files.readString(destination))
            assertEquals("original", Files.readString(backup), "keep the original recoverable without replacing external edits")
        }
    }

    @Test
    fun `hard link preflight failure preserves output and normal workspaces do not confuse the strict loader`() {
        val f = fixture()
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        var sawStagingDirectory = false
        var sawNativeOutput = false
        SplitTemplateExport.export(f.data, f.source, f.assets, onProgress = { _, _ ->
            val stages = Files.list(output).use { entries ->
                entries.filter { it.fileName.toString().startsWith(".ok-toolkit-split-") }.toList()
            }
            for (stage in stages) {
                sawStagingDirectory = true
                assertEquals(output.toRealPath(), stage.parent.toRealPath(), "backups must stay on the output filesystem, including mount points")
                assertFalse(Files.exists(stage.resolve("validation")))
                if (Files.exists(stage.resolve("new"))) {
                    assertTrue(Files.isDirectory(stage.resolve("new")))
                    sawNativeOutput = true
                }
                assertEquals(setOf("保存_1920x1080_按钮"), RuntimeTemplateSources.loadSplit(output, f.root).keys)
            }
        }, renderer = TestTemplateRenderer)
        assertTrue(sawStagingDirectory, "the strict loader must ignore the live staging child directory")
        assertTrue(sawNativeOutput, "the strict loader must also ignore completed native output before commit")
        val original = Files.list(output).use { it.toList() }.single()
        val originalBytes = Files.readAllBytes(original)
        val error = assertFailsWith<IllegalStateException> {
            prepareTemplateFileWorkspace(output) { _, _ -> throw UnsupportedOperationException("hard links unavailable") }
        }
        assertEquals(OkScriptToolkitBundle.message("templateAsset.exportHardLinksUnavailable", output), error.message)
        assertEquals(listOf(original), Files.list(output).use { it.toList() })
        assertContentEquals(originalBytes, Files.readAllBytes(original))
        val workspace = prepareTemplateFileWorkspace(output)
        Files.writeString(workspace.resolve("incomplete.tmp"), "not a PNG")
        assertEquals(setOf("保存_1920x1080_按钮"), RuntimeTemplateSources.loadSplit(output, f.root).keys)
    }

    @Test
    fun `file revision survives own moves and links but detects same-metadata content edits`() {
        val f = fixture()
        val file = Files.writeString(f.root.resolve("Labels.py"), "old enum\n")
        val timestamp = java.nio.file.attribute.FileTime.fromMillis(1111111111000)
        Files.setLastModifiedTime(file, timestamp)
        val original = readTemplateFileRevision(file)
        val renamed = f.root.resolve("renamed.py")
        Files.move(file, renamed)
        assertEquals(original, readTemplateFileRevision(renamed))
        Files.createLink(file, renamed)
        assertEquals(original, readTemplateFileRevision(file))
        Files.writeString(file, "new enum\n")
        Files.setLastModifiedTime(file, timestamp)
        val edited = readTemplateFileRevision(file)
        assertTrue(original is TemplateFileRevision.Present && edited is TemplateFileRevision.Present)
        assertEquals(original.identity, edited.identity)
        assertEquals(original.size, edited.size)
        assertEquals(original.modified, edited.modified)
        assertTrue(original.sha256 != edited.sha256)
    }

    @Test
    fun `enum validation confirms disappearance between stat and open and retains permission failures`() {
        val f = fixture()
        val file = f.root.resolve("Labels.py")
        for (race in listOf("missing", "replacement", "unchanged", "permission", "unstable")) {
            Files.writeString(file, "approved enum")
            val expected = readTemplateFileRevision(file)
            var reads = 0
            val denied = java.nio.file.AccessDeniedException(file.toString())
            val inspect: (Path) -> TemplateFileRevision = { path ->
                reads++
                if (reads == 1) {
                    if (race == "permission") throw denied
                    if (race == "unstable") throw TemplateFileChangedDuringReadException(path)
                    if (race == "missing") Files.delete(path)
                    if (race == "replacement") Files.writeString(path, "replacement enum")
                    throw java.nio.file.NoSuchFileException(path.toString())
                }
                readTemplateFileRevision(path)
            }
            when (race) {
                "permission" -> assertTrue(assertFailsWith<java.nio.file.AccessDeniedException> { requireEnumRevision(file, expected, inspect) } === denied)
                "unchanged" -> requireEnumRevision(file, expected, inspect)
                else -> assertFailsWith<TemplateEnumRevisionChangedException> { requireEnumRevision(file, expected, inspect) }
            }
            assertEquals(if (race == "permission" || race == "unstable") 1 else 2, reads)
        }
        Files.deleteIfExists(file)
        Files.writeString(file, "approved enum")
        val expected = readTemplateFileRevision(file)
        Files.delete(file)
        Files.createDirectory(file)
        assertFailsWith<TemplateEnumRevisionChangedException> { requireEnumRevision(file, expected) }
        assertFailsWith<TemplateFileNotRegularException> { readTemplateFileSnapshot(file) }
    }

    @Test
    fun `review snapshot text and digest use the same bytes and missing has an empty snapshot`() {
        val f = fixture()
        val file = f.root.resolve("Labels.py")
        val missing = readTemplateFileSnapshot(file)
        assertContentEquals(byteArrayOf(), missing.bytes)
        assertEquals(TemplateFileRevision.Missing, missing.revision)
        val content = "class ApprovedLabels: 中文 = 'approved'\n".toByteArray(Charsets.UTF_8)
        Files.write(file, content)
        val snapshot = readTemplateFileSnapshot(file)
        assertContentEquals(content, snapshot.bytes)
        assertEquals(readTemplateFileRevision(file), snapshot.revision)
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(snapshot.bytes).joinToString("") { "%02x".format(it) }
        assertEquals(digest, (snapshot.revision as TemplateFileRevision.Present).sha256)
    }

    @Test
    fun `rollback leaves known special entries in place and reports captured directories without overwriting public replacements`() {
        for (race in listOf("directory", "captured-directory", "captured-with-public")) {
            val f = fixture()
            val destination = Files.writeString(f.root.resolve("Labels.py"), "original")
            val staged = Files.writeString(f.root.resolve("new.py"), "generated")
            val backup = f.root.resolve("old.py")
            val workspace = prepareTemplateFileWorkspace(f.root)
            val changed = IllegalStateException("changed during rollback")
            val move = TemplateFileMove(destination, staged, backup, readTemplateFileRevision(destination), { changed })
            commitTemplateFile(move, workspace)
            fun replace() {
                Files.delete(destination)
                Files.writeString(Files.createDirectory(destination).resolve("keep"), "external directory")
            }
            var captured: Path? = null
            val failure = if (race.startsWith("captured")) {
                assertFailsWith<IllegalStateException> {
                    rollbackTemplateFile(move, workspace, moveEntry = { from, to ->
                        replace()
                        captured = to
                        Files.move(from, to)
                        if (race == "captured-with-public") Files.writeString(Files.createDirectory(from).resolve("keep"), "newer public directory")
                    })
                }
            } else {
                replace()
                assertFailsWith<IllegalStateException> {
                    rollbackTemplateFile(move, workspace, moveEntry = { _, _ -> error("known special entries must not move") })
                }
            }
            assertEquals("original", Files.readString(backup))
            if (captured != null) {
                assertTrue(failure.message!!.contains(destination.toString()))
                assertTrue(failure.message!!.contains(captured.toString()))
                assertEquals("external directory", Files.readString(captured!!.resolve("keep")))
                if (race == "captured-with-public") assertEquals("newer public directory", Files.readString(destination.resolve("keep")))
                else assertFalse(Files.exists(destination))
            } else {
                assertTrue(failure === changed)
                assertEquals("external directory", Files.readString(destination.resolve("keep")))
            }
        }
    }

    @Test
    fun `rollback leaves a known symbolic link in place`() {
        val f = fixture()
        val destination = Files.writeString(f.root.resolve("Labels.py"), "original")
        val staged = Files.writeString(f.root.resolve("new.py"), "generated")
        // Probe only this link-specific case; directory races above must always execute.
        val probe = symbolicLink(f.root.resolve("link-probe"), staged)
        Files.delete(probe)
        val backup = f.root.resolve("old.py")
        val workspace = prepareTemplateFileWorkspace(f.root)
        val changed = IllegalStateException("changed during rollback")
        val move = TemplateFileMove(destination, staged, backup, readTemplateFileRevision(destination), { changed })
        commitTemplateFile(move, workspace)
        Files.delete(destination)
        symbolicLink(destination, staged)
        assertTrue(assertFailsWith<IllegalStateException> {
            rollbackTemplateFile(move, workspace, moveEntry = { _, _ -> error("a known link must not move") })
        } === changed)
        assertTrue(Files.isSymbolicLink(destination))
        assertEquals(staged, Files.readSymbolicLink(destination))
        assertEquals("original", Files.readString(backup))
    }

    @Test
    fun `rollback restores captured ordinary entries before propagating unreadable revision failures`() {
        val f = fixture()
        val destination = Files.writeString(f.root.resolve("Labels.py"), "original")
        val staged = Files.writeString(f.root.resolve("new.py"), "generated")
        val backup = f.root.resolve("old.py")
        val workspace = prepareTemplateFileWorkspace(f.root)
        val move = TemplateFileMove(destination, staged, backup, readTemplateFileRevision(destination), { IllegalStateException("changed") })
        commitTemplateFile(move, workspace)
        val denied = java.nio.file.AccessDeniedException(destination.toString())
        assertTrue(assertFailsWith<java.nio.file.AccessDeniedException> {
            rollbackTemplateFile(move, workspace, readRevision = { throw denied })
        } === denied)
        assertEquals("generated", Files.readString(destination))
        assertEquals("original", Files.readString(backup))
        assertEquals(0L, Files.list(workspace).use { it.count() })
    }

    @Test
    fun `Split export exposes the exact captured recovery location in its top level failure message`() {
        val f = fixture()
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val crop = Files.list(output).use { it.toList().single() }
        val original = Files.readAllBytes(crop)
        changeSourceCrop(f)
        val enumFile = Files.writeString(f.assets.resolve("Labels.py"), "original enum")
        val commitFailure = IllegalStateException("injected final enum failure")
        var quarantine: Path? = null
        var originalBackup: Path? = null
        val operations = SplitTemplateFileOperations(
            commit = { move, workspace ->
                if (move.destination == enumFile) throw commitFailure
                commitTemplateFile(move, workspace)
                if (move.destination == crop) originalBackup = move.backup
            },
            rollback = { move, workspace ->
                rollbackTemplateFile(move, workspace, moveEntry = { from, to ->
                    if (from == crop) {
                        // Replace only after rollback's NOFOLLOW precheck, before its actual capture.
                        Files.delete(from)
                        Files.writeString(Files.createDirectory(from).resolve("keep.txt"), "external directory content")
                        quarantine = to
                    }
                    Files.move(from, to)
                })
            },
        )
        val failure = assertFailsWith<IllegalStateException> {
            SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile,
                writeEnum = { file, _ -> Files.writeString(file, "generated enum"); Unit },
                expectedEnumRevision = readTemplateFileRevision(enumFile), fileOperations = operations, renderer = TestTemplateRenderer)
        }
        val captured = assertNotNull(quarantine, "the actual export must reach rollback's capture race")
        assertTrue(failure.cause === commitFailure)
        assertTrue(failure.message!!.contains(crop.toString()), "the UI only displays the top-level message")
        assertTrue(failure.message!!.contains(captured.toString()), "report the exact quarantine entry, not only its workspace")
        assertTrue(failure.suppressed.any { it.message?.contains(captured.toString()) == true })
        assertEquals("external directory content", Files.readString(captured.resolve("keep.txt")))
        assertContentEquals(original, Files.readAllBytes(assertNotNull(originalBackup)))
        assertEquals("original enum", Files.readString(enumFile))
        assertFalse(Files.exists(crop), "do not use a non-atomic directory restore over a concurrent public entry")
    }

    @Test
    fun `case only Split names install new casing and roll back to the original casing`() {
        for (insensitive in listOf(false, true)) for (fail in listOf(false, true)) {
            val f = fixture()
            f.data.categories[0] = CocoCategory(1, "Foo")
            val enumFile = f.assets.resolve("Labels.py")
            val writeEnum: (Path, List<String>) -> Unit = { file, names -> Files.writeString(file, names.joinToString("\n")); Unit }
            SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile, writeEnum = writeEnum, renderer = TestTemplateRenderer)
            val output = f.assets.resolve("templates")
            val oldFile = output.resolve("Foo_12x10_2_3.png")
            val newFile = output.resolve("foo_12x10_2_3.png")
            val original = Files.readAllBytes(oldFile)
            f.data.categories[0] = CocoCategory(1, "foo")
            val commitFailure = IllegalStateException("injected case-only enum failure")
            val operations = SplitTemplateFileOperations(
                commit = { move, workspace ->
                    if (fail && move.destination == enumFile) throw commitFailure
                    commitTemplateFile(move, workspace)
                },
                // Model only the OS's alias queries; all rendering and file mutations stay real.
                readExistingRevision = { file ->
                    readTemplateFileRevision(if (insensitive && file == newFile && !Files.exists(newFile) && Files.exists(oldFile)) oldFile else file)
                },
                sameExistingFile = { first, second ->
                    if (insensitive && first == oldFile && second == newFile && !Files.exists(newFile) && Files.exists(oldFile)) true
                    else Files.isSameFile(first, second)
                },
            )
            val publish = {
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile, writeEnum = writeEnum,
                    expectedEnumRevision = readTemplateFileRevision(enumFile), fileOperations = operations, renderer = TestTemplateRenderer)
            }
            if (fail) assertTrue(assertFailsWith<TemplateExportRolledBackException>(block = publish).cause === commitFailure)
            else publish()
            val expected = if (fail) oldFile else newFile
            assertEquals(listOf(expected.fileName.toString()), Files.list(output).use { entries -> entries.filter { !it.fileName.toString().startsWith(".ok-toolkit-") }.map { it.fileName.toString() }.toList() })
            assertContentEquals(original, Files.readAllBytes(expected))
            if (!fail) assertEquals(listOf(newFile.fileName.toString()), Files.list(output).use { entries -> entries.map { it.fileName.toString() }.toList() })
        }
    }

    @Test
    fun `failed Split export retains descriptor writes after quarantine inspection and restores old output`() {
        val f = fixture()
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val crop = Files.list(output).use { it.toList().single() }
        val original = Files.readAllBytes(crop)
        changeSourceCrop(f)
        val enumFile = Files.writeString(f.assets.resolve("Labels.py"), "original enum")
        val rejected = IllegalStateException("injected final enum failure")
        var writer: java.nio.channels.SeekableByteChannel? = null
        var wroteLate = false
        val operations = SplitTemplateFileOperations(
            commit = { move, workspace ->
                if (move.destination == enumFile) throw rejected
                commitTemplateFile(move, workspace)
                if (move.destination == crop) writer = Files.newByteChannel(crop, java.nio.file.StandardOpenOption.WRITE)
            },
            rollback = { move, workspace ->
                rollbackTemplateFile(move, workspace, readRevision = { file ->
                    val revision = readTemplateFileRevision(file)
                    if (move.destination == crop && file.fileName.toString().startsWith("rollback-")) {
                        val bytes = "late external descriptor write".toByteArray()
                        writer!!.position(0)
                        writer!!.write(java.nio.ByteBuffer.wrap(bytes))
                        writer!!.truncate(bytes.size.toLong())
                        wroteLate = true
                    }
                    revision
                })
            },
        )
        val failure = try {
            assertFailsWith<TemplateExportRolledBackException> {
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile,
                    writeEnum = { file, _ -> Files.writeString(file, "generated enum"); Unit },
                    expectedEnumRevision = readTemplateFileRevision(enumFile), fileOperations = operations, renderer = TestTemplateRenderer)
            }
        } finally { writer?.close() }
        assertTrue(wroteLate)
        assertTrue(failure.cause === rejected)
        val capture = failure.captures.single { it.file == crop }
        assertEquals("late external descriptor write", Files.readString(capture.captured))
        assertContentEquals(original, Files.readAllBytes(crop))
        assertEquals("original enum", Files.readString(enumFile))
        assertTrue(failure.message!!.contains(capture.captured.toString()))
        assertFalse(failure.message!!.contains("rollback was incomplete"))
    }

    @Test
    fun `final callback observes all prepared installs and original output before any capture`() {
        val f = fixture()
        val enumFile = f.root.resolve("Labels.py")
        val writeEnum: (Path, List<String>) -> Unit = { file, names -> Files.writeString(file, names.joinToString("\n")); Unit }
        SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile, writeEnum = writeEnum, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val oldCrop = Files.list(output).use { it.toList().single() }
        val original = Files.readAllBytes(oldCrop)
        changeSourceCrop(f)
        val originalEnum = Files.readAllBytes(enumFile)
        val rejected = IllegalStateException("fresh project configuration changed")
        var callbacks = 0
        assertTrue(assertFailsWith<IllegalStateException> {
            SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enumFile, writeEnum = writeEnum,
                expectedEnumRevision = readTemplateFileRevision(enumFile), beforeCommit = {
                    callbacks++
                    val prepared = listOf(output, f.root).flatMap { parent ->
                        Files.list(parent).use { entries -> entries.filter { it.fileName.toString().startsWith(".ok-toolkit-publish-") }.toList() }
                    }.flatMap { workspace -> Files.list(workspace).use { it.toList() } }
                    assertEquals(2, prepared.count { it.fileName.toString().startsWith(".ok-toolkit-install-") })
                    assertContentEquals(original, Files.readAllBytes(oldCrop))
                    assertContentEquals(originalEnum, Files.readAllBytes(enumFile))
                    throw rejected
                }, renderer = TestTemplateRenderer)
        } === rejected)
        assertEquals(1, callbacks)
        assertEquals(listOf(oldCrop), Files.list(output).use { it.toList() })
        assertContentEquals(original, Files.readAllBytes(oldCrop))
        assertContentEquals(originalEnum, Files.readAllBytes(enumFile))
        assertNoTemplateStaging(f.root)
    }

    @Test
    fun `commit entry and captured backup use confirmed revision conflicts without masking permissions`() {
        for (phase in listOf("entry", "backup")) for (permission in listOf(false, true)) {
            val f = fixture()
            val original = Files.writeString(f.root.resolve("Labels.py"), "approved enum")
            val stage = Files.createDirectory(f.root.resolve("stage"))
            val staged = Files.writeString(stage.resolve("new.py"), "generated enum")
            val backup = stage.resolve("old.py")
            val workspace = prepareTemplateFileWorkspace(f.root)
            val move = TemplateFileMove(original, staged, backup, readTemplateFileRevision(original), { TemplateEnumRevisionChangedException(original) })
            val inspectedPath = if (phase == "entry") original else backup
            var intercepted = false
            val denied = java.nio.file.AccessDeniedException(inspectedPath.toString())
            val inspect: (Path) -> TemplateFileRevision = { file ->
                if (file == inspectedPath && !intercepted) {
                    intercepted = true
                    if (permission) throw denied
                    if (phase == "entry") Files.delete(file) else Files.writeString(file, "external replacement enum")
                    throw java.nio.file.NoSuchFileException(file.toString())
                }
                readTemplateFileRevision(file)
            }
            if (permission) {
                assertTrue(assertFailsWith<java.nio.file.AccessDeniedException> {
                    commitTemplateFile(move, workspace, readRevision = inspect)
                } === denied)
            } else {
                assertEquals(original, assertFailsWith<TemplateEnumRevisionChangedException> {
                    commitTemplateFile(move, workspace, readRevision = inspect)
                }.file)
            }
            assertTrue(intercepted)
            rollbackTemplateFile(move, workspace)
            if (!permission && phase == "entry") assertFalse(Files.exists(original))
            else assertEquals(if (permission) "approved enum" else "external replacement enum", Files.readString(original))
        }
    }

    @Test
    fun `restoration preflight checks the original file even when the owned workspace supports links`() {
        val f = fixture()
        val output = Files.createDirectories(f.assets.resolve("templates"))
        val original = Files.writeString(output.resolve("old_12x10_0_0.png"), "original owner content")
        val before = readTemplateFileRevision(original)
        val workspace = prepareTemplateFileWorkspace(output)
        val failure = assertFailsWith<IllegalStateException> {
            probeTemplateFileRestoration(original, workspace) { source, _ ->
                assertEquals(original, source)
                throw java.nio.file.AccessDeniedException(source.toString())
            }
        }
        assertEquals(OkScriptToolkitBundle.message("templateAsset.exportHardLinksUnavailable", original), failure.message)
        assertEquals(before, readTemplateFileRevision(original))
        assertEquals(0L, Files.list(workspace).use { it.count() })
        probeTemplateFileRestoration(original, workspace)
        assertEquals(before, readTemplateFileRevision(original), "link/unlink only changes ctime, not the approved content version")
        assertEquals(0L, Files.list(workspace).use { it.count() })
    }

    @Test
    fun `final backup review keeps edits through retained descriptors without rolling back published output`() {
        val f = fixture()
        val output = Files.createDirectories(f.assets.resolve("templates"))
        val destination = Files.writeString(output.resolve("feature_12x10_0_0.png"), "original")
        val stage = Files.createDirectory(output.resolve("stage"))
        val backup = stage.resolve("old.png")
        val staged = Files.writeString(stage.resolve("new.png"), "published replacement")
        val workspace = prepareTemplateFileWorkspace(output)
        val move = TemplateFileMove(destination, staged, backup, readTemplateFileRevision(destination), { IllegalStateException("changed") })
        Files.newByteChannel(destination, java.nio.file.StandardOpenOption.WRITE).use { writer ->
            commitTemplateFile(move, workspace)
            val edited = "external update through old descriptor".toByteArray()
            writer.position(0)
            writer.write(java.nio.ByteBuffer.wrap(edited))
            writer.truncate(edited.size.toLong())
            val failure = assertFailsWith<PublishedTemplateBackupsChangedException> {
                verifyTemplateBackups(listOf(backup to move.expected), listOf(stage, workspace))
            }
            assertEquals(listOf(stage, workspace), failure.paths)
            assertEquals(listOf(backup.toString()), failure.details)
            assertEquals("external update through old descriptor", Files.readString(backup))
            assertEquals("published replacement", Files.readString(destination))
        }
    }

    @Test
    fun `late enum installation failure rolls back installed crops stale removals and the original enum`() {
        val f = fixture()
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        val output = f.assets.resolve("templates")
        val crop = output.resolve("保存_1920x1080_按钮_12x10_2_3.png")
        val originalCrop = Files.readAllBytes(crop)
        val stale = Files.writeString(output.resolve("stale_12x10_0_0.png"), "stale crop")
        val enum = Files.writeString(f.assets.resolve("Labels.py"), "original enum")
        f.data.categories[0] = CocoCategory(1, "replacement")
        val replacement = output.resolve("replacement_12x10_2_3.png")
        val rejected = IllegalStateException("injected enum commit failure")
        var reachedCommit = false
        val failure = assertFailsWith<TemplateExportRolledBackException> {
            SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = enum,
                writeEnum = { file, _ -> Files.writeString(file, "generated enum"); Unit },
                expectedEnumRevision = readTemplateFileRevision(enum),
                fileOperations = SplitTemplateFileOperations(commit = { move, workspace ->
                    if (move.destination == enum) {
                        assertTrue(Files.isRegularFile(replacement), "new PNG must be installed before the fault")
                        assertFalse(Files.exists(crop), "old crop must already be captured")
                        assertFalse(Files.exists(stale), "stale crop must already be captured")
                        reachedCommit = true
                        throw rejected
                    }
                    commitTemplateFile(move, workspace)
                }), renderer = TestTemplateRenderer)
        }
        assertTrue(reachedCommit)
        assertTrue(failure.cause === rejected)
        assertContentEquals(originalCrop, Files.readAllBytes(crop))
        assertEquals("stale crop", Files.readString(stale))
        assertEquals("original enum", Files.readString(enum))
        assertEquals(setOf(crop.fileName.toString(), stale.fileName.toString()), Files.list(output).use { entries ->
            entries.filter { !it.fileName.toString().startsWith(".ok-toolkit-") }.map { it.fileName.toString() }.toList().toSet()
        })
        assertTrue(failure.captures.any { it.file == replacement && Files.isRegularFile(it.captured) })
        assertFalse(Files.exists(replacement))
    }

    @Test
    fun `an explicit reservation spans threads and both formats until its owner closes it`() {
        val f = fixture()
        val enumFile = f.root.resolve("Labels.py")
        val reservation = TemplateExportLocks.reserve(f.assets, enumFile, listOf(f.assets.resolve("templates")))
        val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
        val service = TemplateAssetDataService(project).also { it.templateRenderer = TestTemplateRenderer }.also { it.load(f.root.toString(), "ok_templates") }
        try {
            for (format in TemplateExportFormat.entries) {
                val busy = assertFailsWith<IllegalStateException> {
                    service.saveToAssets(f.assets.toString(), true, enumFile.toString(), format) { _, _ -> error("must not render") }
                }
                assertTrue(reservation.keys.any { busy.message == OkScriptToolkitBundle.message("templateAsset.exportBusy", it) })
                CompletableFuture.runAsync {
                    service.saveToAssets(f.assets.toString(), true, enumFile.toString(), format,
                        expectedEnumRevision = readTemplateFileRevision(enumFile), enumClassName = "ApprovedLabels", reservation = reservation) { _, _ -> }
                }.get(10, TimeUnit.SECONDS)
                assertFailsWith<IllegalStateException> { TemplateExportLocks.reserve(f.assets, enumFile) }
            }
            val rejected = assertFailsWith<IllegalStateException> {
                TemplateExportLocks.withResources(f.root.resolve("unreserved"), reservation = reservation) { error("wrong target must not run") }
            }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportOptionsChanged"), rejected.message)
            TemplateExportLocks.withResources(f.root.resolve("unreserved")) { Unit }
        } finally { reservation.close(); reservation.close() }
        assertEquals(OkScriptToolkitBundle.message("templateAsset.exportOptionsChanged"), assertFailsWith<IllegalStateException> {
            TemplateExportLocks.withResources(f.assets, reservation = reservation) { error("closed owner must not run") }
        }.message)
        TemplateExportLocks.withResources(f.assets, enumFile) { Unit }
    }

    @Test
    fun `closing a borrowed reservation cannot unlock an active failed export`() {
        val f = fixture()
        val reservation = TemplateExportLocks.reserve(f.assets, additionalResources = listOf(f.assets.resolve("templates")))
        val rejected = IllegalStateException("injected final validation failure")
        val result = CompletableFuture.supplyAsync {
            runCatching {
                SplitTemplateExport.export(f.data, f.source, f.assets, expectedEnumRevision = null, reservation = reservation,
                    beforeCommit = {
                        reservation.close()
                        val busy = assertFailsWith<IllegalStateException> { TemplateExportLocks.reserve(f.assets) }
                        assertEquals(OkScriptToolkitBundle.message("templateAsset.exportBusy", resolveTemplatePhysicalPath(f.assets)), busy.message)
                        throw rejected
                    }, renderer = TestTemplateRenderer)
            }.exceptionOrNull()
        }.get(10, TimeUnit.SECONDS)
        assertTrue(result === rejected)
        TemplateExportLocks.withResources(f.assets) { Unit }
        assertFalse(Files.list(f.assets.resolve("templates")).use { it.findAny().isPresent })
    }

    @Test
    fun `concurrent Split and Packed exports to the same destination are rejected before changes`() {
        val f = fixture()
        val output = Files.createDirectories(f.assets.resolve("templates"))
        val old = Files.writeString(output.resolve("old_12x10_0_0.png"), "old")
        val packed = Files.writeString(f.assets.resolve("coco_annotations.json"), "old packed")
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val first = AtomicBoolean(true)
        val running = CompletableFuture.runAsync {
            SplitTemplateExport.export(f.data, f.source, f.assets, onProgress = { _, _ ->
                if (first.compareAndSet(true, false)) {
                    entered.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                }
            }, renderer = TestTemplateRenderer)
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertFailsWith<IllegalStateException> {
                SplitTemplateExport.export(f.data, f.source, f.assets.resolve("../assets"), renderer = TestTemplateRenderer)
            }
            val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
            val service = TemplateAssetDataService(project).also { it.templateRenderer = TestTemplateRenderer }.also { it.load(f.root.toString(), "ok_templates") }
            assertFailsWith<IllegalStateException> {
                service.saveToAssets(f.assets.toString(), false, null) { _, _ -> }
            }
            assertEquals("old", Files.readString(old))
            assertEquals("old packed", Files.readString(packed))
        } finally {
            resume.countDown()
            running.get(10, TimeUnit.SECONDS)
        }
        SplitTemplateExport.export(f.data, f.source, f.assets, renderer = TestTemplateRenderer)
        assertFalse(Files.exists(old))
        assertEquals("old packed", Files.readString(packed))
    }

    @Test
    fun `different destinations sharing an enum reject both formats and failed owners release all resources`() {
        for (format in TemplateExportFormat.entries) {
            val f = fixture()
            val sharedFolder = Files.createDirectories(f.root.resolve("shared"))
            val sharedEnum = Files.writeString(sharedFolder.resolve("Features.py"), "old enum")
            // The ordinary lock behavior must run even on hosts without symlink privileges.
            val aliasedEnum = sharedFolder.resolve("../shared/Features.py")
            val otherTarget = f.root.resolve("other-assets")
            val separateEnum = f.root.resolve("separate/Other.py")
            val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
            val service = TemplateAssetDataService(project).also { it.templateRenderer = TestTemplateRenderer }.also { it.load(f.root.toString(), "ok_templates") }
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val progress: (Int, Int) -> Unit = { _, _ ->
                entered.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                error("injected export failure")
            }
            val running = CompletableFuture.supplyAsync {
                runCatching {
                    when (format) {
                        TemplateExportFormat.SPLIT -> SplitTemplateExport.export(
                            f.data, f.source, f.assets, enumFile = sharedEnum,
                            writeEnum = { file, _ -> Files.writeString(file, "uncommitted enum") }, onProgress = progress,
                            renderer = TestTemplateRenderer,
                        )
                        TemplateExportFormat.PACKED -> service.saveToAssets(f.assets.toString(), true, sharedEnum.toString(), format, progress)
                    }
                }.exceptionOrNull()
            }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS), "$format must acquire its resources before reporting progress")
                assertFailsWith<IllegalStateException> {
                    SplitTemplateExport.export(f.data, f.source, otherTarget, enumFile = aliasedEnum,
                        writeEnum = { _, _ -> throw AssertionError("a rejected export must not write") }, renderer = TestTemplateRenderer)
                }
                assertFailsWith<IllegalStateException> {
                    service.saveToAssets(otherTarget.toString(), true, aliasedEnum.toString(), TemplateExportFormat.PACKED) { _, _ -> }
                }
                assertFalse(Files.exists(otherTarget), "shared-enum conflicts must be rejected before touching the other destination")
                SplitTemplateExport.export(f.data, f.source, otherTarget, enumFile = separateEnum,
                    writeEnum = { file, _ -> Files.writeString(file, "independent enum") }, renderer = TestTemplateRenderer)
                assertEquals("independent enum", Files.readString(separateEnum), "rejected groups must not keep the other destination locked")
                assertEquals("old enum", Files.readString(sharedEnum))
            } finally {
                resume.countDown()
                assertEquals("injected export failure", running.get(10, TimeUnit.SECONDS)?.message)
            }
            assertEquals("old enum", Files.readString(sharedEnum))
            SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = aliasedEnum,
                writeEnum = { file, _ -> Files.writeString(file, "recovered enum") }, renderer = TestTemplateRenderer)
            assertEquals("recovered enum", Files.readString(sharedEnum), "$format failure must release both target and physical enum path")
        }
    }

    @Test
    fun `target and nested enum conflicts work in both orders without locking similar prefixes`() {
        for (parentFirst in listOf(true, false)) {
            val f = fixture()
            val customTarget = f.root.resolve("ok_tasks/assets")
            val nestedEnum = Files.createDirectories(f.assets.resolve("images")).resolve("NestedLabels.py")
            Files.writeString(nestedEnum, "old nested enum")
            val packedEnum = f.root.resolve("packed/Labels.py")
            val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
            val service = TemplateAssetDataService(project).also { it.templateRenderer = TestTemplateRenderer }.also { it.load(f.root.toString(), "ok_templates") }
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val progress: (Int, Int) -> Unit = { _, _ ->
                entered.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                error("injected ancestor export failure")
            }
            val running = CompletableFuture.supplyAsync {
                runCatching {
                    if (parentFirst) service.saveToAssets(f.assets.toString(), true, packedEnum.toString(), TemplateExportFormat.PACKED, progress)
                    else SplitTemplateExport.export(f.data, f.source, customTarget, enumFile = nestedEnum,
                        writeEnum = { _, _ -> error("the owner fails before generating its enum") }, onProgress = progress, renderer = TestTemplateRenderer)
                }.exceptionOrNull()
            }
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                val busy = assertFailsWith<IllegalStateException> {
                    if (parentFirst) SplitTemplateExport.export(f.data, f.source, customTarget, enumFile = nestedEnum,
                        writeEnum = { _, _ -> throw AssertionError("a rejected export must not write") }, renderer = TestTemplateRenderer)
                    else service.saveToAssets(f.assets.toString(), true, packedEnum.toString(), TemplateExportFormat.PACKED) { _, _ -> }
                }
                val busyPath = if (parentFirst) nestedEnum.toRealPath() else f.assets.toRealPath()
                assertEquals(OkScriptToolkitBundle.message("templateAsset.exportBusy", busyPath), busy.message)
                val independentTarget = if (parentFirst) customTarget else f.root.resolve("assets2")
                val independentEnum = if (parentFirst) f.root.resolve("independent/Labels.py") else packedEnum
                SplitTemplateExport.export(f.data, f.source, independentTarget, enumFile = independentEnum,
                    writeEnum = { file, _ -> Files.writeString(file, "independent enum") }, renderer = TestTemplateRenderer)
                assertEquals("independent enum", Files.readString(independentEnum), "rejected groups must not retain any target or enum lock")
                val prefixTarget = f.root.resolve("assets2")
                val prefixEnum = prefixTarget.resolve("Labels.py")
                SplitTemplateExport.export(f.data, f.source, prefixTarget, enumFile = prefixEnum,
                    writeEnum = { file, _ -> Files.writeString(file, "similar prefix enum") }, renderer = TestTemplateRenderer)
                assertEquals("similar prefix enum", Files.readString(prefixEnum), "assets2 must not be treated as a child of assets")
                assertEquals("old nested enum", Files.readString(nestedEnum))
            } finally {
                resume.countDown()
                assertEquals("injected ancestor export failure", running.get(10, TimeUnit.SECONDS)?.message)
            }
            SplitTemplateExport.export(f.data, f.source, customTarget, enumFile = nestedEnum,
                writeEnum = { file, _ -> Files.writeString(file, "recovered nested enum") }, renderer = TestTemplateRenderer)
            assertEquals("recovered nested enum", Files.readString(nestedEnum), "failure must release both ancestor and descendant resources")
            TemplateExportLocks.withResources(f.assets, packedEnum) { Unit }
        }
    }

    @Test
    fun `a symbolic enum alias reserves the same physical file`() {
        val f = fixture()
        val directory = Files.createDirectories(f.root.resolve("shared-enum"))
        val file = Files.writeString(directory.resolve("Labels.py"), "original enum")
        val alias = symbolicLink(f.root.resolve("enum-alias"), directory).resolve("Labels.py")
        val otherTarget = f.root.resolve("other-assets")
        TemplateExportLocks.withResources(f.assets, file) {
            val busy = assertFailsWith<IllegalStateException> { TemplateExportLocks.reserve(otherTarget, alias) }
            assertEquals(OkScriptToolkitBundle.message("templateAsset.exportBusy", file.toRealPath()), busy.message)
        }
        TemplateExportLocks.withResources(otherTarget, alias) { Unit }
        assertEquals("original enum", Files.readString(file))
    }

    @Test
    fun `opaque links remain unverified while observable internal links are identified without following them`() {
        val f = fixture()
        val actual = Files.createDirectories(f.root.resolve("project"))
        val images = Files.createDirectories(actual.resolve("assets/images")).toRealPath()
        val runtime = Files.createDirectories(actual.resolve("runtime"))
        val rootAlias = symbolicLink(f.root.resolve("project-alias"), actual)
        // Model Windows' opaque reparse classification only; traversal and real paths stay real.
        val opaque: (java.nio.file.attribute.BasicFileAttributes) -> Boolean = { it.isSymbolicLink }
        val source = rootAlias.resolve("runtime/crop.png")
        val rejected = assertFailsWith<TemplateOpaqueDirectoryLinkException> {
            templatePathLinkInside(source, images, isOpaqueDirectoryLink = opaque)
        }
        assertEquals(OkScriptToolkitBundle.message("templateAsset.exportEnumOpaqueLink", rootAlias.parent.toRealPath().resolve(rootAlias.fileName)), rejected.message)
        assertEquals(rootAlias.parent.toRealPath().resolve(rootAlias.fileName), rejected.entry)
        assertNull(templatePathLinkInside(source, images, isOpaqueDirectoryLink = { false }), "inspectable symbolic links remain supported")
        val inside = symbolicLink(images.resolve("runtime-alias"), runtime)
        assertEquals(inside, templatePathLinkInside(inside.resolve("crop.png"), images,
            isOpaqueDirectoryLink = opaque), "an observable replaceable entry is identified before following it")
    }

    @Test
    fun `split destinations sharing only the physical templates directory cannot publish concurrently`() {
        val f = fixture()
        val customAssets = Files.createDirectories(f.root.resolve("ok_tasks/assets"))
        val customOutput = Files.createDirectories(customAssets.resolve("templates"))
        Files.createDirectories(f.assets)
        symbolicLink(f.assets.resolve("templates"), customOutput)
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val running = CompletableFuture.supplyAsync {
            runCatching {
                SplitTemplateExport.export(f.data, f.source, f.assets, onProgress = { _, _ ->
                    entered.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                    error("injected aliased export failure")
                }, renderer = TestTemplateRenderer)
            }.exceptionOrNull()
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            assertFailsWith<IllegalStateException> { SplitTemplateExport.export(f.data, f.source, customAssets, renderer = TestTemplateRenderer) }
            val separateAssets = f.root.resolve("separate-assets")
            SplitTemplateExport.export(f.data, f.source, separateAssets, renderer = TestTemplateRenderer)
            assertTrue(Files.isRegularFile(separateAssets.resolve("templates/保存_1920x1080_按钮_12x10_2_3.png")))
            assertEquals(0L, Files.list(customOutput).use { it.count() })
        } finally {
            resume.countDown()
            assertEquals("injected aliased export failure", running.get(10, TimeUnit.SECONDS)?.message)
        }
        SplitTemplateExport.export(f.data, f.source, customAssets, renderer = TestTemplateRenderer)
        assertTrue(Files.isRegularFile(customOutput.resolve("保存_1920x1080_按钮_12x10_2_3.png")), "all physical resources must be released on failure")
    }

    @Test
    fun `enum cannot go inside templates or source authoring and overlapping output is refused`() {
        val f = fixture()
        for (file in listOf(f.assets.resolve("templates/LabelEnum.py"), f.source.resolve("LabelEnum.py"))) {
            assertFailsWith<IllegalArgumentException> {
                SplitTemplateExport.export(f.data, f.source, f.assets, enumFile = file, writeEnum = { _, _ -> }, renderer = TestTemplateRenderer)
            }
        }
        assertFailsWith<IllegalArgumentException> { SplitTemplateExport.export(f.data, f.source, f.source, renderer = TestTemplateRenderer) }
    }

    @Test
    fun `filename parser preserves names and casefold matches Python exceptional cases`() {
        val geometry = assertNotNull(SplitTemplateFormat.parse("space 名_1920x1080_1_2_12x10_2_3.png"))
        assertEquals("space 名_1920x1080_1_2", geometry.name)
        for (separator in listOf('\u0085', '\u2028', '\u2029')) {
            assertEquals("a${separator}b", assertNotNull(SplitTemplateFormat.parse("a${separator}b_12x10_1_1.png")).name)
        }
        for (name in listOf("a/b_12x10_1_1.png", "CON.foo_12x10_1_1.png", "x_0x10_0_0.png", "x_12x10_12_0.png")) {
            assertNull(SplitTemplateFormat.parse(name))
        }
        assertEquals("ssσσıiᎠᎠ", SplitTemplateFormat.caseFold("ẞςΣıIᎠꭰ"))
    }
}
