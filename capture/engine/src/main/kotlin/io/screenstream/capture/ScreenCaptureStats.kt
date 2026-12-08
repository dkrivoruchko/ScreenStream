package io.screenstream.capture

import kotlin.time.Duration

/**
 * An immutable, cumulative snapshot of capture input work in one session.
 *
 * The initial snapshot has zero counts and no readback measurement. During [ScreenCaptureState.Active], activity
 * can publish a changed snapshot when its elapsed-realtime sample is at least one second after the previous
 * committed sample, initially the session creation sample. Assignment can happen later. There is no sampling timer.
 * The final snapshot includes eligible evidence consumed before freeze and is assigned before terminal state.
 * State and statistics are separate conflated flows with independent delivery.
 *
 * Counts saturate at [Long.MAX_VALUE]. Codec and delivery measurements belong to the encoder.
 *
 * @property capturedFrameCount successful RGBA fills selected before freeze, including stale fills and fills whose
 *     handback fails.
 * @property averageReadbackDuration finite, nonnegative mean of selected successful RGBA readbacks, including stale fills.
 *     A measured zero is valid. `null` means no readback sample.
 * @property staleInputDropCount successful fills selected for discard because their capture work became obsolete.
 * @property failedInputDropCount selected failed reads and immediate input settlement failures for selected reads.
 *     A failed read followed by a failed discard contributes one failure.
 */
public class ScreenCaptureStats private constructor(
    public val capturedFrameCount: Long,
    public val averageReadbackDuration: Duration?,
    public val staleInputDropCount: Long,
    public val failedInputDropCount: Long,
) {
    /** Saturating sum of reason counts. Stale input and its failed discard can contribute two distinct reasons. */
    public val inputDropReasonCount: Long get() = staleInputDropCount + minOf(failedInputDropCount, Long.MAX_VALUE - staleInputDropCount)

    public override fun equals(other: Any?): Boolean = (other is ScreenCaptureStats) &&
            (capturedFrameCount == other.capturedFrameCount) &&
            (averageReadbackDuration == other.averageReadbackDuration) &&
            (staleInputDropCount == other.staleInputDropCount) && (failedInputDropCount == other.failedInputDropCount)

    public override fun hashCode(): Int {
        var result = capturedFrameCount.hashCode()
        result = 31 * result + averageReadbackDuration.hashCode()
        result = 31 * result + staleInputDropCount.hashCode()
        return 31 * result + failedInputDropCount.hashCode()
    }

    public override fun toString(): String =
        "ScreenCaptureStats(capturedFrameCount=$capturedFrameCount, averageReadbackDuration=$averageReadbackDuration, " +
                "staleInputDropCount=$staleInputDropCount, failedInputDropCount=$failedInputDropCount)"

    internal companion object {
        internal val EMPTY: ScreenCaptureStats = create(0L, null, 0L, 0L)

        internal fun create(
            capturedFrameCount: Long,
            averageReadbackDuration: Duration?,
            staleInputDropCount: Long,
            failedInputDropCount: Long,
        ): ScreenCaptureStats {
            require(capturedFrameCount >= 0L && staleInputDropCount >= 0L && failedInputDropCount >= 0L)
            require(averageReadbackDuration == null || (averageReadbackDuration.isFinite() && averageReadbackDuration >= Duration.ZERO))
            return ScreenCaptureStats(capturedFrameCount, averageReadbackDuration, staleInputDropCount, failedInputDropCount)
        }
    }
}
