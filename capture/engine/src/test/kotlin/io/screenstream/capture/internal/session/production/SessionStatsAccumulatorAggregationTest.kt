package io.screenstream.capture.internal.session.production

import io.screenstream.capture.ScreenCaptureStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.nanoseconds

internal class SessionStatsAccumulatorAggregationTest {
    // Verification: SES-07
    @Test
    fun selectedReadbacksAndDropReasonsContributeIndependentStats() {
        val stats = SessionStatsAccumulator()
        assertEquals(ScreenCaptureStats.EMPTY, stats.snapshot())

        stats.recordReadback(0L)
        assertEquals(ScreenCaptureStats.create(1L, 0.nanoseconds, 0L, 0L), stats.snapshot())
        stats.recordReadback(15L)
        stats.recordReadback(45L)
        val measured = ScreenCaptureStats.create(3L, 20.nanoseconds, 0L, 0L)
        assertEquals(measured, stats.snapshot())

        stats.recordStaleProductionDrop()
        assertEquals(ScreenCaptureStats.create(3L, 20.nanoseconds, 1L, 0L), stats.snapshot())
        assertEquals(1L, stats.snapshot().inputDropReasonCount)

        stats.recordFailedProductionDrop()
        val result = stats.snapshot()
        assertEquals(ScreenCaptureStats.create(3L, 20.nanoseconds, 1L, 1L), result)
        assertEquals(2L, result.inputDropReasonCount)
    }
}
