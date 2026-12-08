package io.screenstream.capture.internal.metrics

import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import io.screenstream.capture.internal.runtime.SerialTaskSlot
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.DispatchAttemptKind
import io.screenstream.capture.testutil.DispatchOutcome
import java.lang.AutoCloseable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.AssertionError
import kotlin.Exception
import kotlin.IllegalArgumentException
import kotlin.IllegalStateException
import kotlin.Int
import kotlin.Unit
import kotlin.check
import kotlin.checkNotNull
import kotlin.error
import kotlin.let
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.use

internal class SessionMetricsOwnerLifecycleTest {
    /*
     * The wrapper enters the accepted real-slot task and waits for its release hook before returning to
     * SessionMetricsOwner. This arranges owner-visible release-before-submit-return without asserting that ordering
     * inside SerialTaskSlot.trySubmit.
     */
    // Verification: MET-01
    @Test
    fun releaseBeforeSubmitReturnPreservesPendingControlNotification() {
        ReleaseBeforeSubmitReturnTurnSubmitter().use { turnSubmitter ->
            val unusedDispatcher = NonInlineDispatcher { error("submitTurn override must bypass the worker dispatcher") }
            val metrics = CaptureMetrics(12, 34, 56)
            val handle = RecordingHandle()
            val offered = ArrayList<MetricsSnapshot>()
            lateinit var owner: SessionMetricsOwner
            owner = SessionMetricsOwner(
                workerDispatcher = unusedDispatcher,
                sourceSelection = explicit { observer ->
                    observer.onMetricsChanged(metrics)
                    handle
                },
                requestControlTurn = { offered += owner.readSnapshot() },
                submitTurn = turnSubmitter::trySubmit,
            )

            try {
                owner.requestAttachment()
                val snapshot = offered.single()
                assertSame(metrics, snapshot.metrics)
                assertTrue(snapshot.isReady())
                assertNull(snapshot.failure)
            } finally {
                owner.retire()
            }
            assertEquals(1, handle.closeCount.get())
        }
    }

    // Verification: MET-01
    @Test
    fun positiveLossRecoveryAndCompletionKeepSnapshotsFreshAndFenceLateIngress() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            lateinit var observer: CaptureMetricsSource.Observer
            val handle = RecordingHandle()
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit { attachedObserver ->
                    observer = attachedObserver
                    handle
                },
                requestControlTurn = { },
            )

            val initial = owner.readSnapshot()
            assertNull(initial.metrics)

            owner.requestAttachment()
            drain(dispatcher)
            val adoptedUnavailable = owner.readSnapshot()
            assertNotSame(initial, adoptedUnavailable)
            assertNull(adoptedUnavailable.metrics)

            val metrics = CaptureMetrics(10, 20, 30)
            observer.onMetricsChanged(metrics)
            drain(dispatcher)
            val available = owner.readSnapshot()
            assertNotSame(adoptedUnavailable, available)
            assertSame(metrics, available.metrics)

            observer.onMetricsChanged(CaptureMetrics(10, 20, 30))
            val duplicateAvailable = owner.readSnapshot()
            assertEquals(metrics, duplicateAvailable.metrics)
            assertEquals(MetricsAttachmentLifecycle.Live, duplicateAvailable.lifecycle)
            assertTrue(duplicateAvailable.hasAdoptedHandle)
            assertTrue(duplicateAvailable.isReady())
            assertNull(duplicateAvailable.failure)

            observer.onMetricsChanged(null)
            drain(dispatcher)
            val unavailable = owner.readSnapshot()
            assertNotSame(available, unavailable)
            assertNull(unavailable.metrics)
            assertFalse(unavailable.isReady())

            observer.onMetricsChanged(null)
            val duplicateUnavailable = owner.readSnapshot()
            assertNull(duplicateUnavailable.metrics)
            assertEquals(MetricsAttachmentLifecycle.Live, duplicateUnavailable.lifecycle)
            assertTrue(duplicateUnavailable.hasAdoptedHandle)
            assertFalse(duplicateUnavailable.isReady())
            assertNull(duplicateUnavailable.failure)

            val recoveredMetrics = CaptureMetrics(40, 50, 60)
            observer.onMetricsChanged(recoveredMetrics)
            drain(dispatcher)
            val recovered = owner.readSnapshot()
            assertNotSame(unavailable, recovered)
            assertSame(recoveredMetrics, recovered.metrics)
            assertTrue(recovered.isReady())

            observer.onComplete()
            val completedBeforeClose = owner.readSnapshot()
            assertNotSame(recovered, completedBeforeClose)
            assertSame(recoveredMetrics, completedBeforeClose.metrics)
            assertEquals(MetricsAttachmentLifecycle.Completed, completedBeforeClose.lifecycle)
            assertFalse(completedBeforeClose.isCompletionCloseSuccessful)

            observer.onMetricsChanged(CaptureMetrics(70, 80, 90))
            observer.onFailure(IllegalStateException("late failure"))
            observer.onComplete()
            assertSame(completedBeforeClose, owner.readSnapshot())

            drain(dispatcher)
            val completed = owner.readSnapshot()
            assertNotSame(completedBeforeClose, completed)
            assertSame(recoveredMetrics, completed.metrics)
            assertEquals(MetricsAttachmentLifecycle.Completed, completed.lifecycle)
            assertTrue(completed.isCompletionCloseSuccessful)
            assertNull(completed.failure)
            assertEquals(1, handle.closeCount.get())

            observer.onMetricsChanged(null)
            observer.onFailure(IllegalArgumentException("later failure"))
            observer.onComplete()
            assertSame(completed, owner.readSnapshot())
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
        var closeTask: ControlledNonInlineDispatcher.TaskHandle? = null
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
                val owner = SessionMetricsOwner(
                    dispatcher,
                    explicit { attachedObserver ->
                        observer = attachedObserver
                        exactHandle
                    },
                    requestControlTurn = { },
                )

                owner.requestAttachment()
                enterOne(dispatcher)
                observer.onMetricsChanged(metrics)
                observer.onComplete()

                // The first turn forwards completion to Control. Enter the following close separately and hold it open.
                enterOne(dispatcher)
                closeTask = dispatcher.enterNext() ?: error("completion close task was not retained")
                assertTrue(closeEntered.await(5L, TimeUnit.SECONDS))

                val whileCloseEntered = owner.readSnapshot()
                assertSame(exactHandle, enteredHandle.get())
                assertSame(metrics, whileCloseEntered.metrics)
                assertEquals(MetricsAttachmentLifecycle.Completed, whileCloseEntered.lifecycle)
                assertFalse(whileCloseEntered.isCompletionCloseSuccessful)
                assertTrue(whileCloseEntered.isReady())

                observer.onMetricsChanged(null)
                observer.onFailure(IllegalStateException("late failure"))
                observer.onComplete()
                assertSame(whileCloseEntered, owner.readSnapshot())
                assertEquals(1, closeCount.get())

                allowCloseReturn.countDown()
                closeTask.awaitSuccessfulCompletion()
                drain(dispatcher)

                val settled = owner.readSnapshot()
                assertNotSame(whileCloseEntered, settled)
                assertSame(metrics, settled.metrics)
                assertEquals(MetricsAttachmentLifecycle.Completed, settled.lifecycle)
                assertTrue(settled.isCompletionCloseSuccessful)
                assertTrue(settled.isReady())
                assertNull(settled.failure)

                owner.retire()
                drain(dispatcher)
                assertEquals(1, closeCount.get())
            } finally {
                allowCloseReturn.countDown()
                closeTask?.awaitSuccessfulCompletion()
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

            val beforeClose = owner.readSnapshot()
            assertEquals(MetricsAttachmentLifecycle.Completed, beforeClose.lifecycle)
            assertTrue(beforeClose.hasAdoptedHandle)
            assertFalse(beforeClose.isCompletionCloseSuccessful)
            assertTrue(beforeClose.isReady())

            drain(dispatcher)

            val afterClose = owner.readSnapshot()
            assertEquals(MetricsAttachmentLifecycle.Completed, afterClose.lifecycle)
            assertTrue(afterClose.isCompletionCloseSuccessful)
            assertTrue(afterClose.isReady())
            assertEquals(1, subscribeCalls.get())
            assertEquals(1, handle.closeCount.get())
            assertEquals(listOf(0, 1), controlCloseCounts)

            owner.retire()
            owner.retire()
            drain(dispatcher)
            val secondAttachFailure = try {
                owner.requestAttachment()
                null
            } catch (failure: IllegalStateException) {
                failure
            }
            assertTrue(secondAttachFailure != null)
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

            val snapshot = owner.readSnapshot()
            assertEquals(MetricsAttachmentLifecycle.Failed, snapshot.lifecycle)
            assertSame(failure, snapshot.failure)
            assertTrue(snapshot.hasAdoptedHandle)

            observer.onMetricsChanged(CaptureMetrics(40, 50, 60))
            observer.onComplete()
            observer.onFailure(IllegalStateException("late source failure"))
            assertSame(snapshot, owner.readSnapshot())

            drain(dispatcher)
            val controlRequestsBeforeRetirement = controlRequests.get()
            owner.retire()
            drain(dispatcher)

            val retiredSnapshot = owner.readSnapshot()
            assertNotSame(snapshot, retiredSnapshot)
            assertEquals(MetricsAttachmentLifecycle.Retired, retiredSnapshot.lifecycle)
            assertNull(retiredSnapshot.failure)
            assertFalse(retiredSnapshot.isReady())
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
            val handle = RecordingHandle(closeFailure)
            val owner = SessionMetricsOwner(
                closeDispatcher,
                explicit { observer ->
                    observer.onMetricsChanged(CaptureMetrics(1, 2, 3))
                    observer.onComplete()
                    handle
                },
                requestControlTurn = { },
            )
            owner.requestAttachment()
            drain(closeDispatcher)
            assertSame(closeFailure, owner.readSnapshot().failure)
            assertEquals(MetricsAttachmentLifecycle.Failed, owner.readSnapshot().lifecycle)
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
            val failed = deliveredToControl.single()
            assertSame(failed, owner.readSnapshot())
            assertSame(dispatchFailure, failed.failure)
            assertEquals(MetricsAttachmentLifecycle.Failed, failed.lifecycle)
            assertFalse(failed.hasAdoptedHandle)
            val secondAttachFailure = try {
                owner.requestAttachment()
                null
            } catch (failure: IllegalStateException) {
                failure
            }
            assertTrue(secondAttachFailure != null)
            assertEquals(0, subscribeCalls.get())
            owner.retire()
            drain(dispatching)
            assertEquals(listOf(failed), deliveredToControl)
            assertEquals(0, subscribeCalls.get())
        }

        val controlFailure = IllegalStateException("control")
        ControlledNonInlineDispatcher().use { controlDispatcher ->
            val handle = RecordingHandle()
            val owner = SessionMetricsOwner(
                controlDispatcher,
                explicit { observer ->
                    observer.onMetricsChanged(CaptureMetrics(3, 4, 5))
                    handle
                },
                requestControlTurn = { throw controlFailure },
            )
            owner.requestAttachment()
            drain(controlDispatcher)
            assertSame(controlFailure, owner.readSnapshot().failure)
            assertEquals(MetricsAttachmentLifecycle.Failed, owner.readSnapshot().lifecycle)
            assertEquals(1, handle.closeCount.get())
        }
    }

    // Verification: MET-01
    @Test
    fun definiteDispatchRejectionFailsWithoutRetryAndNotifiesControlDirectly() {
        ControlledNonInlineDispatcher(DispatchOutcome.Reject).use { dispatcher ->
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
            assertEquals(MetricsAttachmentLifecycle.Failed, snapshot.lifecycle)
            assertTrue(snapshot.failure is IllegalStateException)
            val secondAttachFailure = try {
                owner.requestAttachment()
                null
            } catch (failure: IllegalStateException) {
                failure
            }
            assertTrue(secondAttachFailure != null)
            assertEquals(0, subscribeCalls.get())
            assertEquals(1, dispatcher.submissions().size)
            assertEquals(0, dispatcher.submissions().count { it.kind == DispatchAttemptKind.Accepted })
            assertEquals(0, dispatcher.pendingCount())
            assertEquals(1, controlRequests.get())
        }
    }

    // Verification: MET-01
    @Test
    fun laterDispatchRejectionPreservesAdoptionAndRunsNoRejectedSuccessor() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val handle = RecordingHandle()
            val controlRequests = AtomicInteger()
            val owner = SessionMetricsOwner(dispatcher, explicit { handle }, controlRequests::incrementAndGet)

            owner.requestAttachment()
            dispatcher.enqueueReject()
            enterOne(dispatcher)

            val snapshot = owner.readSnapshot()
            assertEquals(MetricsAttachmentLifecycle.Failed, snapshot.lifecycle)
            assertTrue(snapshot.hasAdoptedHandle)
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

        val thrown = try {
            owner.requestAttachment()
            null
        } catch (failure: IllegalStateException) {
            failure
        }

        assertTrue(thrown != null)
        assertSame(thrown, owner.readSnapshot().failure)
        assertEquals(MetricsAttachmentLifecycle.Failed, owner.readSnapshot().lifecycle)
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
            val retired = owner.readSnapshot()

            enterOne(dispatcher)
            drain(dispatcher)

            assertSame(retired, owner.readSnapshot())
            assertEquals(MetricsAttachmentLifecycle.Retired, retired.lifecycle)
            assertEquals(0, subscriptions.get())
            assertEquals(0, controlRequests.get())
        }
    }

    // Verification: MET-01
    @Test
    fun taskErrorEscapesByIdentityAndRetainsSlotWithoutSuccessor() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val metrics = CaptureMetrics(12, 34, 56)
            val failure = AssertionError("task error")
            val controlRequests = AtomicInteger()
            val owner = SessionMetricsOwner(
                dispatcher,
                explicit { observer ->
                    observer.onMetricsChanged(metrics)
                    throw failure
                },
                requestControlTurn = controlRequests::incrementAndGet,
            )

            owner.requestAttachment()
            val attachment = dispatcher.enterNext() ?: error("attachment task was not retained")

            assertSame(failure, attachment.awaitCompletion())
            val snapshot = owner.readSnapshot()
            assertSame(metrics, snapshot.metrics)
            assertEquals(MetricsAttachmentLifecycle.Attaching, snapshot.lifecycle)
            assertNull(snapshot.failure)
            assertFalse(snapshot.isReady())
            assertEquals(0, controlRequests.get())

            owner.retire()
            assertEquals(MetricsAttachmentLifecycle.Retired, owner.readSnapshot().lifecycle)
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
            assertEquals(MetricsAttachmentLifecycle.Failed, snapshot.lifecycle)
            assertFalse(snapshot.hasAdoptedHandle)
            assertFalse(snapshot.isReady())
            assertTrue(snapshot.failure is IllegalStateException)
        }
    }

    // Verification: MET-01
    @Test
    fun inlineAndForeignMetricsConflateWhileExactHandleIsStillUnadopted() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val subscribeEntered = CountDownLatch(1)
            val allowReturn = CountDownLatch(1)
            val handle = RecordingHandle()
            val subscriptions = AtomicInteger()
            val first = CaptureMetrics(12, 34, 56)
            val latest = CaptureMetrics(90, 80, 70)
            val offered = ArrayList<MetricsSnapshot>()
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
            owner = SessionMetricsOwner(dispatcher, explicit(source), requestControlTurn = { offered += owner.readSnapshot() })
            var attachment: ControlledNonInlineDispatcher.TaskHandle? = null
            try {
                owner.requestAttachment()
                attachment = checkNotNull(dispatcher.enterNext())
                assertTrue(subscribeEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertSame(first, owner.readSnapshot().metrics)

                // The worker is still inside subscribe while a different thread replaces its inline value.
                observer.onMetricsChanged(null)
                observer.onMetricsChanged(latest)
                val beforeReturn = owner.readSnapshot()
                assertSame(latest, beforeReturn.metrics)
                assertFalse(beforeReturn.hasAdoptedHandle)
                assertFalse(beforeReturn.isReady())
                assertEquals(0, handle.closeCount.get())

                allowReturn.countDown()
                attachment.awaitSuccessfulCompletion()
                drain(dispatcher)

                val adopted = offered.single()
                assertSame(adopted, owner.readSnapshot())
                assertSame(latest, adopted.metrics)
                assertTrue(adopted.hasAdoptedHandle)
                assertTrue(adopted.isReady())
                assertEquals(1, subscriptions.get())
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
                val retiredBeforeReturn = owner.readSnapshot()
                assertEquals(MetricsAttachmentLifecycle.Retired, retiredBeforeReturn.lifecycle)
                observer.onMetricsChanged(CaptureMetrics(10, 20, 30))
                observer.onFailure(IllegalStateException("late callback during retirement"))
                assertSame(retiredBeforeReturn, owner.readSnapshot())
                assertEquals(0, handle.closeCount.get())
                allowReturn.countDown()
                attachment.awaitSuccessfulCompletion()
                drain(dispatcher)

                val snapshot = owner.readSnapshot()
                assertEquals(MetricsAttachmentLifecycle.Retired, snapshot.lifecycle)
                assertTrue(snapshot.hasAdoptedHandle)
                assertFalse(snapshot.isReady())
                observer.onMetricsChanged(CaptureMetrics(50, 60, 70))
                observer.onFailure(IllegalStateException("callback after the exact handle closed"))
                assertSame(snapshot, owner.readSnapshot())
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
            assertSame(expected, owner.readSnapshot().failure)
            assertEquals(MetricsAttachmentLifecycle.Failed, owner.readSnapshot().lifecycle)
        }
    }

    private fun enterOne(dispatcher: ControlledNonInlineDispatcher) {
        val task = dispatcher.enterNext() ?: error("expected an accepted Metrics task")
        task.awaitSuccessfulCompletion()
    }

    private fun drain(dispatcher: ControlledNonInlineDispatcher) {
        while (dispatcher.pendingCount() > 0) enterOne(dispatcher)
    }

    private fun explicit(source: CaptureMetricsSource): SessionMetricsSourceSelection =
        SessionMetricsSourceSelection.Explicit(source)

    private companion object {
        const val TIMEOUT_SECONDS = 5L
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
