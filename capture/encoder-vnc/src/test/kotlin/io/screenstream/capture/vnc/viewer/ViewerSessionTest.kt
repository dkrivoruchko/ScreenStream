package io.screenstream.capture.vnc.viewer

import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.EncodingPreferences
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.fixture.WorkerSync.TIMEOUT_MS
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitSignal
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import io.screenstream.capture.vnc.rfb.TestPixels.rgb565
import io.screenstream.capture.vnc.rfb.TestPixels.rgba
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ViewerSessionTest {
    private val size = FramebufferSize(129, 65)
    private val source = pixels(size) { x, y -> x * 257 + y }
    private val logo = pixels(size) { _, _ -> 0x123456 }

    @Test
    fun equivalentFormatPreservesClaimAndChangedNegotiationRestoresConcurrentDemand() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(size)
        peer.request(UpdateRect(0, 0, 3, 2))
        val original = peer.awaitAndClaim()
        assertEquals(rgba, peer.viewer.initialFormat)
        assertTrue(peer.viewer.setPixelFormat(rgba))
        peer.setEncodings(91, 0, 16)
        val sent = assertIs<WriteResult.Ready>(original.beginWrite()).readBytes()
        peer.finish()
        peer.decoder.decode(sent).assertImage(size, logo) { x, y -> x < 3 && y < 2 }

        peer.request(UpdateRect(2, 1, 4, 2))
        val stale = peer.awaitAndClaim()
        peer.request(UpdateRect(128, 64, 65535, 65535))
        assertTrue(peer.viewer.setPixelFormat(rgb565))
        assertSame(WriteResult.Cancelled, stale.beginWrite())
        peer.finish(DeliveryOutcome.Cancelled)
        val reformatted = peer.awaitAndClaim()
        val preferences = EncodingPreferences()
        for (id in intArrayOf(400, 16, 0)) preferences.add(id)
        peer.viewer.setEncodings(preferences)
        preferences.reset()
        assertSame(WriteResult.Cancelled, reformatted.beginWrite())
        peer.finish(DeliveryOutcome.Cancelled)
        peer.receive(rgb565).assertImage(size, logo, 16, rgb565) { x, y ->
            (x in 2..5 && y in 1..2) || (x == 128 && y == 64)
        }
        peer.setEncodings(77, -223)
        peer.request()
        peer.receive(rgb565).assertImage(size, logo, format = rgb565)
    }

    @Test
    fun incrementalRequestsConsumeOnlyDirtyIntersectionsAndPreserveChangesThatRevert() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            val input = capture.prepareAndAwaitReady(size)
            input.publishAndAwaitAvailability(source)
            val peer = fixture.connect(size)
            val witness = fixture.connect(size)
            peer.request(UpdateRect(0, 0, 32, 64), incremental = true)
            peer.receive().assertImage(size, source) { x, y -> x < 32 && y < 64 }
            peer.request(UpdateRect(0, 0, 64, 64), incremental = true)
            peer.receive().assertImage(size, source) { x, y -> x in 32..63 && y < 64 }
            peer.request(incremental = true)
            peer.receive().assertImage(size, source) { x, y -> x >= 64 || y == 64 }
            peer.request(UpdateRect(0, 0, 1, 1), incremental = true)
            input.publishAndAwaitAvailability(source)
            val other = source.copyOf().apply { this[lastIndex - 1] = 12 }
            input.publishAndAwaitAvailability(other)
            witness.request()
            witness.receive().assertImage(size, other)
            assertSame(PollResult.Wait, peer.viewer.poll())
            val changed = other.copyOf().apply { this[0] = 52 }
            input.publishAndAwaitAvailability(changed)
            val first = peer.awaitAndBeginWrite().readBytes()
            peer.request(incremental = true)
            val next = source.copyOf().apply { this[lastIndex - 1] = 61 }
            val reverted = next.copyOf().apply { this[0] = 52 }
            input.publishAndAwaitAvailability(next)
            input.publishAndAwaitAvailability(reverted)
            peer.finish()
            peer.decoder.decode(first).assertImage(size, changed) { x, y -> x == 0 && y == 0 }
            peer.receive().assertImage(size, reverted) { x, y -> (x < 64 && y < 64) || (x == 128 && y == 64) }
        }
    }

    @Test
    fun partiallyConsumedLeaseSurvivesCloseWhileOtherViewersAdvance() {
        for (workers in listOf(1, 2)) {
            ViewerFixture(workers).use { fixture ->
                RgbaFixture(fixture.encoder).use { capture ->
                    val frame = FramebufferSize(257, 132)
                    val input = capture.prepareAndAwaitReady(frame)
                    val original = pixels(frame) { x, y -> x + y * 501 }
                    input.publishAndAwaitAvailability(original)
                    val slow = fixture.connect(frame)
                    val fast = fixture.connect(frame)
                    slow.request()
                    val ready = slow.awaitAndBeginWrite()
                    assertTrue(ready.buffers.size >= 3)
                    val first = ready.buffers.first()
                    first.position(213)
                    val remaining = ready.buffers.map { it.copyRemaining() }
                    slow.viewer.close()
                    slow.assertClosed(CloseReason.Closed)
                    repeat(3) { i ->
                        val newer = pixels(frame) { x, y -> x * 777 + i * 196 + y }
                        input.publishAndAwaitAvailability(newer)
                        fast.request()
                        fast.receive().assertImage(frame, newer)
                    }
                    for ((i, buffer) in ready.buffers.withIndex()) assertContentEquals(remaining[i], buffer.copyRemaining())
                    slow.finish(DeliveryOutcome.Failed)
                }
            }
        }
    }

    private fun ByteBuffer.copyRemaining(): ByteArray = ByteArray(remaining()).also { duplicate().get(it) }

    @Test
    fun invalidFormatsAndFailedDeliveryIsolateOnlyTheAffectedViewer() = ViewerFixture().use { fixture ->
        assertFailsWith<IllegalArgumentException> { fixture.connect(FramebufferSize(0, 0)) }
        val interruptStatus = LinkedBlockingQueue<Boolean>()
        val healthy = fixture.connect(size) { reason ->
            if (reason == null) interruptStatus.add(Thread.interrupted())
        }
        for (format in listOf(
            PixelFormat(24, 24, bigEndian = false, trueColor = true, 255, 255, 255, 0, 8, 16),
            PixelFormat(32, 0, bigEndian = false, trueColor = true, 255, 255, 255, 0, 8, 16),
            PixelFormat(32, 33, bigEndian = false, trueColor = true, 255, 255, 255, 0, 8, 16),
            PixelFormat(32, 24, bigEndian = false, trueColor = false, 255, 255, 255, 0, 8, 16),
            PixelFormat(32, 24, bigEndian = false, trueColor = true, 254, 255, 255, 0, 8, 16),
            PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 0, 7, 16),
            PixelFormat(32, 24, bigEndian = false, trueColor = true, 255, 255, 255, 0, 8, 25),
        )) {
            val peer = fixture.connect(size)
            assertFalse(peer.viewer.setPixelFormat(format))
            peer.assertClosed(CloseReason.UnsupportedPixelFormat)
            peer.viewer.close()
            assertEquals(CloseReason.UnsupportedPixelFormat, assertIs<PollResult.Closed>(peer.viewer.poll()).reason)
        }
        val broken = fixture.connect(size) { reason ->
            if (reason == null) {
                // Queue the next turn on this same worker before it can wait and consume the interrupt.
                healthy.request()
                Thread.currentThread().interrupt()
                error("Synthetic delivery error")
            }
        }
        broken.request()
        broken.awaitSignal()
        broken.assertClosed(CloseReason.DeliveryFailed)
        assertFalse(checkNotNull(interruptStatus.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "Missing healthy viewer callback" })
        healthy.receive().assertImage(size, logo)

        val failed = fixture.connect(size)
        failed.request()
        failed.awaitAndBeginWrite()
        failed.finish(DeliveryOutcome.Failed)
        failed.assertClosed(CloseReason.DeliveryFailed)

        val committed = fixture.connect(size)
        committed.setEncodings(16)
        committed.request()
        committed.awaitAndBeginWrite()
        committed.finish(DeliveryOutcome.Cancelled)
        committed.assertClosed(CloseReason.DeliveryFailed)

        val uncommitted = fixture.connect(size)
        uncommitted.request()
        uncommitted.awaitAndClaim()
        uncommitted.finish(DeliveryOutcome.Sent)
        uncommitted.assertClosed(CloseReason.DeliveryFailed)

        healthy.request()
        healthy.receive().assertImage(size, logo)
    }

    @Test
    fun closeOvertakesAReadyCallbackAndCannotBeUndoneByItsReentrantPoll() = ViewerFixture().use { fixture ->
        val entered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val observed = LinkedBlockingQueue<PollResult>()
        lateinit var peer: ViewerFixture.Peer
        peer = fixture.connect(size) { reason ->
            if (reason == null) {
                entered.countDown()
                if (released.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) observed.add(peer.viewer.poll())
            }
        }
        try {
            peer.request()
            peer.awaitSignal()
            entered.awaitSignal()
            peer.viewer.close()
            peer.assertClosed(CloseReason.Closed)
        } finally {
            released.countDown()
        }
        val after = observed.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        assertEquals(CloseReason.Closed, assertIs<PollResult.Closed>(after).reason)
    }
}
