package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.FrameRate
import io.screenstream.capture.internal.session.frame.FrameProduction.FreshGrantDecision
import io.screenstream.capture.internal.session.frame.FrameProduction.FreshGrantDecision.Grant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

internal class PacingCalculatorTest {
    private val owner = FrameProduction(0L)

    @Test
    fun autoGrantsImmediatelyEvenAtTheSameTimeButRejectsNegativeTime() {
        val first = grant(FrameRate.Auto, 0L)
        grant(FrameRate.Auto, 0L, first)
        assertSame(FreshGrantDecision.InvalidEvidence, evaluate(FrameRate.Auto, -1L))
    }

    @Test
    fun samplingIntervalPreservesTheFractionalMillisecond() {
        val rate = FrameRate.SamplingInterval(1_500_000_001.nanoseconds)
        val first = grant(rate, 0L)
        assertDeadline(rate, first, 1_500_000_001L)
        val late = grant(rate, 8_000_000_000L, first)
        assertDeadline(rate, late, 9_500_000_001L)
    }

    @Test
    fun everySupportedRateReachesItsExactCumulativeDeadlinesAcrossOneSecond() {
        for (fps in 1..120) {
            val rate = FrameRate.MaxFps(fps)
            val origin = 73L
            var previous = grant(rate, origin)
            for (gap in 1..fps) {
                // Use cumulative elapsed time, independent of how fractional gaps are carried.
                val deadlineNanos = origin + gap * 1_000_000_000L / fps
                previous = assertDeadline(rate, previous, deadlineNanos)
            }
            assertEquals(origin + 1_000_000_000L, previous.grantNanos)
        }
    }

    @Test
    fun lateGrantShiftsTheNextDeadlineWithoutSkippingTheLongerGap() {
        val rate = FrameRate.MaxFps(3)
        val second = assertDeadline(rate, grant(rate, 0L), 333_333_333L)
        assertDeadline(rate, second, 666_666_666L)
        val late = grant(rate, 10_000_000_000L, second)
        assertDeadline(rate, late, 10_333_333_334L)
    }

    @Test
    fun timedRatesRejectClockRegressionAndDeadlinesBeyondLongMax() {
        for (rate in listOf(FrameRate.SamplingInterval(1.seconds), FrameRate.MaxFps(1))) {
            val lastGrantTimeNanos = Long.MAX_VALUE - 1_000_000_000L
            val previous = grant(rate, lastGrantTimeNanos)
            assertSame(FreshGrantDecision.InvalidEvidence, evaluate(rate, lastGrantTimeNanos - 1L, previous), rate.toString())
            assertDeadline(rate, previous, Long.MAX_VALUE)
            assertSame(FreshGrantDecision.InvalidEvidence, evaluate(rate, Long.MAX_VALUE, grant(rate, lastGrantTimeNanos + 1L)), rate.toString())
        }
    }

    @Test
    fun malformedHistoryCannotAuthorizeAReadEvenAfterASecond() {
        val rate = FrameRate.MaxFps(3)
        for ((phase, gap) in listOf(-1 to 333_333_334L, 3 to 333_333_333L, 0 to 333_333_333L, 2 to 333_333_334L)) {
            val badHistory = Grant(owner, 0L, 0L, rate, phase, gap)
            assertSame(
                FreshGrantDecision.InvalidEvidence,
                evaluate(rate, 1_000_000_000L, badHistory),
                "phase=$phase, required gap=$gap ns",
            )
        }
    }

    private fun assertDeadline(rate: FrameRate, previous: Grant, deadlineNanos: Long): Grant {
        val early = assertIs<FreshGrantDecision.Deferred>(evaluate(rate, deadlineNanos - 1L, previous), "$rate at $deadlineNanos")
        assertEquals(deadlineNanos, early.targetNanos, rate.toString())
        return grant(rate, deadlineNanos, previous)
    }

    private fun grant(rate: FrameRate, nowNanos: Long, previous: Grant? = null): Grant =
        assertIs<Grant>(evaluate(rate, nowNanos, previous), "$rate at $nowNanos").also { assertEquals(nowNanos, it.grantNanos) }

    private fun evaluate(rate: FrameRate, nowNanos: Long, previous: Grant? = null): FreshGrantDecision =
        PacingCalculator.evaluateFreshGrant(owner, 0L, rate, nowNanos, previous)
}
