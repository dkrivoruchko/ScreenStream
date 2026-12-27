package io.screenstream.capture.vnc.input

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.fixture.WorkerSync.TIMEOUT_MS
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitSignal
import io.screenstream.capture.vnc.rfb.RfbDecoder.Companion.readBytes
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import java.lang.management.ManagementFactory
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class CaptureSessionTest {
    private val size = FramebufferSize(3, 2)
    private val source = pixels(size) { x, y -> x * 0x604223 + y }
    private val standby = pixels(size) { _, _ -> 0x123456 }

    @Test
    fun stoppedBeforeAttachmentAndDirectEngineCloseFenceAllFutureLoans() = ViewerFixture().use { fixture ->
        val abandoned = fixture.encoder.newRun()
        assertFailsWith<IllegalStateException> { fixture.encoder.newRun() }
        assertTrue(abandoned.stop().isEmpty())
        assertFailsWith<IllegalStateException> { abandoned.attach { true } }
        val capture = RgbaFixture(fixture.encoder)
        assertFailsWith<IllegalStateException> { capture.run.attach { true } }
        capture.admission = false
        capture.session.requestClose()
        val input = capture.requestPreparation(size)
        input.reported.awaitSignal()
        assertNotNull(input.rejected)
        assertEquals(1, input.reportCount.get())
        assertTrue(capture.run.stop().isEmpty())
    }

    @Test
    fun replacementRevokesEveryOldLenderEvenWithIdenticalByteCounts() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            val first = capture.prepareAndAwaitReady(size)
            val loan = first.loan()
            loan.buffer.limit(3).position(1)
            capture.discard(loan)
            capture.discard(first.loan())
            first.publishAndAwaitAvailability(source)
            val held = capture.barrier()
            lateinit var inputWorker: Thread
            val same = capture.prepareAndAwaitReady(size) {
                inputWorker = Thread.currentThread()
                held.hold()
            }
            held.awaitEntry()
            assertSame(BorrowResult.Busy, first.borrow())
            capture.discard(same.loan())
            val peer = fixture.connect(size)
            peer.request()
            val old = peer.awaitAndBeginWrite()
            val transposed = capture.withRetainedFrame {
                val next = capture.requestPreparation(FramebufferSize(2, 3))
                assertSame(BorrowResult.Busy, same.borrow())
                held.release()
                awaitGateWait(inputWorker, fixture.encoder.gate, next)
                assertEquals(0, next.reportCount.get(), "Replacement reported before the last reader retired")
                next
            }
            transposed.reported.awaitSignal()
            capture.discard(transposed.loan())
            // Socket storage remains valid after the final input reader left.
            peer.decoder.decode(old.readBytes()).assertImage(size, source)
            peer.finish()
            val largest = capture.prepareAndAwaitReady(FramebufferSize(65535, 1))
            capture.discard(largest.loan())
            val tooWide = capture.requestPreparation(FramebufferSize(65536, 1))
            tooWide.reported.awaitSignal()
            assertSame(ScreenCaptureProblem.ResourceExhausted, tooWide.rejected?.problem)
        }
    }

    @Suppress("DEPRECATION") // threadId() requires JDK 19. Tests compile against JDK 17.
    private fun awaitGateWait(worker: Thread, gate: Any, pending: RgbaFixture.Input? = null) {
        // After the callback releases the worker, only a wait on the encoder gate shows it is idle.
        val gateId = System.identityHashCode(gate)
        val threads = ManagementFactory.getThreadMXBean()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
        while (pending == null || pending.reportCount.get() == 0) {
            val info = threads.getThreadInfo(worker.id, 0)
            if (info?.threadState == Thread.State.WAITING && info.lockInfo?.identityHashCode == gateId) return
            check(worker.isAlive && System.nanoTime() < deadline) { "Worker did not settle on the encoder gate" }
            Thread.yield()
        }
    }

    @Test
    fun busyDuringComparisonRearmsEvenBeforePreviousAvailabilityReturns() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            val ready = capture.barrier()
            val firstSignal = capture.barrier()
            val input = capture.prepareAndAwaitReady(size, ready::hold)
            ready.awaitEntry()
            input.onAvailable = firstSignal::hold
            input.submit(source)
            assertSame(BorrowResult.Busy, input.borrow())
            ready.release()
            firstSignal.awaitEntry()
            assertTrue(input.availabilitySignals.tryAcquire())
            val peer = fixture.connect(size)
            peer.request()
            peer.receive().assertImage(size, source)
            val next = pixels(size) { _, _ -> 0x1155aa }
            input.submit(next)
            assertSame(BorrowResult.Busy, input.borrow())
            firstSignal.release()
            assertTrue(input.availabilitySignals.tryAcquire(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            capture.discard(input.loan())
            peer.request(incremental = true)
            peer.receive().assertImage(size, next)
        }
    }

    @Test
    fun compatibleResumeReleasesParkedCandidateWithoutAnotherSubmission() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            val ready = capture.barrier()
            val input = capture.prepareAndAwaitReady(size, ready::hold)
            ready.awaitEntry()
            input.submit(source)
            capture.pause(lost = false)
            assertSame(BorrowResult.Busy, input.borrow())
            ready.release()
            capture.activate()
            assertTrue(input.availabilitySignals.tryAcquire(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            val peer = fixture.connect(size)
            peer.request()
            peer.receive().assertImage(size, source)
        }
    }

    @Test
    fun liveStatusFencesRawBeforePauseAndLostContinuitySurvivesLaterRateChanges() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            val input = capture.prepareAndAwaitReady(size)
            input.publishAndAwaitAvailability(source)
            val callback = capture.barrier()
            var worker: Thread? = null
            val peer = fixture.connect(size) { reason ->
                if (reason == null) {
                    worker = Thread.currentThread()
                    callback.hold()
                }
            }
            peer.request()
            val lease = peer.awaitAndClaim()
            callback.awaitEntry()
            capture.revision.status = CaptureRevision.Status.Obsolete
            assertSame(WriteResult.Cancelled, lease.beginWrite())
            capture.pause(lost = false)
            peer.finish(DeliveryOutcome.Cancelled)
            val newcomer = fixture.connect(size)
            newcomer.request()
            callback.release()
            // Both requests were queued behind this callback. Let the only worker go idle
            // before resuming, so a previously queued turn cannot mask a missing wake-up.
            awaitGateWait(checkNotNull(worker), fixture.encoder.gate)
            assertSame(PollResult.Wait, newcomer.viewer.poll())
            capture.activate()
            newcomer.receive().assertImage(size, source)
            peer.receive().assertImage(size, source)
            capture.pause(lost = true)
            capture.pause(lost = false)
            capture.activate()
            peer.request(incremental = true)
            peer.receive().assertImage(size, standby)
            input.publishAndAwaitAvailability(source)
            capture.activate(imageKey = 7)
            peer.request()
            peer.receive().assertImage(size, standby)
        }
    }

    @Test
    fun continuityLossDropsParkedCandidateAndObsoleteSubmission() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            val ready = capture.barrier()
            val input = capture.prepareAndAwaitReady(size, ready::hold)
            ready.awaitEntry()
            input.submit(source)
            capture.pause(lost = false)
            capture.pause(lost = true)
            capture.activate()
            val stale = input.loan()
            val previous = capture.revision
            capture.pause(lost = true)
            capture.activate()
            input.submit(source, stale, previous)
            ready.release()
            val peer = fixture.connect(size)
            peer.request()
            peer.receive().assertImage(size, standby)
            input.publishAndAwaitAvailability(source)
            peer.request(incremental = true)
            peer.receive().assertImage(size, source)
        }
    }

    @Test
    fun closedAndObsoleteHandbacksCannotReviveOrOverwriteSuccessorPixels() = ViewerFixture().use { fixture ->
        for (submit in listOf(false, true)) {
            RgbaFixture(fixture.encoder).use { old ->
                val input = old.prepareAndAwaitReady(size)
                old.revision.status = CaptureRevision.Status.Obsolete
                input.submit(source)
                old.activate()
                val late = input.loan()
                old.admission = false
                old.revision.status = CaptureRevision.Status.Closed
                old.session.requestCutoff()
                old.run.stop()
                assertSame(BorrowResult.Busy, input.borrow())
                RgbaFixture(fixture.encoder).use { fresh ->
                    val expected = pixels(size) { _, _ -> 0x4588a0 }
                    fresh.prepareAndAwaitReady(size).publishAndAwaitAvailability(expected)
                    if (submit) input.submit(source, late) else old.discard(late)
                    val peer = fixture.connect(size)
                    peer.request()
                    peer.receive().assertImage(size, expected)
                    peer.viewer.close()
                }
            }
        }
    }

    @Test
    fun cutoffRejectsReplacementExactlyOnceWhileReaderIsRetained() = ViewerFixture().use { fixture ->
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            capture.withRetainedFrame {
                val pending = capture.requestPreparation(FramebufferSize(2, 3))
                capture.admission = false
                capture.session.requestCutoff()
                pending.reported.awaitSignal()
                assertNotNull(pending.rejected)
                assertTrue(capture.run.stop().isEmpty())
            }
        }
    }
}
