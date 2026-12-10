package io.screenstream.capture.vnc

import android.graphics.Bitmap
import kotlin.math.roundToInt

private const val MAX_BITMAP_DIMENSION = 1024

/**
 * Copies a readable static [bitmap] of at most 1024 pixels per side for idle framebuffer updates.
 * The caller retains ownership and can recycle the bitmap after construction. Encoding ignores alpha.
 */
public class VncIdleImage(bitmap: Bitmap) {
    private val bitmapWidth = bitmap.width
    private val bitmapHeight = bitmap.height
    private val bitmapPixels: IntArray

    init {
        require(bitmapWidth in 1..MAX_BITMAP_DIMENSION && bitmapHeight in 1..MAX_BITMAP_DIMENSION) {
            "Invalid VNC idle bitmap size"
        }
        bitmapPixels = IntArray(bitmapWidth * bitmapHeight)
        bitmap.getPixels(bitmapPixels, 0, bitmapWidth, 0, 0, bitmapWidth, bitmapHeight)
    }

    /**
     * Returns owned Raw bytes for [rectangle] in the given framebuffer. The bitmap is centered on black
     * and scaled down to fit when needed. Peers can share this image across requests.
     *
     * @throws IllegalArgumentException if the framebuffer or rectangle bounds are invalid.
     * @throws ArithmeticException if the payload byte count exceeds the range of [Int].
     */
    public fun encodeRaw(
        framebufferWidth: Int,
        framebufferHeight: Int,
        rectangle: RfbRectangle,
        pixelFormat: RfbTrueColorPixelFormat,
    ): ByteArray {
        require(framebufferWidth in 1..MAX_RFB_DIMENSION && framebufferHeight in 1..MAX_RFB_DIMENSION) {
            "Invalid RFB framebuffer size"
        }
        require(rectangle.x + rectangle.width <= framebufferWidth && rectangle.y + rectangle.height <= framebufferHeight) {
            "RFB rectangle exceeds the framebuffer bounds"
        }

        val bytesPerPixel = pixelFormat.bytesPerPixel
        val payload = ByteArray(Math.toIntExact(rectangle.width.toLong() * rectangle.height * bytesPerPixel))
        val scale = minOf(1.0, framebufferWidth.toDouble() / bitmapWidth, framebufferHeight.toDouble() / bitmapHeight)
        val width = (bitmapWidth * scale).roundToInt().coerceAtLeast(1)
        val height = (bitmapHeight * scale).roundToInt().coerceAtLeast(1)
        val left = (framebufferWidth - width) / 2
        val top = (framebufferHeight - height) / 2
        val startX = maxOf(rectangle.x, left)
        val endX = minOf(rectangle.x + rectangle.width, left + width)
        val startY = maxOf(rectangle.y, top)
        val endY = minOf(rectangle.y + rectangle.height, top + height)
        if (startX >= endX || startY >= endY) return payload

        for (y in startY..<endY) {
            // Sample at the center of each scaled pixel. The rest of the payload stays black.
            val sourceY = ((y - top) * bitmapHeight + bitmapHeight / 2) / height
            val rowOffset = sourceY * bitmapWidth
            var outputOffset = ((y - rectangle.y) * rectangle.width + startX - rectangle.x) * bytesPerPixel
            for (x in startX..<endX) {
                val sourceX = ((x - left) * bitmapWidth + bitmapWidth / 2) / width
                val argb = bitmapPixels[rowOffset + sourceX]
                val pixel = pixelFormat.packPixel((argb ushr 16).toByte(), (argb ushr 8).toByte(), argb.toByte())
                pixelFormat.writePixel(payload, outputOffset, pixel, bytesPerPixel)
                outputOffset += bytesPerPixel
            }
        }
        return payload
    }
}
