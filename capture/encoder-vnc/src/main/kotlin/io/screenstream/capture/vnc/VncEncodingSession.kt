package io.screenstream.capture.vnc

import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.vnc.internal.encoding.ZrleEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater

/**
 * Owns one ordered RFB peer's codec resources. Keep this instance across capture runs and changes to
 * encoding or pixel format. Deliver every successful ZRLE payload in encode order. If one is abandoned,
 * reordered, or delivered in part, close this session and end that peer stream.
 *
 * @param createDeflater Supplies a fresh, zlib-wrapped [Deflater] with no preset dictionary when ZRLE first needs it.
 * The factory must return without calling back into this session. The session takes exclusive ownership
 * and ends the compressor on close.
 */
public class VncEncodingSession(
    private val createDeflater: () -> Deflater = ::Deflater,
) : AutoCloseable {
    private var closed = false
    private var zrleEncoder: ZrleEncoder? = null

    /**
     * Encodes [rectangle] when [expectedFrame] is the current instance for [captureEncoder], or returns null
     * if access is unavailable. Supply the peer's negotiated [pixelFormat] and selected [encoding].
     * The returned array belongs to the caller. Pixel access ends before this call returns.
     * Raw returns packed pixels in row order. ZRLE returns a four-byte big-endian compressed length followed
     * by this rectangle's compressed bytes. If the stream may have advanced when an encode fails, the session
     * closes and propagates the failure.
     *
     * @throws IllegalArgumentException if the rectangle exceeds the bounds of an admitted frame.
     * @throws IllegalStateException if this session is closed.
     */
    @Synchronized
    public fun encode(
        captureEncoder: VncCaptureEncoder,
        expectedFrame: VncFrameInfo,
        rectangle: RfbRectangle,
        pixelFormat: RfbTrueColorPixelFormat,
        encoding: RfbEncoding,
    ): ByteArray? {
        check(!closed) { "VNC encoding session is closed" }
        var streamMayHaveAdvanced = false
        try {
            return captureEncoder.withCurrentFramePixels(expectedFrame) { rgba ->
                val frameSize = expectedFrame.finalImageSize
                require(rectangle.x + rectangle.width <= frameSize.widthPx && rectangle.y + rectangle.height <= frameSize.heightPx) {
                    "RFB rectangle exceeds the frame bounds"
                }
                when (encoding) {
                    RfbEncoding.Raw -> encodeRaw(rgba, frameSize.widthPx, rectangle, pixelFormat)
                    RfbEncoding.Zrle -> {
                        val encoder = zrleEncoder ?: ZrleEncoder(createDeflater).also { zrleEncoder = it }
                        encoder.encode(rgba, frameSize.widthPx, rectangle, pixelFormat) { streamMayHaveAdvanced = true }
                    }
                }
            }
        } catch (failure: Throwable) {
            // A failure while releasing the pin also prevents the caller from receiving the advanced bytes.
            if (streamMayHaveAdvanced) {
                try {
                    close()
                } catch (closeFailure: Throwable) {
                    if (closeFailure !== failure) failure.addSuppressed(closeFailure)
                }
            }
            throw failure
        }
    }

    /** Closes this session after any entered encode finishes. Repeated calls have no effect. */
    @Synchronized
    public override fun close() {
        if (closed) return
        closed = true
        val encoder = zrleEncoder
        zrleEncoder = null
        encoder?.close()
    }

    private fun encodeRaw(
        rgba: ByteBuffer,
        frameWidthPx: Int,
        rectangle: RfbRectangle,
        pixelFormat: RfbTrueColorPixelFormat,
    ): ByteArray {
        val payloadByteCount = Math.toIntExact(rectangle.width.toLong() * rectangle.height * pixelFormat.bytesPerPixel)
        val payload = ByteArray(payloadByteCount)
        val channelsFillBytes = pixelFormat.bitsPerPixel == Int.SIZE_BITS &&
                pixelFormat.redMax == 0xff && pixelFormat.greenMax == 0xff && pixelFormat.blueMax == 0xff &&
                pixelFormat.redShift % Byte.SIZE_BITS == 0 &&
                pixelFormat.greenShift % Byte.SIZE_BITS == 0 &&
                pixelFormat.blueShift % Byte.SIZE_BITS == 0
        if (channelsFillBytes) {
            val littleEndian = pixelFormat.byteOrder == ByteOrder.LITTLE_ENDIAN
            fun wireOffset(shift: Int): Int {
                val offset = shift / Byte.SIZE_BITS
                return if (littleEndian) offset else Int.SIZE_BYTES - 1 - offset
            }

            val redOffset = wireOffset(pixelFormat.redShift)
            val greenOffset = wireOffset(pixelFormat.greenShift)
            val blueOffset = wireOffset(pixelFormat.blueShift)
            // The unused byte stays zero in the new payload.
            forEachRawPixel(frameWidthPx, rectangle, pixelFormat.bytesPerPixel) { sourceOffset, outputOffset ->
                payload[outputOffset + redOffset] = rgba.get(sourceOffset)
                payload[outputOffset + greenOffset] = rgba.get(sourceOffset + 1)
                payload[outputOffset + blueOffset] = rgba.get(sourceOffset + 2)
            }
        } else {
            forEachRawPixel(frameWidthPx, rectangle, pixelFormat.bytesPerPixel) { sourceOffset, outputOffset ->
                val pixel = pixelFormat.packPixel(rgba, sourceOffset)
                pixelFormat.writePixel(payload, outputOffset, pixel, pixelFormat.bytesPerPixel)
            }
        }
        return payload
    }

    private inline fun forEachRawPixel(
        frameWidthPx: Int,
        rectangle: RfbRectangle,
        outputBytesPerPixel: Int,
        writePixel: (sourceOffset: Int, outputOffset: Int) -> Unit,
    ) {
        var outputOffset = 0
        for (row in rectangle.y..<rectangle.y + rectangle.height) {
            var sourceOffset = (row * frameWidthPx + rectangle.x) * Rgba8888Layout.BYTES_PER_PIXEL
            repeat(rectangle.width) {
                writePixel(sourceOffset, outputOffset)
                sourceOffset += Rgba8888Layout.BYTES_PER_PIXEL
                outputOffset += outputBytesPerPixel
            }
        }
    }
}
