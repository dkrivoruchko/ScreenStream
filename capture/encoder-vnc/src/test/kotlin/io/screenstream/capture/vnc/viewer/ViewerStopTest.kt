package io.screenstream.capture.vnc.viewer

import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.fixture.WorkerSync.TIMEOUT_MS
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitExit
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitSignal
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.bgra
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class ViewerStopTest {
    private val size = FramebufferSize(8, 5)
    private val source = pixels(size) { x, y -> x * 1031 + y }
    private val standby = pixels(size) { _, _ -> 0x123456 }

    @Test
    fun stopRestoresLiveRawDemandButPreservesAnExistingStandbyClaim() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(size)
        val idle = fixture.encoder.newRun()
        peer.request()
        val standbyClaim = peer.awaitAndClaim()
        assertTrue(idle.stop().isEmpty())
        val original = assertIs<WriteResult.Ready>(standbyClaim.beginWrite()).readBytes()
        peer.finish()
        peer.decoder.decode(original).assertImage(size, standby)

        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            peer.request(UpdateRect(0, 0, 1, 1))
            val live = peer.awaitAndClaim()
            peer.request(UpdateRect(7, 4, 1, 1), incremental = true)
            assertTrue(capture.run.stop().isEmpty())
            assertSame(WriteResult.Cancelled, live.beginWrite())
            peer.finish(DeliveryOutcome.Cancelled)
            peer.receive().assertImage(size, standby) { x, y -> (x == 0 && y == 0) || (x == 7 && y == 4) }
        }
    }

    @Test
    fun zrleCommitsBeforePollAndSurvivesCutoffAndRenegotiation() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(size)
        peer.setEncodings(16)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            peer.request()
            peer.awaitSignal()
            capture.admission = false
            capture.session.requestCutoff()
            val pending = capture.run.stop().single()
            assertEquals(1L, capture.run.snapshotStats().zrleUpdateCount)
            assertSame(peer.viewer, pending.viewer)
            assertTrue(capture.run.stop().isEmpty())
            peer.setEncodings(0)
            assertTrue(peer.viewer.setPixelFormat(bgra))
            val claim = peer.pollReady()
            assertEquals(PixelEncoding.ZRLE, claim.pixelEncoding)
            val result = assertIs<WriteResult.Ready>(claim.beginWrite()).readBytes()
            peer.finish()
            peer.decoder.decode(result).assertImage(size, source, 16)
            peer.request()
            val logo = peer.awaitAndBeginWrite().readBytes()
            assertFalse(pending.expire())
            peer.finish()
            peer.decoder.decode(logo, bgra).assertImage(size, standby, format = bgra)
            peer.setEncodings(16)
            peer.request()
            peer.receive(bgra).assertImage(size, standby, 16, bgra)
            assertEquals(1L, capture.run.snapshotStats().encodedUpdateCount)
        }
    }

    @Test
    fun expiryIsBoundToOneUnfinishedViewerCommit() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(size)
        val other = fixture.connect(size)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            peer.request()
            val pinned = peer.awaitAndBeginWrite()
            other.request()
            val delivered = other.awaitAndBeginWrite()
            val pending = capture.run.stop()
            assertEquals(2, pending.size)
            val expiring = pending.single { it.viewer === peer.viewer }
            val surviving = pending.single { it.viewer === other.viewer }
            assertNotSame(expiring, surviving)
            // Stopping a later run returns the same handles for writes still pending.
            val repeated = fixture.encoder.newRun().stop()
            assertEquals(2, repeated.size)
            assertSame(expiring, repeated.single { it.viewer === peer.viewer })
            assertSame(surviving, repeated.single { it.viewer === other.viewer })
            assertTrue(expiring.expire())
            assertFalse(expiring.expire())
            peer.assertClosed(CloseReason.Expired)
            peer.decoder.decode(pinned.readBytes()).assertImage(size, source)
            peer.finish(DeliveryOutcome.Failed)
            other.decoder.decode(delivered.readBytes()).assertImage(size, source)
            other.finish()
            assertFalse(surviving.expire())
            other.request()
            other.receive().assertImage(size, standby)
        }
    }

    @Test
    fun concurrentStopAndRawCommitAgreeOnWhetherTheScreenMayBeSent() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            val peer = fixture.connect(size)
            peer.request()
            val lease = peer.awaitAndClaim()
            val (pending, result) = race(capture.run::stop, lease::beginWrite)
            when (result) {
                WriteResult.Cancelled -> {
                    assertTrue(pending.isEmpty())
                    peer.finish(DeliveryOutcome.Cancelled)
                }

                is WriteResult.Ready -> {
                    val write = pending.single()
                    assertSame(peer.viewer, write.viewer)
                    peer.decoder.decode(result.readBytes()).assertImage(size, source)
                    peer.finish()
                    assertFalse(write.expire())
                    peer.request(incremental = true)
                }
            }
            peer.receive().assertImage(size, standby)
        }
    }

    @Test
    fun sentAndExpiryHaveExactlyOneWinner() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(size)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            peer.request()
            peer.decoder.decode(peer.awaitAndBeginWrite().readBytes()).assertImage(size, source)
            val pending = capture.run.stop().single()
            val (expired, _) = race({ pending.expire() }, { peer.finish() })
            assertFalse(pending.expire())
            if (expired) {
                peer.assertClosed(CloseReason.Expired)
            } else {
                peer.request()
                peer.receive().assertImage(size, standby)
            }
        }
    }

    private fun <A, B> race(onWorker: () -> A, onCaller: () -> B): Pair<A, B> {
        val ready = CountDownLatch(1)
        val start = CountDownLatch(1)
        val task = FutureTask {
            ready.countDown()
            start.awaitSignal()
            onWorker()
        }
        val thread = Thread(task).apply { isDaemon = true }
        thread.start()
        return try {
            ready.awaitSignal()
            start.countDown()
            val result = onCaller()
            task.get(TIMEOUT_MS, TimeUnit.MILLISECONDS) to result
        } finally {
            start.countDown()
            thread.awaitExit()
        }
    }
}
