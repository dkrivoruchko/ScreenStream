package io.screenstream.capture.jpeg

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.Rgba8888Layout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class JpegEncoderTest {
    @Test
    fun qualityValidationPrecedesAdmissionAndAttachmentIsSingleUse() {
        for (invalid in listOf(-1, 101)) assertFailsWith<IllegalArgumentException> { JpegEncoder(invalid) }
        val encoder = JpegEncoder(0)
        assertTrue(encoder.tryUpdateQuality(100))
        var open = true
        val session = encoder.attach { open }
        assertFailsWith<IllegalStateException> { encoder.attach { true } }
        assertTrue(encoder.tryUpdateQuality(0))
        open = false
        assertFalse(encoder.tryUpdateQuality(0))
        assertFalse(encoder.tryUpdateQuality(80))
        runBlocking {
            withTimeout(TIMEOUT_MS.milliseconds) {
                encoder.consumeFrames { error("Unexpected delivery after admission closed") }
            }
        }
        session.requestClose()
        assertFailsWith<IllegalStateException> { encoder.attach { true } }
        for (invalid in listOf(-1, 101)) assertFailsWith<IllegalArgumentException> { encoder.tryUpdateQuality(invalid) }
    }

    @Test
    fun lenderResetsWritableDirectRangeAndIsRevokedEvenForEqualByteCount() = withSession {
        assertTrue(encoder.tryUpdateQuality(41))
        attach()
        prepare()
        val old = input
        val first = old.loan()
        assertTrue(first.buffer.isDirect)
        assertFalse(first.buffer.isReadOnly)
        assertEquals(layout.byteCount, first.buffer.capacity())
        first.buffer.limit(2).position(1)
        assertSame(Handback.Done, first.discard())
        val returned = old.loan()
        assertEquals(0, returned.buffer.position())
        assertEquals(layout.byteCount, returned.buffer.limit())
        assertSame(Handback.Done, returned.discard())

        val transposed = Rgba8888Layout.create(layout.heightPx, layout.widthPx)
        prepare(transposed)
        assertSame(BorrowResult.Busy, old.borrow())
        // Exercise JPEG's support for submission before the first Active notification.
        submit(8)
        awaitCounts(1, 1)
        assertTrue(transposed.hasSameDimensionsAs(nativeLayouts.single()))
        assertEquals(listOf(8 to 41), nativeCalls.toList())
        latest().checkFrame(8, 41, revision.info)
        closeAdmission()
        assertSame(BorrowResult.Busy, input.borrow())
        requestPreparation().assertClosedRejection()
    }

    @Test
    fun obsoleteAtSubmitCannotReviveAfterRateOnlyPause() = withSession(quality = 67) {
        start()
        val source = revision
        val loan = input.loan()
        source.status = CaptureRevision.Status.Obsolete
        submit(1, loan = loan, source = source)
        pause()
        resumeAndDrain()
        assertTrue(nativeCalls.isEmpty())
        submit(2)
        awaitCounts(1, 1)
        latest().checkFrame(2, 67, revision.info)
        assertEquals(listOf(2 to 67), nativeCalls.toList())
    }

    @Test
    fun duplicateDiscardFailsWithoutReleasingNewerLoan() = withSession {
        start()
        val old = input.loan()
        // A second borrow during a loan is defensive coverage. The engine holds only one loan.
        assertSame(BorrowResult.Busy, input.borrow())
        assertSame(Handback.Done, old.discard())
        assertEquals(1, input.availabilitySignals.get())
        val current = input.loan()
        // Deliberate protocol violations to check that the second loan remains exclusive.
        val failure = assertIs<InputFailure>(old.discard())
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        assertSame(BorrowResult.Busy, input.borrow())
        submit(3, loan = current)
        awaitCounts(1, 1)
        latest().checkFrame(3, 80, revision.info)
    }

    @Test
    fun pendingFrameAppliesBackpressureUntilWorkerTakesIt() = withSession {
        val first = barrier()
        val firstSignal = barrier()
        val secondSignal = barrier()
        beforeEncode = { if (it == 1) first.stopHere() }
        start()
        input.onInputAvailable = { if (it == 1) firstSignal.stopHere() else secondSignal.stopHere() }
        val retained = input.loan()
        submit(1, loan = retained)
        first.awaitEntry()
        val next = input.loan()
        assertNotSame(retained.buffer, next.buffer)
        submit(2, loan = next)
        assertSame(BorrowResult.Busy, input.borrow())
        assertEquals(0, input.availabilitySignals.get())
        first.release()
        firstSignal.awaitEntry()
        assertEquals(listOf(1 to 80), nativeCalls.toList())
        latest().checkFrame(1, 80, revision.info)

        // Borrow on this thread while the worker is notifying us. The new loan must not reuse frame 2's
        // buffer. Returning from the first notification must not erase the new wait.
        val reusable = input.loan()
        assertNotSame(next.buffer, reusable.buffer)
        submit(31, loan = reusable)
        assertSame(BorrowResult.Busy, input.borrow())
        assertEquals(1, input.availabilitySignals.get())
        firstSignal.release()
        secondSignal.awaitEntry()
        assertEquals(listOf(1 to 80, 2 to 80), nativeCalls.toList())
        latest().checkFrame(2, 80, revision.info)
        val replacement = requestPreparation()
        secondSignal.release()
        replacement.reported.awaitSignal()
        assertNull(replacement.rejection)
        assertEquals(2, input.availabilitySignals.get())
        assertEquals(0, replacement.availabilitySignals.get())
        awaitCounts(3, 3)
        latest().checkFrame(31, 80, revision.info)
    }

    @Test
    fun cutoffRejectsPendingPreparationAndAcceptsLateSubmitWithoutEncoding() = withSession {
        start()
        val loan = input.loan()
        val pending = requestPreparation()
        // Defensive overlap. This snapshot checks for an immediate report only.
        assertEquals(0, pending.reports.get())
        cutoff()
        pending.assertClosedRejection()
        submit(7, loan = loan)
        joinWorker()
        assertEquals(0L, encoder.snapshotStats().encodedFrameCount)
        assertEquals(0, probes.get())
    }

    @Test
    fun submitAfterAdmissionClosesSettlesBeforeCutoffWithoutEncoding() = withSession {
        start()
        val loan = input.loan()
        loan.fill(7)
        closeAdmission()
        submitPixels(loan, grantNs = 7)
        cutoff()
        joinWorker()
        assertEquals(0, probes.get())
        awaitCounts(0, 0)
    }

    @Test
    fun lateDiscardSettlesAfterWorkerStops() = withSession {
        start()
        val loan = input.loan()
        cutoff()
        joinWorker()
        assertSame(Handback.Done, loan.discard())
        assertEquals(0, probes.get())
    }
}
