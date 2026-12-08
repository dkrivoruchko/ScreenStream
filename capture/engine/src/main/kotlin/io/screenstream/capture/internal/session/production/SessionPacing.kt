package io.screenstream.capture.internal.session.production

import io.screenstream.capture.FrameRate
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime.NANOS_PER_SECOND
import kotlin.time.Duration

internal sealed interface PacingDecision {
    class Eligible(internal val nextPhase: Int?, internal val nextRequiredGapNanos: Long) : PacingDecision

    /** Earliest eligible elapsed-realtime instant in nanoseconds. Reevaluate when work resumes. */
    class Deferred(internal val eligibleAtNanos: Long) : PacingDecision
    data object InvalidEvidence : PacingDecision
}

/**
 * The most recent committed MaxFps grant. [phase] carries the accumulated division remainder and [requiredGapNanos]
 * gates the next grant.
 */
internal class CadenceHistory(internal val lastGrantNanos: Long, internal val phase: Int, internal val requiredGapNanos: Long)

/**
 * Computes fresh-capture eligibility from elapsed-realtime nanoseconds. [FrameRate.MaxFps] carries the division
 * remainder across required gaps. At a fixed rate, as many consecutive gaps as frames per second total one second.
 * A late grant advances one phase at its sampled time. [FrameRate.SamplingInterval] uses the previous fresh grant.
 *
 * Inconsistent history, invalid time, or deadline overflow produces [PacingDecision.InvalidEvidence].
 * [SessionProduction] commits capture history only when the matching read is installed.
 */
internal object PacingCalculator {
    private val unpacedEligibleDecision = PacingDecision.Eligible(null, 0L)

    internal fun freshCapture(frameRate: FrameRate, nowNanos: Long, lastFreshGrantNanos: Long?, history: CadenceHistory?): PacingDecision = when (frameRate) {
        FrameRate.Auto -> if (nowNanos >= 0L) unpacedEligibleDecision else PacingDecision.InvalidEvidence
        is FrameRate.MaxFps -> maxFps(
            fps = frameRate.fps,
            nowNanos = nowNanos,
            history = history,
        )

        is FrameRate.SamplingInterval -> samplingIntervalFreshCapture(frameRate.interval, nowNanos, lastFreshGrantNanos)
    }

    private fun samplingIntervalFreshCapture(interval: Duration, nowNanos: Long, lastFreshGrantNanos: Long?): PacingDecision {
        if (nowNanos < 0L) return PacingDecision.InvalidEvidence
        val intervalNanos = interval.inWholeNanoseconds
        if (lastFreshGrantNanos == null) return PacingDecision.Eligible(null, intervalNanos)
        if (lastFreshGrantNanos !in (0L..nowNanos)) return PacingDecision.InvalidEvidence
        val eligibleAt = addOrNull(lastFreshGrantNanos, intervalNanos) ?: return PacingDecision.InvalidEvidence
        return if (nowNanos >= eligibleAt) PacingDecision.Eligible(null, intervalNanos)
        else PacingDecision.Deferred(eligibleAt)
    }

    private fun maxFps(
        fps: Int,
        nowNanos: Long,
        history: CadenceHistory?,
    ): PacingDecision {
        if ((fps !in FrameRate.MAX_FPS_RANGE) || (nowNanos < 0L)) return PacingDecision.InvalidEvidence
        val quotient = NANOS_PER_SECOND / fps.toLong()
        val remainder = (NANOS_PER_SECOND % fps.toLong()).toInt()
        val phase = history?.phase ?: 0
        if (phase !in (0 until fps)) return PacingDecision.InvalidEvidence
        if (history != null) {
            if (history.lastGrantNanos !in (0L..nowNanos)) return PacingDecision.InvalidEvidence
            val carry = if ((remainder != 0) && (history.phase < remainder)) 1L else 0L
            if (history.requiredGapNanos != (quotient + carry)) return PacingDecision.InvalidEvidence
            val eligibleAt = addOrNull(left = history.lastGrantNanos, right = history.requiredGapNanos) ?: return PacingDecision.InvalidEvidence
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
