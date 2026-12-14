package io.screenstream.capture.jpeg.internal.encoding

import android.graphics.BitmapFactory
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import io.screenstream.capture.jpeg.DeviceJpegFixture
import io.screenstream.capture.jpeg.internal.storage.JpegBlocks
import io.screenstream.capture.sink.Rgba8888Layout
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.util.Random
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class NativeJpegCompressorTest {
    @Test
    @SdkSuppress(maxSdkVersion = Build.VERSION_CODES.Q)
    fun libraryLoadsWithoutPlatformCompressor() {
        System.loadLibrary("screenstream_jpeg")
        assertNull(NativeJpegCompressor.createIfAvailable())
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.R)
    fun nativeCompressorEncodesTilePattern() {
        val bytes = createCompressor().encode(DeviceJpegFixture.layout, DeviceJpegFixture.tilePattern())
        DeviceJpegFixture.assertDecodedJpegMatchesPattern(bytes)
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.R)
    fun nativeCompressorTransfersMultipleSegments() {
        val layout = Rgba8888Layout.create(512, 512)
        val random = Random(12345L)
        val pixels = ByteArray(layout.byteCount)
        for (offset in pixels.indices step Rgba8888Layout.BYTES_PER_PIXEL) {
            val gray = random.nextInt(256).toByte()
            pixels[offset] = gray
            pixels[offset + 1] = gray
            pixels[offset + 2] = gray
            pixels[offset + 3] = 0xff.toByte()
        }
        val compressor = createCompressor()
        val bytes = compressor.encode(layout, pixels)
        assertTrue(bytes.size > 65_536, "Fixture did not exercise a second native segment")
        fun endsWithEoi(data: ByteArray): Boolean =
            data.size >= 2 && data[data.lastIndex - 1] == 0xff.toByte() && data.last() == 0xd9.toByte()

        assertTrue(endsWithEoi(bytes), "Missing JPEG end marker")
        assertFalse(endsWithEoi(bytes.copyOf(bytes.size - 1)))
        val options = BitmapFactory.Options()
        val decoded = assertNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        try {
            assertEquals("image/jpeg", options.outMimeType)
            assertEquals(layout.widthPx, decoded.width)
            assertEquals(layout.heightPx, decoded.height)
            // A decoder can accept truncated input. Check the actual noise at the end of the scan.
            val lastRow = IntArray(layout.widthPx)
            decoded.getPixels(lastRow, 0, lastRow.size, 0, decoded.height - 1, lastRow.size, 1)
            val rowStart = pixels.size - layout.rowByteCount
            for (shift in listOf(16, 8, 0)) {
                val error = lastRow.indices.sumOf { x ->
                    val expected = pixels[rowStart + (x * Rgba8888Layout.BYTES_PER_PIXEL)].toInt() and 255
                    abs(((lastRow[x] ushr shift) and 255) - expected)
                }
                assertTrue(error.toDouble() / lastRow.size <= 36.0, "Decoded final row lost the noise pattern")
            }
        } finally {
            decoded.recycle()
        }

        // The same JNI sink must bind to fresh output after the multi-segment transfer.
        val tileJpeg = compressor.encode(DeviceJpegFixture.layout, DeviceJpegFixture.tilePattern())
        DeviceJpegFixture.assertDecodedJpegMatchesPattern(tileJpeg)
    }

    private fun createCompressor(): NativeJpegCompressor {
        return assertNotNull(NativeJpegCompressor.createIfAvailable())
    }

    private fun NativeJpegCompressor.encode(layout: Rgba8888Layout, pixels: ByteArray): ByteArray {
        val input = ByteBuffer.allocateDirect(layout.byteCount)
        input.put(pixels)
        input.flip()
        val output = JpegBlocks()
        output.open()
        try {
            val result = compress(input, layout, DeviceJpegFixture.JPEG_QUALITY, output)
            output.close()
            assertEquals(NativeJpegCompressor.Result.Success, result)
            output.markReady()
        } catch (failure: Throwable) {
            output.discard()
            throw failure
        }
        val bytes = ByteArray(output.byteCount)
        assertEquals(bytes.size, output.copyTo(bytes, 0))
        return bytes
    }
}
