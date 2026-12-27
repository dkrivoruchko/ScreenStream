package io.screenstream.capture

import androidx.annotation.IntRange
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Timing policy for read grants. A grant lets the engine attempt to read the latest image. Consecutive reads
 * can return the same image. Variants are immutable and compare by value.
 *
 * Adopting a different policy resets capture pacing history. Sinks control any separate pacing for their output.
 */
public sealed interface FrameRate {

    /** Grants reads as source availability and processing capacity allow. */
    public data object Auto : FrameRate

    /**
     * Caps the rate of read grants at [fps] per second, based on their elapsed-realtime timestamps.
     *
     * The cap does not guarantee that frames are produced at that rate.
     *
     * @property fps maximum frames per second in [MAX_FPS_RANGE].
     * @throws IllegalArgumentException if [fps] is outside [MAX_FPS_RANGE].
     */
    public class MaxFps(
        @param:IntRange(from = 1, to = 120) @get:IntRange(from = 1, to = 120) public val fps: Int,
    ) : FrameRate {
        init {
            require(fps in MAX_FPS_RANGE) { "fps must be in $MAX_FPS_RANGE" }
        }

        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MaxFps) return false

            return fps == other.fps
        }

        public override fun hashCode(): Int = fps.hashCode()

        public override fun toString(): String = "MaxFps(fps=$fps)"
    }

    /**
     * Spaces read grant timestamps at least [interval] apart under the same pacing history. The first eligible
     * grant can be immediate.
     *
     * @property interval sampling interval in [SAMPLING_INTERVAL_RANGE].
     * @throws IllegalArgumentException if [interval] is outside [SAMPLING_INTERVAL_RANGE].
     */
    public class SamplingInterval(public val interval: Duration) : FrameRate {
        init {
            require(interval in SAMPLING_INTERVAL_RANGE) {
                "interval must be in $SAMPLING_INTERVAL_RANGE"
            }
        }

        public override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SamplingInterval) return false

            return interval == other.interval
        }

        public override fun hashCode(): Int = interval.hashCode()

        public override fun toString(): String = "SamplingInterval(interval=$interval)"
    }

    public companion object {
        /** Inclusive valid range for [MaxFps.fps]. */
        public val MAX_FPS_RANGE: kotlin.ranges.IntRange = 1..120

        /** Inclusive valid range for [SamplingInterval.interval], `1,000` through `3,600,000` milliseconds. */
        public val SAMPLING_INTERVAL_RANGE: ClosedRange<Duration> = 1_000.milliseconds..3_600_000.milliseconds
    }
}
