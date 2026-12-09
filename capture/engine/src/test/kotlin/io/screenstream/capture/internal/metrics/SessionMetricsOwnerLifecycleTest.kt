package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.DispatchOutcome
import java.lang.AutoCloseable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class SessionMetricsOwnerLifecycleTest {
    /*
     * The wrapper enters the accepted real-slot task and waits for its release hook before returning to
     * SessionMetricsOwner. This arranges owner-visible release-before-submit-return without asserting that ordering
     * inside SerialTaskSlot.trySubmit.
     */
    // Verification: MET-01
    @Test
    fun repeatedReleaseBeforeSubmitReturnDeliversPendingMetricsInOrder() {
        ReleaseBeforeSubmitReturnTurnSubmitter().use { turnSubmitter ->
            val unusedDispatcher = NonInlineDispatcher { error("submitTurn override must bypass the worker dispatcher") }
            val metrics = listOf(CaptureMetrics(12, 34, 56), CaptureMetrics(24, 34, 56), CaptureMetrics(48, 34, 56))
            val handle = RecordingHandle()
            val offered = ArrayList<MetricsSnapshot>()
            lateinit var observer: CaptureMetricsSource.Observer
            lateinit var owner: SessionMetricsOwner
            owner = SessionMetricsOwner(
                workerDispatcher = unusedDispatcher,
                sourceSelection = explicit { attachedObserver ->
                    observer = attachedObserver
                    observer.onMetricsChanged(metrics.first())
                    handle
                },
                requestControlTurn = {
                    offered += owner.readSnapshot()
                    metrics.getOrNull(offered.size)?.let(observer::onMetricsChanged)
                },
                submitTurn = turnSubmitter::trySubmit,
            )

            try {
                owner.requestAttachment()
                assertEquals(metrics, offered.map { it.metrics })
                val finalSnapshot = owner.readSnapshot()
                assertEquals(metrics.last(), finalSnapshot.metrics)
                assertTrue(finalSnapshot.isReady())
                assertNull(finalSnapshot.failure)
                assertTrue(offered.all { it.isReady() && it.failure == null })
            } finally {
                owner.retire()
            }
            assertEquals(1, handle.closeCount.get())
        }
    }

    // Verification: MET-01
    @Test
    fun positiveLossRecoveryAndCompletionReportMetricsAndFenceLateCallbacks() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            lateinit var observer: CaptureMetricsSource.Observer
            val handle = RecordingHandle()
            val controlRequests = AtomicInteger()
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit { attachedObserver ->
                    observer = attachedObserver
                    handle
                },
                requestControlTurn = controlRequests::incrementAndGet,
            )

            owner.readSnapshot().assertMetricsState(null, ready = false)

            owner.requestAttachment()
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(null, ready = false)
            val attachedReports = controlRequests.get()

            val metrics = CaptureMetrics(10, 20, 30)
            observer.onMetricsChanged(metrics)
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(metrics, ready = true)
            assertTrue(controlRequests.get() > attachedReports)

            observer.onMetricsChanged(CaptureMetrics(10, 20, 30))
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(metrics, ready = true)
            val reportsBeforeLoss = controlRequests.get()

            observer.onMetricsChanged(null)
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(null, ready = false)
            assertTrue(controlRequests.get() > reportsBeforeLoss)

            observer.onMetricsChanged(null)
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(null, ready = false)
            val reportsBeforeRecovery = controlRequests.get()

            val recoveredMetrics = CaptureMetrics(40, 50, 60)
            observer.onMetricsChanged(recoveredMetrics)
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(recoveredMetrics, ready = true)
            val reportsBeforeCompletion = controlRequests.get()
            assertTrue(reportsBeforeCompletion > reportsBeforeRecovery)

            observer.onComplete()
            owner.readSnapshot().assertMetricsState(recoveredMetrics, ready = true)

            observer.onMetricsChanged(CaptureMetrics(70, 80, 90))
            observer.onFailure(IllegalStateException("late failure"))
            observer.onComplete()
            owner.readSnapshot().assertMetricsState(recoveredMetrics, ready = true)

            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(recoveredMetrics, ready = true)
            assertEquals(1, handle.closeCount.get())
            val completionReports = controlRequests.get()
            assertTrue(completionReports > reportsBeforeCompletion)

            observer.onMetricsChanged(null)
            observer.onFailure(IllegalArgumentException("later failure"))
            observer.onComplete()
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(recoveredMetrics, ready = true)
            assertEquals(completionReports, controlRequests.get())
            assertEquals(1, handle.closeCount.get())
        }
    }

    // Verification: MET-01
    @Test
    fun enteredBlockingCompletionCloseRetainsExactHandleAndFencesLateIngress() {
        val dispatcher = ControlledNonInlineDispatcher(threadName = "Metrics-Blocking-Close")
        val closeEntered = CountDownLatch(1)
        val allowCloseReturn = CountDownLatch(1)
        val enteredHandle = AtomicReference<AutoCloseable?>()
        val closeCount = AtomicInteger()
        val offered = ConcurrentLinkedQueue<MetricsSnapshot>()
        var completion: FutureTask<Unit>? = null
        dispatcher.use {
            try {
                lateinit var observer: CaptureMetricsSource.Observer
                lateinit var exactHandle: AutoCloseable
                exactHandle = AutoCloseable {
                    enteredHandle.set(exactHandle)
                    closeCount.incrementAndGet()
                    closeEntered.countDown()
                    check(allowCloseReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "Metrics close was not released" }
                }
                val metrics = CaptureMetrics(10, 20, 30)
                lateinit var owner: SessionMetricsOwner
                owner = SessionMetricsOwner(
                    dispatcher,
                    explicit { attachedObserver ->
                        observer = attachedObserver
                        exactHandle
                    },
                    requestControlTurn = { offered.add(owner.readSnapshot()) },
                )

                owner.requestAttachment()
                enterOne(dispatcher)
                observer.onMetricsChanged(metrics)
                observer.onComplete()

                val acceptedWork = FutureTask<Unit> { drain(dispatcher) }
                completion = acceptedWork
                Thread(acceptedWork, "Metrics-Completion-Driver").apply { isDaemon = true }.start()
                assertTrue(closeEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

                assertSame(exactHandle, enteredHandle.get())
                owner.readSnapshot().assertMetricsState(metrics, ready = true)
                assertTrue(offered.any { it.metrics == metrics && it.isReady() && it.failure == null })

                observer.onMetricsChanged(null)
                observer.onFailure(IllegalStateException("late failure"))
                observer.onComplete()
                owner.readSnapshot().assertMetricsState(metrics, ready = true)
                assertEquals(1, closeCount.get())
                val reportsWhileHeld = offered.size

                allowCloseReturn.countDown()
                acceptedWork.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

                owner.readSnapshot().assertMetricsState(metrics, ready = true)
                assertEquals(reportsWhileHeld, offered.size)

                owner.retire()
                drain(dispatcher)
                assertEquals(1, closeCount.get())
            } finally {
                allowCloseReturn.countDown()
                completion?.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        }
    }

    // Verification: MET-01
    @Test
    fun explicitSelectionSubscribesExactSourceOnceAndAdoptsInlineCompletionHandleOnce() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val metrics = CaptureMetrics(10, 20, 30)
            val handle = RecordingHandle()
            val subscribeCalls = AtomicInteger()
            val controlCloseCounts = ArrayList<Int>()
            val source = CaptureMetricsSource { observer ->
                subscribeCalls.incrementAndGet()
                observer.onMetricsChanged(metrics)
                observer.onComplete()
                handle
            }
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit(source),
                requestControlTurn = { controlCloseCounts += handle.closeCount.get() },
            )

            owner.requestAttachment()
            enterOne(dispatcher)

            owner.readSnapshot().assertMetricsState(metrics, ready = true)

            drain(dispatcher)

            owner.readSnapshot().assertMetricsState(metrics, ready = true)
            assertEquals(1, subscribeCalls.get())
            assertEquals(1, handle.closeCount.get())
            assertTrue(controlCloseCounts.isNotEmpty() && controlCloseCounts.all { it == 0 })

            owner.retire()
            owner.retire()
            drain(dispatcher)
            assertFailsWith<IllegalStateException> { owner.requestAttachment() }
            assertEquals(1, subscribeCalls.get())
            assertEquals(1, handle.closeCount.get())
        }
    }

    // Verification: MET-01
    @Test
    fun failureTreatsErrorAsOpaqueDataAndClosesHandleOnce() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val failure = AssertionError("source data")
            val handle = RecordingHandle()
            val controlRequests = AtomicInteger()
            lateinit var observer: CaptureMetricsSource.Observer
            val source = CaptureMetricsSource { attachedObserver ->
                observer = attachedObserver
                observer.onFailure(failure)
                handle
            }
            val owner = SessionMetricsOwner(dispatcher, explicit(source), controlRequests::incrementAndGet)

            owner.requestAttachment()
            enterOne(dispatcher)

            owner.readSnapshot().assertMetricsState(null, ready = false, expectedFailure = failure)

            observer.onMetricsChanged(CaptureMetrics(40, 50, 60))
            observer.onComplete()
            observer.onFailure(IllegalStateException("late source failure"))
            owner.readSnapshot().assertMetricsState(null, ready = false, expectedFailure = failure)

            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(null, ready = false, expectedFailure = failure)
            assertEquals(1, handle.closeCount.get())
            val controlRequestsBeforeRetirement = controlRequests.get()
            assertTrue(controlRequestsBeforeRetirement > 0)
            owner.retire()
            drain(dispatcher)

            owner.readSnapshot().assertMetricsState(null, ready = false)
            assertEquals(1, handle.closeCount.get())
            assertEquals(controlRequestsBeforeRetirement, controlRequests.get())
        }
    }

    // Verification: MET-01
    @Test
    fun subscribeCloseDispatchAndControlExceptionsBecomeExactOwnerFailure() {
        val subscribeFailure = IllegalStateException("subscribe")
        assertAttachmentFailure(subscribeFailure) { throw subscribeFailure }

        val closeFailure = IllegalArgumentException("close")
        ControlledNonInlineDispatcher().use { closeDispatcher ->
            val metrics = CaptureMetrics(1, 2, 3)
            val handle = RecordingHandle(closeFailure)
            val owner = SessionMetricsOwner(
                closeDispatcher,
                explicit { observer ->
                    observer.onMetricsChanged(metrics)
                    observer.onComplete()
                    handle
                },
                requestControlTurn = { },
            )
            owner.requestAttachment()
            drain(closeDispatcher)
            owner.readSnapshot().assertMetricsState(metrics, ready = false, expectedFailure = closeFailure)
            assertEquals(1, handle.closeCount.get())
            owner.retire()
            drain(closeDispatcher)
            assertEquals(1, handle.closeCount.get())
        }

        val dispatchFailure = IllegalStateException("dispatch")
        ControlledNonInlineDispatcher(DispatchOutcome.Throw(dispatchFailure)).use { dispatching ->
            val subscribeCalls = AtomicInteger()
            val deliveredToControl = ArrayList<MetricsSnapshot>()
            lateinit var owner: SessionMetricsOwner
            owner = SessionMetricsOwner(
                dispatching,
                explicit {
                    subscribeCalls.incrementAndGet()
                    RecordingHandle()
                },
                requestControlTurn = { deliveredToControl += owner.readSnapshot() },
            )
            owner.requestAttachment()
            deliveredToControl.single().assertMetricsState(null, ready = false, expectedFailure = dispatchFailure)
            owner.readSnapshot().assertMetricsState(null, ready = false, expectedFailure = dispatchFailure)
            assertFailsWith<IllegalStateException> { owner.requestAttachment() }
            assertEquals(0, subscribeCalls.get())
            owner.retire()
            drain(dispatching)
            assertEquals(1, deliveredToControl.size)
            assertEquals(0, subscribeCalls.get())
        }

        val controlFailure = IllegalStateException("control")
        ControlledNonInlineDispatcher().use { controlDispatcher ->
            val metrics = CaptureMetrics(3, 4, 5)
            val handle = RecordingHandle()
            val owner = SessionMetricsOwner(
                controlDispatcher,
                explicit { observer ->
                    observer.onMetricsChanged(metrics)
                    handle
                },
                requestControlTurn = { throw controlFailure },
            )
            owner.requestAttachment()
            drain(controlDispatcher)
            owner.readSnapshot().assertMetricsState(metrics, ready = false, expectedFailure = controlFailure)
            assertEquals(1, handle.closeCount.get())
        }
    }

    // Verification: MET-01
    @Test
    fun definiteDispatchRejectionFailsWithoutRetryAndNotifiesControlDirectly() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            dispatcher.enqueueReject()
            val controlRequests = AtomicInteger()
            val subscribeCalls = AtomicInteger()
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit {
                    subscribeCalls.incrementAndGet()
                    RecordingHandle()
                },
                controlRequests::incrementAndGet,
            )

            owner.requestAttachment()

            val snapshot = owner.readSnapshot()
            assertFalse(snapshot.isReady())
            assertTrue(snapshot.failure is IllegalStateException)
            assertFailsWith<IllegalStateException> { owner.requestAttachment() }
            drain(dispatcher)
            assertEquals(0, subscribeCalls.get())
            assertEquals(1, controlRequests.get())
        }
    }

    // Verification: MET-01
    @Test
    fun laterDispatchRejectionLeavesReturnedHandleForRetirement() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val handle = RecordingHandle()
            val controlRequests = AtomicInteger()
            val owner = SessionMetricsOwner(dispatcher, explicit { handle }, controlRequests::incrementAndGet)

            owner.requestAttachment()
            dispatcher.enqueueReject()
            enterOne(dispatcher)

            val snapshot = owner.readSnapshot()
            assertFalse(snapshot.isReady())
            assertTrue(snapshot.failure is IllegalStateException)
            assertEquals(0, handle.closeCount.get())
            assertEquals(1, controlRequests.get())

            owner.retire()
            drain(dispatcher)
            assertEquals(1, handle.closeCount.get())
            assertEquals(1, controlRequests.get())
        }
    }

    // Verification: MET-01
    @Test
    fun sameThreadEntryIsAContractViolationAndRunsNoAttachment() {
        val attachmentCalls = AtomicInteger()
        val controlRequests = AtomicInteger()
        val dispatcher = NonInlineDispatcher { task ->
            task.run()
            true
        }
        val owner = SessionMetricsOwner(
            dispatcher,
            explicit {
                attachmentCalls.incrementAndGet()
                RecordingHandle()
            },
            controlRequests::incrementAndGet,
        )

        val thrown = assertFailsWith<IllegalStateException> { owner.requestAttachment() }
        owner.readSnapshot().assertMetricsState(null, ready = false, expectedFailure = thrown)
        assertEquals(0, attachmentCalls.get())
        assertEquals(1, controlRequests.get())
    }

    // Verification: MET-01
    @Test
    fun retiredOwnerDoesNotAttachWhenAlreadyAcceptedWorkEnters() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val subscriptions = AtomicInteger()
            val controlRequests = AtomicInteger()
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit {
                    subscriptions.incrementAndGet()
                    RecordingHandle()
                },
                requestControlTurn = controlRequests::incrementAndGet,
            )

            owner.requestAttachment()
            owner.retire()
            owner.readSnapshot().assertMetricsState(null, ready = false)

            enterOne(dispatcher)
            drain(dispatcher)

            owner.readSnapshot().assertMetricsState(null, ready = false)
            assertEquals(0, subscriptions.get())
            assertEquals(0, controlRequests.get())
        }
    }

    // Verification: MET-01
    @Test
    fun submissionErrorEscapesByIdentityAndLaterMetricsNotifyControl() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val handle = RecordingHandle()
            val failure = AssertionError("worker submission error")
            val subscribeCalls = AtomicInteger()
            val controlReports = ArrayList<MetricsSnapshot>()
            lateinit var observer: CaptureMetricsSource.Observer
            lateinit var owner: SessionMetricsOwner
            owner = SessionMetricsOwner(
                workerDispatcher = dispatcher,
                sourceSelection = explicit { attachedObserver ->
                    subscribeCalls.incrementAndGet()
                    observer = attachedObserver
                    handle
                },
                requestControlTurn = { controlReports += owner.readSnapshot() },
            )

            owner.requestAttachment()
            drain(dispatcher)
            val initialControlRequests = controlReports.size
            val metrics = CaptureMetrics(12, 34, 56)
            dispatcher.enqueueThrow(failure)

            assertSame(failure, assertFailsWith<AssertionError> { observer.onMetricsChanged(metrics) })
            drain(dispatcher)
            val snapshot = owner.readSnapshot()
            assertEquals(metrics, snapshot.metrics)
            assertTrue(snapshot.isReady())
            assertNull(snapshot.failure)
            assertEquals(1, subscribeCalls.get())
            assertEquals(0, handle.closeCount.get())
            assertEquals(initialControlRequests, controlReports.size)

            val latest = CaptureMetrics(24, 36, 56)
            observer.onMetricsChanged(latest)
            drain(dispatcher)
            val report = controlReports.drop(initialControlRequests).single()
            assertEquals(latest, report.metrics)
            assertTrue(report.isReady())
            assertNull(report.failure)

            owner.retire()
            drain(dispatcher)
            assertEquals(1, handle.closeCount.get())
            assertEquals(initialControlRequests + 1, controlReports.size)
        }
    }

    // Verification: MET-01
    @Test
    fun ownerBodyErrorEscapesUnchangedAndLaterMetricsDoNotNotifyControl() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val metrics = CaptureMetrics(12, 34, 56)
            val failure = AssertionError("task error")
            val controlRequests = AtomicInteger()
            lateinit var observer: CaptureMetricsSource.Observer
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit { attachedObserver ->
                    observer = attachedObserver
                    observer.onMetricsChanged(metrics)
                    throw failure
                },
                requestControlTurn = controlRequests::incrementAndGet,
            )

            owner.requestAttachment()
            val attachment = dispatcher.enterNext() ?: error("attachment task was not retained")

            assertSame(failure, attachment.awaitCompletion())
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(metrics, ready = false)
            assertEquals(0, controlRequests.get())

            observer.onMetricsChanged(CaptureMetrics(24, 36, 56))
            drain(dispatcher)
            assertNull(owner.readSnapshot().failure)
            assertFalse(owner.readSnapshot().isReady())
            assertEquals(0, controlRequests.get())

            owner.retire()
        }
    }

    // Verification: MET-01
    @Test
    fun javaNullHandleIsFailedAttachmentEvidence() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit(NullHandleCaptureMetricsSource()),
                requestControlTurn = { },
            )
            owner.requestAttachment()
            drain(dispatcher)

            val snapshot = owner.readSnapshot()
            assertFalse(snapshot.isReady())
            assertTrue(snapshot.failure is IllegalStateException)
        }
    }

    // Verification: MET-01
    @Test
    fun inlineAndForeignMetricsConflateUntilSubscribeReturns() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val subscribeEntered = CountDownLatch(1)
            val allowReturn = CountDownLatch(1)
            val handle = RecordingHandle()
            val subscriptions = AtomicInteger()
            val first = CaptureMetrics(12, 34, 56)
            val latest = CaptureMetrics(90, 80, 70)
            val offered = ConcurrentLinkedQueue<MetricsSnapshot>()
            lateinit var observer: CaptureMetricsSource.Observer
            lateinit var owner: SessionMetricsOwner
            val source = CaptureMetricsSource { attachedObserver ->
                subscriptions.incrementAndGet()
                observer = attachedObserver
                observer.onMetricsChanged(first)
                subscribeEntered.countDown()
                check(allowReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "Metrics subscribe was not released" }
                handle
            }
            owner = SessionMetricsOwner(dispatcher, explicit(source), requestControlTurn = { offered.add(owner.readSnapshot()) })
            var attachment: ControlledNonInlineDispatcher.TaskHandle? = null
            try {
                owner.requestAttachment()
                attachment = checkNotNull(dispatcher.enterNext())
                assertTrue(subscribeEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                owner.readSnapshot().assertMetricsState(first, ready = false)

                // The worker is still inside subscribe while a different thread replaces its inline value.
                observer.onMetricsChanged(null)
                observer.onMetricsChanged(latest)
                owner.readSnapshot().assertMetricsState(latest, ready = false)
                assertEquals(0, handle.closeCount.get())
                assertTrue(offered.isEmpty())

                allowReturn.countDown()
                attachment.awaitSuccessfulCompletion()
                drain(dispatcher)

                offered.single().assertMetricsState(latest, ready = true)
                owner.readSnapshot().assertMetricsState(latest, ready = true)
                assertEquals(1, subscriptions.get())
                assertEquals(0, handle.closeCount.get())
            } finally {
                owner.retire()
                allowReturn.countDown()
                attachment?.awaitSuccessfulCompletion()
                drain(dispatcher)
            }

            assertEquals(1, handle.closeCount.get())
        }
    }

    // Verification: MET-01
    @Test
    fun retirementClosesLateHandleWithoutWake() {
        val dispatcher = ControlledNonInlineDispatcher()
        val subscribeEntered = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val handle = RecordingHandle()
        val controlRequests = AtomicInteger()
        dispatcher.use {
            try {
                lateinit var observer: CaptureMetricsSource.Observer
                val source = CaptureMetricsSource { attachedObserver ->
                    observer = attachedObserver
                    subscribeEntered.countDown()
                    check(allowReturn.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "Metrics subscribe was not released" }
                    handle
                }
                val owner = SessionMetricsOwner(dispatcher, explicit(source), controlRequests::incrementAndGet)

                owner.requestAttachment()
                val attachment = dispatcher.enterNext() ?: error("attachment task was not retained")
                assertTrue(subscribeEntered.await(5L, TimeUnit.SECONDS))

                owner.retire()
                observer.onMetricsChanged(CaptureMetrics(10, 20, 30))
                observer.onFailure(IllegalStateException("late callback during retirement"))
                owner.readSnapshot().assertMetricsState(null, ready = false)
                assertEquals(0, handle.closeCount.get())
                allowReturn.countDown()
                attachment.awaitSuccessfulCompletion()
                drain(dispatcher)

                owner.readSnapshot().assertMetricsState(null, ready = false)
                observer.onMetricsChanged(CaptureMetrics(50, 60, 70))
                observer.onFailure(IllegalStateException("callback after the exact handle closed"))
                drain(dispatcher)
                owner.readSnapshot().assertMetricsState(null, ready = false)
                assertEquals(1, handle.closeCount.get())
                assertEquals(0, controlRequests.get())
            } finally {
                allowReturn.countDown()
            }
        }
    }

    private fun assertAttachmentFailure(expected: Exception, subscribe: () -> AutoCloseable) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit { subscribe() },
                requestControlTurn = { },
            )
            owner.requestAttachment()
            drain(dispatcher)
            owner.readSnapshot().assertMetricsState(null, ready = false, expectedFailure = expected)
        }
    }

    private fun MetricsSnapshot.assertMetricsState(
        expectedMetrics: CaptureMetrics?,
        ready: Boolean,
        expectedFailure: Throwable? = null,
    ) {
        assertEquals(expectedMetrics, metrics)
        assertEquals(ready, isReady())
        assertSame(expectedFailure, failure)
    }

    private fun enterOne(dispatcher: ControlledNonInlineDispatcher) {
        val task = dispatcher.enterNext() ?: error("expected an accepted Metrics task")
        task.awaitSuccessfulCompletion()
    }

    private fun drain(dispatcher: ControlledNonInlineDispatcher) {
        repeat(MAX_DRAIN_TURNS) {
            val task = dispatcher.enterNext() ?: return
            task.awaitSuccessfulCompletion()
        }
        check(dispatcher.pendingCount() == 0) { "Accepted Metrics work did not drain within $MAX_DRAIN_TURNS turns" }
    }

    private fun explicit(source: CaptureMetricsSource): SessionMetricsSourceSelection =
        SessionMetricsSourceSelection.Explicit(source)

    private companion object {
        const val TIMEOUT_SECONDS = 5L
        const val MAX_DRAIN_TURNS = 16
    }

    private class ReleaseBeforeSubmitReturnTurnSubmitter : AutoCloseable {
        private val dispatcher = ControlledNonInlineDispatcher(threadName = "Metrics-Settlement")
        private val slot = SerialTaskSlot(dispatcher)

        fun trySubmit(
            task: () -> Unit,
            afterTaskReleased: () -> Unit,
        ): SerialTaskSlot.Submission {
            val releaseCompleted = AtomicBoolean(false)
            val submission = slot.trySubmit(task) {
                afterTaskReleased()
                releaseCompleted.set(true)
            }
            check(submission === SerialTaskSlot.Submission.Accepted) { "Metrics turn was not accepted by the real slot" }

            val retainedTask = dispatcher.enterNext() ?: error("accepted Metrics turn was not retained")
            retainedTask.awaitSuccessfulCompletion()
            check(releaseCompleted.get()) { "Metrics turn release did not complete before submit returned" }
            return submission
        }

        override fun close() {
            dispatcher.close()
        }
    }

    private class RecordingHandle(
        private val closeFailure: Exception? = null,
    ) : AutoCloseable {
        val closeCount = AtomicInteger()

        override fun close() {
            closeCount.incrementAndGet()
            closeFailure?.let { throw it }
        }
    }
}
