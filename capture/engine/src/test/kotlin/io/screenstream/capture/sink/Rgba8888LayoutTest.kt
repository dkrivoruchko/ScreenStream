package io.screenstream.capture.sink

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class Rgba8888LayoutTest {
    @Test
    fun tightlyPackedRowsAndImagesFitUpToTheLargestWholePixel() {
        assertEquals(4, Rgba8888Layout.BYTES_PER_PIXEL)

        fun assertByteCounts(width: Int, height: Int, rowBytes: Int, imageBytes: Int) {
            val layout = Rgba8888Layout.create(width, height)
            assertEquals(width, layout.widthPx)
            assertEquals(height, layout.heightPx)
            assertEquals(rowBytes, layout.rowByteCount)
            assertEquals(imageBytes, layout.byteCount)
        }

        assertByteCounts(1, 1, 4, 4)
        assertByteCounts(3, 2, 12, 24)
        // Exercise both limits without allocating the image.
        assertByteCounts(536_870_911, 1, 2_147_483_644, 2_147_483_644)
        assertByteCounts(1, 536_870_911, 4, 2_147_483_644)
    }

    @Test
    fun rowOrImageBeyondTheIntLimitIsRejected() {
        assertFailsWith<ArithmeticException> { Rgba8888Layout.create(536_870_912, 1) }
        assertFailsWith<ArithmeticException> { Rgba8888Layout.create(1, 536_870_912) }
        assertFailsWith<ArithmeticException> { Rgba8888Layout.create(536_870_911, 2) }
    }

    @Test
    fun eachDimensionMustBePositive() {
        for (invalid in listOf(0, -1)) {
            assertFailsWith<IllegalArgumentException> { Rgba8888Layout.create(invalid, 1) }
            assertFailsWith<IllegalArgumentException> { Rgba8888Layout.create(1, invalid) }
        }
    }

    @Test
    fun matchingDimensionsRequireBothAxesEvenForEqualByteCounts() {
        val layout = Rgba8888Layout.create(3, 2)
        assertTrue(layout.hasSameDimensionsAs(Rgba8888Layout.create(3, 2)))
        assertFalse(layout.hasSameDimensionsAs(Rgba8888Layout.create(2, 3)))
        assertFalse(layout.hasSameDimensionsAs(Rgba8888Layout.create(3, 3)))
        assertFalse(layout.hasSameDimensionsAs(Rgba8888Layout.create(4, 2)))
    }

    @Test
    fun readbackRequiresExactDirectWritableStorageAndPreservesPositionAndLimit() {
        val layout = Rgba8888Layout.create(2, 2)

        fun assertEligibility(buffer: ByteBuffer, accepted: Boolean) {
            val position = buffer.position()
            val limit = buffer.limit()
            assertEquals(accepted, layout.acceptsReadbackBuffer(buffer), buffer.toString())
            assertEquals(position, buffer.position())
            assertEquals(limit, buffer.limit())
        }

        assertEligibility(ByteBuffer.allocateDirect(16), accepted = true)
        assertEligibility(ByteBuffer.allocate(16), accepted = false)
        assertEligibility(ByteBuffer.allocateDirect(16).asReadOnlyBuffer(), accepted = false)
        assertEligibility(ByteBuffer.allocateDirect(16).apply { position(1) }, accepted = false)
        assertEligibility(ByteBuffer.allocateDirect(16).apply { limit(15) }, accepted = false)
        assertEligibility(ByteBuffer.allocateDirect(15), accepted = false)
        assertEligibility(ByteBuffer.allocateDirect(17).apply { limit(16) }, accepted = false)
        val exactSlice = ByteBuffer.allocateDirect(18).apply {
            position(1)
            limit(17)
        }.slice()
        assertEligibility(exactSlice, accepted = true)
    }
}
