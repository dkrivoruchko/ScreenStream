package io.screenstream.capture.jpeg.internal

import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.RgbaSessionFixture
import io.screenstream.capture.jpeg.awaitSignal
import io.screenstream.capture.jpeg.fill
import io.screenstream.capture.jpeg.latest
import io.screenstream.capture.jpeg.withSession
import io.screenstream.capture.sink.BorrowResult
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class JpegWorkerTest {
    @Test
    fun qualityRoundTripFencesOldGenerationAndPrefersPendingPixels() = withSession {
        val encoding = barrier()
        beforeEncode = { if (it == 1) encoding.stopHere() }
        start()
        submit(1)
        encoding.awaitEntry()
        assertTrue(encoder.tryUpdateQuality(65))
        submit(2)
        assertTrue(encoder.tryUpdateQuality(80))
        encoding.release()
        assertEquals(1L, awaitCounts(2, 1).staleFrameCount)
        latest().checkFrame(2, 80, revision.info)
        assertEquals(listOf(1 to 80, 2 to 80), nativeCalls.toList())
    }

    @Test
    fun frameworkReencodesCopiedPixelsWithOriginalMetadataAfterBufferReuse() = withSession(JpegBackendMode.FrameworkOnly) {
        val compressing = barrier()
        beforeEncode = { compressing.stopHere() }
        start()
        val original = revision.info
        val first = input.loan()
        submit(9, grantNs = 312, loan = first)
        compressing.awaitEntry()
        val returned = input.loan()
        assertSame(first.buffer, returned.buffer)
        returned.fill(23)
        assertSame(Handback.Done, returned.discard())
        compressing.release()
        awaitCounts(1, 1)
        pause()
        activate()
        assertTrue(encoder.tryUpdateQuality(100))
        assertEquals(1L, awaitCounts(2, 2).staleFrameCount)
        latest().checkFrame(9, 100, original, 312)
        pause()
        changeBeforeWorkerSelection { assertTrue(encoder.tryUpdateQuality(90)) }
        activate()
        assertEquals(1L, awaitCounts(3, 3).staleFrameCount)
        latest().checkFrame(9, 90, original, 312)
        assertTrue(encoder.tryUpdateQuality(90))
        pause()
        resumeAndDrain()
        assertEquals(listOf(9 to 80, 9 to 100, 9 to 90), frameworkCalls.toList())
        assertEquals(0, probes.get())
    }

    @Test
    fun nativeReencodesAfterRatePauseBlocksPublication() = withSession {
        verifyReencodeAfterRatePause()
        assertEquals(listOf(1 to 80, 2 to 80, 2 to 80), nativeCalls.toList())
        assertEquals(1, probes.get())
    }

    @Test
    fun frameworkReencodesAfterRatePauseBlocksPublication() = withSession(JpegBackendMode.FrameworkOnly) {
        verifyReencodeAfterRatePause()
        assertEquals(listOf(1 to 80, 2 to 80, 2 to 80), frameworkCalls.toList())
        assertEquals(0, probes.get())
    }

    private fun RgbaSessionFixture.verifyReencodeAfterRatePause() {
        val encoding = barrier()
        beforeEncode = { if (it == 2) encoding.stopHere() }
        start()
        val original = revision.info
        submit(1)
        awaitCounts(1, 1)
        submit(2, grantNs = 4321)
        encoding.awaitEntry()
        pause()
        val replacement = requestPreparation()
        encoding.release()
        replacement.reported.awaitSignal()
        assertNull(replacement.rejection)
        assertEquals(1L, awaitCounts(2, 1).staleFrameCount)
        activate()
        assertEquals(1L, awaitCounts(3, 2).staleFrameCount)
        latest().checkFrame(2, 80, original, 4321)
    }

    @Test
    fun resumeBeforeCompletionPublishesDirectlyWithoutRetry() = withSession {
        val encoding = barrier()
        beforeEncode = { encoding.stopHere() }
        start()
        val original = revision.info
        submit(1)
        encoding.awaitEntry()
        pause()
        // Defensive ordering. Adopting a rate change normally requires preparation behind this encode.
        activate()
        encoding.release()
        awaitCounts(1, 1)
        latest().checkFrame(1, 80, original)
        assertEquals(1, nativeCalls.size)
    }

    @Test
    fun obsoleteBeforePauseAllowsOneRetryAtTheNewQuality() = withSession {
        val initial = barrier()
        val newQuality = barrier()
        val retry = barrier()
        beforeEncode = {
            when (nativeCalls.size) {
                1 -> initial.stopHere()
                2 -> newQuality.stopHere()
                3 -> retry.stopHere()
            }
        }
        start()
        submit(1)
        initial.awaitEntry()
        revision.status = CaptureRevision.Status.Obsolete
        initial.release()
        assertEquals(1L, awaitCounts(1, 0).staleFrameCount)
        pause()

        // The new quality supersedes the pending retry and gets its own retry for the same pixels.
        assertTrue(encoder.tryUpdateQuality(65))
        prepare()
        activate()
        newQuality.awaitEntry()
        revision.status = CaptureRevision.Status.Obsolete
        newQuality.release()
        awaitCounts(2, 0)
        pause()

        prepare()
        activate()
        retry.awaitEntry()
        pause()
        retry.release()
        awaitCounts(3, 0)
        resumeAndDrain()
        assertEquals(listOf(1 to 80, 1 to 65, 1 to 65), nativeCalls.toList())
        awaitCounts(3, 0)
    }

    @Test
    fun freshPendingFrameSupersedesResumeRetry() = withSession {
        val encoding = barrier()
        beforeEncode = { if (it == 1) encoding.stopHere() }
        start()
        val original = revision.info
        submit(1)
        encoding.awaitEntry()
        submit(2)
        pause()
        encoding.release()
        awaitCounts(1, 0)
        val old = input
        prepare()
        activate()
        awaitCounts(2, 1)
        // Check revocation after the pending frame no longer makes even the current lender busy.
        assertSame(BorrowResult.Busy, old.borrow())
        latest().checkFrame(2, 80, original)
        assertEquals(listOf(1 to 80, 2 to 80), nativeCalls.toList())
    }

    @Test
    fun continuityLossCancelsRetryEvenAfterAnotherRatePause() = withSession {
        val encoding = barrier()
        beforeEncode = { encoding.stopHere() }
        start()
        submit(1)
        encoding.awaitEntry()
        pause()
        encoding.release()
        awaitCounts(1, 0)
        pause(lost = true, rateChanged = false)
        pause()
        resumeAndDrain()
        assertEquals(1, nativeCalls.size)
        awaitCounts(1, 0)
    }

    @Test
    fun continuityLossDropsPendingPixelsAndReopensTheSlotWhileEncoding() = withSession {
        val encoding = barrier()
        beforeEncode = { if (it == 3) encoding.stopHere() }
        start()
        submit(1)
        awaitCounts(1, 1)
        submit(2)
        awaitCounts(2, 2)
        // Hold the first buffer, which the lender would otherwise pick after continuity loss.
        val encodingLoan = input.loan()
        submit(3, loan = encodingLoan)
        encoding.awaitEntry()
        submit(4)
        assertSame(BorrowResult.Busy, input.borrow())
        assertEquals(0, input.availabilitySignals.get())
        pause(lost = true, rateChanged = true)
        assertEquals(1, input.availabilitySignals.get())
        activate()
        assertEquals(1L, encoder.snapshotStats().staleFrameCount)
        val fresh = input.loan()
        assertNotSame(encodingLoan.buffer, fresh.buffer)
        submit(5, loan = fresh)
        encoding.release()
        assertEquals(2L, awaitCounts(4, 3).staleFrameCount)
        latest().checkFrame(5, 80, revision.info)
        cutoff()
        joinWorker()
        assertEquals(listOf(1 to 80, 2 to 80, 3 to 80, 5 to 80), nativeCalls.toList())
    }

    @Test
    fun incompatibleActiveWithoutPauseDefensivelyInvalidatesSameSizeImage() = withSession {
        start()
        submit(1)
        awaitCounts(1, 1)
        // Omit Paused deliberately to isolate the independent comparison of applied plans.
        activate(TestRevision(imageKey = 1))
        assertEquals(1L, encoder.snapshotStats().staleFrameCount)
        submit(2)
        assertEquals(1L, awaitCounts(2, 2).staleFrameCount)
        latest().checkFrame(2, 80, revision.info)
    }

    @Test
    fun encodeFinishingAfterCutoffIsNeitherPublishedNorRetried() {
        for (obsolete in listOf(false, true)) {
            withSession {
                val encoding = barrier()
                beforeEncode = { if (it == 2) encoding.stopHere() }
                start()
                submit(1)
                awaitCounts(1, 1)
                submit(2)
                encoding.awaitEntry()

                // Only obsolescence invalidates both the unclaimed cache entry and the in-flight encode.
                if (obsolete) revision.status = CaptureRevision.Status.Obsolete
                cutoff()
                assertEquals(if (obsolete) 1L else 0L, awaitCounts(1, 1).staleFrameCount)
                encoding.release()
                joinWorker()
                assertEquals(if (obsolete) 2L else 0L, awaitCounts(2, 1).staleFrameCount)
                assertEquals(listOf(1 to 80, 2 to 80), nativeCalls.toList())
            }
        }
    }

    @Test
    fun cutoffCancelsPendingResumeRetry() = withSession {
        val encoding = barrier()
        beforeEncode = { encoding.stopHere() }
        start()
        submit(1)
        encoding.awaitEntry()
        pause()
        encoding.release()
        awaitCounts(1, 0)
        cutoff()
        joinWorker()
        assertEquals(1, nativeCalls.size)
        awaitCounts(1, 0)
    }
}
