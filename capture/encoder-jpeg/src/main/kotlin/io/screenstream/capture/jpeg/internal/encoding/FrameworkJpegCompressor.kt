package io.screenstream.capture.jpeg.internal.encoding

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Build
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.jpeg.internal.FrameMetadata
import io.screenstream.capture.jpeg.internal.RgbaInput
import io.screenstream.capture.jpeg.internal.checkRgbaBuffer
import io.screenstream.capture.jpeg.internal.storage.JpegBlocks
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import java.nio.ByteBuffer

/**
 * The worker alone uses the bitmap and scratch row. Once the copy is complete, a quality
 * change can reuse the bitmap even if the engine has overwritten the direct buffer.
 */
internal class FrameworkJpegCompressor {
    private var bitmap: Bitmap? = null
    private var argbRow: IntArray? = null

    internal var retainedMetadata: FrameMetadata? = null
        private set

    /** The caller retains ownership of [input]. Only a failed storage allocation returns a failure. */
    internal fun copyInput(input: RgbaInput): InputFailure? {
        val layout = input.layout
        val buffer = input.buffer
        checkRgbaBuffer(buffer, layout)

        if (bitmap == null) prepareBitmap(layout)?.let { return it }
        val target = checkNotNull(bitmap)
        check(target.width == layout.widthPx && target.height == layout.heightPx)
        // A partial copy can mix two frames. Invalidate the old metadata before changing any pixels.
        retainedMetadata = null
        val row = argbRow
        if (row == null) {
            target.copyPixelsFromBuffer(buffer)
        } else {
            copyToPaddedBitmap(target, buffer, layout, row)
        }
        retainedMetadata = input.metadata
        return null
    }

    /** On normal return, close [output] and check for write failures before publishing. */
    internal fun compress(quality: Int, output: JpegBlocks): Boolean {
        check(retainedMetadata != null && quality in 0..100)
        check(output.byteCount == 0 && output.failure == null)
        return checkNotNull(bitmap).compress(Bitmap.CompressFormat.JPEG, quality, output)
    }

    /** A failed copy can leave an allocated bitmap without metadata. Check its dimensions before reuse. */
    internal fun releaseIfDimensionsChanged(layout: Rgba8888Layout) {
        val current = bitmap ?: return
        if (current.width != layout.widthPx || current.height != layout.heightPx) release()
    }

    internal fun release() {
        retainedMetadata = null
        argbRow = null
        val current = bitmap ?: return
        bitmap = null
        current.recycle()
        check(current.isRecycled)
    }

    @SuppressLint("UseKtx")
    private fun prepareBitmap(layout: Rgba8888Layout): InputFailure? {
        val target = try {
            Bitmap.createBitmap(layout.widthPx, layout.heightPx, Bitmap.Config.ARGB_8888)
        } catch (cause: OutOfMemoryError) {
            return InputFailure(ScreenCaptureProblem.ResourceExhausted, cause)
        }
        bitmap = target
        val needsScratchRow = try {
            check(!target.isRecycled && target.isMutable && target.config == Bitmap.Config.ARGB_8888)
            check(target.width == layout.widthPx && target.height == layout.heightPx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                check(target.colorSpace == ColorSpace.get(ColorSpace.Named.SRGB))
            }
            val rowStrideBytes = target.rowBytes
            check(rowStrideBytes >= layout.rowByteCount)
            val bitmapByteCount = rowStrideBytes.toLong() * layout.heightPx
            check(bitmapByteCount == target.byteCount.toLong() && bitmapByteCount <= target.allocationByteCount.toLong())
            rowStrideBytes > layout.rowByteCount
        } catch (failure: Throwable) {
            releaseAfterFailure(failure)
            throw failure
        }
        if (needsScratchRow) {
            argbRow = try {
                IntArray(layout.widthPx)
            } catch (failure: Throwable) {
                releaseAfterFailure(failure)
                if (failure !is OutOfMemoryError) throw failure
                return InputFailure(ScreenCaptureProblem.ResourceExhausted, failure)
            }
        }
        return null
    }

    private fun releaseAfterFailure(failure: Throwable) {
        // A failed release takes precedence over the original allocation or validation failure.
        try {
            release()
        } catch (releaseFailure: Throwable) {
            releaseFailure.addSuppressed(failure)
            throw releaseFailure
        }
    }

    // The engine supplies tightly packed, opaque RGBA rows. For a padded bitmap, pack one row
    // as ARGB and let setPixels handle the destination stride. Byte reads avoid byte-order assumptions.
    private fun copyToPaddedBitmap(target: Bitmap, buffer: ByteBuffer, layout: Rgba8888Layout, row: IntArray) {
        for (y in 0..<layout.heightPx) {
            val rowOffset = y * layout.rowByteCount
            for (x in row.indices) {
                val pixelOffset = rowOffset + x * Rgba8888Layout.BYTES_PER_PIXEL
                val red = buffer[pixelOffset].toInt() and 0xFF
                val green = buffer[pixelOffset + 1].toInt() and 0xFF
                val blue = buffer[pixelOffset + 2].toInt() and 0xFF
                row[x] = OPAQUE_ALPHA_MASK or (red shl 16) or (green shl 8) or blue
            }
            target.setPixels(row, 0, layout.widthPx, 0, y, layout.widthPx, 1)
        }
    }

    private companion object {
        private const val OPAQUE_ALPHA_MASK: Int = -0x1000000
    }
}
