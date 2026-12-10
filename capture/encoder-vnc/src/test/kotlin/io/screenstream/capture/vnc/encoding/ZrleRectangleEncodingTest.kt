package io.screenstream.capture.vnc.encoding

import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.testutil.CaptureFixture
import io.screenstream.capture.vnc.testutil.ZrleReader
import io.screenstream.capture.vnc.testutil.bytes
import io.screenstream.capture.vnc.testutil.rgb332
import io.screenstream.capture.vnc.testutil.rgb565
import io.screenstream.capture.vnc.testutil.rgb888
import java.nio.ByteOrder
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

internal class ZrleRectangleEncodingTest {
    @Test
    fun zrleUsesTheCompactPixelWidthAndBytesFromEachNegotiatedFormat() {
        CaptureFixture(1, 1).use { capture ->
            val frame = capture.submit(capture.prepareAndActivate()) { _, _ -> 0x81a2c3 }
            val low = rgb888()
            val high = low.copy(redShift = 24, greenShift = 16, blueShift = 8)
            val split = high.copy(blueShift = 0)
            // Both CPIXEL windows fit. ScreenStream follows the least-significant convention here.
            val eitherWindow = rgb565(ByteOrder.BIG_ENDIAN).copy(bitsPerPixel = 32, redShift = 19, greenShift = 13, blueShift = 8)
            VncEncodingSession().use { peer ->
                ZrleReader().use { decoder ->
                    val compactBig = bytes(0x81, 0xa2, 0xc3)
                    val compactLittle = bytes(0xc3, 0xa2, 0x81)
                    val vectors = listOf(
                        low to compactBig,
                        low.copy(byteOrder = ByteOrder.LITTLE_ENDIAN) to compactLittle,
                        high to compactBig,
                        high.copy(byteOrder = ByteOrder.LITTLE_ENDIAN) to compactLittle,
                        high.copy(depth = 32) to bytes(0x81, 0xa2, 0xc3, 0),
                        split to bytes(0x81, 0xa2, 0, 0xc3),
                        split.copy(byteOrder = ByteOrder.LITTLE_ENDIAN) to bytes(0xc3, 0, 0xa2, 0x81),
                        eitherWindow to bytes(0x85, 0x18, 0),
                        eitherWindow.copy(byteOrder = ByteOrder.LITTLE_ENDIAN) to bytes(0, 0x18, 0x85),
                        rgb565(ByteOrder.BIG_ENDIAN) to bytes(0x85, 0x18),
                        rgb565(ByteOrder.LITTLE_ENDIAN) to bytes(0x18, 0x85),
                    )
                    for ((format, expected) in vectors) {
                        val payload = capture.encodeZrle(peer, frame, pixelFormat = format)
                        assertContentEquals(expected, decoder.read(payload, 1, 1, expected.size), format.toString())
                    }
                }
            }
        }
    }

    @Test
    fun zrleDecodesClippedTilesInRasterOrderFromTheRequestedRectangle() {
        val rectangle = RfbRectangle(2, 1, 66, 65)
        val red = 0xff0000
        val green = 0x00ff00
        val blue = 0x0000ff
        val magenta = 0xff00ff
        val white = 0xffffff
        fun colorAt(x: Int, y: Int): Int = when {
            x !in 2..67 || y !in 1..65 -> white
            x >= 66 && y == 65 -> magenta
            x >= 66 -> blue
            y == 65 -> if (x % 2 == 0) green else red
            (x + y) % 2 == 0 -> red
            else -> green
        }

        CaptureFixture(69, 68).use { capture ->
            val frame = capture.submit(capture.prepareAndActivate(), rgbAt = ::colorAt)
            val wireColors = mapOf(red to 0xe0, green to 0x1c, blue to 0x03, magenta to 0xe3)
            val expected = ByteArray(rectangle.width * rectangle.height) { index ->
                val x = rectangle.x + index % rectangle.width
                val y = rectangle.y + index / rectangle.width
                wireColors.getValue(colorAt(x, y)).toByte()
            }
            VncEncodingSession().use { peer ->
                ZrleReader().use { decoder ->
                    val payload = capture.encodeZrle(peer, frame, rectangle, rgb332())
                    assertContentEquals(expected, decoder.read(payload, rectangle.width, rectangle.height, 1))
                }
            }
        }
    }

    @Test
    fun zrlePreservesPixelsWhenQuantizedColorsMatchOrDiffer() {
        val rectangle = RfbRectangle(2, 1, 5, 4)
        val pixelCount = rectangle.width * rectangle.height
        CaptureFixture(8, 6).use { capture ->
            val revision = capture.prepareAndActivate()
            VncEncodingSession().use { peer ->
                ZrleReader().use { decoder ->
                    for (mismatch in listOf(null, 1, rectangle.width, pixelCount - 1)) {
                        val frame = capture.submit(revision) { x, y ->
                            val index = (y - rectangle.y) * rectangle.width + x - rectangle.x
                            when {
                                index == mismatch -> 0xff0000
                                index % 2 == 0 -> 0x8294d0
                                else -> 0x8395d1
                            }
                        }
                        val payload = capture.encodeZrle(peer, frame, rectangle, rgb332())
                        val expected = ByteArray(pixelCount) { if (it == mismatch) 0xe0.toByte() else 0x92.toByte() }
                        assertContentEquals(expected, decoder.read(payload, rectangle.width, rectangle.height, 1))
                    }
                }
            }
        }
    }

    @Test
    fun zrleDecodesMixedPayloadSizesInOrderAndPreservesEarlierBytes() {
        val width = 321
        val height = 193
        val random = Random(6143)
        val colors = IntArray(width * height) { random.nextInt(0x1000000) }
        val expected = ByteArray(colors.size * 3)
        for ((index, color) in colors.withIndex()) {
            expected[index * 3] = (color ushr 16).toByte()
            expected[index * 3 + 1] = (color ushr 8).toByte()
            expected[index * 3 + 2] = color.toByte()
        }

        CaptureFixture(width, height).use { capture ->
            val frame = capture.submit(capture.prepareAndActivate()) { x, y -> colors[y * width + x] }
            VncEncodingSession().use { peer ->
                ZrleReader().use { decoder ->
                    val first = capture.encodeZrle(peer, frame)
                    val firstCopy = first.copyOf()
                    assertTrue(first.size > 16 * 1024)
                    assertContentEquals(expected, decoder.read(first, width, height, 3))

                    repeat(3) {
                        val small = capture.encodeZrle(peer, frame, RfbRectangle(0, 0, 1, 1))
                        assertContentEquals(expected.copyOf(3), decoder.read(small, 1, 1, 3))
                        val large = capture.encodeZrle(peer, frame)
                        assertTrue(large.size > 16 * 1024)
                        assertContentEquals(expected, decoder.read(large, width, height, 3))
                    }
                    assertContentEquals(firstCopy, first)
                }
            }
        }
    }
}
