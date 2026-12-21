package io.screenstream.vnc.server

import io.screenstream.capture.vnc.EncodingPreferences
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.Viewer
import java.nio.ByteBuffer

/** Process viewer requests in wire order. Discard key, pointer and clipboard input. */
internal class RfbClientMessageReader(private val viewer: Viewer) {
    private var clipboardBytesRemaining = 0L
    private var encodingsRemaining = 0
    private val encodingPreferences = EncodingPreferences()

    /**
     * True counts one parsing step, which may consume only a payload fragment.
     * False means more input is needed or the viewer rejected the format. Rejection consumes the message.
     */
    fun read(input: ByteBuffer): Boolean {
        if (clipboardBytesRemaining != 0L) {
            val consumed = minOf(clipboardBytesRemaining, input.remaining().toLong()).toInt()
            input.position(input.position() + consumed)
            clipboardBytesRemaining -= consumed
            return consumed != 0
        }
        if (encodingsRemaining > 0) return readEncodings(input)
        if (!input.hasRemaining()) return false

        val start = input.position()
        when (input.get(start).toInt()) {
            0 -> { // SetPixelFormat
                if (input.remaining() < 20) return false
                input.position(start + 4)
                val format = PixelFormat(
                    bitsPerPixel = input.u8(),
                    depth = input.u8(),
                    bigEndian = input.u8() != 0,
                    trueColor = input.u8() != 0,
                    redMax = input.u16(),
                    greenMax = input.u16(),
                    blueMax = input.u16(),
                    redShift = input.u8(),
                    greenShift = input.u8(),
                    blueShift = input.u8(),
                )
                input.position(start + 20)
                return viewer.setPixelFormat(format)
            }

            2 -> { // SetEncodings header
                if (input.remaining() < 4) return false
                input.position(start + 2)
                encodingsRemaining = input.u16()
                encodingPreferences.reset()
                if (encodingsRemaining == 0) viewer.setEncodings(encodingPreferences)
            }

            3 -> { // FramebufferUpdateRequest
                if (input.remaining() < 10) return false
                input.position(start + 1)
                val incremental = input.u8() != 0
                viewer.request(UpdateRect(input.u16(), input.u16(), input.u16(), input.u16()), incremental)
            }

            4 -> return skip(input, 8) // KeyEvent
            5 -> return skip(input, 6) // PointerEvent
            6 -> { // ClientCutText header
                if (input.remaining() < 8) return false
                input.position(start + 4)
                // U32. Skip in bounded chunks even when the declared length exceeds Int.MAX_VALUE.
                clipboardBytesRemaining = input.int.toLong() and 0xffffffffL
            }

            else -> throw IllegalArgumentException("Unknown RFB message")
        }
        return true
    }

    private fun skip(input: ByteBuffer, bytes: Int): Boolean {
        if (input.remaining() < bytes) return false
        input.position(input.position() + bytes)
        return true
    }

    // The encoder selects from the IDs in wire order. Feed them as they arrive and never
    // allocate an array proportional to the peer's advertised preference count.
    private fun readEncodings(input: ByteBuffer): Boolean {
        if (input.remaining() < Int.SIZE_BYTES) return false
        while (encodingsRemaining > 0 && input.remaining() >= Int.SIZE_BYTES) {
            encodingPreferences.add(input.int)
            encodingsRemaining--
        }
        if (encodingsRemaining == 0) viewer.setEncodings(encodingPreferences)
        return true
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and 0xff

    private fun ByteBuffer.u16(): Int = short.toInt() and 0xffff
}
