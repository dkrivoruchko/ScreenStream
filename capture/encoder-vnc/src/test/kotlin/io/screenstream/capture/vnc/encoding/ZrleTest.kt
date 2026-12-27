package io.screenstream.capture.vnc.encoding

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.bgra
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import io.screenstream.capture.vnc.rfb.TestPixels.rgb565
import io.screenstream.capture.vnc.rfb.TestPixels.rgba
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class ZrleTest {
    @Test
    fun packedRowsIgnoreStridePaddingAndRepackWhenThirdColorArrivesLate() = ViewerFixture().use { fixture ->
        val size = FramebufferSize(73, 13)
        val rect = UpdateRect(3, 2, 69, 9)
        val colors = intArrayOf(0xff0080, 0x20a0e0, 0x876543, 0x123456, 0x0123ff)
        val peer = fixture.connect(size)
        peer.setEncodings(16)
        for (format in listOf(rgba, bgra)) {
            assertTrue(peer.viewer.setPixelFormat(format))
            for (count in listOf(2, 3, 4, 5, 1)) {
                val source = palettePixels(size, rect, colors, count)
                fixture.withHeapFrame(size, source) {
                    peer.request(rect)
                    val update = peer.receive(format)
                    val mode = if (count == 5) 0 else count
                    assertEquals(listOf(mode, mode), update.single().modes)
                    update.assertImage(size, source, 16, format) { x, y -> x in 3..71 && y in 2..10 }
                    peer.request(UpdateRect(3, 2, 2, 1))
                    val small = peer.receive(format)
                    assertEquals(listOf(if (count == 1) 1 else 0), small.single().modes)
                    small.assertImage(size, source, 16, format) { x, y -> x in 3..4 && y == 2 }
                }
            }
        }
    }

    private fun palettePixels(size: FramebufferSize, rect: UpdateRect, colors: IntArray, count: Int): ByteArray = pixels(size) { x, y ->
        val local = (x - rect.x) % 64
        val width = if (x < rect.x + 64) 64 else 5
        when {
            x !in 3..71 || y !in 2..10 -> 0xabcdef
            count == 1 -> colors.first()
            y == 10 && local == width - 1 -> colors[count - 1]
            else -> colors[(x + y) % maxOf(2, count - 1)]
        }
    }

    @Test
    fun runsCrossRowsButStopAtTileEdgesAndIncludeLengthTerminators() = ViewerFixture().use { fixture ->
        val size = FramebufferSize(65, 65)
        val source = pixels(size) { x, y ->
            if (x == 64 || y == 64) 0xf0e1d2
            else when (y * 64 + x) {
                0 -> 0x010203
                in 1..255 -> 0x8090fe
                in 256..511 -> 0x234567
                in 512..768 -> 0xff1188
                in 769..1279 -> 0x7e01f3
                else -> 0xf0e1d2
            }
        }
        fixture.withHeapFrame(size, source) {
            for (format in listOf(rgba, bgra)) {
                val peer = fixture.connect(size)
                peer.setEncodings(16)
                assertTrue(peer.viewer.setPixelFormat(format))
                peer.request()
                val update = peer.receive(format)
                assertEquals(listOf(128, 1, 1, 1), update.single().modes)
                update.assertImage(size, source, 16, format)
            }
        }
    }

    @Test
    fun viewersKeepIndependentStreamsAcrossRectanglesRawUpdatesAndCaptureRuns() = ViewerFixture().use { fixture ->
        val size = FramebufferSize(225, 131)
        val peers = List(2) { fixture.connect(size) }
        val random = java.util.Random(42)
        repeat(2) {
            RgbaFixture(fixture.encoder).use { capture ->
                val source = pixels(size) { _, _ -> random.nextInt() }
                capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
                for (peer in peers) {
                    assertTrue(peer.viewer.setPixelFormat(rgba))
                    peer.setEncodings(16)
                    peer.request()
                    val first = peer.awaitAndBeginWrite()
                    assertTrue(first.buffers.size > 1)
                    val bytes = first.readBytes()
                    peer.finish()
                    peer.decoder.decode(bytes).assertImage(size, source, 16)
                }
                for (peer in peers.reversed()) {
                    peer.setEncodings(0)
                    peer.request(UpdateRect(0, 0, 1, 1))
                    val lease = peer.awaitAndBeginWrite()
                    val raw = lease.readBytes()
                    peer.setEncodings(16)
                    assertTrue(peer.viewer.setPixelFormat(rgb565))
                    peer.request(UpdateRect(0, 1, 65, 65))
                    peer.request(UpdateRect(200, 1, 25, 65))
                    peer.finish()
                    peer.decoder.decode(raw).assertImage(size, source) { x, y -> x == 0 && y == 0 }
                    val update = peer.receive(rgb565)
                    assertEquals(2, update.size)
                    update.assertImage(size, source, 16, rgb565) { x, y -> x !in 65 until 200 && y in 1..65 }
                }
            }
        }
    }
}
