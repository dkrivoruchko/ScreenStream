package io.screenstream.capture.vnc.region

import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture.Companion.wholeFrame
import io.screenstream.capture.vnc.internal.PixelRegion
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class RectangleLimitTest {
    private val board = FramebufferSize(512, 256)

    private fun addCheckerboardPixels(count: Int, add: (UpdateRect) -> Unit) {
        repeat(count) { i ->
            val y = i / 256
            add(UpdateRect(2 * (i % 256) + y % 2, y, 1, 1))
        }
    }

    @Test
    fun fullWidthSplitPreservesEveryRowAndOnlyAppliesToZrle() {
        for (width in listOf(2048, 4096, 65535)) {
            val limit = 4_194_304 / width
            for (height in listOf(limit, limit + 1)) {
                val region = PixelRegion(FramebufferSize(width, height)).apply { fill() }
                assertEquals(1, region.rectangles(zrle = false) { false }?.size)
                val plan = checkNotNull(region.rectangles(zrle = true) { false })
                assertEquals(if (height == limit) 1 else 2, plan.size)
                var row = 0
                for (rect in plan.sortedBy { it.y }) {
                    assertEquals(0, rect.x)
                    assertEquals(row, rect.y)
                    assertEquals(width, rect.width)
                    assertTrue(rect.height in 1..limit)
                    row += rect.height
                }
                assertEquals(height, row)
            }
        }
    }

    @Test
    fun mergingAtTheLimitSucceedsButSplittingAnAdditionalBandCanOverflow() {
        val region = PixelRegion(FramebufferSize(4096, 1282))
        addCheckerboardPixels(65533, region::add)
        region.add(UpdateRect(0, 257, 4096, 1025))
        val exact = checkNotNull(region.rectangles(zrle = true) { false })
        assertEquals(65535, exact.size)
        val band = exact.filter { it.width == 4096 }.sortedBy { it.y }
        assertEquals(2, band.size)
        assertEquals(257, band.first().y)
        assertEquals(band.first().y + band.first().height, band.last().y)
        assertEquals(1282, band.last().y + band.last().height)
        assertTrue(band.all { it.x == 0 && it.height in 1..1024 })
        region.add(UpdateRect(507, 255, 1, 1))
        val raw = checkNotNull(region.rectangles(zrle = false) { false })
        assertEquals(65535, raw.size)
        assertEquals(1025, raw.single { it.width == 4096 }.height)
        assertNull(region.rectangles(zrle = true) { false })
        assertTrue(checkNotNull(region.rectangles(zrle = false) { true }).isEmpty())
        var passes = 0
        assertTrue(checkNotNull(region.rectangles(zrle = false) { ++passes > 2 }).isEmpty())
    }

    @Test
    fun wireCountAcceptsU16MaximumThenFallsBackToDemandOrClosesOnlyThisViewer() = ViewerFixture().use { fixture ->
        val source = pixels(board) { _, _ -> 0x123456 }
        val peer = fixture.connect(board)
        val survivor = fixture.connect(board)
        survivor.setEncodings(16)
        survivor.request()
        survivor.receive().assertImage(board, source, 16)

        // The first lease has reserved all dirtiness and prevents selection until the batch is complete.
        peer.request()
        peer.awaitAndBeginWrite().readBytes()
        addCheckerboardPixels(65535) { peer.request(it) }
        peer.finish()
        val maximum = peer.receive()
        assertEquals(65535, maximum.size)
        maximum.assertImage(board, source) { x, y -> (x + y) % 2 == 0 && !(x == 511 && y == 255) }

        peer.setEncodings(16)
        peer.request()
        peer.decoder.decode(peer.awaitAndBeginWrite().readBytes())
        addCheckerboardPixels(65536) { peer.request(it) }
        peer.request(wholeFrame, incremental = true)
        peer.finish()
        peer.receive().assertImage(board, source, 16)

        RgbaFixture(fixture.encoder).use { capture ->
            peer.request()
            peer.decoder.decode(peer.awaitAndBeginWrite().readBytes())
            peer.finishWithOverflow()
            assertEquals(0L, capture.run.snapshotStats().encodingFailureCount)
        }
        survivor.request()
        survivor.receive().assertImage(board, source, 16)
    }

    @Test
    fun screenOverflowCountsOneFailureWithoutChangingSuccessfulUpdateMeans() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            val source = pixels(board) { _, _ -> 0xabcdef }
            capture.prepareAndAwaitReady(board).publishAndAwaitAvailability(source)
            val peer = fixture.connect(board)
            peer.setEncodings(16)
            peer.request()
            peer.decoder.decode(peer.awaitAndBeginWrite().readBytes()).assertImage(board, source, 16)
            val before = capture.run.snapshotStats()
            assertEquals(1L, before.encodedUpdateCount)
            assertEquals(0L, before.encodingFailureCount)

            peer.finishWithOverflow()
            val after = capture.run.snapshotStats()
            assertEquals(1L, after.encodingFailureCount)
            assertEquals(1L, after.encodedUpdateCount)
            assertEquals(before.averageEncodingDuration, after.averageEncodingDuration)
            assertEquals(before.averageUpdateByteCount, after.averageUpdateByteCount)
        }
    }

    private fun ViewerFixture.Peer.finishWithOverflow() {
        // Hold the current write until the entire next request batch is queued.
        addCheckerboardPixels(65536) { request(it) }
        finish()
        assertClosed(CloseReason.EncodingFailed)
    }
}
