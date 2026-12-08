package io.screenstream.capture.jpeg.internal.storage

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

internal class ImmutableEncodedPayloadStorageTest {
    // Verification: STO-01
    @Test
    fun copiesOrderedSegmentsAtBothDestinationEdges() {
        val payload = ImmutableEncodedPayload(
            segments = arrayOf(byteArrayOf(1, 2), byteArrayOf(3), byteArrayOf(4, 5)),
            byteCount = 5,
        )

        val atStart = ByteArray(7) { 9 }
        assertEquals(5, payload.copyTo(atStart, 0))
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 9, 9), atStart)

        val atEnd = ByteArray(7) { 9 }
        assertEquals(5, payload.copyTo(atEnd, destinationOffset = 2))
        assertContentEquals(byteArrayOf(9, 9, 1, 2, 3, 4, 5), atEnd)
    }

    // Verification: STO-01
    @Test
    fun invalidDestinationRangeLeavesDestinationUnchanged() {
        val payload = ImmutableEncodedPayload(arrayOf(byteArrayOf(1, 2), byteArrayOf(3)), byteCount = 3)
        val untouched = byteArrayOf(8, 7, 6, 5)
        for (offset in listOf(-1, 2, Int.MAX_VALUE)) {
            val destination = untouched.copyOf()
            assertFailsWith<IndexOutOfBoundsException> { payload.copyTo(destination, offset) }
            assertContentEquals(untouched, destination)
        }
    }

    // Verification: STO-01
    @Test
    fun flatteningReturnsIndependentCallerOwnedArrays() {
        val payload = ImmutableEncodedPayload(arrayOf(byteArrayOf(4), byteArrayOf(5, 6)), byteCount = 3)
        val first = payload.toByteArray()
        assertContentEquals(byteArrayOf(4, 5, 6), first)

        first[0] = 99
        assertContentEquals(byteArrayOf(4, 5, 6), payload.toByteArray())
    }

    // Verification: STO-01
    @Test
    fun constructionRejectsEmptySegmentsInvalidTotalsAndOverflow() {
        val invalidInputs = listOf(
            emptyArray<ByteArray>() to 1,
            arrayOf(byteArrayOf()) to 1,
            arrayOf(byteArrayOf(1)) to 0,
            arrayOf(byteArrayOf(1, 2)) to 1,
            arrayOf(byteArrayOf(1)) to 2,
        )
        for ((segments, count) in invalidInputs) {
            assertFailsWith<IllegalArgumentException> { ImmutableEncodedPayload(segments, count) }
        }

        // The total is 2^32 + 1 MiB, which would wrap to the declared count with Int accumulation.
        val oneMiBSegment = ByteArray(1 shl 20)
        val aliasedSegments = Array(4_097) { oneMiBSegment }
        assertFailsWith<IllegalArgumentException> {
            ImmutableEncodedPayload(segments = aliasedSegments, byteCount = oneMiBSegment.size)
        }
    }
}
