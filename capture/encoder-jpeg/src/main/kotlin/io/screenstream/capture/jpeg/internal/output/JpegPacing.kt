package io.screenstream.capture.jpeg.internal.output

import io.screenstream.capture.FrameRate


internal sealed interface PacingDecision {
    class Eligible(internal val nextPhase: Int?, internal val nextRequiredGapNanos: Long) : PacingDecision

    /** Earliest eligible elapsed-realtime instant in nanoseconds. Reevaluate when work resumes. */
    class Deferred(internal val eligibleAtNanos: Long) : PacingDecision
    data object InvalidEvidence : PacingDecision
}

/**
 * Cadence after the most recent [FrameRate.MaxFps] JPEG commit. [phase] carries the division remainder and
 * [requiredGapNanos] is the minimum time from that commit to the next.
 */
internal class CadenceHistory(internal val lastCommitNanos: Long, internal val phase: Int, internal val requiredGapNanos: Long)

/**
 * Computes fresh JPEG commit eligibility using elapsed realtime and independent JPEG cadence history.
 * [FrameRate.MaxFps] carries the division remainder so that, at a fixed rate, one second spans as many required
 * gaps as frames per second. A late commit advances the phase once at its actual time. The caller advances
 * history only after a successful JPEG commit.
 *
 * [FrameRate.Auto] and [FrameRate.SamplingInterval] ignore cadence history and add no JPEG commit delay.
 * A negative time sample produces [PacingDecision.InvalidEvidence] in every mode. [FrameRate.MaxFps] also
 * rejects an invalid rate, inconsistent history, or deadline overflow.
 */
internal object PacingCalculator {
    private val unpacedEligibleDecision = PacingDecision.Eligible(null, 0L)

    internal fun freshOutput(frameRate: FrameRate, nowNanos: Long, history: CadenceHistory?): PacingDecision = when (frameRate) {
        is FrameRate.MaxFps -> maxFps(
            fps = frameRate.fps,
            nowNanos = nowNanos,
            history = history,
        )

        FrameRate.Auto, is FrameRate.SamplingInterval ->
            if (nowNanos >= 0L) unpacedEligibleDecision else PacingDecision.InvalidEvidence
    }

    private fun maxFps(
        fps: Int,
        nowNanos: Long,
        history: CadenceHistory?,
    ): PacingDecision {
        if ((fps !in FrameRate.MAX_FPS_RANGE) || (nowNanos < 0L)) return PacingDecision.InvalidEvidence
        val quotient = 1_000_000_000L / fps.toLong()
        val remainder = (1_000_000_000L % fps.toLong()).toInt()
        val phase = history?.phase ?: 0
        if (phase !in (0 until fps)) return PacingDecision.InvalidEvidence
        if (history != null) {
            if (history.lastCommitNanos !in (0L..nowNanos)) return PacingDecision.InvalidEvidence
            val carry = if ((remainder != 0) && (history.phase < remainder)) 1L else 0L
            if (history.requiredGapNanos != (quotient + carry)) return PacingDecision.InvalidEvidence
            val eligibleAt = addOrNull(left = history.lastCommitNanos, right = history.requiredGapNanos) ?: return PacingDecision.InvalidEvidence
            if (nowNanos < eligibleAt) return PacingDecision.Deferred(eligibleAt)
        }
        val sum = phase + remainder
        val carry = if (sum >= fps) 1 else 0
        return PacingDecision.Eligible(sum - (carry * fps), quotient + carry.toLong())
    }

    private fun addOrNull(left: Long, right: Long): Long? = try {
        Math.addExact(left, right)
    } catch (_: ArithmeticException) {
        null
    }
}
