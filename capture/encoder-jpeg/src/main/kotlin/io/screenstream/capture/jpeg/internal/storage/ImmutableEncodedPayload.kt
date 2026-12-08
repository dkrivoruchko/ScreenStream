package io.screenstream.capture.jpeg.internal.storage

import io.screenstream.capture.jpeg.internal.encoding.EncodedPayload

/**
 * Adopts the supplied outer array and each inner [ByteArray] without copying. The producer must relinquish
 * every mutable alias at construction. Every segment must be nonempty and their lengths must add up to
 * the declared positive byte count. Codec success and transaction commit establish complete encoded output.
 */
internal class ImmutableEncodedPayload(
    private val segments: Array<ByteArray>,
    override val byteCount: Int,
) : EncodedPayload {

    init {
        require(byteCount > 0)
        require(segments.isNotEmpty())

        var validatedByteCount = 0L
        for (segment in segments) {
            require(segment.isNotEmpty())
            validatedByteCount += segment.size.toLong()
            require(validatedByteCount <= Int.MAX_VALUE.toLong())
        }
        require(validatedByteCount == byteCount.toLong())
    }

    /**
     * Validates the entire destination range before writing. An invalid range throws [IndexOutOfBoundsException]
     * and leaves the destination untouched.
     */
    override fun copyTo(destination: ByteArray, destinationOffset: Int): Int {
        val copyEndExclusive = destinationOffset.toLong() + byteCount.toLong()
        if ((destinationOffset < 0) || (copyEndExclusive > destination.size.toLong())) {
            throw IndexOutOfBoundsException("destinationOffset=$destinationOffset, byteCount=$byteCount, destinationSize=${destination.size}")
        }

        var writeOffset = destinationOffset
        for (segment in segments) {
            System.arraycopy(segment, 0, destination, writeOffset, segment.size)
            writeOffset += segment.size
        }
        return byteCount
    }

    /** Returns an independent caller-owned array sized to [byteCount]. */
    internal fun toByteArray(): ByteArray {
        val destination = ByteArray(byteCount)
        copyTo(destination, 0)
        return destination
    }
}
