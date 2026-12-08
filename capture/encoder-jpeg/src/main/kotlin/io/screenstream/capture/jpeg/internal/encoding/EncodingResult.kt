package io.screenstream.capture.jpeg.internal.encoding

import io.screenstream.capture.ScreenCaptureProblem

internal fun interface EncodingResultCallback {
    fun onResult(result: EncodingResult)
}

/** Result reported through [EncodingResultCallback] for an input whose settlement was transferred. */
internal sealed interface EncodingResult {
    /**
     * Reporting this result transfers the immutable payload to JPEG output. Output decides whether to commit it.
     *
     * @property encodeDurationNanos Successful encode duration in nonnegative elapsed-realtime nanoseconds.
     */
    class Encoded(internal val payload: EncodedPayload, internal val encodeDurationNanos: Long) : EncodingResult {
        init {
            require(encodeDurationNanos >= 0L)
        }
    }

    /** A safely settled Framework compressor rejection drops this frame and leaves the backend available. */
    data object CompressionRejected : EncodingResult

    /** The prepared input layout's readiness became invalid. The engine rechecks readiness while admission remains open. */
    data object TargetReadinessInvalidated : EncodingResult

    /** Processing failed. The stable [problem] can fail the capture session if this production is still current. */
    class Failed(internal val problem: ScreenCaptureProblem, internal val cause: Throwable?) : EncodingResult

    /** Cutoff prevented work from entering or made a returned result ineligible for output. */
    data object SuppressedByCutoff : EncodingResult
}

/** Complete encoded storage. Relinquish all mutable aliases before transferring it by reporting [EncodingResult.Encoded]. */
internal interface EncodedPayload {
    /** Positive and constant for the lifetime of this payload. */
    val byteCount: Int

    /** Copies the entire payload into the validated destination at [destinationOffset] and returns [byteCount]. */
    fun copyTo(destination: ByteArray, destinationOffset: Int): Int
}
