package io.screenstream.capture.internal.metrics

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.DispatchOutcome
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class DisplayMetricsSubscriptionTest {
    @Test
    fun listenerRegistrationFailureReachesObserverAndUnregistersListener() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = SubscriptionFixture(dispatcher, Build.VERSION_CODES.CINNAMON_BUN)
            val observer = RecordingMetricsObserver()
            val listenerRegistrationFailure = IllegalStateException("registration failed")
            fixture.platform.listenerRegistrationFailure = listenerRegistrationFailure

            fixture.source.subscribe(observer).use {
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()

                fixture.platform.assertListenerRemovedOnce()
                observer.assertFailure(listenerRegistrationFailure)
            }
            fixture.platform.assertListenerRemovedOnce()
        }
    }

    @Test
    fun rejectedInitialDispatchThrowsAfterListenerCleanup() {
        assertInitialDispatchFailure(DispatchOutcome.Reject)
    }

    @Test
    fun thrownInitialDispatchPreservesTheCauseAndSuppressesCleanupFailure() {
        assertInitialDispatchFailure(DispatchOutcome.Throw(IllegalArgumentException("initial dispatch failed")))
    }

    @Test
    fun initialReentrantDispatchEscapesSubscribeAfterExactCleanup() {
        val dispatchFailure = IllegalArgumentException("reentrant dispatcher then threw")
        val outcomes = listOf(DispatchOutcome.Accept, DispatchOutcome.Reject, DispatchOutcome.Throw(dispatchFailure))
        for (outcome in outcomes) {
            var reenterNext = true
            ControlledNonInlineDispatcher(afterOutcomeSelected = { task ->
                if (reenterNext) {
                    reenterNext = false
                    task.run()
                }
            }).use { dispatcher ->
                val fixture = SubscriptionFixture(dispatcher)
                val observer = RecordingMetricsObserver()
                val cleanupFailure = IllegalStateException("listener unregister failed")
                fixture.platform.listenerUnregisterFailure = cleanupFailure
                dispatcher.enqueue(outcome)

                val failure = assertFailsWith<IllegalStateException> { fixture.source.subscribe(observer) }

                assertSame(cleanupFailure, failure.suppressed.single())
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges()
                fixture.platform.assertListenerUnregisterAttempt()
                assertTrue(fixture.platform.removedListeners.isEmpty())
            }
        }
    }

    @Test
    fun fatalInitialDispatchWakesEarlyWorkerAndFencesUnpublishedSubscription() {
        val preservedSuppressed = IllegalStateException("preexisting diagnostic")
        val dispatchFailure = AssertionError("initial dispatch failed after handing off the task").apply {
            addSuppressed(preservedSuppressed)
        }
        val workerFailure = AtomicReference<Throwable?>()
        val earlyWorker = AtomicReference<Thread>()
        ControlledNonInlineDispatcher(afterOutcomeSelected = startEarlyWorker@{ task ->
            if (earlyWorker.get() != null) return@startEarlyWorker
            val worker = Thread({
                try {
                    task.run()
                } catch (failure: Throwable) {
                    workerFailure.set(failure)
                }
            }, "Metrics-Early-Worker").apply { isDaemon = true }
            earlyWorker.set(worker)
            worker.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(METRICS_TIMEOUT_SECONDS)
            while (worker.state != Thread.State.WAITING) {
                check(worker.isAlive && (System.nanoTime() < deadline)) { "Early worker did not await dispatch acceptance" }
                Thread.yield()
            }
        }).use { dispatcher ->
            val fixture = SubscriptionFixture(dispatcher)
            val observer = RecordingMetricsObserver()
            dispatcher.enqueue(DispatchOutcome.Throw(dispatchFailure))

            try {
                assertSame(dispatchFailure, assertFailsWith<AssertionError> { fixture.source.subscribe(observer) })
            } finally {
                joinBounded(checkNotNull(earlyWorker.get()))
            }
            fixture.platform.triggerChanged(fixture.displayId)
            dispatcher.drainMetricsTasks()

            assertTrue(fixture.platform.listenerUnregisterCallbacks().isEmpty())
            assertTrue(fixture.platform.windowUnregisterCallbacks().isEmpty())
            assertSame(preservedSuppressed, dispatchFailure.suppressed.single())
            assertNull(workerFailure.get())
            observer.assertChanges()
        }
    }

    @Test
    fun sameDispatchAndCleanupExceptionEscapesWithoutSelfSuppression() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = SubscriptionFixture(dispatcher)
            val failure = IllegalArgumentException("dispatch and unregister")
            dispatcher.enqueueThrow(failure)
            fixture.platform.listenerUnregisterFailure = failure
            val observer = RecordingMetricsObserver()
            assertSame(failure, assertFailsWith<IllegalArgumentException> { fixture.source.subscribe(observer) })
            assertTrue(failure.suppressed.isEmpty())
            fixture.platform.assertListenerUnregisterAttempt()
            assertTrue(fixture.platform.removedListeners.isEmpty())
            fixture.platform.triggerChanged(fixture.displayId)
            dispatcher.drainMetricsTasks()
            observer.assertChanges()
        }
    }

    @Test
    fun throwingFailureObserverStillAllowsCleanupAfterRegistrationFailure() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = SubscriptionFixture(dispatcher)
            val failure = IllegalStateException("register")
            fixture.platform.listenerRegistrationFailure = failure
            val observer = RecordingMetricsObserver().apply { onReportedFailure = { error("observer refused failure") } }
            fixture.source.subscribe(observer).use {
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertFailure(failure)
                fixture.platform.assertListenerRemovedOnce()
            }
            assertEquals(1, fixture.platform.listenerUnregisterAttempts.size)
        }
    }

    @Test
    fun fatalListenerRemovalEscapesCloseButTheWaitingWorkerReturnsNormally() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = SubscriptionFixture(dispatcher)
            val observer = RecordingMetricsObserver()
            val handle = fixture.source.subscribe(observer)
            val listenerUnregisterFailure = AssertionError("display listener unregistration failed")
            val unregisterEntered = CountDownLatch(1)
            val allowUnregisterThrow = CountDownLatch(1)
            fixture.platform.onListenerUnregister = {
                unregisterEntered.countDown()
                assertTrue(allowUnregisterThrow.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Display listener removal was not released")
                throw listenerUnregisterFailure
            }

            val callerFailure = AtomicReference<Throwable?>()
            val caller = startMetricsClose(
                name = "Metrics-Fatal-Caller-Close",
                handle = handle,
                failure = callerFailure,
            )
            val refreshTask = try {
                assertTrue(unregisterEntered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val task = checkNotNull(dispatcher.enterNext())
                assertTrue(task.awaitEntered())
                val worker = checkNotNull(task.enteredThread)
                awaitCloseContention(worker, caller)
                task
            } finally {
                allowUnregisterThrow.countDown()
                joinBounded(caller)
            }

            assertSame(listenerUnregisterFailure, callerFailure.get())
            refreshTask.awaitSuccessfulCompletion()
            fixture.platform.triggerChanged(fixture.displayId)
            dispatcher.drainMetricsTasks()
            assertSame(listenerUnregisterFailure, assertFailsWith<AssertionError> { handle.close() })

            fixture.platform.assertListenerUnregisterAttempt()
            assertTrue(fixture.platform.removedListeners.isEmpty())
            observer.assertChanges()
        }
    }

    @Test
    fun closeBeforeInitialWorkerEntryPreventsPublication() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = SubscriptionFixture(dispatcher, Build.VERSION_CODES.CINNAMON_BUN)
            val observer = RecordingMetricsObserver()

            fixture.source.subscribe(observer).use { handle ->
                observer.assertChanges()
                val closeCompleted = CountDownLatch(1)
                val closeFailure = AtomicReference<Throwable?>()
                val closeThread = startMetricsClose(
                    name = "Metrics-Accepted-Initial-Caller-Close",
                    handle = handle,
                    failure = closeFailure,
                    completed = closeCompleted,
                )
                try {
                    assertTrue(closeCompleted.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    assertNull(closeFailure.get())
                    fixture.platform.assertListenerRemovedOnce()
                } finally {
                    // Release the accepted work even on failure, then join any close still in progress.
                    try {
                        dispatcher.runNextMetricsTask()
                        dispatcher.drainMetricsTasks()
                    } finally {
                        joinBounded(closeThread)
                    }
                }

                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges()
                handle.close()
                assertEquals(1, fixture.platform.listenerUnregisterAttempts.size)
            }
        }
    }

    @Test
    fun explicitBuiltInSourceUsesItsPublicSubscriptionFailureBoundary() {
        val dispatchFailure = IllegalArgumentException("public refresh dispatch failed")
        ControlledNonInlineDispatcher(DispatchOutcome.Throw(dispatchFailure)).use { publicDispatcher ->
            ControlledNonInlineDispatcher().use { attachmentDispatcher ->
                val fixture = SubscriptionFixture(publicDispatcher)
                lateinit var attachment: MetricsAttachment
                val reports = ArrayList<MetricsSnapshot>()
                attachment = MetricsAttachment(
                    workerDispatcher = attachmentDispatcher,
                    sourceSelection = SessionMetricsSourceSelection.Explicit(fixture.source),
                    requestControlTurn = { reports += attachment.readSnapshot() },
                )

                attachment.requestAttachment()
                attachmentDispatcher.drainMetricsTasks()

                val failed = reports.single()
                assertSame(dispatchFailure, failed.failure)
                assertNull(failed.metrics)
                assertFalse(failed.isReady())
                val platform = fixture.platform
                platform.assertListenerRemovedOnce()
                platform.triggerChanged(fixture.displayId)
                publicDispatcher.drainMetricsTasks()
                attachmentDispatcher.drainMetricsTasks()
                assertSame(dispatchFailure, reports.single().failure)
                attachment.retire()
                attachmentDispatcher.drainMetricsTasks()
                platform.assertListenerRemovedOnce()
            }
        }
    }

    private fun assertInitialDispatchFailure(outcome: DispatchOutcome) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = SubscriptionFixture(dispatcher, Build.VERSION_CODES.CINNAMON_BUN)
            val observer = RecordingMetricsObserver()
            fixture.platform.onListenerRegistration = { fixture.platform.triggerChanged(fixture.displayId) }
            fixture.platform.onListenerUnregister = { fixture.platform.triggerChanged(fixture.displayId) }
            val cleanupFailure = IllegalStateException("listener unregister failed after dispatch refusal")
            if (outcome is DispatchOutcome.Throw) fixture.platform.listenerUnregisterFailure = cleanupFailure
            dispatcher.enqueue(outcome)

            val actual = assertFailsWith<Exception> { fixture.source.subscribe(observer) }

            if (outcome is DispatchOutcome.Throw) {
                assertSame(outcome.failure, actual)
                assertSame(cleanupFailure, actual.suppressed.single())
            } else {
                assertIs<IllegalStateException>(actual)
            }
            fixture.platform.triggerChanged(fixture.displayId)
            dispatcher.drainMetricsTasks()
            observer.assertChanges()
            if (outcome is DispatchOutcome.Throw) {
                fixture.platform.assertListenerUnregisterAttempt()
                assertTrue(fixture.platform.removedListeners.isEmpty())
            } else {
                fixture.platform.assertListenerRemovedOnce()
            }
        }
    }

    // These histories stop before a geometry read. The listener only needs a Handler token.
    private class SubscriptionFixture(
        dispatcher: ControlledNonInlineDispatcher,
        sdkInt: Int = Build.VERSION_CODES.S,
    ) {
        val displayId = Display.DEFAULT_DISPLAY
        val platform = ScriptedDisplayPlatform(sdkInt, listenerHandler = mockk())
        val source: DisplayMetricsSource

        init {
            val context = mockk<Context>()
            val manager = mockk<DisplayManager>()
            val target = mockk<Display>()
            every { context.applicationContext } returns context
            every { context.getSystemService(DisplayManager::class.java) } returns manager
            every { manager.getDisplay(displayId) } returns target
            every { target.displayId } returns displayId
            every { target.isValid } returns true
            source = DisplayMetricsSource.forFixedDisplay(context, target, dispatcher, platform)
        }
    }
}
