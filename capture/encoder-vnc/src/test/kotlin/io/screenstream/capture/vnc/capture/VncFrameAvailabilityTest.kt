package io.screenstream.capture.vnc.capture

import io.screenstream.capture.FrameRate
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.testutil.CaptureFixture
import io.screenstream.capture.vnc.testutil.QueuedExecutor
import io.screenstream.capture.vnc.testutil.TIMEOUT_SECONDS
import io.screenstream.capture.vnc.testutil.bytes
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class VncFrameAvailabilityTest {
    @Test
    fun engineHandbackDoesNotInvokeAvailabilityObserversInline() = runBlocking {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val revision = capture.prepareAndActivate()
            val loan = capture.borrow()
            capture.fillLoan(loan) { _, _ -> 0x123456 }
            var submitting = false
            var observedDuringSubmit: Boolean? = null
            val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                capture.captureEncoder.latestFrameInfo.collect { availability ->
                    if (availability != null) observedDuringSubmit = submitting
                }
            }
            try {
                submitting = true
                assertSame(EncodingInputSettlement.Settled, capture.submitLoan(loan, revision, 123L))
                submitting = false
                capture.dispatchPending()
                assertEquals(false, observedDuringSubmit)
            } finally {
                collector.cancelAndJoin()
            }
        }
    }

    @Test
    fun rateOnlyResumeReoffersAppliedFrameMetadataAndUnchangedPixels() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val initial = capture.prepareAndActivate()
            val first = capture.submit(initial, timeNs = 23L) { _, _ -> 0x824193 }
            val rateOnly = capture.revision(ScreenCaptureParameters.DEFAULT.copy(frameRate = FrameRate.MaxFps(10)))
            VncEncodingSession().use { peer ->
                initial.status = CaptureRevision.Status.Obsolete
                capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = false, frameRateChanged = true))
                assertNull(capture.encodeRaw(peer, first))
                capture.dispatchPending()
                assertNull(capture.captureEncoder.latestFrameInfo.value)

                capture.prepareAndActivate(rateOnly)
                val resumed = assertNotNull(capture.captureEncoder.latestFrameInfo.value)
                assertNotSame(first, resumed)
                assertEquals(first.sequence, resumed.sequence)
                assertEquals(first.generation, resumed.generation)
                assertEquals(initial.outputInfo, resumed.outputInfo)
                assertEquals(23L, resumed.presentationTimeNs)
                assertNull(capture.encodeRaw(peer, first))
                assertContentEquals(bytes(0, 0x82, 0x41, 0x93), capture.encodeRaw(peer, resumed))

                val fresh = capture.submit(rateOnly, timeNs = 42L) { _, _ -> 0x123456 }
                assertEquals(rateOnly.outputInfo, fresh.outputInfo)
                assertEquals(42L, fresh.presentationTimeNs)
                assertTrue(fresh.sequence > resumed.sequence)
                assertEquals(resumed.generation, fresh.generation)
                assertNull(capture.encodeRaw(peer, resumed))
                assertContentEquals(bytes(0, 0x12, 0x34, 0x56), capture.encodeRaw(peer, fresh))
            }
        }
    }

    @Test(timeout = TIMEOUT_SECONDS * 1_000L)
    fun rateOnlyResumeBeforePublicationReplacesTheStaleNotice() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val initial = capture.prepareAndActivate()
            val first = capture.submit(initial, timeNs = 23L) { _, _ -> 0x824193 }
            val rateOnly = capture.revision(ScreenCaptureParameters.DEFAULT.copy(frameRate = FrameRate.MaxFps(10)))
            initial.status = CaptureRevision.Status.Obsolete
            capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = false, frameRateChanged = true))
            capture.activate(rateOnly)

            VncEncodingSession().use { peer ->
                assertSame(first, capture.captureEncoder.latestFrameInfo.value)
                assertNull(capture.encodeRaw(peer, first))

                capture.dispatchPending()
                val resumed = assertNotNull(capture.captureEncoder.latestFrameInfo.value)
                assertNotSame(first, resumed)
                assertEquals(first.sequence, resumed.sequence)
                assertEquals(first.generation, resumed.generation)
                assertEquals(first.outputInfo, resumed.outputInfo)
                assertEquals(first.presentationTimeNs, resumed.presentationTimeNs)
                assertNull(capture.encodeRaw(peer, first))
                assertContentEquals(bytes(0, 0x82, 0x41, 0x93), capture.encodeRaw(peer, resumed))
            }
        }
    }

    @Test
    fun equalSizeImageChangeWithdrawsOldPixelsUntilFreshInputArrives() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val initial = capture.prepareAndActivate()
            val first = capture.submit(initial) { _, _ -> 0x123456 }
            initial.status = CaptureRevision.Status.Obsolete
            capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = true, frameRateChanged = false))
            capture.session.onCaptureInputChanged(CaptureInputChange.Paused(imageContinuityLost = false, frameRateChanged = true))
            val resumed = capture.prepareAndActivate(capture.revision())
            assertNull(capture.captureEncoder.latestFrameInfo.value)

            VncEncodingSession().use { peer ->
                assertNull(capture.encodeRaw(peer, first))
                val fresh = capture.submit(resumed) { _, _ -> 0xabcdef }
                assertEquals(resumed.outputInfo, fresh.outputInfo)
                assertNotEquals(first.generation, fresh.generation)
                assertTrue(fresh.sequence > first.sequence)
                assertContentEquals(bytes(0, 0xab, 0xcd, 0xef), capture.encodeRaw(peer, fresh))
            }
        }
    }

    @Test
    fun inactiveRevisionAndLateHandbackDoNotAuthorizeNewPixels() {
        CaptureFixture(1, 1, QueuedExecutor()).use { capture ->
            val revision = capture.prepareAndActivate()
            val nextRevision = capture.revision()
            val first = capture.submit(revision) { _, _ -> 0x123456 }
            VncEncodingSession().use { peer ->
                val unannounced = capture.borrow()
                capture.fillLoan(unannounced) { _, _ -> 0xffffff }
                assertSame(EncodingInputSettlement.Settled, capture.submitLoan(unannounced, nextRevision, 200L))
                capture.dispatchPending()
                assertContentEquals(bytes(0, 0x12, 0x34, 0x56), capture.encodeRaw(peer, first))

                val obsolete = capture.borrow()
                capture.fillLoan(obsolete) { _, _ -> 0xabcdef }
                revision.status = CaptureRevision.Status.Obsolete
                assertNull(capture.encodeRaw(peer, first))
                assertSame(EncodingInputSettlement.Settled, capture.submitLoan(obsolete, revision, 300L))
                capture.dispatchPending()
                capture.captureEncoder.latestFrameInfo.value?.let { observed ->
                    assertEquals(first.sequence, observed.sequence)
                    assertEquals(first.presentationTimeNs, observed.presentationTimeNs)
                    assertNull(capture.encodeRaw(peer, observed))
                }

                capture.activate(nextRevision)
                val admitted = capture.submit(nextRevision, timeNs = 400L) { _, _ -> 0x654321 }
                val late = capture.borrow()
                capture.fillLoan(late) { _, _ -> 0xfedcba }
                capture.admissionOpen = false
                assertNull(capture.encodeRaw(peer, admitted))
                capture.session.requestCutoff()
                assertSame(EncodingInputSettlement.Settled, capture.submitLoan(late, nextRevision, 500L))
                capture.session.requestClose()
                capture.dispatchPending()
                assertNull(capture.captureEncoder.latestFrameInfo.value)
                assertSame(EncoderInputResult.Busy, capture.session.tryBorrow())
            }
        }
    }
}
