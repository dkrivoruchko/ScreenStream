package io.screenstream.capture.vnc

import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ImageSize

/**
 * Immutable metadata for submitted pixels during one availability interval.
 *
 * Pass the exact instance from [VncCaptureEncoder.latestFrameInfo] and its originating encoder to
 * [VncEncodingSession.encode]. A compatible resume can offer the same metadata and pixels through a fresh instance.
 */
public class VncFrameInfo internal constructor(
    internal val outputInfo: CaptureOutputInfo,
    internal val presentationTimeNs: Long,
    internal val sequence: Long,
    internal val generation: Long,
) {
    /** Dimensions of the submitted pixels. Use them to bound the rectangle for this instance. */
    public val finalImageSize: ImageSize get() = outputInfo.finalImageSize
}
