package io.screenstream.capture.jpeg

import kotlin.time.Duration

/**
 * Immutable cumulative JPEG measurements for one run. The frame counts and drop counters saturate at [Long.MAX_VALUE].
 *
 * @property encodedFrameCount Successful encodes, including results later discarded as stale.
 * @property committedFrameCount Fresh JPEG commits, regardless of delivery. Cached delivery adds no commit.
 * @property averageCommittedFps Commit rate over the interval from first to latest commit, including idle periods.
 * Zero with fewer than two commits or no positive interval.
 * @property averageEncodingDuration Mean duration of successful encodes. Zero before the first successful encode.
 * @property lastEncodedByteCount Size of the most recent successful encode. Zero before the first successful encode.
 * @property averageEncodedByteCount Rounded mean size of successful encodes. Zero before the first successful encode.
 */
public class JpegEncoderStats internal constructor(
    public val encodedFrameCount: Long,
    public val committedFrameCount: Long,
    public val averageCommittedFps: Double,
    public val averageEncodingDuration: Duration,
    public val lastEncodedByteCount: Int,
    public val averageEncodedByteCount: Int,
    public val frameProductionDrops: JpegProductionDropStats,
    public val droppedDeliveries: JpegDeliveryDropStats,
) {
    public override fun equals(other: Any?): Boolean = (other is JpegEncoderStats) &&
            (encodedFrameCount == other.encodedFrameCount) && (committedFrameCount == other.committedFrameCount) &&
            (averageCommittedFps == other.averageCommittedFps) && (averageEncodingDuration == other.averageEncodingDuration) &&
            (lastEncodedByteCount == other.lastEncodedByteCount) && (averageEncodedByteCount == other.averageEncodedByteCount) &&
            (frameProductionDrops == other.frameProductionDrops) && (droppedDeliveries == other.droppedDeliveries)

    public override fun hashCode(): Int {
        var result = encodedFrameCount.hashCode()
        result = 31 * result + committedFrameCount.hashCode()
        result = 31 * result + averageCommittedFps.hashCode()
        result = 31 * result + averageEncodingDuration.hashCode()
        result = 31 * result + lastEncodedByteCount
        result = 31 * result + averageEncodedByteCount
        result = 31 * result + frameProductionDrops.hashCode()
        return 31 * result + droppedDeliveries.hashCode()
    }

    public override fun toString(): String =
        "JpegEncoderStats(encodedFrameCount=$encodedFrameCount, committedFrameCount=$committedFrameCount, " +
                "averageCommittedFps=$averageCommittedFps, averageEncodingDuration=$averageEncodingDuration, " +
                "lastEncodedByteCount=$lastEncodedByteCount, averageEncodedByteCount=$averageEncodedByteCount, " +
                "frameProductionDrops=$frameProductionDrops, droppedDeliveries=$droppedDeliveries)"
}

/**
 * Production drops accounted for after a filled input is handed back to JPEG.
 *
 * @property byStaleWork Work dropped because it became obsolete before JPEG output could commit it.
 * @property byFailure Failed codec processing accepted for accounting, including a rejection that lets capture continue.
 * @property total Saturating sum of both drop counts.
 */
public class JpegProductionDropStats internal constructor(
    public val byStaleWork: Long,
    public val byFailure: Long,
) {
    public val total: Long get() = byStaleWork + minOf(byFailure, Long.MAX_VALUE - byStaleWork)
    public override fun equals(other: Any?): Boolean =
        other is JpegProductionDropStats && byStaleWork == other.byStaleWork && byFailure == other.byFailure

    public override fun hashCode(): Int = 31 * byStaleWork.hashCode() + byFailure.hashCode()
    public override fun toString(): String = "JpegProductionDropStats(byStaleWork=$byStaleWork, byFailure=$byFailure)"
}

/**
 * Delivery drops accepted for accounting before the JPEG cutoff.
 *
 * @property byHandoffBusy Delivery opportunities skipped while another callback handoff occupied the slot.
 * @property byCallbackFailure Entered callbacks that threw an [Exception] and were accepted for accounting.
 * @property total Saturating sum of both drop counts.
 */
public class JpegDeliveryDropStats internal constructor(
    public val byHandoffBusy: Long,
    public val byCallbackFailure: Long,
) {
    public val total: Long get() = byHandoffBusy + minOf(byCallbackFailure, Long.MAX_VALUE - byHandoffBusy)
    public override fun equals(other: Any?): Boolean =
        other is JpegDeliveryDropStats && byHandoffBusy == other.byHandoffBusy && byCallbackFailure == other.byCallbackFailure

    public override fun hashCode(): Int = 31 * byHandoffBusy.hashCode() + byCallbackFailure.hashCode()
    public override fun toString(): String = "JpegDeliveryDropStats(byHandoffBusy=$byHandoffBusy, byCallbackFailure=$byCallbackFailure)"
}
