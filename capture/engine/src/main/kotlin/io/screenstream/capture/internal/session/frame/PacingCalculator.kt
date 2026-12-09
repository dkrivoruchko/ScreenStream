package io.screenstream.capture.internal.session.frame

import io.screenstream.capture.FrameRate
import io.screenstream.capture.internal.runtime.NANOS_PER_SECOND
import io.screenstream.capture.internal.session.frame.FrameProduction.FreshGrantDecision
import io.screenstream.capture.internal.session.frame.FrameProduction.FreshGrantDecision.Grant

/**
 * Computes fresh-capture eligibility from elapsed-realtime nanoseconds. [FrameRate.MaxFps] carries the division
 * remainder across required gaps. At a fixed rate, as many consecutive gaps as frames per second total one second.
 * A late grant advances one phase at its sampled time. [FrameRate.SamplingInterval] uses the previous fresh grant.
 *
 * Inconsistent history, invalid time, or deadline overflow produces [FreshGrantDecision.InvalidEvidence].
 * [FrameProduction] commits capture history only when the matching read is installed.
 */
internal object PacingCalculator {
    internal fun evaluateFreshGrant(
        owner: FrameProduction,
        cadenceGeneration: Long,
        frameRate: FrameRate,
        nowNanos: Long,
        lastGrant: Grant?,
    ): FreshGrantDecision {
        if (nowNanos < 0L) return FreshGrantDecision.InvalidEvidence
        val fps = when (frameRate) {
            FrameRate.Auto -> return Grant(owner, cadenceGeneration, nowNanos, frameRate)
            is FrameRate.SamplingInterval -> {
                if (lastGrant != null) {
                    checkDeadline(lastGrant.grantNanos, frameRate.interval.inWholeNanoseconds, nowNanos)?.let { return it }
                }
                return Grant(owner, cadenceGeneration, nowNanos, frameRate)
            }

            is FrameRate.MaxFps -> frameRate.fps
        }

        if (fps !in FrameRate.MAX_FPS_RANGE) return FreshGrantDecision.InvalidEvidence
        val baseGapNanos = NANOS_PER_SECOND / fps.toLong()
        val remainder = (NANOS_PER_SECOND % fps.toLong()).toInt()
        val lastMaxFpsGrant = lastGrant?.takeIf { it.hasMaxFpsHistory }
        val phase = lastMaxFpsGrant?.phase ?: 0
        if (phase !in (0 until fps)) return FreshGrantDecision.InvalidEvidence
        if (lastMaxFpsGrant != null) {
            val expectedCarry = if (phase < remainder) 1L else 0L
            if (lastMaxFpsGrant.requiredGapNanos != baseGapNanos + expectedCarry) return FreshGrantDecision.InvalidEvidence
            checkDeadline(lastMaxFpsGrant.grantNanos, lastMaxFpsGrant.requiredGapNanos, nowNanos)?.let { return it }
        }
        val sum = phase + remainder
        val nextCarry = if (sum >= fps) 1 else 0
        return Grant(owner, cadenceGeneration, nowNanos, frameRate, phase = sum - nextCarry * fps, requiredGapNanos = baseGapNanos + nextCarry)
    }

    private fun checkDeadline(lastGrantNanos: Long, gapNanos: Long, nowNanos: Long): FreshGrantDecision? {
        if (lastGrantNanos !in 0L..nowNanos) return FreshGrantDecision.InvalidEvidence
        val eligibleAtNanos = try {
            Math.addExact(lastGrantNanos, gapNanos)
        } catch (_: ArithmeticException) {
            return FreshGrantDecision.InvalidEvidence
        }
        return if (nowNanos < eligibleAtNanos) FreshGrantDecision.Deferred(eligibleAtNanos) else null
    }
}
