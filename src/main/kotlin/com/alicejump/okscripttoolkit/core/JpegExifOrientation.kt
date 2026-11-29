package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.stream.ImageInputStream

/** Split sources use cv2.imread geometry; reject JPEG orientation instead of silently using raw pixels. */
internal object JpegExifOrientation {
    fun requireUnoriented(input: ImageInputStream) {
        val position = input.streamPosition
        val order = input.byteOrder
        try {
            input.byteOrder = ByteOrder.BIG_ENDIAN
            if (input.read() != 0xff || input.read() != 0xd8) return
            while (true) {
                if (input.read() != 0xff) return
                var marker = input.read()
                while (marker == 0xff) marker = input.read()
                if (marker < 0 || marker == 0xda || marker == 0xd9) return
                if (marker == 0x01 || marker == 0xd8 || marker in 0xd0..0xd7) continue
                val length = input.readUnsignedShort()
                if (length < 2) return
                val segment = ByteArray(length - 2)
                input.readFully(segment)
                if (marker == 0xe1) {
                    val orientation = orientation(segment) ?: continue
                    require(orientation == 1) {
                        OkScriptToolkitBundle.message("templateAsset.splitJpegOrientation", orientation)
                    }
                    return
                }
            }
        } finally {
            input.seek(position)
            input.byteOrder = order
        }
    }

    private fun orientation(segment: ByteArray): Int? {
        if (segment.size < 14 || !segment.copyOfRange(0, 6).contentEquals(byteArrayOf(69, 120, 105, 102, 0, 0))) return null
        val tiff = ByteBuffer.wrap(segment, 6, segment.size - 6).slice()
        tiff.order(when {
            tiff.get(0) == 73.toByte() && tiff.get(1) == 73.toByte() -> ByteOrder.LITTLE_ENDIAN
            tiff.get(0) == 77.toByte() && tiff.get(1) == 77.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return 1
        })
        fun short(at: Int) = tiff.getShort(at).toInt() and 0xffff
        fun long(at: Int) = tiff.getInt(at).toLong() and 0xffffffffL
        if (short(2) != 42) return 1
        val offset = long(4)
        if (offset > tiff.limit() - 2L) return 1
        val start = offset.toInt()
        val count = short(start)
        if (count > (tiff.limit() - start - 2) / 12) return 1
        repeat(count) { index ->
            val entry = start + 2 + index * 12
            if (short(entry) == 0x0112 && short(entry + 2) == 3 && long(entry + 4) == 1L) {
                return short(entry + 8).takeIf { it in 1..8 } ?: 1
            }
        }
        return null
    }
}
