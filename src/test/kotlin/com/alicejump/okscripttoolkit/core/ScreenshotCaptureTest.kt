package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestFileLinks
import com.alicejump.okscripttoolkit.TestTmp
import java.awt.image.BufferedImage
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScreenshotCaptureTest {
    private fun entries(directory: Path): List<String> =
        Files.list(directory).use { files -> files.map { it.fileName.toString() }.sorted().toList() }

    @Test
    fun `numbered screenshot rechecks an import completed before its reservation`() {
        val root = TestTmp.create("ok-screenshot-import-race")
        val directory = Files.createDirectory(root.toPath().resolve("ok_templates"))
        val data = CocoAnnotationData().also { it.load(root.absolutePath, "ok_templates") }
        val importer = CocoAnnotationData().also { it.load(root.absolutePath, "ok_templates") }
        val incoming = root.resolve("incoming.png")
        assertTrue(ImageIO.write(BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", incoming))
        val importedBytes = incoming.readBytes()
        var raced = false
        val screenshotBytes = byteArrayOf(7, 8, 9)
        assertNull(captureNextNumberedScreenshot(directory, { physicalDirectory ->
            val candidate = data.nextImageName(physicalDirectory)
            if (!raced) {
                raced = true
                assertEquals("1", candidate)
                assertEquals(1, importer.importImages(listOf(incoming), physicalDirectory.toFile()))
            }
            candidate
        }) { output ->
            assertEquals(directory.resolve("2.png"), output)
            // The stale name's reservation must have been released before the retry.
            TemplateExportLocks.withResources(directory.resolve("1.png")) { }
            assertEquals(output, captureScreenshotToNewFile(output) { staged ->
                Files.write(staged, screenshotBytes)
                true
            })
            null
        })
        assertTrue(raced)
        assertContentEquals(importedBytes, Files.readAllBytes(directory.resolve("1.png")))
        assertContentEquals(screenshotBytes, Files.readAllBytes(directory.resolve("2.png")))
        assertEquals(listOf("1.png", "2.png"), entries(directory))
    }

    @Test
    fun `numbered screenshot rechecks COCO only reservations without reloading current data`() {
        val root = TestTmp.create("ok-screenshot-coco-race")
        val directory = Files.createDirectory(root.toPath().resolve("ok_templates"))
        val data = CocoAnnotationData().also { it.load(root.absolutePath, "ok_templates") }
        val registrar = CocoAnnotationData().also { it.load(root.absolutePath, "ok_templates") }
        val originalData = CocoAnnotationData.serializeCoco(data.data)
        val originalRevision = data.revision
        var raced = false
        var authoring: String? = null
        assertNull(captureNextNumberedScreenshot(directory, { physicalDirectory ->
            val candidate = data.nextImageName(physicalDirectory)
            if (!raced) {
                raced = true
                assertEquals("1", candidate)
                assertTrue(registrar.saveAnnotationEdits(listOf(CocoAnnotationEdit(
                    "1.png", 4 to 3, listOf("reserved" to intArrayOf(0, 0, 1, 1)),
                ))))
                authoring = Files.readString(directory.resolve("coco_annotations.json"))
            }
            candidate
        }) { output ->
            assertEquals(directory.resolve("2.png"), output)
            Files.writeString(output, "captured")
            null
        })
        assertFalse(Files.exists(directory.resolve("1.png")))
        assertEquals(authoring, Files.readString(directory.resolve("coco_annotations.json")))
        assertEquals(originalRevision, data.revision)
        assertEquals(originalData, CocoAnnotationData.serializeCoco(data.data))
        assertEquals("captured", Files.readString(directory.resolve("2.png")))
    }

    @Test
    fun `numbered screenshot keeps reservation and capture on the frozen physical directory`() {
        val root = TestTmp.create("ok-screenshot-alias-race").toPath()
        val original = Files.createDirectory(root.resolve("original"))
        val replacement = Files.createDirectory(root.resolve("replacement"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("templates"), original)
        val data = CocoAnnotationData()
        var retargeted = false
        assertNull(captureNextNumberedScreenshot(alias, { physicalDirectory ->
            assertEquals(original.toRealPath(), physicalDirectory)
            val candidate = data.nextImageName(physicalDirectory)
            if (!retargeted) {
                retargeted = true
                Files.delete(alias)
                TestFileLinks.createSymbolicLink(alias, replacement)
            }
            candidate
        }) { output ->
            assertEquals(original.resolve("1.png"), output)
            assertFailsWith<IllegalStateException> { TemplateExportLocks.withResources(original) { } }
            TemplateExportLocks.withResources(replacement) { }
            assertEquals(output, captureScreenshotToNewFile(output) { staged ->
                Files.writeString(staged, "frozen")
                true
            })
            null
        })
        assertTrue(retargeted)
        assertEquals(listOf("1.png"), entries(original))
        assertTrue(entries(replacement).isEmpty())
        TemplateExportLocks.withResources(original) { }
    }

    @Test
    fun `cancelled numbered screenshot releases its reservation before returning`() {
        val directory = TestTmp.create("ok-screenshot-cancel").toPath()
        var cancelChecks = 0
        val result = captureNextNumberedScreenshot(directory, { "1" }, { ++cancelChecks >= 2 }) {
            error("A cancelled screenshot must not invoke capture")
        }
        assertEquals(ScreenshotCapture.CANCELLED, result)
        assertTrue(entries(directory).isEmpty())
        TemplateExportLocks.withResources(directory) { }
    }

    @Test
    fun `existing destination is never passed to or replaced by the worker`() {
        val directory = TestTmp.create("ok-screenshot-existing").toPath()
        val output = Files.write(directory.resolve("1.png"), byteArrayOf(11, 22, 33))
        assertFailsWith<FileAlreadyExistsException> {
            captureScreenshotToNewFile(output) { error("Existing destinations must be rejected before capture") }
        }
        assertContentEquals(byteArrayOf(11, 22, 33), Files.readAllBytes(output))
        assertEquals(listOf("1.png"), entries(directory))
    }

    @Test
    fun `late destination creation keeps its bytes and cleans the worker staging directory`() {
        val directory = TestTmp.create("ok-screenshot-late-writer").toPath()
        val output = directory.resolve("1.png")
        assertFailsWith<FileAlreadyExistsException> {
            captureScreenshotToNewFile(output) { staged ->
                assertEquals(directory, staged.parent.parent)
                Files.write(staged, byteArrayOf(1, 2, 3))
                Files.write(output, byteArrayOf(9, 8, 7))
                true
            }
        }
        assertContentEquals(byteArrayOf(9, 8, 7), Files.readAllBytes(output))
        assertEquals(listOf("1.png"), entries(directory))
    }

    @Test
    fun `successful private capture preserves output extension exact bytes and final path`() {
        for (extension in listOf("png", "bmp")) {
            val directory = TestTmp.create("ok-screenshot-success-$extension").toPath()
            val output = directory.resolve("shot.$extension")
            val bytes = byteArrayOf(0, 1, 2, 3, 127, -128, -1)
            assertEquals(output, captureScreenshotToNewFile(output) { staged ->
                assertEquals(output.fileName, staged.fileName)
                assertEquals(directory, staged.parent.parent)
                assertFalse(staged == output)
                Files.write(staged, bytes)
                true
            })
            assertContentEquals(bytes, Files.readAllBytes(output))
            assertEquals(listOf("shot.$extension"), entries(directory))
        }
    }

    @Test
    fun `cleanup failure preserves the installed screenshot and its successful result`() {
        for (cleanupFailure in listOf(IOException("delete failed"), UncheckedIOException(IOException("walk failed")))) {
            val directory = TestTmp.create("ok-screenshot-cleanup-success").toPath()
            val output = directory.resolve("shot.png")
            val bytes = byteArrayOf(7, 8, 9)
            var cleanupAttempted = false
            assertEquals(output, captureScreenshotToNewFile(output, cleanup = {
                cleanupAttempted = true
                throw cleanupFailure
            }) { staged ->
                Files.write(staged, bytes)
                true
            })
            assertTrue(cleanupAttempted)
            assertContentEquals(bytes, Files.readAllBytes(output))
        }
    }

    @Test
    fun `cleanup failure cannot replace the original capture or installation failure`() {
        for (cleanupFailure in listOf(IOException("delete failed"), UncheckedIOException(IOException("walk failed")))) {
            val directory = TestTmp.create("ok-screenshot-cleanup-failure").toPath()
            val output = directory.resolve("shot.png")
            val original = IOException("capture failed")
            var cleanupAttempts = 0
            val cleanup: (Path) -> Unit = { cleanupAttempts++; throw cleanupFailure }
            val observed = assertFailsWith<IOException> {
                captureScreenshotToNewFile(output, cleanup = cleanup) { throw original }
            }
            assertSame(original, observed)
            assertFalse(Files.exists(output))
            assertFailsWith<FileAlreadyExistsException> {
                captureScreenshotToNewFile(output, cleanup = cleanup) { staged ->
                    Files.writeString(staged, "captured")
                    Files.writeString(output, "another writer")
                    true
                }
            }
            assertEquals(2, cleanupAttempts)
            assertEquals("another writer", Files.readString(output))
        }
    }

    @Test
    fun `worker failure or exception removes private partial files without installing output`() {
        for (throws in listOf(false, true)) {
            val directory = TestTmp.create("ok-screenshot-worker-failure").toPath()
            val output = directory.resolve("shot.png")
            val capture = {
                captureScreenshotToNewFile(output) { staged ->
                    Files.writeString(staged, "partial")
                    Files.writeString(staged.resolveSibling("worker.tmp"), "partial sibling")
                    if (throws) error("worker failed")
                    false
                }
            }
            if (throws) assertFailsWith<IllegalStateException> { capture() } else assertNull(capture())
            assertFalse(Files.exists(output))
            assertTrue(entries(directory).isEmpty())
        }
    }

    @Test
    fun `worker capture freezes a directory alias before creating its private output`() {
        val root = TestTmp.create("ok-screenshot-worker-alias").toPath()
        val original = Files.createDirectory(root.resolve("original"))
        val replacement = Files.createDirectory(root.resolve("replacement"))
        val alias = TestFileLinks.createSymbolicLink(root.resolve("templates"), original)
        val actual = captureScreenshotToNewFile(alias.resolve("shot.bmp")) { staged ->
            assertEquals(original.toRealPath(), staged.parent.parent)
            Files.delete(alias)
            TestFileLinks.createSymbolicLink(alias, replacement)
            Files.writeString(staged, "captured")
            true
        }
        assertEquals(original.resolve("shot.bmp"), actual)
        assertEquals("captured", Files.readString(original.resolve("shot.bmp")))
        assertEquals(listOf("shot.bmp"), entries(original))
        assertTrue(entries(replacement).isEmpty())
    }
}
