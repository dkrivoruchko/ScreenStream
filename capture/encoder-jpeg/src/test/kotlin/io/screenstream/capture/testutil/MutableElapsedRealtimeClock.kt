package io.screenstream.capture.testutil

import io.screenstream.capture.jpeg.internal.ElapsedRealtimeClock
import java.util.concurrent.atomic.AtomicLong

internal class MutableElapsedRealtimeClock(
    initialNanos: Long = 0L,
) : ElapsedRealtimeClock {
    private val valueNanos = AtomicLong(initialNanos)

    override fun nowNanos(): Long = valueNanos.get()

    internal fun setNanos(value: Long) {
        valueNanos.set(value)
    }
}
