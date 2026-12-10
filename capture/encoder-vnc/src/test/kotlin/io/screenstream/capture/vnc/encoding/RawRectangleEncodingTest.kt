package io.screenstream.capture.vnc.encoding

import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.testutil.CaptureFixture
import io.screenstream.capture.vnc.testutil.bytes
import io.screenstream.capture.vnc.testutil.rgb332
import io.screenstream.capture.vnc.testutil.rgb565
import io.screenstream.capture.vnc.testutil.rgb888
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals

internal class RawRectangleEncodingTest {
    @Test
    fun rawPacksCroppedRowsInNegotiatedPixelWidthAndByteOrder() {
        CaptureFixture(3, 3).use { capture ->
            val colors = intArrayOf(
                0x101010, 0x202020, 0x303030,
                0x404040, 0xff0000, 0x00ff00,
                0x505050, 0x0000ff, 0x807f80,
            )
            val frame = capture.submit(capture.prepareAndActivate()) { x, y -> colors[y * 3 + x] }
            val crop = RfbRectangle(1, 1, 2, 2)
            VncEncodingSession().use { peer ->
                assertContentEquals(
                    bytes(0xe0, 0x1c, 0x03, 0x8e),
                    peer.encode(capture.captureEncoder, frame, crop, rgb332(), RfbEncoding.Raw),
                )
                assertContentEquals(
                    bytes(0xf8, 0, 0x07, 0xe0, 0, 0x1f, 0x83, 0xf0),
                    peer.encode(capture.captureEncoder, frame, crop, rgb565(ByteOrder.BIG_ENDIAN), RfbEncoding.Raw),
                )
                assertContentEquals(
                    bytes(0, 0xf8, 0xe0, 0x07, 0x1f, 0, 0xf0, 0x83),
                    peer.encode(capture.captureEncoder, frame, crop, rgb565(ByteOrder.LITTLE_ENDIAN), RfbEncoding.Raw),
                )
                val lowRed = rgb888(ByteOrder.LITTLE_ENDIAN).copy(redShift = 0, blueShift = 16)
                assertContentEquals(
                    bytes(0xff, 0, 0, 0, 0, 0xff, 0, 0, 0, 0, 0xff, 0, 0x80, 0x7f, 0x80, 0),
                    peer.encode(capture.captureEncoder, frame, crop, lowRed, RfbEncoding.Raw),
                )
            }
        }
    }

    @Test
    fun rawPacksCropped32BitPixelsWithZeroPaddingAndNegotiatedChannels() {
        CaptureFixture(4, 3).use { capture ->
            val colors = intArrayOf(
                0x101010, 0x202020, 0x303030, 0x404040,
                0x505050, 0x12957e, 0x81a2c3, 0x606060,
                0x707070, 0xfe02b7, 0x3940da, 0x808080,
            )
            val frame = capture.submit(capture.prepareAndActivate()) { x, y -> colors[y * 4 + x] }
            val crop = RfbRectangle(1, 1, 2, 2)
            val rgb = rgb888()
            val interiorPadding = rgb.copy(redShift = 8, greenShift = 24, depth = 32)
            val vectors = listOf(
                rgb to bytes(
                    0, 0x12, 0x95, 0x7e, 0, 0x81, 0xa2, 0xc3,
                    0, 0xfe, 0x02, 0xb7, 0, 0x39, 0x40, 0xda,
                ),
                rgb.copy(byteOrder = ByteOrder.LITTLE_ENDIAN) to bytes(
                    0x7e, 0x95, 0x12, 0, 0xc3, 0xa2, 0x81, 0,
                    0xb7, 0x02, 0xfe, 0, 0xda, 0x40, 0x39, 0,
                ),
                interiorPadding to bytes(
                    0x95, 0, 0x12, 0x7e, 0xa2, 0, 0x81, 0xc3,
                    0x02, 0, 0xfe, 0xb7, 0x40, 0, 0x39, 0xda,
                ),
                interiorPadding.copy(byteOrder = ByteOrder.LITTLE_ENDIAN) to bytes(
                    0x7e, 0x12, 0, 0x95, 0xc3, 0x81, 0, 0xa2,
                    0xb7, 0xfe, 0, 0x02, 0xda, 0x39, 0, 0x40,
                ),
                rgb.copy(redShift = 17, greenShift = 9, blueShift = 1) to bytes(
                    0, 0x25, 0x2a, 0xfc, 0x01, 0x03, 0x45, 0x86,
                    0x01, 0xfc, 0x05, 0x6e, 0, 0x72, 0x81, 0xb4,
                ),
                rgb.copy(redMax = 127) to bytes(
                    0, 0x09, 0x95, 0x7e, 0, 0x40, 0xa2, 0xc3,
                    0, 0x7f, 0x02, 0xb7, 0, 0x1c, 0x40, 0xda,
                ),
            )
            VncEncodingSession().use { peer ->
                for ((format, expected) in vectors) {
                    val payload = peer.encode(capture.captureEncoder, frame, crop, format, RfbEncoding.Raw)
                    assertContentEquals(expected, payload, format.toString())
                }
            }
        }
    }
}
