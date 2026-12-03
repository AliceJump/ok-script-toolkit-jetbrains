package com.alicejump.okscripttoolkit.core

import java.awt.image.BufferedImage
import java.nio.file.Path

internal data class TemplateImageDimensions(val width: Int, val height: Int)

/** Only successful complete decodes are reusable; no encoded bytes or screenshot pixels are retained. */
internal class TemplateImageValidationCache(
    private val capacity: Int = 1024,
    private val decode: (Path, ByteArray, Boolean) -> BufferedImage = { file, bytes, requirePng ->
        if (requirePng) RuntimeTemplateSources.readCompletePng(file, bytes)
        else RuntimeTemplateSources.readCompleteImage(file, bytes)
    },
) {
    private data class Key(val sha256: String, val requirePng: Boolean)
    private val sizes = LinkedHashMap<Key, TemplateImageDimensions>(16, 0.75f, true)

    init { require(capacity > 0) }

    /** [sha256] belongs to these exact [bytes], freshly read by the export's source/output validation. */
    fun dimensions(file: Path, bytes: ByteArray, sha256: String, requirePng: Boolean = false): TemplateImageDimensions {
        val key = Key(sha256, requirePng)
        synchronized(sizes) { sizes[key] }?.let { return it }
        // Different exports can validate independently; the map lock never encloses image decoding.
        val image = decode(file, bytes, requirePng)
        val dimensions = try { TemplateImageDimensions(image.width, image.height) } finally { image.flush() }
        synchronized(sizes) {
            sizes[key] = dimensions
            if (sizes.size > capacity) sizes.entries.iterator().run { next(); remove() }
        }
        return dimensions
    }
}

internal val templateImageValidation = TemplateImageValidationCache()
