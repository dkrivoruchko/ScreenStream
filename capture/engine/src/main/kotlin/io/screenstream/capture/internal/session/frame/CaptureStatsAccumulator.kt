package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.ScreenCaptureStats
import kotlin.time.Duration.Companion.nanoseconds

/** Accounts for exact capture evidence selected before the terminal snapshot. */
internal class CaptureStatsAccumulator {
    private var capturedFrameCount = 0L
    private var staleInputDropCount = 0L
    private var failedInputDropCount = 0L
    private var meanReadbackDurationNanos = 0.0

    internal var hasUncommittedChanges: Boolean = false
        private set

    /** A saturated frame count freezes the running mean. */
    internal fun recordReadback(durationNanos: Long) {
        require(durationNanos >= 0L)
        if (capturedFrameCount == Long.MAX_VALUE) return
        capturedFrameCount += 1L
        meanReadbackDurationNanos = nextFiniteMean(meanReadbackDurationNanos, durationNanos.toDouble(), capturedFrameCount)
        hasUncommittedChanges = true
    }

    internal fun recordStaleInputDrop() {
        staleInputDropCount = incrementDropCount(staleInputDropCount)
    }

    internal fun recordFailedInputDrop() {
        failedInputDropCount = incrementDropCount(failedInputDropCount)
    }

    internal fun snapshot(): ScreenCaptureStats = ScreenCaptureStats.create(
        capturedFrameCount = capturedFrameCount,
        averageReadbackDuration = if (capturedFrameCount == 0L) null else meanReadbackDurationNanos.nanoseconds,
        staleInputDropCount = staleInputDropCount,
        failedInputDropCount = failedInputDropCount,
    )

    internal fun markSnapshotCommitted() {
        hasUncommittedChanges = false
    }

    private fun nextFiniteMean(currentMean: Double, sample: Double, newCount: Long): Double {
        val candidate = currentMean + ((sample - currentMean) / newCount.toDouble())
        if (candidate.isFinite() && (candidate >= 0.0)) return candidate
        return currentMean
    }

    private fun incrementDropCount(value: Long): Long {
        if (value == Long.MAX_VALUE) return value
        hasUncommittedChanges = true
        return value + 1L
    }
}
