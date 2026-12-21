package io.screenstream.capture.vnc.rfb

import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.rfb.TestPixels.bgra
import io.screenstream.capture.vnc.rfb.TestPixels.rgba
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Inflater
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class DecodedRectangle(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    val encoding: Int,
) {
    val modes = mutableListOf<Int>()
    val colors = if (encoding == -223) IntArray(0) else IntArray(width * height)
}

/** One connection's RFB reader. Never allow a later rectangle to supply bytes missing from this one. */
internal class RfbDecoder : AutoCloseable {
    private val stream = Inflater()

    override fun close() = stream.end()

    fun decode(bytes: ByteArray, format: PixelFormat = rgba): List<DecodedRectangle> {
        val input = ByteBuffer.wrap(bytes)
        assertEquals(0, input.u16(), "FramebufferUpdate type and padding")
        val count = input.u16()
        assertTrue(count > 0)
        val rectangles = List(count) { readRectangle(input, count, format) }
        assertEquals(0, input.remaining(), "Trailing wire bytes")
        return rectangles
    }

    // Inspect the payload before the decoder applies its own CPIXEL width rules.
    fun inflateSingleZrleRectangle(bytes: ByteArray): ByteArray {
        val input = ByteBuffer.wrap(bytes)
        assertEquals(1, input.int)
        input.position(8)
        val pixels = input.u16() * input.u16()
        assertEquals(16, input.int)
        val length = input.int
        assertEquals(length, input.remaining())
        return inflate(input, length, pixels).array()
    }

    private fun readRectangle(input: ByteBuffer, count: Int, format: PixelFormat): DecodedRectangle {
        val rect = DecodedRectangle(input.u16(), input.u16(), input.u16(), input.u16(), input.int)
        assertTrue(rect.width > 0 && rect.height > 0)
        when (rect.encoding) {
            -223 -> {
                assertEquals(1, count)
                assertEquals(0, rect.x)
                assertEquals(0, rect.y)
            }

            0 -> for (i in rect.colors.indices) rect.colors[i] = input.color(format, compact = false)
            16 -> readZrle(input, rect, format)
            else -> error("Unexpected encoding ${rect.encoding}")
        }
        return rect
    }

    private fun readZrle(input: ByteBuffer, rect: DecodedRectangle, format: PixelFormat) {
        val length = input.int.toLong() and 0xffffffffL
        assertTrue(length in 1..input.remaining().toLong())
        val data = inflate(input, length.toInt(), rect.colors.size)
        for (top in 0 until rect.height step 64) {
            for (left in 0 until rect.width step 64) {
                readTile(data, rect, left, top, format)
            }
        }
        assertEquals(0, data.remaining(), "Trailing decompressed bytes")
    }

    private fun inflate(input: ByteBuffer, length: Int, pixels: Int): ByteBuffer {
        val start = input.position()
        stream.setInput(input.array(), input.arrayOffset() + start, length)
        input.position(start + length)
        val output = ByteArrayOutputStream()
        val scratch = ByteArray(8192)
        while (true) {
            val count = stream.inflate(scratch)
            check(!stream.finished() && !stream.needsDictionary())
            if (count == 0) {
                check(stream.needsInput() && stream.remaining == 0) { "Stalled zlib stream" }
                break
            }
            output.write(scratch, 0, count)
            check(output.size() <= pixels * 6) { "Excess tile payload" }
        }
        return ByteBuffer.wrap(output.toByteArray())
    }

    private fun readTile(data: ByteBuffer, rect: DecodedRectangle, left: Int, top: Int, format: PixelFormat) {
        val width = minOf(64, rect.width - left)
        val height = minOf(64, rect.height - top)
        val mode = data.u8()
        rect.modes.add(mode)
        val palette = IntArray(if (mode in 1..4) mode else 0) { data.color(format, compact = true) }
        var run = 0
        var current = 0
        for (y in 0 until height) {
            var packed = 0
            var remaining = 0
            for (x in 0 until width) {
                rect.colors[(top + y) * rect.width + left + x] = when (mode) {
                    0 -> data.color(format, compact = true)
                    1 -> palette.single()
                    in 2..4 -> {
                        val bits = if (mode == 2) 1 else 2
                        if (remaining == 0) {
                            packed = data.u8()
                            remaining = 8
                        }
                        remaining -= bits
                        palette[(packed ushr remaining) and ((1 shl bits) - 1)]
                    }

                    128 -> {
                        if (run == 0) {
                            current = data.color(format, compact = true)
                            run = 1
                            do {
                                val part = data.u8()
                                run += part
                                check(run <= width * height)
                            } while (part == 255)
                        }
                        run--
                        current
                    }

                    else -> error("Unexpected tile mode $mode")
                }
            }
            check(packed and ((1 shl remaining) - 1) == 0) { "Nonzero packed row padding" }
        }
        assertEquals(0, run, "Run crossed a tile boundary")
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and 255

    private fun ByteBuffer.u16(): Int = short.toInt() and 65535

    // Read the negotiated integer in client order. Compact pixels omit one unused byte.
    private fun ByteBuffer.color(format: PixelFormat, compact: Boolean): Int = with(format) {
        val fitsLow = redMax.toLong() shl redShift < 0x1000000 &&
                greenMax.toLong() shl greenShift < 0x1000000 && blueMax.toLong() shl blueShift < 0x1000000
        val fitsHigh = minOf(redShift, greenShift, blueShift) >= 8
        val shortened = compact && bitsPerPixel == 32 && depth <= 24 && (fitsLow || fitsHigh)
        val count = if (shortened) 3 else bitsPerPixel / 8
        var value = 0
        repeat(count) {
            val byte = if (bigEndian) count - it - 1 else it
            value = value or (u8() shl (8 * byte))
        }
        if (shortened && !fitsLow) value = value shl 8
        if (!compact && (format == rgba || format == bgra)) {
            check(value ushr 24 == 255) { "Lost opaque padding during raw copy or red/blue swap" }
        }
        value and ((redMax shl redShift) or (greenMax shl greenShift) or (blueMax shl blueShift))
    }

    internal companion object {
        fun WriteResult.Ready.readBytes(): ByteArray {
            assertTrue(buffers.isNotEmpty())
            val copy = ByteArray(buffers.sumOf { it.remaining() })
            var offset = 0
            for (buffer in buffers) {
                assertTrue(buffer.isReadOnly && buffer.hasRemaining())
                assertEquals(0, buffer.position())
                val count = buffer.remaining()
                buffer.get(copy, offset, count)
                offset += count
            }
            return copy
        }
    }
}
