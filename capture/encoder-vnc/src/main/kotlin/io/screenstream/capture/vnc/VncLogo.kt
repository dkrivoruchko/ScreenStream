package io.screenstream.capture.vnc

import io.screenstream.capture.sink.Rgba8888Layout
import java.nio.ByteBuffer

/**
 * Standby artwork for requested updates when no screen image is published.
 * The encoder centers it at its original size and clips it to the viewer’s framebuffer.
 *
 * Copies [argb] and composites it once over the opaque [backgroundArgb]. Both use packed
 * ARGB with alpha in the high byte. The array holds one straight-alpha pixel per element
 * in top-down rows without padding.
 *
 * @throws IllegalArgumentException for nonpositive dimensions, a nonopaque background or
 * an array that does not contain exactly one element per pixel.
 * @throws ArithmeticException if the RGBA byte count exceeds `Int.MAX_VALUE`.
 */
public class VncLogo(
    internal val width: Int,
    internal val height: Int,
    argb: IntArray,
    backgroundArgb: Int,
) {
    internal val backgroundRgba: Int = (backgroundArgb shl 8) or 255
    internal val pixels: ByteBuffer

    init {
        require((backgroundArgb ushr 24) == 255)
        val layout = Rgba8888Layout.create(width, height)
        require(argb.size == width * height)
        val result = ByteBuffer.allocate(layout.byteCount)
        for (pixel in argb) {
            val alpha = pixel ushr 24
            for (channel in 0..2) {
                val shift = 16 - channel * 8
                val source = (pixel ushr shift) and 255
                val background = (backgroundArgb ushr shift) and 255
                result.put(((source * alpha + background * (255 - alpha) + 127) / 255).toByte())
            }
            result.put(255.toByte())
        }
        result.flip()
        pixels = result.asReadOnlyBuffer()
    }
}
