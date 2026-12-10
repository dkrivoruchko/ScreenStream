package io.screenstream.capture.vnc.rfb

import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.testutil.rgb565
import io.screenstream.capture.vnc.testutil.rgb888
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame

internal class RfbRequestValuesTest {
    @Test
    fun rectangleComparesAndPrintsItsCoordinatesAndDimensions() {
        val rectangle = RfbRectangle(1, 2, 3, 4)
        val equalRectangle = RfbRectangle(1, 2, 3, 4)

        assertEquals(rectangle, equalRectangle)
        assertEquals(equalRectangle.hashCode(), rectangle.hashCode())
        assertEquals("RfbRectangle(x=1, y=2, width=3, height=4)", rectangle.toString())
        assertNotEquals(rectangle, RfbRectangle(2, 2, 3, 4))
        assertNotEquals(rectangle, RfbRectangle(1, 3, 3, 4))
        assertNotEquals(rectangle, RfbRectangle(1, 2, 4, 4))
        assertNotEquals(rectangle, RfbRectangle(1, 2, 3, 5))
    }

    @Test
    fun pixelFormatCopyPreservesUnchangedFieldsAndValueBehavior() {
        val format = rgb565(ByteOrder.BIG_ENDIAN)
        val same = format.copy()
        val littleEndian = format.copy(byteOrder = ByteOrder.LITTLE_ENDIAN)

        assertNotSame(format, same)
        assertEquals(format, same)
        assertEquals(format.hashCode(), same.hashCode())
        assertEquals(rgb565(ByteOrder.LITTLE_ENDIAN), littleEndian)
        assertNotEquals(format, littleEndian)
        assertNotEquals(format, format.copy(depth = 15))
        assertEquals(
            "RfbTrueColorPixelFormat(bitsPerPixel=16, byteOrder=BIG_ENDIAN, redMax=31, greenMax=63, " +
                    "blueMax=31, redShift=11, greenShift=5, blueShift=0, depth=16)",
            format.toString(),
        )
    }

    @Test
    fun rejectsInvalidNegotiatedFormatsAndRectangleFields() {
        val format = rgb888()
        assertFailsWith<IllegalArgumentException> { format.copy(bitsPerPixel = 24) }
        assertFailsWith<IllegalArgumentException> { format.copy(depth = 0) }
        assertFailsWith<IllegalArgumentException> { format.copy(depth = 33) }
        assertFailsWith<IllegalArgumentException> { format.copy(redMax = 254) }
        assertFailsWith<IllegalArgumentException> { format.copy(redMax = 0) }
        assertFailsWith<IllegalArgumentException> { format.copy(redShift = 8) }
        assertFailsWith<IllegalArgumentException> { format.copy(redShift = 25) }
        assertFailsWith<IllegalArgumentException> { format.copy(redShift = -1) }
        assertFailsWith<IllegalArgumentException> { RfbRectangle(-1, 0, 1, 1) }
        assertFailsWith<IllegalArgumentException> { RfbRectangle(0, 0, 0, 1) }
        assertFailsWith<IllegalArgumentException> { RfbRectangle(0, 0, 1, 0x1_0000) }
        assertFailsWith<IllegalArgumentException> { RfbRectangle(Int.MAX_VALUE, 0, 1, 1) }
    }
}
