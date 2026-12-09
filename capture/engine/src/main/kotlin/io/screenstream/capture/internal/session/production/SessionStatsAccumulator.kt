package io.screenstream.capture.internal.session.production

import io.screenstream.capture.ScreenCaptureStats
import kotlin.time.Duration.Companion.nanoseconds

/** Accounts for exact capture evidence selected before the terminal snapshot. */
internal class SessionStatsAccumulator {
    private var capturedFrameCount = 0L
    private var staleInputDropCount = 0L
    private var failedInputDropCount = 0L
    private var meanReadbackDurationNanos = 0.0

    internal var hasUnpublishedChanges: Boolean = false
        private set

    /** A saturated frame count freezes the running mean. */
    internal fun recordReadback(durationNanos: Long) {
        require(durationNanos >= 0L)
        if (capturedFrameCount == Long.MAX_VALUE) return
        capturedFrameCount += 1L
        meanReadbackDurationNanos = nextFiniteMean(meanReadbackDurationNanos, durationNanos.toDouble(), capturedFrameCount)
        hasUnpublishedChanges = true
    }

    internal fun recordStaleProductionDrop() {
        val incremented = incrementDropCount(staleInputDropCount) ?: return
        staleInputDropCount = incremented
    }

    internal fun recordFailedProductionDrop() {
        val incremented = incrementDropCount(failedInputDropCount) ?: return
        failedInputDropCount = incremented
    }

    internal fun snapshot(): ScreenCaptureStats = ScreenCaptureStats.create(
        capturedFrameCount = capturedFrameCount,
        averageReadbackDuration = if (capturedFrameCount == 0L) null else meanReadbackDurationNanos.nanoseconds,
        staleInputDropCount = staleInputDropCount,
        failedInputDropCount = failedInputDropCount,
    )

    internal fun markSnapshotCommitted() {
        hasUnpublishedChanges = false
    }

    private fun nextFiniteMean(current: Double, sample: Double, count: Long): Double {
        val candidate = current + ((sample - current) / count.toDouble())
        if (candidate.isFinite() && (candidate >= 0.0)) return candidate
        return current
    }

    private fun incrementDropCount(value: Long): Long? {
        if (value == Long.MAX_VALUE) return null
        hasUnpublishedChanges = true
        return value + 1L
    }
}
