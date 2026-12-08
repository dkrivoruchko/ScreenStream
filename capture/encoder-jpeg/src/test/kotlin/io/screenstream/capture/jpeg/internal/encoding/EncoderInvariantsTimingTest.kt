package io.screenstream.capture.jpeg.internal.encoding

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal class EncoderInvariantsTimingTest {
    // Verification: ENC-01
    @Test
    fun encodeDurationIsExactIncludingZeroAndRejectsInvalidClockSamples() {
        assertEquals(0L, checkedJpegEncodeDurationNanos(startedAtNanos = 0L, finishedAtNanos = 0L))
        assertEquals(7L, checkedJpegEncodeDurationNanos(startedAtNanos = 11L, finishedAtNanos = 18L))

        assertFailsWith<IllegalArgumentException> {
            checkedJpegEncodeDurationNanos(startedAtNanos = -1L, finishedAtNanos = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            checkedJpegEncodeDurationNanos(startedAtNanos = 2L, finishedAtNanos = 1L)
        }
    }
}
