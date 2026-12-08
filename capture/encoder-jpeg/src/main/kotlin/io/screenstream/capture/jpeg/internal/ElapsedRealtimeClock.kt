package io.screenstream.capture.jpeg.internal

/** Samples nonnegative, monotonic nanoseconds since boot, including deep sleep. Samples can be equal. */
internal fun interface ElapsedRealtimeClock {
    fun nowNanos(): Long
}
