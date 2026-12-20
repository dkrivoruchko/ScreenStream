package io.screenstream.capture.internal.runtime

/** Nonnegative, monotonic nanoseconds since boot, including deep sleep. */
internal fun interface ElapsedRealtimeClock {
    /** Samples elapsed realtime in nanoseconds. Consecutive samples can be equal. */
    fun nowNanos(): Long
}

@field:JvmSynthetic
internal const val NANOS_PER_MILLISECOND: Long = 1_000_000L

@field:JvmSynthetic
internal const val NANOS_PER_SECOND: Long = 1_000_000_000L
