package io.screenstream.capture.jpeg.internal.output

import io.screenstream.capture.jpeg.JpegDeliveryDropStats
import io.screenstream.capture.jpeg.JpegEncoderStats
import io.screenstream.capture.jpeg.JpegProductionDropStats
import kotlin.math.floor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/** Tracks unsampled changes separately from publication of sampled snapshots. */
internal class JpegStatsAccumulator {
    private var encodedFrameCount = 0L
    private var committedFrameCount = 0L
    private var framesDroppedByStaleWork = 0L
    private var framesDroppedByFailure = 0L
    private var deliveriesDroppedByHandoffBusy = 0L
    private var deliveriesDroppedByCallbackFailure = 0L
    private var meanEncodingDurationNanos = 0.0
    private var meanEncodedByteCount = 0.0
    private var lastEncodedByteCount = 0
    private var firstOutputCommitNanos: Long? = null
    private var lastOutputCommitNanos: Long? = null
    private var frozenAverageCommittedFps: Double? = null

    internal var hasUnsampledChanges: Boolean = false
        private set

    internal fun recordEncodeSuccess(durationNanos: Long, encodedByteCount: Int) {
        require(durationNanos >= 0L)
        require(encodedByteCount > 0)
        if (encodedFrameCount == Long.MAX_VALUE) {
            if (lastEncodedByteCount != encodedByteCount) {
                lastEncodedByteCount = encodedByteCount
                hasUnsampledChanges = true
            }
            return
        }
        encodedFrameCount += 1L
        meanEncodingDurationNanos = nextFiniteMean(meanEncodingDurationNanos, durationNanos.toDouble(), encodedFrameCount)
        meanEncodedByteCount = nextFiniteMean(meanEncodedByteCount, encodedByteCount.toDouble(), encodedFrameCount)
        lastEncodedByteCount = encodedByteCount
        hasUnsampledChanges = true
    }

    internal fun recordCommit(outputCommitNanos: Long) {
        require(outputCommitNanos >= 0L)
        if (committedFrameCount == Long.MAX_VALUE) {
            if (frozenAverageCommittedFps == null) frozenAverageCommittedFps = snapshot().averageCommittedFps
            return
        }
        committedFrameCount += 1L
        if (firstOutputCommitNanos == null) firstOutputCommitNanos = outputCommitNanos
        lastOutputCommitNanos = outputCommitNanos
        hasUnsampledChanges = true
    }

    internal fun recordStaleProductionDrop() {
        val incremented = incrementDropCount(framesDroppedByStaleWork) ?: return
        framesDroppedByStaleWork = incremented
    }

    internal fun recordFailedProductionDrop() {
        val incremented = incrementDropCount(framesDroppedByFailure) ?: return
        framesDroppedByFailure = incremented
    }

    internal fun recordHandoffBusyDrop() {
        val incremented = incrementDropCount(deliveriesDroppedByHandoffBusy) ?: return
        deliveriesDroppedByHandoffBusy = incremented
    }

    internal fun recordCallbackFailureDrop() {
        val incremented = incrementDropCount(deliveriesDroppedByCallbackFailure) ?: return
        deliveriesDroppedByCallbackFailure = incremented
    }

    internal fun snapshot(): JpegEncoderStats {
        val averageCommittedFps = frozenAverageCommittedFps ?: if (committedFrameCount < 2L) {
            0.0
        } else {
            val first = firstOutputCommitNanos
            val last = lastOutputCommitNanos
            val committedFrameSpanNanos = if ((first == null) || (last == null)) 0L else last - first
            if (committedFrameSpanNanos <= 0L) {
                0.0
            } else {
                val computedAverageCommittedFps =
                    ((committedFrameCount - 1L).toDouble() * 1_000_000_000.0) / committedFrameSpanNanos.toDouble()
                if (computedAverageCommittedFps.isFinite()) computedAverageCommittedFps else Double.MAX_VALUE
            }
        }
        val averageEncodedByteCount = if (encodedFrameCount == 0L) {
            0
        } else {
            floor(meanEncodedByteCount + 0.5).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
        }
        return JpegEncoderStats(
            encodedFrameCount = encodedFrameCount,
            committedFrameCount = committedFrameCount,
            frameProductionDrops = JpegProductionDropStats(framesDroppedByStaleWork, framesDroppedByFailure),
            droppedDeliveries = JpegDeliveryDropStats(deliveriesDroppedByHandoffBusy, deliveriesDroppedByCallbackFailure),
            averageCommittedFps = averageCommittedFps,
            averageEncodingDuration = if (encodedFrameCount == 0L) Duration.ZERO else meanEncodingDurationNanos.nanoseconds,
            lastEncodedByteCount = lastEncodedByteCount,
            averageEncodedByteCount = averageEncodedByteCount,
        )
    }

    internal fun markSampled() {
        hasUnsampledChanges = false
    }

    private fun nextFiniteMean(current: Double, sample: Double, count: Long): Double {
        val candidate = current + ((sample - current) / count.toDouble())
        if (candidate.isFinite() && (candidate >= 0.0)) return candidate
        return current
    }

    private fun incrementDropCount(value: Long): Long? {
        if (value == Long.MAX_VALUE) return null
        hasUnsampledChanges = true
        return value + 1L
    }
}
