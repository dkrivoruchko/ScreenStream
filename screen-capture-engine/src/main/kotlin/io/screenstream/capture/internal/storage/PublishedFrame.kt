package io.screenstream.capture.internal.storage

import io.screenstream.capture.CaptureOutputInfo

/**
 * Immutable payload and metadata for a fresh output candidate. Session commitment makes the same frame eligible for
 * delivery. Cached-first delivery reuses that committed frame and its original metadata.
 */
internal class PublishedFrame(
    internal val payload: ImmutableEncodedPayload,
    internal val outputInfo: CaptureOutputInfo,
    internal val sequence: Long,
    internal val outputTimestampElapsedRealtimeNanos: Long,
) {
    init {
        require(sequence > 0L)
        require(outputTimestampElapsedRealtimeNanos >= 0L)
    }
}
