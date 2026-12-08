package io.screenstream.capture.jpeg.internal.output

import io.screenstream.capture.FrameRate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

internal class PacingCalculatorTimingTest {
    // Verification: SES-05
    @Test
    fun freshOutputDefersUntilExactMaxFpsBoundary() {
        val history = CadenceHistory(
            lastCommitNanos = 100L,
            phase = 0,
            requiredGapNanos = 500_000_000L,
        )
        val rate = FrameRate.MaxFps(2)

        val early = assertIs<PacingDecision.Deferred>(PacingCalculator.freshOutput(rate, 500_000_099L, history))
        assertEquals(500_000_100L, early.eligibleAtNanos)

        val boundary = assertIs<PacingDecision.Eligible>(PacingCalculator.freshOutput(rate, 500_000_100L, history))
        assertEquals(500_000_000L, boundary.nextRequiredGapNanos)
    }

    // Verification: SES-05
    @Test
    fun samplingOnlyPacesCaptureAndFrameRateCarriesItsRemainder() {
        val rate = FrameRate.MaxFps(3)
        val first = assertIs<PacingDecision.Eligible>(PacingCalculator.freshOutput(rate, 0L, null))
        val afterFirst = CadenceHistory(0L, assertNotNull(first.nextPhase, "Missing phase at the first commit"), first.nextRequiredGapNanos)
        assertEquals(333_333_333L, afterFirst.requiredGapNanos)

        val second = assertIs<PacingDecision.Eligible>(PacingCalculator.freshOutput(rate, 333_333_333L, afterFirst))
        val afterSecond = CadenceHistory(333_333_333L, assertNotNull(second.nextPhase, "Missing phase at the second commit"), second.nextRequiredGapNanos)
        assertEquals(333_333_333L, afterSecond.requiredGapNanos)

        val lateTime = 10_000_000_000L
        val third = assertIs<PacingDecision.Eligible>(PacingCalculator.freshOutput(rate, lateTime, afterSecond))
        val afterThird = CadenceHistory(lateTime, assertNotNull(third.nextPhase, "Missing phase at the late commit"), third.nextRequiredGapNanos)
        val early = assertIs<PacingDecision.Deferred>(PacingCalculator.freshOutput(rate, lateTime + 333_333_333L, afterThird))
        assertEquals(lateTime + 333_333_334L, early.eligibleAtNanos)
        val fourth = assertIs<PacingDecision.Eligible>(PacingCalculator.freshOutput(rate, early.eligibleAtNanos, afterThird))
        assertEquals(333_333_333L, fourth.nextRequiredGapNanos)

        val sampling = assertIs<PacingDecision.Eligible>(
            PacingCalculator.freshOutput(FrameRate.SamplingInterval(1.seconds), lateTime, afterThird),
        )
        assertNull(sampling.nextPhase)
        assertEquals(0L, sampling.nextRequiredGapNanos)
    }
}
