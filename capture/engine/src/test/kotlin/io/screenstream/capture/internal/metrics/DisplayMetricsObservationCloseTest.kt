package io.screenstream.capture.internal.metrics

import android.graphics.Rect
import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class DisplayMetricsObservationCloseTest {
    @get:Rule
    val displays = SimulatedDisplays()

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun closeDuringWindowContextRegistrationSettlesLateReturnAndFencesPublication() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val registration = HeldMetricsOperation("Window callback registration")
            fixture.platform.onWindowCallbackRegistration = registration::hold
            fixture.source.subscribe(observer).use { handle ->
                val callback = registration.whileHeld(dispatcher) {
                    val registeredCallback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)
                    handle.close()
                    fixture.platform.assertListenerRemovedOnce()
                    assertTrue(fixture.platform.windowUnregisterCallbacks().isEmpty())
                    fixture.platform.contextCallbackUnregisterFailure =
                        IllegalStateException("deferred unregister failed")
                    registeredCallback
                }

                val platform = fixture.platform
                assertEquals(listOf(callback), platform.windowUnregisterCallbacks())
                assertSame(platform.lastRegisteredWindowContext, platform.lastUnregisterContext)
                platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                platform.triggerContextConfigurationChanged(callback)
                dispatcher.drainMetricsTasks()
                handle.close()
                observer.assertChanges()
            }
            fixture.platform.assertExactUnregisterAttempts()
            assertTrue(fixture.platform.removedWindows.isEmpty())
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun closeDuringDisplayValidationFencesPublicationAndCallbackRegistration() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val validation = HeldMetricsOperation("Display validation")
            fixture.platform.getDisplayOverride = { manager, id ->
                validation.hold()
                manager.getDisplay(id)
            }

            fixture.source.subscribe(observer).use { handle ->
                validation.whileHeld(dispatcher) { handle.close() }

                assertNull(fixture.platform.lastRegisteredWindowCallback)
                fixture.platform.assertListenerRemovedOnce()
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun closeDuringWindowContextCreationFencesPublicationAndCallbackRegistration() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val creation = HeldMetricsOperation("Window context creation")
            fixture.platform.onWindowContextCreated = creation::hold
            fixture.source.subscribe(observer).use { handle ->
                creation.whileHeld(dispatcher) { handle.close() }

                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges()
                assertNull(fixture.platform.lastRegisteredWindowCallback)
                assertTrue(fixture.platform.windowUnregisterCallbacks().isEmpty())
                fixture.platform.assertListenerRemovedOnce()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun windowContextRegistrationFailureUnregistersBothExactRegistrations() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val windowCallbackRegistrationFailure = IllegalStateException("WindowContext callback registration failed")
            fixture.platform.contextCallbackRegistrationFailure = windowCallbackRegistrationFailure
            fixture.source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                observer.assertFailure(windowCallbackRegistrationFailure)
                fixture.platform.assertBothRegistrationsRemovedOnce()
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertFailure(windowCallbackRegistrationFailure)
            }

            fixture.platform.assertBothRegistrationsRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun contextCallbackCleanupExceptionAllowsListenerCleanupButAnErrorStopsIt() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val handle = fixture.source.subscribe(observer)
            dispatcher.runNextMetricsTask()
            val cleanupFailure = IllegalStateException("context callback cleanup failed")
            fixture.platform.contextCallbackUnregisterFailure = cleanupFailure

            assertSame(cleanupFailure, assertFailsWith(cleanupFailure::class) { handle.close() })
            fixture.platform.assertListenerRemovedOnce()
            assertTrue(fixture.platform.removedWindows.isEmpty())
            assertSame(cleanupFailure, assertFailsWith(cleanupFailure::class) { handle.close() })
            fixture.platform.assertExactUnregisterAttempts()
        }

        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val platform = fixture.platform
            val observer = RecordingMetricsObserver()
            platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            val handle = fixture.source.subscribe(observer)
            dispatcher.runNextMetricsTask()
            val cleanupFailure = AssertionError("window callback removal failed")
            platform.onWindowCallbackUnregister = { throw cleanupFailure }

            assertSame(cleanupFailure, assertFailsWith<AssertionError> { handle.close() })
            platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            platform.triggerChanged(fixture.displayId)
            platform.triggerContextConfigurationChanged()
            dispatcher.drainMetricsTasks()
            assertSame(cleanupFailure, assertFailsWith<AssertionError> { handle.close() })

            observer.assertChanges(CaptureMetrics(640, 480, 160))
            val registration = platform.windowRegistrations.single()
            val attempt = platform.windowUnregisterAttempts.single()
            assertSame(registration.context, attempt.context)
            assertSame(registration.callback, attempt.callback)
            assertTrue(platform.removedWindows.isEmpty())
            assertTrue(platform.listenerUnregisterAttempts.isEmpty())
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun automaticCleanupAndCallerCloseShareOneUnregisterFailure() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val handle = fixture.source.subscribe(observer)
            dispatcher.runNextMetricsTask()
            val initial = checkNotNull(observer.changes().single())
            val readFailure = IllegalStateException("refresh read failed")
            val listenerUnregisterFailure = IllegalArgumentException("unregister failed")
            val unregisterEntered = CountDownLatch(1)
            val allowUnregisterReturn = CountDownLatch(1)
            val callerFailure = AtomicReference<Throwable?>()
            var caller: Thread? = null
            fixture.platform.maximumBoundsFailure = readFailure
            fixture.platform.listenerUnregisterFailure = listenerUnregisterFailure
            fixture.platform.onListenerUnregister = {
                unregisterEntered.countDown()
                assertTrue(allowUnregisterReturn.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Display listener removal was not released")
            }

            fixture.platform.triggerChanged(fixture.displayId)
            val refresh = checkNotNull(dispatcher.enterNext())
            try {
                assertTrue(unregisterEntered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                val closeThread = startMetricsClose(
                    name = "Metrics-Caller-Close",
                    handle = handle,
                    failure = callerFailure,
                )
                caller = closeThread
                awaitCloseContention(closeThread, checkNotNull(refresh.enteredThread))
                fixture.platform.triggerChanged(fixture.displayId)
            } finally {
                allowUnregisterReturn.countDown()
                caller?.let(::joinBounded)
                refresh.awaitSuccessfulCompletion()
            }

            assertSame(listenerUnregisterFailure, callerFailure.get())
            assertSame(listenerUnregisterFailure, assertFailsWith(listenerUnregisterFailure::class) { handle.close() })
            observer.assertFailure(readFailure, initial)
            fixture.platform.assertExactUnregisterAttempts()
            assertTrue(fixture.platform.removedListeners.isEmpty())
            fixture.platform.maximumBoundsFailure = null
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            fixture.platform.triggerChanged(fixture.displayId)
            dispatcher.drainMetricsTasks()
            observer.assertFailure(readFailure, initial)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun fatalListenerRemovalEscapesTheFailingRefreshAndIsReplayedByClose() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val handle = fixture.source.subscribe(observer)
            val refreshFailure = IllegalStateException("metrics refresh failed")
            val listenerUnregisterFailure = AssertionError("display listener unregistration failed")
            fixture.platform.maximumBoundsFailure = refreshFailure
            fixture.platform.onListenerUnregister = { throw listenerUnregisterFailure }

            val refreshTask = checkNotNull(dispatcher.enterNext())
            assertSame(listenerUnregisterFailure, refreshTask.awaitCompletion())
            assertSame(listenerUnregisterFailure, assertFailsWith<AssertionError> { handle.close() })
            fixture.platform.maximumBoundsFailure = null
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
            fixture.platform.triggerChanged(fixture.displayId)
            dispatcher.drainMetricsTasks()

            observer.assertFailure(refreshFailure)
            fixture.platform.assertExactUnregisterAttempts()
            assertTrue(fixture.platform.removedListeners.isEmpty())
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun closeReturnsWhileAnAdmittedMetricsCallbackIsBlocked() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            val callbackEntered = CountDownLatch(1)
            val allowCallbackReturn = CountDownLatch(1)
            val observer = RecordingMetricsObserver().apply {
                onValue = {
                    callbackEntered.countDown()
                    assertTrue(allowCallbackReturn.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Metrics callback was not released")
                }
            }
            val handle = fixture.source.subscribe(observer)
            val initialTask = dispatcher.enterNext() ?: error("initial task was not retained")
            val closeCompleted = CountDownLatch(1)
            val closeFailure = AtomicReference<Throwable?>()
            var closeThread: Thread? = null
            try {
                assertTrue(callbackEntered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                closeThread = startMetricsClose(
                    name = "Metrics-Nonwaiting-Close",
                    handle = handle,
                    completed = closeCompleted,
                    failure = closeFailure,
                )
                assertTrue(closeCompleted.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                fixture.platform.triggerChanged(fixture.displayId)
            } finally {
                allowCallbackReturn.countDown()
                try {
                    closeThread?.let(::joinBounded) ?: handle.close()
                } finally {
                    initialTask.awaitSuccessfulCompletion()
                }
            }
            assertNull(closeFailure.get())
            dispatcher.drainMetricsTasks()
            observer.assertChanges(CaptureMetrics(640, 480, 160))
            fixture.platform.assertBothRegistrationsRemovedOnce()
            handle.close()
            fixture.platform.assertBothRegistrationsRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun closeDuringDetachedWindowUnregisterNeverReplaysItsLateFailure() {
        assertLateWindowRemoval(IllegalStateException("late window removal"), expectedWorkerFailure = null)
        val error = AssertionError("late window removal")
        assertLateWindowRemoval(error, expectedWorkerFailure = error)
    }

    private fun assertLateWindowRemoval(lateFailure: Throwable, expectedWorkerFailure: Throwable?) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val platform = fixture.platform
            val observer = RecordingMetricsObserver()
            platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use { handle ->
                dispatcher.drainMetricsTasks()
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val throwingLateFailure = AtomicBoolean()
                platform.onWindowCallbackUnregister = {
                    entered.countDown()
                    assertTrue(release.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Window callback removal was not released")
                    throwingLateFailure.set(true)
                    throw lateFailure
                }
                platform.triggerRemoved(fixture.displayId)
                val invalidation = checkNotNull(dispatcher.enterNext())
                try {
                    assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    handle.close()
                    assertFalse(throwingLateFailure.get())
                    platform.assertListenerRemovedOnce()
                    platform.triggerContextConfigurationChanged()
                } finally {
                    release.countDown()
                    assertSame(expectedWorkerFailure, invalidation.awaitCompletion())
                }
                assertTrue(throwingLateFailure.get())
                handle.close()
                platform.triggerAdded(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(CaptureMetrics(640, 480, 160))
                platform.assertExactUnregisterAttempts()
                assertTrue(platform.removedWindows.isEmpty())
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun simultaneousCallersShareBothCleanupFailuresWithoutRetryOrSelfSuppression() {
        for (sameCause in listOf(false, true)) {
            ControlledNonInlineDispatcher().use { dispatcher ->
                val fixture = DisplayObservationFixture(dispatcher, displays)
                val platform = fixture.platform
                val observer = RecordingMetricsObserver()
                platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
                val callbackFailure = IllegalArgumentException("window unregister")
                val listenerFailure = if (sameCause) callbackFailure else IllegalStateException("display unregister")
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val firstFailure = AtomicReference<Throwable?>()
                val secondFailure = AtomicReference<Throwable?>()
                val handle = fixture.source.subscribe(observer)
                dispatcher.drainMetricsTasks()
                platform.contextCallbackUnregisterFailure = callbackFailure
                platform.listenerUnregisterFailure = listenerFailure
                platform.onListenerUnregister = {
                    entered.countDown()
                    assertTrue(release.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Display listener removal was not released")
                }
                val firstCaller = startMetricsClose("First close", handle, firstFailure)
                var secondCaller: Thread? = null
                try {
                    assertTrue(entered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    secondCaller = startMetricsClose("Second close", handle, secondFailure)
                    awaitCloseContention(secondCaller, firstCaller)
                } finally {
                    release.countDown()
                    joinBounded(firstCaller)
                    secondCaller?.let(::joinBounded)
                }

                assertSame(callbackFailure, firstFailure.get())
                assertSame(callbackFailure, secondFailure.get())
                assertSame(callbackFailure, assertFailsWith<IllegalArgumentException> { handle.close() })
                if (sameCause) {
                    assertTrue(callbackFailure.suppressed.isEmpty())
                } else {
                    assertSame(listenerFailure, callbackFailure.suppressed.single())
                }
                platform.assertExactUnregisterAttempts()
                assertTrue(platform.removedWindows.isEmpty())
                assertTrue(platform.removedListeners.isEmpty())
                observer.assertChanges(CaptureMetrics(640, 480, 160))
            }
        }
    }
}
