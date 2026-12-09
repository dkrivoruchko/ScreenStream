package io.screenstream.capture.internal

import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.capture.isExactWritableRgbaCarrier
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class Rgba8888LayoutValidationTest {
    // Verification: SES-04
    // Verification: CAP-02
    @Test
    fun layoutRejectsRowAndTotalByteCountsBeyondIntCapacity() {
        val onePixel = Rgba8888Layout.create(widthPx = 1, heightPx = 1)
        assertEquals(4, onePixel.rowByteCount)
        assertEquals(4, onePixel.byteCount)

        val largestAddressableRow = Rgba8888Layout.create(
            widthPx = Int.MAX_VALUE / 4,
            heightPx = 1,
        )
        assertEquals(Int.MAX_VALUE - 3, largestAddressableRow.rowByteCount)
        assertEquals(Int.MAX_VALUE - 3, largestAddressableRow.byteCount)

        assertFailsWith<ArithmeticException> {
            Rgba8888Layout.create(
                widthPx = (Int.MAX_VALUE / 4) + 1,
                heightPx = 1,
            )
        }
        assertFailsWith<ArithmeticException> {
            Rgba8888Layout.create(
                widthPx = Int.MAX_VALUE / 4,
                heightPx = 2,
            )
        }
    }

    // Verification: SES-04
    // Verification: CAP-02
    @Test
    fun layoutRequiresPositiveDimensionsAndComparesBothAxes() {
        listOf(0, -1).forEach { invalid ->
            assertFailsWith<IllegalArgumentException> {
                Rgba8888Layout.create(widthPx = invalid, heightPx = 1)
            }
            assertFailsWith<IllegalArgumentException> {
                Rgba8888Layout.create(widthPx = 1, heightPx = invalid)
            }
        }

        val layout = Rgba8888Layout.create(widthPx = 3, heightPx = 2)
        assertTrue(layout.hasSameDimensionsAs(Rgba8888Layout.create(widthPx = 3, heightPx = 2)))
        assertFalse(layout.hasSameDimensionsAs(Rgba8888Layout.create(widthPx = 2, heightPx = 3)))
        assertFalse(layout.hasSameDimensionsAs(Rgba8888Layout.create(widthPx = 3, heightPx = 3)))
        assertFalse(layout.hasSameDimensionsAs(Rgba8888Layout.create(widthPx = 4, heightPx = 2)))
    }

    // Verification: CAP-04
    @Test
    fun rgbaCarrierRequiresDirectWritableBufferWithExactRange() {
        val expectedByteCount = 16
        assertTrue(ByteBuffer.allocateDirect(expectedByteCount).isExactWritableRgbaCarrier(expectedByteCount))
        assertFalse(ByteBuffer.allocate(expectedByteCount).isExactWritableRgbaCarrier(expectedByteCount))
        assertFalse(
            ByteBuffer.allocateDirect(expectedByteCount)
                .asReadOnlyBuffer()
                .isExactWritableRgbaCarrier(expectedByteCount),
        )
        assertFalse(
            ByteBuffer.allocateDirect(expectedByteCount).apply { position(1) }
                .isExactWritableRgbaCarrier(expectedByteCount),
        )
        assertFalse(
            ByteBuffer.allocateDirect(expectedByteCount).apply { limit(expectedByteCount - 1) }
                .isExactWritableRgbaCarrier(expectedByteCount),
        )
        // Matching the limit still leaves a distinct, oversized backing range.
        assertFalse(
            ByteBuffer.allocateDirect(expectedByteCount + 1).apply { limit(expectedByteCount) }
                .isExactWritableRgbaCarrier(expectedByteCount),
        )
        val boundedSlice = ByteBuffer.allocateDirect(expectedByteCount + 2).apply {
            position(1)
            limit(expectedByteCount + 1)
        }.slice()
        assertTrue(boundedSlice.isExactWritableRgbaCarrier(expectedByteCount))
    }
}
