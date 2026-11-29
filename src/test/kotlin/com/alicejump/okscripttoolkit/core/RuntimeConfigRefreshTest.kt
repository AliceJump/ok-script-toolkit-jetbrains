package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotEquals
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
    fun `probing another root does not consume a pending forced refresh of the cached root`() {
        val queue = ConfigProbeQueue()
        assertTrue(queue.request("A", force = false, resolvedRoot = null))
        assertFalse(queue.request("A", force = true, resolvedRoot = null))
        assertFalse(queue.request("B", force = false, resolvedRoot = null))
        // A completed after its config changed, and B became the reserved follow-up.
        assertEquals("B", queue.finish("A"))
        assertNull(queue.finish("B"))
        assertTrue(queue.request("A", force = false, resolvedRoot = "A"),
            "A's old cached result cannot suppress its unconsumed forced refresh")
        assertNull(queue.finish("A"))
        assertFalse(queue.request("A", force = false, resolvedRoot = "A"),
            "starting A's replacement probe consumes exactly its own pending force")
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

    @Test
    fun `a future dated unrelated file cannot mask Split additions edits or removals`() {
        val root = TestTmp.create("split-watch-individual-stamps").toPath()
        val folder = Files.createDirectories(root.resolve("templates"))
        val future = Files.writeString(root.resolve("effects.json"), "{}")
        Files.setLastModifiedTime(future, FileTime.fromMillis(System.currentTimeMillis() + 86_400_000))
        fun stamps() = runtimeFileStamps(listOf(future) + splitWatchedFiles(folder))
        val empty = stamps()
        val crop = Files.writeString(folder.resolve("feature_20x12_2_3.png"), "original")
        val added = stamps()
        assertNotEquals(empty, added)
        assertEquals(empty[future], added[future])
        Files.writeString(crop, "updated image contents")
        val edited = stamps()
        assertNotEquals(added, edited)
        assertEquals(added[future], edited[future])
        assertEquals(edited, runtimeFileStamps(edited.keys.reversed()),
            "directory enumeration order is not a refresh signal")
        Files.delete(crop)
        assertNotEquals(edited, stamps())
    }

    @Test
    fun `replacement identity and removal after enumeration invalidate the watched snapshot`() {
        val root = TestTmp.create("split-watch-file-identity").toPath()
        val file = Files.writeString(root.resolve("feature.png"), "original")
        val before = runtimeFileStamps(listOf(file))
        val replacement = Files.writeString(root.resolve("replacement.png"), "replaced")
        Files.setLastModifiedTime(replacement, before.getValue(file)!!.modified)
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)
        val after = runtimeFileStamps(listOf(file))
        if (before.getValue(file)!!.identity != null) assertNotEquals(before, after)
        assertEquals(before.getValue(file)!!.size, after.getValue(file)!!.size)
        assertEquals(before.getValue(file)!!.modified, after.getValue(file)!!.modified)
        Files.delete(file)
        val removed = runtimeFileStamps(listOf(file))
        assertNotEquals(after, removed)
        assertNull(removed.getValue(file))
        assertNotEquals(removed, runtimeFileStamps(emptyList()), "the path set is also part of the snapshot")
    }
}
