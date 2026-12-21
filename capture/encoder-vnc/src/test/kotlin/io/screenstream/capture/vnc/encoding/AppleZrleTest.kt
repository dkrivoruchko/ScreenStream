package io.screenstream.capture.vnc.encoding

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal class AppleZrleTest {
    private val requested = PixelFormat(32, 32, bigEndian = false, trueColor = true, 255, 255, 255, 16, 8, 0)

    @Test
    fun bothIdsInTheCurrentListSelectCompactPixelsForOneViewerOnly() = ViewerFixture(workers = 1).use { fixture ->
        val size = FramebufferSize(1, 1)
        val apple = fixture.connect(size)
        val other = fixture.connect(size)
        apple.setEncodings(1011, 1002, 6, 16, -239, 1104, 1100, -223, 1101, 1105, 1107, 1109, 1110)
        assertTrue(apple.viewer.setPixelFormat(requested))
        assertTrue(other.viewer.setPixelFormat(requested))
        other.setEncodings(16)

        // Alternate on one worker, keeping each viewer's original zlib stream throughout.
        apple.assertTile("01 563412")
        other.assertTile("01 56341200")
        apple.assertTile("01 563412")
        apple.setEncodings(1011, 16)
        apple.assertTile("01 56341200")
        apple.setEncodings(1011, 1011, 16)
        apple.assertTile("01 56341200")
        apple.setEncodings(1002, 16)
        apple.assertTile("01 56341200")
        apple.setEncodings(1002, 16, 1011)
        apple.assertTile("01 563412")
        apple.setEncodings(16)
        apple.assertTile("01 56341200")
    }

    @Test
    fun appleIdsPreservePendingRawAndItsWireBytes() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(FramebufferSize(1, 1))
        assertTrue(peer.viewer.setPixelFormat(requested))
        peer.setEncodings(0)
        peer.request()
        val claimed = peer.awaitAndClaim()
        peer.setEncodings(1011, 1002, 0, 16)
        val raw = assertIs<WriteResult.Ready>(claimed.beginWrite()).readBytes()
        peer.finish()
        assertContentEquals("00000001000000000001000100000000563412ff".hexToByteArray(), raw)
        peer.request()
        assertContentEquals(raw, peer.awaitAndBeginWrite().readBytes())
        peer.finish()

        peer.setEncodings(1011, 1002, 16)
        peer.assertTile("01 563412")
    }

    @Test
    fun onlyBgrxDepth32UsesApplePacking() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(FramebufferSize(1, 1))
        assertTrue(peer.viewer.setPixelFormat(requested))
        peer.setEncodings(1011, 1002, 16)
        peer.assertTile("01 563412")
        assertTrue(peer.viewer.setPixelFormat(PixelFormat(32, 31, false, true, 255, 255, 255, 16, 8, 0)))
        peer.assertTile("01 56341200")
        assertTrue(peer.viewer.setPixelFormat(PixelFormat(32, 32, false, true, 255, 255, 255, 0, 8, 16)))
        peer.assertTile("01 12345600")
        assertTrue(peer.viewer.setPixelFormat(PixelFormat(32, 32, true, true, 255, 255, 255, 16, 8, 0)))
        peer.assertTile("01 00123456")
        assertTrue(peer.viewer.setPixelFormat(PixelFormat(32, 30, false, true, 1023, 1023, 1023, 20, 10, 0)))
        peer.assertTile("01 59458304")
    }

    @Test
    fun changingProfilePreservesCommittedZrleAndRestoresStandardPackingOnTheNextRequest() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(FramebufferSize(1, 1))
        assertTrue(peer.viewer.setPixelFormat(requested))
        peer.setEncodings(1011, 1002, 16)
        peer.request()
        val committed = peer.awaitAndClaim()
        peer.setEncodings(16)
        val bytes = assertIs<WriteResult.Ready>(committed.beginWrite()).readBytes()
        peer.finish()
        assertContentEquals("01563412".hexToByteArray(), peer.decoder.inflateSingleZrleRectangle(bytes))
        peer.assertTile("01 56341200")
    }

    @Test
    fun repeatedFormatAfterResizeKeepsCompactRawPaletteAndRunPixels() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(FramebufferSize(1, 8))
        assertTrue(peer.viewer.setPixelFormat(requested))
        peer.setEncodings(1011, 1002, 16, -223)
        peer.assertTile("01 563412")

        val size = FramebufferSize(8, 1)
        val alternating = pixels(size) { x, _ -> if (x % 2 == 0) 0x123456 else 0xabcdef }
        fixture.withHeapFrame(size, alternating) {
            peer.request()
            assertEquals(-223, peer.receive().single().encoding)
            assertTrue(peer.viewer.setPixelFormat(requested))
            peer.assertTile("02 563412 efcdab 55")
        }
        fixture.withHeapFrame(size, pixels(size) { x, _ -> if (x < 4) 0x123456 else 0xabcdef }) {
            peer.assertTile("80 563412 03 efcdab 03")
        }
        fixture.withHeapFrame(size, pixels(size) { x, _ -> 0x123400 + x }) {
            peer.assertTile("00 003412 013412 023412 033412 043412 053412 063412 073412")
        }
    }

    private fun ViewerFixture.Peer.assertTile(expected: String) {
        request()
        val bytes = awaitAndBeginWrite().readBytes()
        finish()
        assertContentEquals(expected.replace(" ", "").hexToByteArray(), decoder.inflateSingleZrleRectangle(bytes))
    }
}
