package com.alicejump.okscripttoolkit

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.assertTrue

/** Nonuniform pixels make synthesized JPEG areas observable; no external codec is needed by tests. */
object TestJpegImages {
    const val WIDTH = 64
    const val HEIGHT = 48

    fun valid(): ByteArray {
        val image = BufferedImage(WIDTH, HEIGHT, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until HEIGHT) for (x in 0 until WIDTH) image.setRGB(x, y,
            (((x * 11 + y * 3) % 256) shl 16) or (((y * 17 + x * 5) % 256) shl 8) or ((x * 7 + y * 13) % 256))
        return ByteArrayOutputStream().use { output ->
            assertTrue(ImageIO.write(image, "jpeg", output))
            output.toByteArray()
        }
    }

    fun accepted(source: ByteArray): Map<String, ByteArray> {
        val profile = "ICC_PROFILE\u0000\u0001\u0001not an ICC profile".toByteArray(Charsets.US_ASCII)
        val app2 = byteArrayOf(0xff.toByte(), 0xe2.toByte(), 0, (profile.size + 2).toByte()) + profile
        return linkedMapOf(
            "valid" to source,
            "complete-pixels-no-eoi" to source.copyOf(source.size - 2),
            "ignored-invalid-icc" to source.copyOfRange(0, 2) + app2 + source.copyOfRange(2, source.size),
            "trailing-extra-bytes" to source.copyOf(source.size - 2) + "garbage".toByteArray() + source.takeLast(2).toByteArray(),
        )
    }

    fun damaged(source: ByteArray): Map<String, ByteArray> {
        val sos = (0 until source.size - 1).first { source[it] == 0xff.toByte() && source[it + 1] == 0xda.toByte() }
        val scan = sos + 2 + ((source[sos + 2].toInt() and 0xff) shl 8) + (source[sos + 3].toInt() and 0xff)
        val halfway = scan + (source.size - scan) / 2
        return linkedMapOf(
            "truncated-tail" to source.copyOf(source.size - 20),
            "truncated-scan" to source.copyOf(halfway),
            "premature-eoi" to source.copyOf(halfway) + byteArrayOf(0xff.toByte(), 0xd9.toByte()),
            "invalid-marker-bytes" to source.copyOfRange(0, 2) + "garbage".toByteArray() + source.copyOfRange(2, source.size),
        )
    }
}
