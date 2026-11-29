package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RuntimeConfigRefreshTest {
    @Test
    fun `forced requests during a probe coalesce into a reserved follow-up`() {
        val queue = ConfigProbeQueue()
        assertTrue(queue.request("project", force = false, resolvedRoot = null))
        repeat(3) { assertFalse(queue.request("project", force = true, resolvedRoot = null)) }
        assertEquals("project", queue.finish("project"))
        assertFalse(queue.request("project", force = false, resolvedRoot = "project"))
        assertNull(queue.finish("project"))
        assertFalse(queue.request("project", force = false, resolvedRoot = "project"))
    }

    @Test
    fun `a request at the completion boundary still forces another probe`() {
        val queue = ConfigProbeQueue()
        assertTrue(queue.request("project", force = true, resolvedRoot = "project"))
        assertNull(queue.finish("project"))
        assertTrue(queue.request("project", force = true, resolvedRoot = "project"))
        assertNull(queue.finish("project"))
    }

    @Test
    fun `project root changes queue the latest requested source`() {
        val queue = ConfigProbeQueue()
        assertTrue(queue.request("first", force = false, resolvedRoot = null))
        assertFalse(queue.request("second", force = false, resolvedRoot = null))
        assertFalse(queue.request("third", force = true, resolvedRoot = null))
        assertEquals("third", queue.finish("first"))
        assertNull(queue.finish("third"))
    }

    @Test
    fun `returning to the running root cancels a stale destination but preserves forced dirtiness`() {
        for (forced in listOf(false, true)) {
            val queue = ConfigProbeQueue()
            assertTrue(queue.request("A", force = false, resolvedRoot = null))
            if (forced) assertFalse(queue.request("A", force = true, resolvedRoot = null))
            assertFalse(queue.request("B", force = false, resolvedRoot = null))
            assertFalse(queue.request("A", force = false, resolvedRoot = null))
            assertEquals(if (forced) "A" else null, queue.finish("A"))
            if (forced) assertNull(queue.finish("A"))
        }
    }

    @Test
    fun `config change is handled independently of the active Split directory`() {
        var probes = 0
        assertTrue(handleRuntimeConfigChange("config.py") { probes++ })
        assertTrue(handleRuntimeConfigChange("src/config.py") { probes++ })
        assertFalse(handleRuntimeConfigChange("src/feature_20x12_2_3.png") { probes++ })
        assertEquals(2, probes)
    }

    @Test
    fun `a Split directory removed between checking and enumerating is skipped`() {
        val folder = Files.createDirectories(TestTmp.create("split-watch-disappearing").toPath().resolve("templates"))
        val files = splitWatchedFiles(folder) { path ->
            Files.delete(path)
            Files.list(path).use { it.toList() }
        }
        assertTrue(files.isEmpty())
    }

    @Test
    fun `other Split directory IO failures remain visible and normal children are watched`() {
        val folder = Files.createDirectories(TestTmp.create("split-watch-errors").toPath().resolve("templates"))
        val file = Files.writeString(folder.resolve("feature_20x12_2_3.png"), "contents")
        Files.createDirectories(folder.resolve("notes"))
        assertEquals(listOf(folder, file), splitWatchedFiles(folder))
        assertFailsWith<NoSuchFileException> { splitWatchedFiles(folder) { throw NoSuchFileException("other-file") } }
        assertFailsWith<AccessDeniedException> { splitWatchedFiles(folder) { throw AccessDeniedException(folder.toString()) } }
    }
}
