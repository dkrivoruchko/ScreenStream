package io.screenstream.capture.internal.encoding

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.testutil.TestInput
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/** A controllable plugin holds the old layout until it supplies settlement or reports that settlement failed. */
internal class EncoderSessionOwnerTest {
    // Verification: INP-01
    // Verification: SES-08
    @Test
    fun closeWaitsForEnteredCutoffToReturn() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}) { _, _ -> }
        val results = mutableListOf<EncoderInputFailure?>()
        owner.reconcileLayout(firstLayout, results::add)
        val cutoffEntered = CountDownLatch(1)
        val releaseCutoff = CountDownLatch(1)
        encoder.onCutoff = {
            cutoffEntered.countDown()
            assertTrue(releaseCutoff.await(5, TimeUnit.SECONDS), "Cutoff was not released")
        }

        val retirement = FutureTask { owner.retire() }
        Thread(retirement).apply { isDaemon = true }.start()
        try {
            assertTrue(cutoffEntered.await(5, TimeUnit.SECONDS), "Cutoff did not enter")
            encoder.preparations.single().complete()
            assertFalse(owner.tryFinishCutoffAttempt())
            // Drain while cutoff is still entered so a premature close cannot stay hidden in the queue.
            worker.runAll()
            assertTrue(encoder.closeAttempts.isEmpty())
        } finally {
            releaseCutoff.countDown()
        }
        retirement.get(5, TimeUnit.SECONDS)
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
        assertTrue(results.isEmpty())
    }

    // Verification: INP-01
    // Verification: SES-08
    @Test
    fun pluginClosesLateUnusedLayoutAfterPreparationSettles() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        owner.reconcileLayout(firstLayout, results::add)
        owner.retire()
        worker.runAll()
        assertTrue(encoder.closeAttempts.isEmpty())

        // Setup had already entered. Its late success belongs to the plugin and never authorizes a borrow.
        encoder.preparations.single().complete()
        assertSame(EncoderInputResult.Busy, owner.acquireInput())
        assertSame(firstLayout, encoder.ownedLayout)
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
        assertNull(encoder.ownedLayout)
        assertTrue(results.isEmpty())
    }

    // Verification: INP-01
    // Verification: SES-08
    @Test
    fun throwingCutoffPreventsCloseEvenAfterLatePreparation() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        owner.reconcileLayout(firstLayout, results::add)
        encoder.onCutoff = {
            encoder.preparations.single().complete()
            throw IllegalStateException("cutoff did not settle")
        }

        owner.retire()
        owner.retire()
        worker.runAll()

        assertEquals(1, encoder.cutoffRequests)
        assertTrue(encoder.closeAttempts.isEmpty())
        assertSame(firstLayout, encoder.ownedLayout)
        assertTrue(results.isEmpty())
    }

    // Verification: INP-01
    @Test
    fun replacementFailurePreservesItsOutcomeAndLeavesOldLayoutForClose() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        owner.reconcileLayout(firstLayout, results::add)
        encoder.preparations.single().complete()
        assertEquals(listOf<EncoderInputFailure?>(null), results)
        results.clear()

        val cause = IllegalStateException("old layout could not settle")
        val failure = EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, cause)
        owner.reconcileLayout(secondLayout, results::add)
        encoder.preparations.last().events.prepared(failure)

        val reportedFailure = assertNotNull(results.single())
        assertEquals(failure.problem, reportedFailure.problem)
        assertSame(cause, reportedFailure.cause)
        owner.retire()
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
    }

    // Verification: INP-01
    @Test
    fun failuresRecheckTheExactPreparationAcrossReplacement() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        var admitLater: (() -> Unit)? = null
        val admittedFailures = mutableListOf<Exception>()
        val owner = EncoderSessionOwner(encoder, worker::post, {}) { cause, ifCurrent ->
            admitLater = { ifCurrent { admittedFailures += cause } }
        }
        owner.reconcileLayout(firstLayout) {}
        val first = encoder.preparations.single()
        first.complete()
        first.events.failed(IllegalStateException("first layout"))
        owner.reconcileLayout(secondLayout) {}
        val second = encoder.preparations.last()

        checkNotNull(admitLater).invoke()
        assertTrue(admittedFailures.isEmpty())

        val pendingFailure = IllegalStateException("pending second layout")
        second.events.failed(pendingFailure)
        checkNotNull(admitLater).invoke()
        assertEquals(listOf<Exception>(pendingFailure), admittedFailures)

        second.complete()
        val readyFailure = IllegalStateException("ready second layout")
        second.events.failed(readyFailure)
        checkNotNull(admitLater).invoke()
        assertEquals(listOf<Exception>(pendingFailure, readyFailure), admittedFailures)
    }

    // Verification: INP-01
    @Test
    fun delayedDuplicateOffersFailureOnlyForTheCurrentPreparation() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val results = mutableListOf<EncoderInputFailure?>()
        val admittedFailures = mutableListOf<Exception>()
        val owner = EncoderSessionOwner(encoder, worker::post, {}) { cause, ifCurrent ->
            ifCurrent { admittedFailures += cause }
        }
        owner.reconcileLayout(firstLayout, results::add)
        val first = encoder.preparations.single()
        assertTrue(results.isEmpty())
        first.complete()
        first.events.prepared()
        assertEquals(1, admittedFailures.size)

        owner.reconcileLayout(secondLayout, results::add)
        val second = encoder.preparations.last()
        first.events.prepared()
        second.complete()
        owner.retire()
        second.events.prepared()
        worker.runAll()

        assertEquals(1, admittedFailures.size)
        assertEquals(listOf<EncoderInputFailure?>(null, null), results)
        assertEquals(listOf<Rgba8888Layout?>(secondLayout), encoder.closeAttempts)
    }

    // Verification: INP-01
    // Verification: SES-08
    @Test
    fun closeWaitsForPendingReplacementToSettleAfterActualCutoff() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val results = mutableListOf<EncoderInputFailure?>()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        owner.reconcileLayout(firstLayout, results::add)
        encoder.preparations.single().complete()
        assertSame(EncodingReconcileSubmission.Accepted, owner.reconcileLayout(secondLayout, results::add))

        owner.closeAdmission()
        assertTrue(owner.reconcileLayout(secondLayout, results::add) is EncodingReconcileSubmission.Rejected)
        assertEquals(0, encoder.cutoffRequests)
        owner.retire()
        worker.runAll()
        assertEquals(1, encoder.cutoffRequests)
        assertSame(firstLayout, encoder.ownedLayout)
        assertTrue(encoder.closeAttempts.isEmpty())

        encoder.preparations.last().settleOldLayoutAfterCutoff()
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(null), encoder.closeAttempts)
        assertEquals(listOf<EncoderInputFailure?>(null), results)
    }

    // Verification: SES-08
    // Verification: INP-01
    @Test
    fun throwingPreparationIgnoresInlineAndLaterReportsAndPreservesCause() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val results = mutableListOf<EncoderInputFailure?>()
        val owner = EncoderSessionOwner(encoder, worker::post, {}) { _, _ ->
            fail("A report from a throwing preparation offered another failure")
        }
        val failure = ScreenCaptureException.create(ScreenCaptureProblem.ResourceExhausted)
        val report = EncoderInputFailure(ScreenCaptureProblem.InvalidRequest)
        encoder.onPrepare = { preparation ->
            preparation.complete()
            preparation.events.prepared(report)
            assertTrue(results.isEmpty())
            throw failure
        }

        owner.reconcileLayout(firstLayout, results::add)
        val events = encoder.preparations.single().events
        events.prepared()
        events.prepared(report)
        val failed = assertNotNull(results.single())
        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
        assertSame(failure, failed.cause)
        owner.retire()
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
    }

    // Verification: INP-01
    @Test
    fun nonExceptionPreparationThrowEscapesAndItsReportsRemainInert() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val results = mutableListOf<EncoderInputFailure?>()
        val owner = EncoderSessionOwner(encoder, worker::post, {}) { _, _ ->
            fail("A report from a throwing preparation offered a failure")
        }
        val failure = AssertionError("prepare did not return")
        encoder.onPrepare = { preparation ->
            preparation.complete()
            throw failure
        }

        assertSame(failure, assertFailsWith<AssertionError> { owner.reconcileLayout(firstLayout, results::add) })
        val events = encoder.preparations.single().events
        events.prepared()
        events.prepared(EncoderInputFailure(ScreenCaptureProblem.InvalidRequest))
        assertTrue(results.isEmpty())
    }

    // Verification: INP-01
    @Test
    fun explicitPreparationFailurePreservesItsProblemAndCause() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        val cause = ScreenCaptureException.create(ScreenCaptureProblem.InternalFailure)
        val failure = EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, cause)
        encoder.onPrepare = { it.events.prepared(failure) }

        assertSame(EncodingReconcileSubmission.Accepted, owner.reconcileLayout(firstLayout, results::add))
        val failed = checkNotNull(results.single())
        assertSame(ScreenCaptureProblem.ResourceExhausted, failed.problem)
        assertSame(cause, failed.cause)
    }

    // Verification: INP-01
    // Verification: SES-08
    @Test
    fun engineHeldLoanBlocksTerminalCloseUntilDiscardReturns() {
        val worker = CloseWorker()
        var discardReturned = false
        lateinit var encoder: RecordingEncoderSession
        val pluginLoan = object : EncodingInput(ByteBuffer.allocateDirect(firstLayout.byteCount)) {
            override fun discard(): EncodingInputSettlement.Immediate {
                worker.runAll()
                assertTrue(encoder.closeAttempts.isEmpty())
                discardReturned = true
                return EncodingInputSettlement.Settled
            }

            override fun submit(
                revision: CaptureRevision,
                presentationTimeNs: Long,
                onComplete: (TransferredInputResult) -> Unit,
            ): EncodingInputSettlement = error("Unexpected submission")
        }
        encoder = RecordingEncoderSession { pluginLoan }
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        owner.reconcileLayout(firstLayout) {}
        encoder.preparations.single().complete()
        val input = owner.acquireInput() as EncodingInput
        assertSame(pluginLoan.buffer, input.buffer)

        owner.retire()
        worker.runAll()
        assertTrue(encoder.closeAttempts.isEmpty())
        assertSame(EncodingInputSettlement.Settled, input.discard())
        assertTrue(discardReturned)
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
    }

    // Verification: INP-01
    // Verification: SES-08
    @Test
    fun throwingDiscardKeepsExactLoanAndPreventsTerminalClose() {
        val failure = IllegalStateException("discard did not return")
        val encoder = RecordingEncoderSession {
            object : EncodingInput(ByteBuffer.allocateDirect(firstLayout.byteCount)) {
                override fun discard(): EncodingInputSettlement.Immediate = throw failure

                override fun submit(
                    revision: CaptureRevision,
                    presentationTimeNs: Long,
                    onComplete: (TransferredInputResult) -> Unit,
                ): EncodingInputSettlement = error("Unexpected submission")
            }
        }
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        owner.reconcileLayout(firstLayout) {}
        encoder.preparations.single().complete()
        val input = owner.acquireInput() as EncodingInput

        owner.retire()
        assertSame(failure, assertFailsWith<IllegalStateException> { input.discard() })
        worker.runAll()

        assertSame(firstLayout, encoder.ownedLayout)
        assertTrue(encoder.closeAttempts.isEmpty())
    }

    // Verification: SES-08
    @Test
    fun rejectedCloseDoesNotReleaseTheLayoutOrRetry() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        var rejectNextClose = true
        val owner = EncoderSessionOwner(
            encoder,
            { task ->
                if (rejectNextClose) {
                    rejectNextClose = false
                    false
                } else {
                    worker.post(task)
                }
            },
            {},
            { _, _ -> },
        )
        owner.reconcileLayout(firstLayout) {}
        encoder.preparations.single().complete()

        owner.retire()
        owner.retire()

        worker.runAll()
        assertTrue(encoder.closeAttempts.isEmpty())
        assertSame(firstLayout, encoder.ownedLayout)
    }

    private class CloseWorker {
        private val tasks = ConcurrentLinkedQueue<Runnable>()

        fun post(task: Runnable): Boolean = tasks.offer(task)

        fun runAll() {
            while (true) {
                val task = tasks.poll() ?: return
                task.run()
            }
        }
    }

    private class RecordingEncoderSession(
        private val lend: () -> EncodingInput = { TestInput() },
    ) : EncoderSession {
        inner class Preparation(
            private val layout: Rgba8888Layout,
            val events: EncoderInputEvents,
        ) {
            fun complete() {
                ownedLayout = layout
                events.prepared()
            }

            fun fail(failure: Exception) = events.prepared(EncoderInputFailure(ScreenCaptureProblem.InternalFailure, failure))

            fun settleOldLayoutAfterCutoff() {
                check(cutoffRequests > 0)
                ownedLayout = null
                fail(IllegalStateException("replacement stopped before successor setup"))
            }
        }

        val preparations = mutableListOf<Preparation>()
        val closeAttempts = mutableListOf<Rgba8888Layout?>()
        var ownedLayout: Rgba8888Layout? = null
            private set
        var onCutoff: () -> Unit = {}
        var onPrepare: (Preparation) -> Unit = {}
        var cutoffRequests = 0
            private set

        override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
            check(cutoffRequests == 0)
            val preparation = Preparation(layout, events)
            preparations += preparation
            onPrepare(preparation)
        }

        override fun tryBorrow(): EncoderInputResult {
            checkNotNull(ownedLayout)
            check(cutoffRequests == 0)
            return lend()
        }

        override fun requestCutoff() {
            cutoffRequests++
            onCutoff()
        }

        override fun requestClose() {
            closeAttempts += ownedLayout
            ownedLayout = null
        }
    }

    private companion object {
        private val firstLayout = Rgba8888Layout.create(2, 2)
        private val secondLayout = Rgba8888Layout.create(3, 2)
    }
}
