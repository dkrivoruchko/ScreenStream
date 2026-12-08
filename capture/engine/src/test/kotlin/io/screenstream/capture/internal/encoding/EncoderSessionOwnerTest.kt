package io.screenstream.capture.internal.encoding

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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A controllable plugin holds the old layout until it supplies settlement or reports that settlement failed. */
internal class EncoderSessionOwnerTest {
    // Verification: SES-08
    @Test
    fun concurrentTerminalContenderCannotTreatAnEnteredCutoffAsComplete() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}) { _, _ -> }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val complete = AtomicBoolean()
        encoder.onCutoff = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val first = Thread { complete.set(owner.tryFinishCutoffAttempt()) }
        first.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(owner.tryFinishCutoffAttempt())
            assertFalse(complete.get())
            assertTrue(encoder.closeAttempts.isEmpty())
        } finally {
            release.countDown()
            first.join(5_000L)
        }
        assertFalse(first.isAlive)
        assertTrue(complete.get())
        assertTrue(owner.tryFinishCutoffAttempt())
        assertEquals(1, encoder.cutoffRequests)
        owner.retire()
        worker.runAll()
        assertEquals(1, encoder.closeAttempts.size)
    }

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

    // Verification: SES-08
    @Test
    fun terminalCloseWaitsForCutoffInvocationToReturnNormally() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        owner.reconcileLayout(firstLayout, results::add)
        encoder.onCutoff = {
            encoder.preparations.single().complete()
            // Drain dispatched work while cutoff is still on the stack to expose an early close.
            worker.runAll()
            assertTrue(encoder.closeAttempts.isEmpty())
        }

        owner.retire()
        worker.runAll()

        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
        assertTrue(results.isEmpty())
    }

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
    fun failedReplacementLeavesOldLayoutWithPluginAndDoesNotAuthorizeBorrow() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        val failure = IllegalStateException("old layout could not settle")
        owner.reconcileLayout(firstLayout, results::add)
        assertTrue(results.isEmpty())
        assertFailsWith<IllegalStateException> { owner.acquireInput() }
        encoder.preparations.single().complete()
        assertEquals(listOf<EncoderInputFailure?>(null), results)
        assertFailsWith<IllegalStateException> { encoder.preparations.single().events.prepared() }

        assertSame(EncodingReconcileSubmission.Accepted, owner.reconcileLayout(secondLayout, results::add))
        assertFailsWith<IllegalStateException> { owner.acquireInput() }
        encoder.preparations.last().fail(failure)

        assertSame(failure, checkNotNull(results.last()).cause)
        assertSame(firstLayout, encoder.ownedLayout)
        assertFailsWith<IllegalStateException> { owner.acquireInput() }
        assertEquals(0, encoder.borrowAttempts)
        owner.retire()
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
    }

    // Verification: INP-01
    @Test
    fun failureAndInputAvailabilityRecheckTheExactPreparationAcrossReplacement() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        var admitLater: ((() -> Unit) -> Unit)? = null
        var admitted = false
        var wakes = 0
        val owner = EncoderSessionOwner(encoder, worker::post, { wakes++ }, { _, ifCurrent -> admitLater = ifCurrent })
        owner.reconcileLayout(firstLayout) {}
        val first = encoder.preparations.single()
        first.complete()
        first.events.inputAvailable()
        first.events.failed(IllegalStateException("first layout"))
        owner.reconcileLayout(secondLayout) {}
        val second = encoder.preparations.last()

        checkNotNull(admitLater).invoke { admitted = true }
        assertFalse(admitted)
        first.events.inputAvailable()
        second.events.inputAvailable()
        assertEquals(1, wakes)
        second.events.failed(IllegalStateException("pending second layout"))
        checkNotNull(admitLater).invoke { admitted = true }
        assertTrue(admitted)

        second.complete()
        second.events.inputAvailable()
        assertEquals(2, wakes)
    }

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
        assertEquals(listOf(firstLayout), encoder.installedLayouts)
        assertEquals(listOf<Rgba8888Layout?>(null), encoder.closeAttempts)
        assertEquals(listOf<EncoderInputFailure?>(null), results)
    }

    // Verification: INP-01
    @Test
    fun rejectedReplacementLeavesOldLayoutOwnedUntilTerminalClose() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        owner.reconcileLayout(firstLayout, results::add)
        encoder.preparations.single().complete()

        val failure = IllegalStateException("plugin rejected replacement dispatch")
        encoder.rejection = failure
        assertSame(EncodingReconcileSubmission.Accepted, owner.reconcileLayout(secondLayout, results::add))
        assertSame(failure, checkNotNull(results.last()).cause)
        assertEquals(listOf(firstLayout), encoder.installedLayouts)
        assertSame(firstLayout, encoder.ownedLayout)

        owner.retire()
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
    }

    // Verification: SES-08
    // Verification: INP-01
    @Test
    fun inlineReadyFollowedByThrowDoesNotAuthorizeBorrow() {
        val encoder = RecordingEncoderSession()
        val worker = CloseWorker()
        val owner = EncoderSessionOwner(encoder, worker::post, {}, { _, _ -> })
        val results = mutableListOf<EncoderInputFailure?>()
        val failure = IllegalStateException("prepare threw after reporting ready")
        encoder.onPrepare = { preparation ->
            preparation.complete()
            assertTrue(results.isEmpty())
            assertFailsWith<IllegalStateException> { owner.acquireInput() }
            throw failure
        }

        assertSame(EncodingReconcileSubmission.Accepted, owner.reconcileLayout(firstLayout, results::add))
        assertSame(failure, checkNotNull(results.single()).cause)
        assertFailsWith<IllegalStateException> { owner.acquireInput() }
        assertEquals(0, encoder.borrowAttempts)
        owner.retire()
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
    }

    // Verification: SES-08
    @Test
    fun engineHeldLoanBlocksReplacementAndTerminalCloseUntilDiscardReturns() {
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

        assertFailsWith<IllegalStateException> { owner.reconcileLayout(secondLayout) {} }
        owner.retire()
        worker.runAll()
        assertTrue(encoder.closeAttempts.isEmpty())
        assertSame(EncodingInputSettlement.Settled, input.discard())
        assertTrue(discardReturned)
        worker.runAll()
        assertEquals(listOf<Rgba8888Layout?>(firstLayout), encoder.closeAttempts)
    }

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
        var closeSubmissions = 0
        val owner = EncoderSessionOwner(
            encoder,
            {
                closeSubmissions += 1
                false
            },
            {},
            { _, _ -> },
        )
        owner.reconcileLayout(firstLayout) {}
        encoder.preparations.single().complete()

        owner.retire()
        owner.retire()

        assertEquals(1, encoder.cutoffRequests)
        assertEquals(1, closeSubmissions)
        assertTrue(encoder.closeAttempts.isEmpty())
        assertSame(firstLayout, encoder.ownedLayout)
    }

    private class CloseWorker {
        private val tasks = ArrayDeque<Runnable>()

        fun post(task: Runnable): Boolean {
            tasks.addLast(task)
            return true
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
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
                installedLayouts += layout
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
        val installedLayouts = mutableListOf<Rgba8888Layout>()
        val closeAttempts = mutableListOf<Rgba8888Layout?>()
        var ownedLayout: Rgba8888Layout? = null
            private set
        var onCutoff: () -> Unit = {}
        var onPrepare: (Preparation) -> Unit = {}
        var rejection: Exception? = null
        var cutoffRequests = 0
            private set
        var borrowAttempts = 0
            private set

        override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) {
            check(cutoffRequests == 0)
            val preparation = Preparation(layout, events)
            val failure = rejection
            if (failure != null) {
                preparation.fail(failure)
                return
            }
            preparations += preparation
            onPrepare(preparation)
        }

        override fun tryBorrow(): EncoderInputResult {
            checkNotNull(ownedLayout)
            check(cutoffRequests == 0)
            borrowAttempts++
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
