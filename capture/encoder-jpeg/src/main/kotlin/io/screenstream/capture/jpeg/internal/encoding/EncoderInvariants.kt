package io.screenstream.capture.jpeg.internal.encoding

/** Fallback cause when exact resource or transaction settlement remains unproved and no specific cause is available. */
internal val encodingSettlementUnproved: RuntimeException =
    object : RuntimeException("Encoding cleanup did not settle exactly", null, false, false) {}

/**
 * Returns the exact difference between monotonic clock samples in nanoseconds for a successful JPEG encode.
 *
 * @throws IllegalArgumentException if the start is negative or the finish precedes it.
 */
internal fun checkedJpegEncodeDurationNanos(startedAtNanos: Long, finishedAtNanos: Long): Long {
    require(startedAtNanos >= 0L)
    require(finishedAtNanos >= startedAtNanos)
    return Math.subtractExact(finishedAtNanos, startedAtNanos)
}
