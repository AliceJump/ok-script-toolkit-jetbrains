package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TemplateImageValidationTest {
    private fun imageBytes(width: Int, height: Int, color: Int = 0x123456, format: String = "png"): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        try {
            for (y in 0 until height) for (x in 0 until width) image.setRGB(x, y, color)
            return ByteArrayOutputStream().use { output ->
                check(ImageIO.write(image, format, output))
                output.toByteArray()
            }
        } finally { image.flush() }
    }

    private fun decode(file: Path, bytes: ByteArray, requirePng: Boolean): BufferedImage =
        if (requirePng) RuntimeTemplateSources.readCompletePng(file, bytes)
        else RuntimeTemplateSources.readCompleteImage(file, bytes)

    @Test
    fun `successful content validation is reused across paths and only least recently used entries are evicted`() {
        val root = TestTmp.create("template-image-cache").toPath()
        val samples = listOf(imageBytes(2, 3), imageBytes(4, 5), imageBytes(6, 7))
        val decodes = mutableMapOf<String, Int>()
        val cache = TemplateImageValidationCache(capacity = 2, decode = { file, bytes, requirePng ->
            val digest = templateSourceHash(bytes)
            decodes[digest] = decodes.getOrDefault(digest, 0) + 1
            decode(file, bytes, requirePng)
        })
        fun size(index: Int, name: String = "sample.png") = samples[index].let { bytes ->
            cache.dimensions(root.resolve(name), bytes, templateSourceHash(bytes))
        }
        assertEquals(TemplateImageDimensions(2, 3), size(0))
        assertEquals(TemplateImageDimensions(4, 5), size(1))
        assertEquals(TemplateImageDimensions(2, 3), size(0, "another-path.png"))
        assertEquals(TemplateImageDimensions(6, 7), size(2))
        assertEquals(TemplateImageDimensions(2, 3), size(0))
        assertEquals(TemplateImageDimensions(4, 5), size(1))
        assertEquals(listOf(1, 2, 1), samples.map { decodes[templateSourceHash(it)] })
    }

    @Test
    fun `same size and timestamp edits require fresh complete validation and failed decodes are never cached`() {
        val root = TestTmp.create("template-image-cache-edits").toPath()
        val valid = imageBytes(4, 3)
        val file = Files.write(root.resolve("source.png"), valid)
        val modified = Files.getLastModifiedTime(file)
        var decodes = 0
        val cache = TemplateImageValidationCache(decode = { path, bytes, requirePng ->
            decodes++
            decode(path, bytes, requirePng)
        })
        fun size(): TemplateImageDimensions {
            val snapshot = readTemplateFileSnapshot(file)
            val revision = snapshot.revision as TemplateFileRevision.Present
            return cache.dimensions(file, snapshot.bytes, revision.sha256)
        }
        assertEquals(TemplateImageDimensions(4, 3), size())
        val damaged = valid.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        Files.write(file, damaged)
        Files.setLastModifiedTime(file, modified)
        repeat(2) { assertFailsWith<IllegalArgumentException> { size() } }
        assertEquals(3, decodes)
        Files.write(file, valid)
        Files.setLastModifiedTime(file, modified)
        assertEquals(TemplateImageDimensions(4, 3), size())
        assertEquals(3, decodes)
    }

    @Test
    fun `generic image validation cannot satisfy the stricter native PNG validation`() {
        val file = TestTmp.create("template-image-cache-format").toPath().resolve("image.png")
        val bmp = imageBytes(4, 3, format = "bmp")
        var decodes = 0
        val cache = TemplateImageValidationCache(decode = { path, bytes, requirePng ->
            decodes++
            decode(path, bytes, requirePng)
        })
        val digest = templateSourceHash(bmp)
        assertEquals(TemplateImageDimensions(4, 3), cache.dimensions(file, bmp, digest))
        repeat(2) { assertFailsWith<IllegalArgumentException> { cache.dimensions(file, bmp, digest, requirePng = true) } }
        assertEquals(TemplateImageDimensions(4, 3), cache.dimensions(file, bmp, digest))
        assertEquals(3, decodes)
    }

    @Test
    fun `independent validations can decode concurrently without holding the shared cache lock`() {
        val file = TestTmp.create("template-image-cache-concurrency").toPath().resolve("image.png")
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val cache = TemplateImageValidationCache(decode = { path, bytes, requirePng ->
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            decode(path, bytes, requirePng)
        })
        val first = imageBytes(2, 3)
        val second = imageBytes(4, 5)
        val futures = listOf(first, second).map { bytes ->
            CompletableFuture.supplyAsync { cache.dimensions(file, bytes, templateSourceHash(bytes)) }
        }
        val concurrent = try { entered.await(5, TimeUnit.SECONDS) } finally { release.countDown() }
        val dimensions = futures.map { it.get(10, TimeUnit.SECONDS) }
        assertTrue(concurrent, "image decoding must stay outside the shared map lock")
        assertEquals(listOf(TemplateImageDimensions(2, 3), TemplateImageDimensions(4, 5)), dimensions)
    }
}
