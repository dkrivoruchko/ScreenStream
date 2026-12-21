package io.screenstream.capture.vnc.input

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.capture.vnc.fixture.RgbaFixture
import io.screenstream.capture.vnc.fixture.ViewerFixture
import io.screenstream.capture.vnc.fixture.WorkerSync.TIMEOUT_MS
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitExit
import io.screenstream.capture.vnc.fixture.WorkerSync.awaitSignal
import io.screenstream.capture.vnc.rfb.TestPixels.assertImage
import io.screenstream.capture.vnc.rfb.TestPixels.pixels
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class EncoderFailureTest {
    private val size = FramebufferSize(3, 2)
    private val fresh = pixels(size) { _, _ -> 0x001234 }

    @Test
    fun coldWorkerFailureRejectsOnceWithItsOriginalCauseAndAllowsANewRun() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(size)
        for ((cause, expected) in listOf(
            IllegalStateException("Scripted setup failure") to ScreenCaptureProblem.InternalFailure,
            OutOfMemoryError("Scripted memory failure") to ScreenCaptureProblem.ResourceExhausted,
        )) {
            val run = fixture.encoder.newRun()
            val session = run.attach { true }
            val reports = LinkedBlockingQueue<InputFailure>()
            val caller = Thread.currentThread()
            lateinit var worker: Thread
            val input = object : RgbaPreparation {
                // A cold preparation first reads layout in prepareStorage. Exercise the worker's
                // exception classification without inducing real memory pressure.
                override val layout: Rgba8888Layout
                    get() {
                        worker = Thread.currentThread()
                        check(worker !== caller && !Thread.holdsLock(fixture.encoder.gate))
                        throw cause
                    }

                override fun ready(tryBorrow: () -> BorrowResult) = error("Failed layout became ready")
                override fun reject(failure: InputFailure) {
                    reports.add(failure)
                }

                override fun inputAvailable() = error("No lender")
                override fun reportLayoutFailure(failure: InputFailure) = error("No installed layout")
            }
            try {
                session.prepare(input)
                val failure = assertNotNull(reports.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
                worker.awaitExit()
                assertSame(expected, failure.problem)
                assertSame(cause, failure.cause)

                // The Engine can ignore a superseded preparation's rejection and ask for a new layout.
                val replacementReports = LinkedBlockingQueue<InputFailure>()
                val replacementInput = object : RgbaPreparation by input {
                    override val layout = Rgba8888Layout.create(size.width, size.height)

                    override fun reject(failure: InputFailure) {
                        replacementReports.add(failure)
                    }
                }
                session.prepare(replacementInput)
                val replacement = assertNotNull(replacementReports.poll())
                assertSame(expected, replacement.problem)
                assertSame(cause, replacement.cause)
                assertTrue(replacementReports.isEmpty())
                assertTrue(reports.isEmpty())
            } finally {
                run.stop()
                session.requestClose()
            }
            RgbaFixture(fixture.encoder).use { next ->
                next.prepareAndAwaitReady(size).publishAndAwaitAvailability(fresh)
                peer.request()
                peer.receive().assertImage(size, fresh)
            }
        }
    }

    @Test
    fun extraStorageFailureRevokesInstalledLenderWithoutASecondPreparationReport() = ViewerFixture().use { fixture ->
        val cause = OutOfMemoryError("Scripted extra storage failure")
        val failures = LinkedBlockingQueue<InputFailure>()
        val installed = RgbaFixture(fixture.encoder).use { capture ->
            val input = capture.Input(size) {}
            val caller = Thread.currentThread()
            val preparation = object : RgbaPreparation by input {
                @Volatile
                var armed = false

                // Only supplyStorage reads the installed layout on the worker outside the gate.
                override val layout: Rgba8888Layout
                    get() {
                        if (armed && Thread.currentThread() !== caller && !Thread.holdsLock(fixture.encoder.gate)) {
                            throw cause
                        }
                        return input.layout
                    }

                override fun reportLayoutFailure(failure: InputFailure) {
                    failures.add(failure)
                }
            }
            capture.session.prepare(preparation)
            input.reported.awaitSignal()
            assertNull(input.rejected)
            val loan = input.loan()
            preparation.armed = true
            input.submit(fresh, loan)
            // The submitted screen retains the only buffer. A second borrow requests another.
            assertSame(BorrowResult.Busy, input.borrow())
            val failure = assertNotNull(failures.poll(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            assertSame(ScreenCaptureProblem.ResourceExhausted, failure.problem)
            assertSame(cause, failure.cause)
            assertSame(BorrowResult.Busy, input.borrow())
            input
        }
        assertTrue(failures.isEmpty())
        assertEquals(1, installed.reportCount.get())
        assertNull(installed.rejected)
        RgbaFixture(fixture.encoder).use { next ->
            next.prepareAndAwaitReady(size).publishAndAwaitAvailability(fresh)
            val peer = fixture.connect(size)
            peer.request()
            peer.receive().assertImage(size, fresh)
        }
    }

    @Test
    fun stopSettlesBlockedReplacementEvenWhileEngineAdmissionRemainsOpen() = ViewerFixture().use { fixture ->
        val peer = fixture.connect(size)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(fresh)
            capture.withRetainedFrame {
                val pending = capture.requestPreparation(FramebufferSize(2, 3))
                assertTrue(capture.admission)
                capture.run.stop()
                pending.reported.awaitSignal()
                assertNotNull(pending.rejected)
                assertEquals(1, pending.reportCount.get())
            }
        }
        RgbaFixture(fixture.encoder).use { next ->
            val source = pixels(size) { _, _ -> 0xaabbcc }
            next.prepareAndAwaitReady(size).publishAndAwaitAvailability(source)
            peer.request()
            peer.receive().assertImage(size, source)
        }
    }

    @Test
    fun encoderCloseRejectsPendingSetupAndRevokesUnclaimedAndClaimedWork() = ViewerFixture().use { fixture ->
        val first = fixture.connect(size)
        val second = fixture.connect(size)
        RgbaFixture(fixture.encoder).use { capture ->
            capture.prepareAndAwaitReady(size).publishAndAwaitAvailability(fresh)
            capture.withRetainedFrame {
                val pending = capture.requestPreparation(FramebufferSize(2, 3))
                // Request standby after the layout change so only close can revoke these leases.
                first.request()
                first.awaitSignal()
                second.request()
                val claimed = second.awaitAndClaim()
                fixture.encoder.close()
                fixture.encoder.close()
                pending.reported.awaitSignal()
                assertNotNull(pending.rejected)
                first.assertClosed(CloseReason.Closed)
                second.assertClosed(CloseReason.Closed)
                assertSame(WriteResult.Cancelled, claimed.beginWrite())
                second.finish(DeliveryOutcome.Cancelled)
                assertFailsWith<IllegalStateException> { fixture.encoder.newRun() }
                assertFailsWith<IllegalStateException> { fixture.connect(size) }
            }
            assertTrue(capture.run.stop().isEmpty())
        }
    }
}
