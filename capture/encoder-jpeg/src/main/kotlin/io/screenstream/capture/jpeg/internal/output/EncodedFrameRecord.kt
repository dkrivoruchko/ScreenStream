package io.screenstream.capture.jpeg.internal.output

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.jpeg.JpegOptions
import io.screenstream.capture.jpeg.internal.encoding.EncodedPayload

/**
 * Immutable payload and metadata with the proposed commit sequence and elapsed-realtime timestamp. Only a
 * successful fresh commit consumes that sequence and advances cadence. Cached delivery reuses the committed
 * record, including its original sequence and timestamp.
 */
internal class EncodedFrameRecord(
    internal val payload: EncodedPayload,
    internal val outputInfo: CaptureOutputInfo,
    internal val encoderOptions: JpegOptions,
    internal val sequence: Long,
    internal val outputTimestampElapsedRealtimeNanos: Long,
) {
    init {
        require(sequence > 0L)
        require(outputTimestampElapsedRealtimeNanos >= 0L)
    }
}
