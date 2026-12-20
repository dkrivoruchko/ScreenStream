package io.screenstream.capture.jpeg

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.jpeg.internal.EncodedJpeg

/**
 * A complete JPEG borrowed for one [JpegEncoder.consumeFrames] callback. Outside that callback
 * or on any other thread, reading a property or calling [copyTo] throws [IllegalStateException].
 * You can keep copied bytes and immutable metadata values after the callback ends.
 */
public class JpegFrame private constructor(jpeg: EncodedJpeg) {
    private var borrowedJpeg: EncodedJpeg? = jpeg

    @Volatile
    private var callbackThread: Thread? = Thread.currentThread()

    /** Number of bytes needed to copy the entire JPEG. Always positive. */
    public val byteCount: Int get() = checkedJpeg().byteCount

    /** Capture settings and geometry of the original pixels, even on replay or re-encoding. */
    public val outputInfo: CaptureOutputInfo get() = checkedJpeg().outputInfo

    /**
     * Time since boot in nanoseconds, including deep sleep, when the engine granted the read
     * before borrowing the input buffer. Replays and re-encodes preserve the original read grant time.
     * Several deliveries can share this timestamp.
     */
    public val readGrantTimeNs: Long get() = checkedJpeg().readGrantTimeNs

    /** Quality hint in `0..100` used for this JPEG, even if the encoder has since changed quality. */
    public val quality: Int get() = checkedJpeg().quality

    /**
     * Copies the entire JPEG into [destination] at [offset] and returns [byteCount].
     *
     * @throws IndexOutOfBoundsException if [offset] is negative or the JPEG does not fit. The
     * destination is unchanged in either case.
     * @throws IllegalStateException outside the callback or on another thread.
     */
    public fun copyTo(destination: ByteArray, offset: Int = 0): Int = checkedJpeg().copyTo(destination, offset)

    private fun checkedJpeg(): EncodedJpeg {
        check(callbackThread === Thread.currentThread()) { "Access the JPEG only on the callback thread during the callback" }
        return checkNotNull(borrowedJpeg)
    }

    internal companion object {
        // A fresh wrapper keeps an escaped frame invalid even if the next callback replays the same JPEG.
        fun deliver(jpeg: EncodedJpeg, onFrame: (JpegFrame) -> Unit) {
            val frame = JpegFrame(jpeg)
            try {
                onFrame(frame)
            } finally {
                frame.borrowedJpeg = null
                frame.callbackThread = null
            }
        }
    }
}
