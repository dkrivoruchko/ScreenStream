package io.screenstream.capture.vnc.internal

import io.screenstream.capture.vnc.PixelFormat
import java.nio.ByteBuffer

/** Packed colors have their first wire byte in the most significant used byte. */
internal class PixelConversion(val format: PixelFormat) {
    val pixelBytes = format.bitsPerPixel / 8
    private val red = channel(format.redMax, format.redShift)
    private val green = channel(format.greenMax, format.greenShift)
    private val blue = channel(format.blueMax, format.blueShift)
    private val mask = red[255] or green[255] or blue[255]
    private val compactable = pixelBytes == 4 && format.depth <= 24
    private val lowThree = compactable && mask ushr 24 == 0
    private val highThree = compactable && !lowThree && mask and 255 == 0
    val compactBytes = if (lowThree || highThree) 3 else pixelBytes
    val copyRgba = pixelBytes == 4 && red[255] == 255 && green[255] == 0xff00 &&
            blue[255] == 0xff0000 && !format.bigEndian
    val swapRedBlue = pixelBytes == 4 && red[255] == 0xff0000 && green[255] == 0xff00 &&
            blue[255] == 255 && !format.bigEndian
    val compactRgb = compactBytes == 3 && (copyRgba || swapRedBlue)

    private fun channel(max: Int, shift: Int): IntArray = IntArray(256) { ((it * max + 127) / 255) shl shift }

    private fun pack(rgba: Int): Int = red[rgba ushr 24] or green[rgba ushr 16 and 255] or blue[rgba ushr 8 and 255]

    private fun order(value: Int, bytes: Int): Int =
        if (format.bigEndian) value else Integer.reverseBytes(value) ushr ((4 - bytes) * 8)

    fun pixel(rgba: Int): Int = when {
        copyRgba -> rgba
        swapRedBlue -> (rgba and 0x00ff00ff) or (rgba ushr 24 shl 8) or (rgba shl 16 and 0xff000000.toInt())
        else -> order(pack(rgba), pixelBytes)
    }

    fun compact(rgba: Int): Int {
        // Compact RGB and BGR drop the padding byte. The generic path repacks RGB and zeros unused bits.
        if (compactRgb) return pixel(rgba) ushr 8
        val value = pack(rgba)
        return order(if (highThree) value ushr 8 else value, compactBytes)
    }

    fun write(output: ByteBuffer, color: Int, bytes: Int) {
        when (bytes) {
            1 -> output.put(color.toByte())
            2 -> output.putShort(color.toShort())
            3 -> {
                output.putShort((color ushr 8).toShort())
                output.put(color.toByte())
            }

            4 -> output.putInt(color)
        }
    }

    fun raw(output: UpdateOutput, input: ByteBuffer, startPixel: Int, pixelCount: Int) {
        if (copyRgba) {
            output.copy(input, startPixel * 4, pixelCount * 4)
            return
        }
        var position = startPixel
        val end = startPixel + pixelCount
        while (position < end) {
            val block = output.writable(pixelBytes)
            val limit = minOf(end, position + block.remaining() / pixelBytes)
            // Direct buffers can expose arrays too. Keep their paired writes and respect the input view's limit.
            if (swapRedBlue && !block.isDirect && block.hasArray() && input.hasArray() &&
                position >= 0 && limit <= input.limit() / 4
            ) {
                val pixels = input.array()
                val bytes = block.array()
                var source = input.arrayOffset() + position * 4
                var destination = block.arrayOffset() + block.position()
                while (position < limit) {
                    bytes[destination] = pixels[source + 2]
                    bytes[destination + 1] = pixels[source + 1]
                    bytes[destination + 2] = pixels[source]
                    bytes[destination + 3] = pixels[source + 3]
                    source += 4
                    destination += 4
                    position++
                }
                block.position(destination - block.arrayOffset())
            } else if (swapRedBlue) {
                // Both buffers are big-endian. Swap R and B in each half, leaving G and padding intact.
                while (limit - position >= 2) {
                    val pair = input.getLong(position * 4)
                    val greenAndPadding = pair and 0x00ff00ff00ff00ffL
                    val redBits = (pair ushr 16) and 0x0000ff000000ff00L
                    val blueBits = (pair and 0x0000ff000000ff00L) shl 16
                    block.putLong(greenAndPadding or redBits or blueBits)
                    position += 2
                }
            }
            while (position < limit) {
                write(block, pixel(input.getInt(position * 4)), pixelBytes)
                position++
            }
        }
    }
}
