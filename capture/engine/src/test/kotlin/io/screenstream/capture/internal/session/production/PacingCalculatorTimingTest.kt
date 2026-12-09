package io.screenstream.capture.internal.session.production

import io.screenstream.capture.FrameRate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds

internal class PacingCalculatorTimingTest {
    // Verification: SES-05
    @Test
    fun autoIsImmediateAndNegativeClockIsInvalid() {
        val eligible = PacingCalculator.freshCapture(FrameRate.Auto, nowNanos = 0L, lastFreshGrantNanos = null, history = null)
        assertIs<PacingDecision.Eligible>(eligible)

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
    fun lateMaxFpsGrantUsesItsActualTimeForTheNextDeadline() {
        val frameRate = FrameRate.MaxFps(3)
        val first = maxFpsHistoryAfterGrant(frameRate, nowNanos = 0L, previous = null)
        val beforeFirstDeadline = PacingCalculator.freshCapture(frameRate, 333_333_332L, first.lastGrantNanos, first)
        assertEquals(333_333_333L, assertIs<PacingDecision.Deferred>(beforeFirstDeadline).eligibleAtNanos)
        val second = maxFpsHistoryAfterGrant(frameRate, nowNanos = 333_333_333L, previous = first)

        assertSame(
            PacingDecision.InvalidEvidence,
            PacingCalculator.freshCapture(frameRate, 333_333_332L, second.lastGrantNanos, second),
        )

        val late = maxFpsHistoryAfterGrant(frameRate, nowNanos = 10_000_000_000L, previous = second)
        val early = PacingCalculator.freshCapture(frameRate, 10_333_333_333L, late.lastGrantNanos, late)
        assertEquals(10_333_333_334L, assertIs<PacingDecision.Deferred>(early).eligibleAtNanos)
        assertIs<PacingDecision.Eligible>(
            PacingCalculator.freshCapture(frameRate, 10_333_333_334L, late.lastGrantNanos, late),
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
                nowNanos = 0L,
                lastFreshGrantNanos = 1L,
                history = null,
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

    private fun maxFpsHistoryAfterGrant(frameRate: FrameRate.MaxFps, nowNanos: Long, previous: CadenceHistory?): CadenceHistory {
        val grant = assertIs<PacingDecision.Eligible>(
            PacingCalculator.freshCapture(frameRate, nowNanos, previous?.lastGrantNanos, previous),
        )
        return CadenceHistory(nowNanos, checkNotNull(grant.nextPhase), grant.nextRequiredGapNanos)
    }
}
