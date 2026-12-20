package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.ScreenCaptureStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal class CaptureStatsAccumulatorTest {
    @Test
    fun zeroReadbackCountsTowardTheMean() {
        val stats = CaptureStatsAccumulator()
        assertEquals(ScreenCaptureStats.EMPTY, stats.snapshot())
        stats.recordReadback(0L)
        assertEquals(ScreenCaptureStats.create(1L, 0.nanoseconds, 0L, 0L), stats.snapshot())
        stats.recordReadback(15L)
        stats.recordReadback(45L)
        assertEquals(ScreenCaptureStats.create(3L, 20.nanoseconds, 0L, 0L), stats.snapshot())
    }

    @Test
    fun dropsLeaveTheMeanAndEarlierSnapshotsUnchanged() {
        val stats = CaptureStatsAccumulator()
        stats.recordReadback(20L)
        val measured = stats.snapshot()

        stats.recordStaleInputDrop()
        assertEquals(ScreenCaptureStats.create(1L, 20.nanoseconds, 1L, 0L), stats.snapshot())
        assertEquals(1L, stats.snapshot().inputDropReasonCount)
        stats.recordFailedInputDrop()
        assertEquals(ScreenCaptureStats.create(1L, 20.nanoseconds, 1L, 1L), stats.snapshot())
        assertEquals(2L, stats.snapshot().inputDropReasonCount)
        assertEquals(ScreenCaptureStats.create(1L, 20.nanoseconds, 0L, 0L), measured)
        assertEquals(0L, measured.inputDropReasonCount)
    }

    @Test
    fun negativeReadbackCannotChangeOrDirtyCommittedStatistics() {
        val stats = CaptureStatsAccumulator()
        stats.recordReadback(20L)
        stats.recordStaleInputDrop()
        stats.recordFailedInputDrop()
        stats.markSnapshotCommitted()
        assertFailsWith<IllegalArgumentException> { stats.recordReadback(-1L) }
        assertEquals(ScreenCaptureStats.create(1L, 20.nanoseconds, 1L, 1L), stats.snapshot())
        assertFalse(stats.hasUncommittedChanges)
    }

    @Test
    fun meanRemainsFiniteWhenTheNanosecondSumWouldOverflow() {
        val stats = CaptureStatsAccumulator()
        stats.recordReadback(4_000_000_000_000_000_000L)
        stats.recordReadback(8_000_000_000_000_000_000L)
        assertEquals(6_000_000_000L.seconds, stats.snapshot().averageReadbackDuration)
    }
}
