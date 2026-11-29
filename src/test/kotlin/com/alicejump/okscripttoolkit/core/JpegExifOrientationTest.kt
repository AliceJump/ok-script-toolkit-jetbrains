package com.alicejump.okscripttoolkit.core

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JpegExifOrientationTest {
    private fun jpeg(orientation: Int, order: ByteOrder): ByteArray {
        val output = ByteArrayOutputStream()
        assertTrue(ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "jpg", output))
        val source = output.toByteArray()
        val exif = ByteBuffer.allocate(32).order(order)
        exif.put(byteArrayOf(69, 120, 105, 102, 0, 0))
        exif.put(if (order == ByteOrder.LITTLE_ENDIAN) byteArrayOf(73, 73) else byteArrayOf(77, 77))
        exif.putShort(42); exif.putInt(8); exif.putShort(1)
        exif.putShort(0x112); exif.putShort(3); exif.putInt(1); exif.putShort(orientation.toShort())
        return source.copyOfRange(0, 2) + byteArrayOf(0xff.toByte(), 0xe1.toByte(), 0, 34) + exif.array() + source.copyOfRange(2, source.size)
    }

    @Test fun `Split rejects every transformed EXIF orientation and restores the input stream`() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) for (orientation in 1..8) {
            ImageIO.createImageInputStream(ByteArrayInputStream(jpeg(orientation, order))).use { input ->
                input.byteOrder = ByteOrder.LITTLE_ENDIAN
                if (orientation == 1) JpegExifOrientation.requireUnoriented(input)
                else assertFailsWith<IllegalArgumentException> { JpegExifOrientation.requireUnoriented(input) }
                assertEquals(0L, input.streamPosition)
                assertEquals(ByteOrder.LITTLE_ENDIAN, input.byteOrder)
                val readers = ImageIO.getImageReaders(input)
                val reader = readers.next()
                try {
                    reader.input = input
                    val image = reader.read(0)
                    assertEquals(3, image.width)
                    assertEquals(2, image.height)
                } finally { reader.dispose() }
            }
        }
    }

    @Test fun `only the first EXIF orientation determines whether the source needs rotation`() {
        for ((first, second) in listOf(1 to 6, 6 to 1)) {
            val left = jpeg(first, ByteOrder.LITTLE_ENDIAN)
            val right = jpeg(second, ByteOrder.BIG_ENDIAN)
            val duplicate = left.copyOfRange(0, 38) + right.copyOfRange(2, 38) + left.copyOfRange(38, left.size)
            ImageIO.createImageInputStream(ByteArrayInputStream(duplicate)).use { input ->
                if (first == 1) JpegExifOrientation.requireUnoriented(input)
                else assertFailsWith<IllegalArgumentException> { JpegExifOrientation.requireUnoriented(input) }
                assertEquals(0L, input.streamPosition)
            }
        }
    }
}
