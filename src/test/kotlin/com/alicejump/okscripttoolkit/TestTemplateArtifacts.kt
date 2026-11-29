package com.alicejump.okscripttoolkit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals

fun assertNoTemplateStaging(vararg roots: Path) {
    val remaining = roots.filter { Files.exists(it) }.flatMap { root ->
        Files.walk(root).use { entries -> entries.filter { it.fileName.toString().startsWith(".ok-toolkit-") }.toList() }
    }.distinct()
    assertEquals(emptyList(), remaining, "temporary Split, Packed, enum and install directories must be removed")
}
