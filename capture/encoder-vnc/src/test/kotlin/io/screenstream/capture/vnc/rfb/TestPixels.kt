package io.screenstream.capture.vnc.rfb

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelFormat
import java.nio.ByteBuffer
import kotlin.math.roundToInt
import kotlin.test.assertEquals

internal object TestPixels {
    val rgba = PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 0, 8, 16)
    val bgra = PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 16, 8, 0)
    val rgb565 = PixelFormat(16, 16, bigEndian = true, trueColor = true, 31, 63, 31, 11, 5, 0)

    fun pixels(size: FramebufferSize, rgb: (x: Int, y: Int) -> Int): ByteArray {
        val buffer = ByteBuffer.allocate(size.width * size.height * 4)
        for (y in 0 until size.height) {
            for (x in 0 until size.width) buffer.putInt((rgb(x, y) shl 8) or 255)
        }
        return buffer.array()
    }

    fun List<DecodedRectangle>.assertImage(
        size: FramebufferSize,
        source: ByteArray,
        encoding: Int = 0,
        format: PixelFormat = rgba,
        expected: (x: Int, y: Int) -> Boolean = { _, _ -> true },
    ) {
        val seen = BooleanArray(size.width * size.height)
        fun channel(offset: Int, max: Int, shift: Int): Int {
            val component = source[offset].toInt() and 255
            return (component * (max / 255.0)).roundToInt() shl shift
        }
        for (rect in this) {
            assertEquals(encoding, rect.encoding)
            check(rect.x + rect.width <= size.width && rect.y + rect.height <= size.height)
            for ((index, actual) in rect.colors.withIndex()) {
                val x = rect.x + index % rect.width
                val y = rect.y + index / rect.width
                val pixel = y * size.width + x
                check(!seen[pixel]) { "Overlapping rectangles at ($x, $y)" }
                seen[pixel] = true
                val offset = pixel * 4
                val color = with(format) {
                    channel(offset, redMax, redShift) or channel(offset + 1, greenMax, greenShift) or
                            channel(offset + 2, blueMax, blueShift)
                }
                if (color != actual) assertEquals(color, actual, "Pixel ($x, $y)")
            }
        }
        for (index in seen.indices) {
            val x = index % size.width
            val y = index / size.width
            check(expected(x, y) == seen[index]) { "Wrong coverage at ($x, $y)" }
        }
    }
}
