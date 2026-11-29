package io.screenstream.capture.internal.session.production

import io.screenstream.capture.FrameRate
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import kotlin.time.Duration

internal sealed interface PacingDecision {
    class Eligible(internal val nextPhase: Int?, internal val nextRequiredGapNanos: Long) : PacingDecision
    class Deferred(internal val eligibleAtNanos: Long) : PacingDecision
    data object InvalidEvidence : PacingDecision
}

internal class CadenceHistory(internal val lastGrantNanos: Long, internal val phase: Int, internal val requiredGapNanos: Long)

/**
 * Pure elapsed-time pacing. Fresh capture and output have independent grant histories. `MaxFps` carries the division
 * remainder across required gaps. Any `fps` consecutive required gaps in one unchanged cadence total exactly one
 * second. A late grant advances one phase at its actual grant time. SamplingInterval gates only fresh capture.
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

    internal fun freshOutput(frameRate: FrameRate, nowNanos: Long, history: CadenceHistory?): PacingDecision = when (frameRate) {
        is FrameRate.MaxFps -> maxFps(
            fps = frameRate.fps,
            nowNanos = nowNanos,
            history = history,
        )

        FrameRate.Auto, is FrameRate.SamplingInterval ->
            if (nowNanos >= 0L) unpacedEligibleDecision else PacingDecision.InvalidEvidence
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
        val quotient = ElapsedRealtimeClock.NANOS_PER_SECOND / fps.toLong()
        val remainder = (ElapsedRealtimeClock.NANOS_PER_SECOND % fps.toLong()).toInt()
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
