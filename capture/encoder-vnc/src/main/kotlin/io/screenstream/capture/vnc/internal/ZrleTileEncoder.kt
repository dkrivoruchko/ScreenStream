package io.screenstream.capture.vnc.internal

import io.screenstream.capture.vnc.internal.UpdateEncoder.Image
import java.nio.ByteBuffer

/** Worker-owned scratch. The next encode overwrites the bytes consumed by the current compression call. */
internal class ZrleTileEncoder {
    private val tile = ByteBuffer.allocate(1 + TILE_SIZE * TILE_SIZE * 4)
    private val palette = IntArray(4)
    private val paletteIndices = ByteArray(TILE_SIZE * TILE_SIZE)
    val bytes: ByteArray = tile.array()

    fun encode(image: Image, conversion: PixelConversion, left: Int, top: Int, width: Int, height: Int): Int {
        val screen = image.screen
        // A direct loan may expose an array. Check the actual view and account for its offset.
        if (screen != null && conversion.compactRgb && screen.hasArray()) {
            val stride = image.size.width * 4
            val start = screen.arrayOffset() + top * stride + left * 4
            return encodeRgb(screen.array(), start, stride, width, height, conversion)
        }

        tile.clear()
        if (image.isBackground(left, top, width, height)) {
            tile.put(1)
            conversion.write(tile, conversion.compact(image.backgroundRgba), conversion.compactBytes)
            return tile.position()
        }
        tile.put(0)
        var first = 0
        var solid = true
        for (y in top until top + height) {
            for (x in left until left + width) {
                val color = conversion.compact(image.rgbaAt(x, y))
                if (x == left && y == top) first = color
                if (color != first) solid = false
                conversion.write(tile, color, conversion.compactBytes)
            }
        }
        if (!solid) return tile.position()
        tile.put(0, 1)
        return 1 + conversion.compactBytes
    }

    private fun encodeRgb(source: ByteArray, start: Int, stride: Int, width: Int, height: Int, conversion: PixelConversion): Int {
        val firstChannel = if (conversion.swapRedBlue) 2 else 0
        val lastChannel = 2 - firstChannel

        fun writeColor(offset: Int, pixel: Int) {
            bytes[offset] = source[pixel + firstChannel]
            bytes[offset + 1] = source[pixel + 1]
            bytes[offset + 2] = source[pixel + lastChannel]
        }

        fun writeRun(offset: Int, pixel: Int, length: Int): Int {
            writeColor(offset, pixel)
            var index = offset + 3
            // Plain RLE stores length minus one, including a final byte even for a multiple of 255.
            var remaining = length - 1
            while (remaining >= 255) {
                bytes[index++] = 255.toByte()
                remaining -= 255
            }
            bytes[index++] = remaining.toByte()
            return index
        }

        // Try runs across row boundaries within this tile. Allow one byte per pixel before zlib.
        val budget = 1 + width * height
        var index = 1
        var runStart = start
        var runLength = 0
        for (row in 0 until height) {
            var pixel = start + row * stride
            val end = pixel + width * 4
            while (pixel < end) {
                if (source[pixel] != source[runStart] || source[pixel + 1] != source[runStart + 1] ||
                    source[pixel + 2] != source[runStart + 2]
                ) {
                    index = writeRun(index, runStart, runLength)
                    if (index > budget) return writePaletteOrRaw(source, start, stride, width, height, conversion)
                    runStart = pixel
                    runLength = 0
                }
                runLength++
                pixel += 4
            }
        }
        if (index == 1) {
            bytes[0] = 1
            writeColor(1, start)
            return 4
        }
        val length = writeRun(index, runStart, runLength)
        if (length > budget) return writePaletteOrRaw(source, start, stride, width, height, conversion)
        bytes[0] = 128.toByte()
        return length
    }

    // Only non-solid tiles that exceeded the Plain RLE budget reach this fallback.
    private fun writePaletteOrRaw(source: ByteArray, start: Int, stride: Int, width: Int, height: Int, conversion: PixelConversion): Int {
        val firstChannel = if (conversion.swapRedBlue) 2 else 0
        val lastChannel = 2 - firstChannel
        val rawSize = 1 + width * height * 3
        var colors = 0
        var bits = 1
        var count = 0
        for (row in 0 until height) {
            var pixel = start + row * stride
            val end = pixel + width * 4
            while (pixel < end) {
                val color = ((source[pixel + firstChannel].toInt() and 255) shl 16) or
                        ((source[pixel + 1].toInt() and 255) shl 8) or
                        (source[pixel + lastChannel].toInt() and 255)
                var id = 0
                while (id < colors && palette[id] != color) id++
                if (id == colors) {
                    if (colors == palette.size) return writeRaw(source, start, stride, width, height, firstChannel)
                    palette[colors++] = color
                    if (colors == 3) bits = 2
                    val rowBytes = (width * bits + 7) / 8
                    if (1 + colors * 3 + height * rowBytes >= rawSize) return writeRaw(source, start, stride, width, height, firstChannel)
                }
                paletteIndices[count++] = id.toByte()
                pixel += 4
            }
        }

        tile.clear()
        tile.put(colors.toByte())
        for (id in 0 until colors) conversion.write(tile, palette[id], 3)
        var index = tile.position()
        var offset = 0
        // Each row starts at the high bit of a new byte, with zero padding on the right.
        repeat(height) {
            var shift = 8
            var packed = 0
            repeat(width) {
                shift -= bits
                packed = packed or (paletteIndices[offset++].toInt() shl shift)
                if (shift == 0) {
                    bytes[index++] = packed.toByte()
                    shift = 8
                    packed = 0
                }
            }
            if (shift != 8) bytes[index++] = packed.toByte()
        }
        return index
    }

    private fun writeRaw(source: ByteArray, start: Int, stride: Int, width: Int, height: Int, firstChannel: Int): Int {
        val lastChannel = 2 - firstChannel
        bytes[0] = 0
        var index = 1
        for (row in 0 until height) {
            var pixel = start + row * stride
            val end = pixel + width * 4
            while (pixel < end) {
                bytes[index++] = source[pixel + firstChannel]
                bytes[index++] = source[pixel + 1]
                bytes[index++] = source[pixel + lastChannel]
                pixel += 4
            }
        }
        return index
    }

    internal companion object {
        const val TILE_SIZE = 64
    }
}
