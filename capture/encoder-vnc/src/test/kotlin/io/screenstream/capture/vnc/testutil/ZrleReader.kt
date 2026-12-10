package io.screenstream.capture.vnc.testutil

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Inflater
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Reads RFC 6143 ZRLE rectangles using one zlib stream and returns CPIXELs in framebuffer row order. */
internal class ZrleReader : AutoCloseable {
    private val stream = Inflater()

    fun read(payload: ByteArray, width: Int, height: Int, pixelBytes: Int): ByteArray {
        val input = inflate(payload)
        val rectangle = ByteArray(width * height * pixelBytes)
        for (tileY in 0 until height step 64) {
            for (tileX in 0 until width step 64) {
                val tileWidth = minOf(64, width - tileX)
                val tileHeight = minOf(64, height - tileY)
                val tile = readTile(input, tileWidth, tileHeight, pixelBytes)
                val rowBytes = tileWidth * pixelBytes
                repeat(tileHeight) { row ->
                    tile.copyInto(
                        rectangle,
                        destinationOffset = ((tileY + row) * width + tileX) * pixelBytes,
                        startIndex = row * rowBytes,
                        endIndex = (row + 1) * rowBytes,
                    )
                }
            }
        }
        assertFalse(input.hasRemaining(), "ZRLE contains data beyond the requested rectangle")
        return rectangle
    }

    private fun inflate(payload: ByteArray): ByteBuffer {
        val length = ByteBuffer.wrap(payload).int
        assertEquals(payload.size - Int.SIZE_BYTES, length)
        assertTrue(length > 0)
        stream.setInput(payload, Int.SIZE_BYTES, length)

        val output = ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        while (true) {
            val count = stream.inflate(chunk)
            if (count == 0) break
            output.write(chunk, 0, count)
        }
        assertTrue(stream.needsInput(), "ZRLE rectangle did not consume its complete zlib payload")
        assertFalse(stream.finished(), "ZRLE rectangles share an open zlib stream")
        return ByteBuffer.wrap(output.toByteArray())
    }

    private fun readTile(input: ByteBuffer, width: Int, height: Int, pixelBytes: Int): ByteArray {
        val pixels = ByteArray(width * height * pixelBytes)
        when (val mode = input.readUnsignedByte()) {
            0 -> input.get(pixels)
            1 -> {
                val color = input.readPixel(pixelBytes)
                writeRun(pixels, offset = 0, color, count = width * height)
            }

            in 2..16 -> {
                val palette = List(mode) { input.readPixel(pixelBytes) }
                val bitsPerIndex = when (mode) {
                    2 -> 1
                    in 3..4 -> 2
                    else -> 4
                }
                val indicesPerByte = 8 / bitsPerIndex
                val mask = (1 shl bitsPerIndex) - 1
                repeat(height) { row ->
                    var packed = 0
                    repeat(width) { column ->
                        val indexInByte = column % indicesPerByte
                        if (indexInByte == 0) packed = input.readUnsignedByte()
                        val shift = (indicesPerByte - indexInByte - 1) * bitsPerIndex
                        val color = palette[(packed ushr shift) and mask]
                        color.copyInto(pixels, destinationOffset = (row * width + column) * pixelBytes)
                    }
                }
            }

            128, in 130..255 -> {
                val palette = List(mode - 128) { input.readPixel(pixelBytes) }
                var offset = 0
                while (offset < pixels.size) {
                    val color: ByteArray
                    val count: Int
                    if (palette.isEmpty()) {
                        color = input.readPixel(pixelBytes)
                        count = input.readRunLength()
                    } else {
                        val index = input.readUnsignedByte()
                        color = palette[index and 0x7f]
                        count = if (index < 128) 1 else input.readRunLength()
                    }
                    offset = writeRun(pixels, offset, color, count)
                }
            }

            else -> error("Invalid ZRLE tile subencoding: $mode")
        }
        return pixels
    }

    private fun writeRun(pixels: ByteArray, offset: Int, color: ByteArray, count: Int): Int {
        assertTrue(count in 1..(pixels.size - offset) / color.size, "ZRLE run exceeds its tile")
        repeat(count) { color.copyInto(pixels, destinationOffset = offset + it * color.size) }
        return offset + count * color.size
    }

    private fun ByteBuffer.readPixel(pixelBytes: Int): ByteArray = ByteArray(pixelBytes).also { get(it) }

    private fun ByteBuffer.readUnsignedByte(): Int = get().toInt() and 0xff

    private fun ByteBuffer.readRunLength(): Int {
        var length = 1
        do {
            val part = readUnsignedByte()
            length += part
        } while (part == 255)
        return length
    }

    override fun close() = stream.end()
}
