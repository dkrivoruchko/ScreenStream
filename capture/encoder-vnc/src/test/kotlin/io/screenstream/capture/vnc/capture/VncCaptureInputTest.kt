package io.screenstream.capture.vnc.capture

import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.testutil.CaptureFixture
import io.screenstream.capture.vnc.testutil.QueuedExecutor
import io.screenstream.capture.vnc.testutil.TestInputEvents
import io.screenstream.capture.vnc.testutil.bytes
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

internal class VncCaptureInputTest {
    @Test
    fun singleEngineAttachmentPublishesSubmittedPixelsAndPreservesThemOnDiscard() {
        CaptureFixture(2, 1).use { capture ->
            assertNull(capture.captureEncoder.latestFrameInfo.value)
            assertFailsWith<IllegalStateException> { capture.captureEncoder.createSession { true } }

            val revision = capture.prepareAndActivate()
            val filled = capture.borrow()
            capture.assertCompatibleLoan(filled)
            val notice = capture.submit(revision, timeNs = 123L, loan = filled) { x, _ ->
                if (x == 0) 0x102030 else 0x405060
            }
            assertEquals(revision.outputInfo, notice.outputInfo)
            assertEquals(123L, notice.presentationTimeNs)

            val unused = capture.borrow()
            capture.fillLoan(unused) { _, _ -> 0xabcdef }
            VncEncodingSession().use { peer ->
                val expected = bytes(0, 0x10, 0x20, 0x30, 0, 0x40, 0x50, 0x60)
                assertContentEquals(expected, capture.encodeRaw(peer, notice, RfbRectangle(0, 0, 2, 1)))
                assertSame(EncodingInputSettlement.Settled, unused.discard())
                assertContentEquals(expected, capture.encodeRaw(peer, notice, RfbRectangle(0, 0, 2, 1)))
            }
            capture.session.requestCutoff()
            capture.session.requestClose()
            assertFailsWith<IllegalStateException> { capture.captureEncoder.createSession { true } }
        }
    }

    @Test
    fun cutoffFailsPendingPreparationAndClosesInputAdmission() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val events = TestInputEvents()
            capture.session.prepare(capture.layout, events)
            capture.session.requestCutoff()
            capture.dispatchPending()

            assertIs<EncoderInputFailure>(events.awaitPreparation())
            capture.session.requestClose()
            capture.dispatchPending()
            assertEquals(1, events.preparations.size)
            assertSame(EncoderInputResult.Busy, capture.session.tryBorrow())
            assertNull(capture.captureEncoder.latestFrameInfo.value)
            assertEquals(0, events.availableCount)
        }
    }

    @Test
    fun cutoffDuringPreparationCannotAuthorizeInput() {
        lateinit var cutoff: () -> Unit
        CaptureFixture(1, 1, QueuedExecutor()) { size ->
            cutoff()
            ByteBuffer.allocateDirect(size)
        }.use { capture ->
            cutoff = capture.session::requestCutoff
            val events = TestInputEvents()
            capture.session.prepare(capture.layout, events)
            capture.dispatchPending()

            assertIs<EncoderInputFailure>(events.awaitPreparation())
            assertSame(EncoderInputResult.Busy, capture.session.tryBorrow())
            assertNull(capture.captureEncoder.latestFrameInfo.value)
        }
    }

    @Test
    fun preparationRejectsEitherFramebufferDimensionOutsideTheRfbRange() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val oversized = listOf(Rgba8888Layout.create(65_536, 1), Rgba8888Layout.create(1, 65_536))
            for (layout in oversized) {
                val events = TestInputEvents()
                capture.session.prepare(layout, events)
                capture.dispatchPending()

                assertEquals(ScreenCaptureProblem.InvalidRequest, assertIs<EncoderInputFailure>(events.awaitPreparation()).problem)
            }
        }
    }

    @Test
    fun allocationFailuresReportTheProblemAndCauseWithoutPublishingAFrame() {
        val failures = listOf(
            IllegalStateException("Input storage unavailable") to ScreenCaptureProblem.InternalFailure,
            OutOfMemoryError("Input storage exhausted") to ScreenCaptureProblem.ResourceExhausted,
        )
        for ((cause, problem) in failures) {
            CaptureFixture(1, 1, QueuedExecutor()) { throw cause }.use { capture ->
                val events = TestInputEvents()
                capture.session.prepare(capture.layout, events)
                capture.dispatchPending()

                val failure = assertIs<EncoderInputFailure>(events.awaitPreparation())
                assertSame(cause, failure.cause)
                assertEquals(problem, failure.problem)
                assertNull(capture.captureEncoder.latestFrameInfo.value)
            }
        }
    }

    @Test
    fun inputRecoveryWakesOnlyTheCurrentPreparationAfterBusy() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val original = TestInputEvents()
            val revision = capture.prepareAndActivate(events = original)
            val successor = TestInputEvents()

            capture.withBusyInput(revision) {
                revision.status = CaptureRevision.Status.Obsolete
                capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = false, frameRateChanged = true))
                capture.session.prepare(capture.layout, successor)
            }
            capture.dispatchPending()
            assertNull(successor.awaitPreparation())
            assertEquals(0, original.availableCount)
            assertEquals(0, successor.availableCount)

            val nextRevision = capture.revision()
            capture.activate(nextRevision)
            capture.dispatchPending()
            capture.withBusyInput(nextRevision) {
                assertEquals(0, successor.availableCount)
            }
            capture.dispatchPending()
            assertEquals(1, successor.availableCount)
            assertEquals(0, original.availableCount)
            assertSame(EncodingInputSettlement.Settled, capture.borrow().discard())
        }
    }
}
