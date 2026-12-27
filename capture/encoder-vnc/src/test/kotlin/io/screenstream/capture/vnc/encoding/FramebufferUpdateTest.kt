package io.screenstream.capture.vnc.encoding

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.bgra
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import io.screenstream.capture.vnc.rfb.TestPixels.rgb565
import io.screenstream.capture.vnc.rfb.TestPixels.rgba
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

internal class FramebufferUpdateTest {
    private val centeredRgb565 = PixelFormat(32, 16, bigEndian = true, trueColor = true, 31, 63, 31, 19, 13, 8)

    @Test
    fun rawAndZrleRespectClientEndianMasksAndCompactBytePlacement() = ViewerFixture().use { fixture ->
        val size = FramebufferSize(9, 5)
        val source = pixels(size) { x, y -> ((x * 31) shl 16) or ((y * 63) shl 8) or (x * 15 + y * 33) }
        val peer = fixture.connect(size)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            for (format in clientFormats()) {
                assertTrue(peer.viewer.setPixelFormat(format))
                for (encoding in listOf(0, 16)) {
                    peer.setEncodings(encoding)
                    peer.request()
                    peer.receive(format).assertImage(size, source, encoding, format)
                }
            }
        }
    }

    private fun clientFormats(): List<PixelFormat> = listOf(
        rgba, bgra, rgb565,
        PixelFormat(8, 8, bigEndian = false, trueColor = true, 7, 7, 3, 5, 2, 0),
        PixelFormat(16, 16, bigEndian = false, trueColor = true, 31, 63, 31, 11, 5, 0),
        PixelFormat(32, 30, bigEndian = false, trueColor = true, 1023, 1023, 1023, 20, 10, 0),
        PixelFormat(32, 32, bigEndian = false, trueColor = true, 255, 255, 255, 16, 8, 0),
        PixelFormat(32, 24, bigEndian = true, trueColor = true, 255, 255, 255, 16, 8, 0),
        PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 24, 16, 8),
        PixelFormat(32, 24, bigEndian = true, trueColor = true, 255, 255, 255, 8, 16, 24),
        centeredRgb565,
        PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 24, 8, 0),
    )

    @Test
    fun bigEndianZrleUsesLowThreeBytesWhenEitherCompactLayoutFits() {
        val red = VncLogo(1, 1, IntArray(1), 0xffff0000.toInt())
        ViewerFixture(logo = red).use { fixture ->
            val peer = fixture.connect(FramebufferSize(1, 1))
            assertTrue(peer.viewer.setPixelFormat(centeredRgb565))
            peer.setEncodings(16)
            peer.request()
            val bytes = peer.awaitAndBeginWrite().readBytes()
            peer.finish()

            // rfbproto's ZRLE convention selects the low three bytes of 0x00F80000.
            assertContentEquals(byteArrayOf(1, 0xf8.toByte(), 0, 0), peer.decoder.inflateSingleZrleRectangle(bytes))
        }
    }

    @Test
    fun rawRgb565UsesLiteralBigEndianPrimaryColors() = ViewerFixture().use { fixture ->
        val size = FramebufferSize(3, 1)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(pixels(size) { x, _ -> 0xff0000 ushr (8 * x) })
            val peer = fixture.connect(size)
            assertTrue(peer.viewer.setPixelFormat(rgb565))
            peer.request()
            val bytes = peer.awaitAndBeginWrite().readBytes()
            peer.finish()
            assertContentEquals(
                byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0, 3, 0, 1, 0, 0, 0, 0, -8, 0, 7, -32, 0, 31),
                bytes,
            )
        }
    }

    @Test
    fun oddRawRowsAndCropsPreserveBothPixelsOfEveryPairAcrossOutputBlocks() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            for (size in listOf(FramebufferSize(257, 131), FramebufferSize(16385, 3), FramebufferSize(16379, 2))) {
                val source = pixels(size) { x, y -> x * 0x3787 + y * 0x10007 }
                val input = capture.prepareAndAwaitReady(size)
                input.publishAndAwaitAvailability(source)
                val peer = fixture.connect(size)
                for (format in listOf(rgba, bgra)) {
                    assertTrue(peer.viewer.setPixelFormat(format))
                    peer.request()
                    peer.receive(format).assertImage(size, source, format = format)
                    peer.request(UpdateRect(1, 1, size.width - 2, size.height - 1))
                    peer.receive(format).assertImage(size, source, format = format) { x, y ->
                        x in 1 until size.width - 1 && y > 0
                    }
                }
                peer.viewer.close()
            }
        }
    }

    @Test
    fun rawBgraCropRespectsArrayOffsetAndStrideAcrossBlocks() = ViewerFixture().use { fixture ->
        val size = FramebufferSize(261, 68)
        val source = pixels(size) { x, y -> x * 0x1257 + y * 0x10007 }
        fixture.withHeapFrame(size, source) {
            val peer = fixture.connect(size)
            assertTrue(peer.viewer.setPixelFormat(bgra))
            peer.request(UpdateRect(3, 2, 257, 65))
            peer.receive(bgra).assertImage(size, source, format = bgra) { x, y -> x in 3..259 && y in 2..66 }
        }
    }

    @Test
    fun distinctRgbValuesQuantizeToOneSolidRgb332Tile() = ViewerFixture().use { fixture ->
        val size = FramebufferSize(63, 2)
        val format = PixelFormat(8, 8, bigEndian = false, trueColor = true, 7, 7, 3, 5, 2, 0)
        val source = pixels(size) { x, _ -> if (x % 2 == 0) 0xff0000 else 0xf50b09 }
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            val peer = fixture.connect(size)
            assertTrue(peer.viewer.setPixelFormat(format))
            peer.setEncodings(16)
            peer.request()
            val update = peer.receive(format)
            assertEquals(listOf(1), update.single().modes)
            update.assertImage(size, source, 16, format)
        }
    }

    @Test
    fun standbySnapshotsStraightAlphaArtworkAndCropsOddMargins() {
        val art = intArrayOf(
            0, 0, 0, -1,
            0x00010203, 0x80ff0000.toInt(), 0xff00ff00.toInt(), 0xff0000ff.toInt(),
            -1, 0, 0, 0,
        )
        val logo = VncLogo(4, 3, art, 0xff0000ff.toInt())
        art.fill(0)
        assertFailsWith<IllegalArgumentException> { VncLogo(4, 1, IntArray(3), 0xff0000ff.toInt()) }
        ViewerFixture(logo = logo).use { fixture ->
            for (width in listOf(3, 7, 135)) {
                val size = FramebufferSize(width, if (width == 3) 1 else 5)
                val left = Math.floorDiv(width - 4, 2)
                val middle = size.height / 2
                val source = pixels(size) { x, y ->
                    when {
                        y == middle - 1 && x == left + 3 -> 0xffffff
                        y == middle && x == left + 1 -> 0x80007f
                        y == middle && x == left + 2 -> 0x00ff00
                        y == middle + 1 && x == left -> 0xffffff
                        else -> 0x0000ff
                    }
                }
                val peer = fixture.connect(size)
                peer.request()
                peer.receive().assertImage(size, source)
                // A narrow Raw crop shortens the artwork view before ZRLE reads the full visible logo.
                peer.request(UpdateRect(0, middle, width / 2, 1))
                peer.receive().assertImage(size, source) { x, y -> x < width / 2 && y == middle }
                peer.setEncodings(16)
                peer.request()
                peer.receive().assertImage(size, source, 16)
                assertTrue(peer.viewer.setPixelFormat(rgb565))
                peer.setEncodings(0)
                peer.request()
                peer.receive(rgb565).assertImage(size, source, format = rgb565)
            }
        }
    }
}
