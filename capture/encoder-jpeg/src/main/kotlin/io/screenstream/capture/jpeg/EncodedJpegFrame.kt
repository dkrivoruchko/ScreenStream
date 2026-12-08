package io.screenstream.capture.jpeg

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.jpeg.internal.output.EncodedFrameRecord

/**
 * A complete JPEG borrowed for the receiving callback. Read its properties and copy bytes on that callback's
 * thread while the callback is executing. Access outside that scope throws [IllegalStateException].
 *
 * You can keep the copied bytes and immutable metadata you read during the callback. Cached delivery preserves
 * the original bytes, metadata, and commit identity.
 */
public class EncodedJpegFrame internal constructor(frame: EncodedFrameRecord) {
    private val gate = Any()
    private var callbackThread: Thread? = Thread.currentThread()
    private var retainedFrame: EncodedFrameRecord? = frame

    /** Positive size of the complete encoded payload in bytes. */
    public val byteCount: Int get() = checkedFrame().payload.byteCount

    /** Immutable applied capture settings and geometry for these bytes. */
    public val outputInfo: CaptureOutputInfo get() = checkedFrame().outputInfo

    /** Session-local output commit number. Fresh commits start at one and never wrap. A consumer can observe gaps. */
    public val sequence: Long get() = checkedFrame().sequence

    /**
     * Elapsed-realtime sample used for the output commit, in nanoseconds since boot including deep sleep. Different
     * commits can have equal timestamps.
     */
    public val outputTimestampElapsedRealtimeNanos: Long get() = checkedFrame().outputTimestampElapsedRealtimeNanos

    /** Immutable encoder options applied to this payload. */
    public val encoderOptions: JpegOptions get() = checkedFrame().encoderOptions

    /**
     * Copies the full payload to caller-owned storage and returns [byteCount].
     *
     * @param destination array with room for [byteCount] bytes starting at [destinationOffset].
     * @param destinationOffset zero-based byte offset at which to start copying.
     * @throws IndexOutOfBoundsException if the requested destination range does not fit. The destination is unchanged
     *     when the range is invalid.
     */
    public fun copyTo(destination: ByteArray, destinationOffset: Int = 0): Int {
        val payload = checkedFrame().payload
        if ((destinationOffset < 0) || ((destinationOffset.toLong() + payload.byteCount) > destination.size)) {
            throw IndexOutOfBoundsException("destinationOffset=$destinationOffset, byteCount=${payload.byteCount}, destinationSize=${destination.size}")
        }
        return payload.copyTo(destination, destinationOffset)
    }

    /** Returns a newly allocated copy whose bytes can be kept after the callback. */
    public fun toByteArray(): ByteArray {
        val payload = checkedFrame().payload
        return ByteArray(payload.byteCount).also { payload.copyTo(it, 0) }
    }

    internal fun revoke() {
        synchronized(gate) {
            retainedFrame = null
            callbackThread = null
        }
    }

    private fun checkedFrame(): EncodedFrameRecord = synchronized(gate) {
        val frame = checkNotNull(retainedFrame) { "EncodedJpegFrame is valid only during its callback body" }
        check(callbackThread === Thread.currentThread()) { "EncodedJpegFrame is valid only on its callback thread" }
        frame
    }
}
