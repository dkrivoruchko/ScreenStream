package io.screenstream.capture.vnc.internal

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.capture.vnc.internal.PixelRegion.Rectangle
import io.screenstream.capture.vnc.internal.ViewerSession.Update
import io.screenstream.capture.vnc.internal.ZrleTileEncoder.Companion.TILE_SIZE
import java.nio.ByteBuffer
import java.util.zip.Deflater

/** Worker-owned conversion scratch. No frame or connection is retained between updates. */
internal class UpdateEncoder(private val logo: VncLogo) {
    private val tiles = ZrleTileEncoder()
    private val artwork = logo.pixels.duplicate()
    private var background = ByteBuffer.allocate(0)
    private var backgroundWidth = 0
    private var conversion = PixelConversion(PixelFormat.RGBA)

    fun encode(update: Update): Boolean {
        if (update.cancelled) return false
        val output = update.output
        val target = update.resizeRequests?.size
        if (target != null) {
            writeDesktopSize(output, target)
            return true
        }

        val cancelled = { update.cancelled }
        val rectangles = checkNotNull(update.selected).rectangles(update.useZrle, cancelled)
            ?: update.demand.rectangles(update.useZrle, cancelled)
        if (update.cancelled) return false
        checkNotNull(rectangles) { "FramebufferUpdate rectangle count exceeds U16" }
        output.writable(4).putInt(rectangles.size)
        if (update.pixelFormat != conversion.format) {
            conversion = PixelConversion(update.pixelFormat)
            backgroundWidth = 0
        }
        val image = Image(update.demand.size, update.frame?.pixels?.duplicate())
        if (image.screen == null) {
            // A previous Raw crop may have shortened the limit, even if the background is cached.
            artwork.clear()
            if (!update.useZrle) prepareBackground(image.size.width)
        }

        var stream: Deflater? = null
        for (rect in rectangles) {
            if (update.cancelled) return false
            val header = writeRectangleHeader(output, rect, update.useZrle)
            if (update.useZrle) {
                stream = writeZrle(update, image, rect, header, stream) ?: return false
            } else if (!image.writeRaw(update, rect)) {
                return false
            }
        }
        return true
    }

    private fun writeDesktopSize(output: UpdateOutput, target: FramebufferSize) {
        val header = output.writable(16)
        header.putInt(1).putInt(0)
        header.putShort(target.width.toShort()).putShort(target.height.toShort())
        header.putInt(DESKTOP_SIZE)
    }

    private fun writeRectangleHeader(output: UpdateOutput, rect: Rectangle, zrle: Boolean): ByteBuffer {
        val header = output.writable(if (zrle) 16 else 12)
        header.putShort(rect.x.toShort()).putShort(rect.y.toShort())
        header.putShort(rect.width.toShort()).putShort(rect.height.toShort())
        header.putInt(if (zrle) ZRLE else RAW)
        return header
    }

    private fun writeZrle(update: Update, image: Image, rect: Rectangle, header: ByteBuffer, committedStream: Deflater?): Deflater? {
        val lengthOffset = header.position()
        header.putInt(0)
        val output = update.output
        val start = output.byteCount
        var stream = committedStream
        val right = rect.x + rect.width
        val bottom = rect.y + rect.height
        var y = rect.y
        while (y < bottom) {
            val height = minOf(TILE_SIZE, bottom - y)
            var x = rect.x
            while (x < right) {
                if (update.cancelled) return null
                val width = minOf(TILE_SIZE, right - x)
                val length = tiles.encode(image, conversion, x, y, width, height)
                if (stream == null) stream = update.commitZrle() ?: return null
                output.compress(stream, tiles.bytes, length)
                x += width
            }
            y += height
        }
        output.flush(checkNotNull(stream))
        header.putInt(lengthOffset, Math.toIntExact(output.byteCount - start))
        return stream
    }

    private fun prepareBackground(width: Int) {
        if (width <= backgroundWidth) return
        val rowBytes = width * conversion.pixelBytes
        if (background.capacity() < rowBytes) background = ByteBuffer.allocate(rowBytes)
        background.clear()
        val color = conversion.pixel(logo.backgroundRgba)
        repeat(width) { conversion.write(background, color, conversion.pixelBytes) }
        backgroundWidth = width
    }

    internal inner class Image(val size: FramebufferSize, val screen: ByteBuffer?) {
        private val logoLeft = (size.width - logo.width) shr 1
        private val logoTop = (size.height - logo.height) shr 1

        val backgroundRgba: Int get() = logo.backgroundRgba

        fun isBackground(left: Int, top: Int, width: Int, height: Int): Boolean =
            screen == null && (left >= logoLeft + logo.width || left + width <= logoLeft ||
                    top >= logoTop + logo.height || top + height <= logoTop)

        fun rgbaAt(x: Int, y: Int): Int = when {
            screen != null -> screen.getInt((y * size.width + x) * 4)
            x - logoLeft in 0 until logo.width && y - logoTop in 0 until logo.height ->
                artwork.getInt(((y - logoTop) * logo.width + x - logoLeft) * 4)

            else -> logo.backgroundRgba
        }

        fun writeRaw(update: Update, rect: Rectangle): Boolean {
            val output = update.output
            val bottom = rect.y + rect.height
            if (screen != null && conversion.copyRgba && rect.width == size.width) {
                // Full rows are contiguous. Keep cancellation bounded even for a full refresh.
                val rowBytes = size.width * 4
                val rowsPerBatch = maxOf(1, RAW_BATCH_BYTES / rowBytes)
                for (y in rect.y until bottom step rowsPerBatch) {
                    if (update.cancelled) return false
                    output.copy(screen, y * rowBytes, minOf(rowsPerBatch, bottom - y) * rowBytes)
                }
                return true
            }
            val right = rect.x + rect.width
            val logoStart = maxOf(rect.x, logoLeft)
            val logoEnd = minOf(right, logoLeft + logo.width)
            for (y in rect.y until bottom) {
                if (update.cancelled) return false
                if (screen != null) {
                    conversion.raw(output, screen, y * size.width + rect.x, rect.width)
                } else if (y - logoTop !in 0 until logo.height || logoStart >= logoEnd) {
                    output.copy(background, 0, rect.width * conversion.pixelBytes)
                } else {
                    output.copy(background, 0, (logoStart - rect.x) * conversion.pixelBytes)
                    val offset = (y - logoTop) * logo.width + logoStart - logoLeft
                    conversion.raw(output, artwork, offset, logoEnd - logoStart)
                    output.copy(background, 0, (right - logoEnd) * conversion.pixelBytes)
                }
            }
            return true
        }
    }

    internal companion object {
        const val RAW = 0
        const val ZRLE = 16
        const val DESKTOP_SIZE = -223
        private const val RAW_BATCH_BYTES = 64 * 1024
    }
}
