package io.screenstream.capture.vnc.viewer

import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ViewerResizeTest {
    private val old = FramebufferSize(7, 3)
    private val target = FramebufferSize(3, 7)
    private val initial = UpdateRect(1, 1, 1, 1)

    private fun ViewerFixture.Peer.pipelineRequests() {
        request(UpdateRect(6, 2, 1, 1), incremental = true)
        request(UpdateRect(2, 6, 1, 1), incremental = true)
        request(UpdateRect(0, 0, 1, 1), incremental = true)
    }

    @Test
    fun committedResizeAdoptsNewClippingEvenIfCaptureStopsBeforeDelivery() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(old)
        val fixed = fixture.connect(old)
        peer.setEncodings(-223)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(target).publishAndAwaitAvailability(pixels(target) { _, _ -> 0xab1133 })
            peer.request(initial)
            val resize = peer.awaitAndBeginWrite()
            assertEquals(old, peer.viewer.initialSize)
            assertSame(PollResult.Wait, fixed.viewer.poll())
            fixed.request()
            fixed.assertClosed(CloseReason.ResizeUnsupported)
            peer.pipelineRequests()
            assertEquals(target, fixture.connect(FramebufferSize(0, 0)).viewer.initialSize)
            val pending = capture.run.stop().single()
            assertSame(peer.viewer, pending.viewer)
            assertContentEquals(
                byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0, 0, 3, 0, 7, -1, -1, -1, 33),
                resize.readBytes(),
            )
            peer.finish()
            assertFalse(pending.expire())
            val standby = pixels(target) { _, _ -> 0x123456 }
            peer.receive().assertImage(target, standby) { x, y -> (x == 0 && y == 0) || (x == 2 && y == 6) }
            peer.request(incremental = true)
            peer.receive().assertImage(target, standby) { x, y -> !(x == 0 && y == 0) && !(x == 2 && y == 6) }
            assertEquals(old, fixture.connect(old).viewer.initialSize)
        }
    }

    @Test
    fun stopBeforeResizeCommitRestoresOriginalAndOldClippedDemand() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(old)
        peer.setEncodings(-223)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(target).publishAndAwaitAvailability(pixels(target) { _, _ -> 0xf38831 })
            peer.request(initial)
            val resize = peer.awaitAndClaim()
            assertNull(resize.pixelEncoding)
            assertEquals(0L, capture.run.snapshotStats().encodedUpdateCount)
            peer.pipelineRequests()
            assertTrue(capture.run.stop().isEmpty())
            assertSame(WriteResult.Cancelled, resize.beginWrite())
            peer.finish(DeliveryOutcome.Cancelled)
            peer.receive().assertImage(old, pixels(old) { _, _ -> 0x123456 }) { x, y ->
                (x == 0 && y == 0) || (x == 1 && y == 1) || (x == 6 && y == 2)
            }
        }
    }

    @Test
    fun profileChangeCancelsPendingResizeInBothDirections() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(old)
        peer.setEncodings(16, -223)
        fixture.withHeapFrame(target, pixels(target) { _, _ -> 0x123456 }) {
            // The initial pixel format uses the same packing for both profiles.
            peer.request()
            val standard = peer.awaitAndClaim()
            peer.setEncodings(1011, 1002, 16, -223)
            assertSame(WriteResult.Cancelled, standard.beginWrite())
            peer.finish(DeliveryOutcome.Cancelled)

            val apple = peer.awaitAndClaim()
            peer.setEncodings(16, -223)
            assertSame(WriteResult.Cancelled, apple.beginWrite())
            peer.finish(DeliveryOutcome.Cancelled)
            assertEquals(-223, peer.receive().single().encoding)
        }
    }

    @Test
    fun newerTargetSupersedesClaimedResizeAndNextImageUsesLatestDimensions() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(old)
        peer.setEncodings(16, -223)
        peer.request()
        peer.receive().assertImage(old, pixels(old) { _, _ -> 0x123456 }, 16)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(target).publishAndAwaitAvailability(pixels(target) { _, _ -> 0x335577 })
            peer.request()
            val stale = peer.awaitAndClaim()
            val latest = FramebufferSize(5, 4)
            val source = pixels(latest) { x, y -> x * 0x001122 + y }
            capture.prepareAndAwaitReady(latest).publishAndAwaitAvailability(source)
            assertSame(WriteResult.Cancelled, stale.beginWrite())
            peer.finish(DeliveryOutcome.Cancelled)
            val resize = peer.receive().single()
            assertEquals(-223, resize.encoding)
            assertEquals(latest, FramebufferSize(resize.width, resize.height))
            peer.request(incremental = true)
            peer.receive().assertImage(latest, source, 16)
        }
    }
}
