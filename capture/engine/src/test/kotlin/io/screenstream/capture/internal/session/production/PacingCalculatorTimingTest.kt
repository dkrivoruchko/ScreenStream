package io.screenstream.capture.internal.session.production

import io.screenstream.capture.FrameRate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

internal class PacingCalculatorTimingTest {
    // Verification: SES-05
    @Test
    fun autoIsImmediateAndNegativeClockIsInvalid() {
        val eligible = PacingCalculator.freshCapture(FrameRate.Auto, nowNanos = 0L, lastFreshGrantNanos = null, history = null)
        assertIs<PacingDecision.Eligible>(eligible)
        assertNull(eligible.nextPhase)
        assertEquals(0L, eligible.nextRequiredGapNanos)

        assertSame(
            PacingDecision.InvalidEvidence,
            PacingCalculator.freshCapture(FrameRate.Auto, nowNanos = -1L, lastFreshGrantNanos = null, history = null),
        )
    }

    // Verification: SES-05
    @Test
    fun samplingIntervalDefersFreshCapture() {
        val sampling = FrameRate.SamplingInterval(1_000.milliseconds)
        val first = PacingCalculator.freshCapture(sampling, nowNanos = 0L, lastFreshGrantNanos = null, history = null)
        assertIs<PacingDecision.Eligible>(first)
        assertEquals(1_000_000_000L, first.nextRequiredGapNanos)

        val early = PacingCalculator.freshCapture(
            sampling,
            nowNanos = 999_999_999L,
            lastFreshGrantNanos = 0L,
            history = null,
        )
        assertIs<PacingDecision.Deferred>(early)
        assertEquals(1_000_000_000L, early.eligibleAtNanos)

        val boundary = PacingCalculator.freshCapture(
            frameRate = sampling,
            nowNanos = 1_000_000_000L,
            lastFreshGrantNanos = 0L,
            history = null,
        )
        assertIs<PacingDecision.Eligible>(boundary)
    }

    // Verification: SES-05
    @Test
    fun rationalMaxFpsAdvancesOnePhasePerGrantWithoutCatchUp() {
        val frameRate = FrameRate.MaxFps(3)
        val first = PacingCalculator.freshCapture(frameRate, nowNanos = 0L, lastFreshGrantNanos = null, history = null)
        assertIs<PacingDecision.Eligible>(first)
        assertEquals(1, first.nextPhase)
        assertEquals(333_333_333L, first.nextRequiredGapNanos)
        val firstHistory = CadenceHistory(0L, assertNotNull(first.nextPhase, "Missing phase at first grant"), first.nextRequiredGapNanos)

        val early = PacingCalculator.freshCapture(frameRate, 333_333_332L, 0L, firstHistory)
        assertIs<PacingDecision.Deferred>(early)
        assertEquals(333_333_333L, early.eligibleAtNanos)

        val exact = PacingCalculator.freshCapture(frameRate, 333_333_333L, 0L, firstHistory)
        assertIs<PacingDecision.Eligible>(exact)
        assertEquals(2, exact.nextPhase)
        assertEquals(333_333_333L, exact.nextRequiredGapNanos)
        val exactHistory = CadenceHistory(
            lastGrantNanos = 333_333_333L,
            phase = assertNotNull(exact.nextPhase, "Missing phase at the next grant"),
            requiredGapNanos = exact.nextRequiredGapNanos,
        )

        // A late sample advances one rational phase at its actual grant time.
        val deepSleep = PacingCalculator.freshCapture(frameRate, 10_000_000_000L, 333_333_333L, exactHistory)
        assertIs<PacingDecision.Eligible>(deepSleep)
        assertEquals(0, deepSleep.nextPhase)
        assertEquals(333_333_334L, deepSleep.nextRequiredGapNanos)

        assertSame(
            PacingDecision.InvalidEvidence,
            PacingCalculator.freshCapture(frameRate, 333_333_332L, 333_333_333L, exactHistory),
        )
    }

    // Verification: SES-05
    @Test
    fun malformedHistoryAndOverflowCannotAuthorizeFreshCapture() {
        assertSame(
            PacingDecision.InvalidEvidence,
            PacingCalculator.freshCapture(
                frameRate = FrameRate.MaxFps(3),
                nowNanos = 1_000_000_000L,
                lastFreshGrantNanos = 0L,
                history = CadenceHistory(lastGrantNanos = 0L, phase = 0, requiredGapNanos = 333_333_333L),
            ),
        )
        assertSame(
            PacingDecision.InvalidEvidence,
            PacingCalculator.freshCapture(
                frameRate = FrameRate.SamplingInterval(1_000.milliseconds),
                nowNanos = Long.MAX_VALUE,
                lastFreshGrantNanos = Long.MAX_VALUE - 1,
                history = null,
            ),
        )
    }
}
