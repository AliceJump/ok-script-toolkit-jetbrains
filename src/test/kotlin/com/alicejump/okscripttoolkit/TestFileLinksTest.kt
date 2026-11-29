package com.alicejump.okscripttoolkit

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TestFileLinksTest {
    @Test
    fun `successful capability probe cleans its files and never masks a fixture error`() {
        val root = TestTmp.create("file-links-probe").toPath()
        val target = Files.writeString(root.resolve("target"), "keep")
        val before = Files.list(root).use { it.toList() }
        TestFileLinks.requireSymbolicLinks(root)
        assertEquals(before, Files.list(root).use { it.toList() })
        val link = TestFileLinks.createSymbolicLink(root.resolve("link"), target)
        assertTrue(Files.isSymbolicLink(link))
        assertFailsWith<FileAlreadyExistsException> { TestFileLinks.createSymbolicLink(link, target) }
        assertEquals("keep", Files.readString(target))
    }
}
