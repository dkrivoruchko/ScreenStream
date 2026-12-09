package io.screenstream.capture.internal.metrics

import android.graphics.Rect
import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.DispatchOutcome
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class DisplayMetricsRefreshFailureTest {
    @get:Rule
    val displays = SimulatedDisplays()

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun laterReentrantDispatchEscapesWithoutObserverNotification() {
        var reenterNext = false
        ControlledNonInlineDispatcher(afterOutcomeSelected = { task ->
            if (reenterNext) {
                reenterNext = false
                task.run()
            }
        }).use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }

            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                reenterNext = true

                assertFailsWith<IllegalStateException> { fixture.platform.triggerChanged(fixture.displayId) }
                dispatcher.drainMetricsTasks()

                observer.assertChanges(initial)
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun refreshDispatchFailureClosesAndFencesListener() {
        assertRefreshSubmissionFailure(DispatchOutcome.Reject, expectedFailure = null)
        val dispatchFailure = IllegalArgumentException("refresh dispatch failed")
        assertRefreshSubmissionFailure(DispatchOutcome.Throw(dispatchFailure), expectedFailure = dispatchFailure)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun fatalRefreshDispatchFencesObservationAndKeepsCloseWithReturnedHandle() {
        val dispatchFailure = AssertionError("refresh dispatch failed")
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use { handle ->
                dispatcher.drainMetricsTasks()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                dispatcher.enqueue(DispatchOutcome.Throw(dispatchFailure))

                assertSame(dispatchFailure, assertFailsWith<AssertionError> {
                    fixture.platform.triggerChanged(fixture.displayId)
                })
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()

                observer.assertChanges(initial)
                assertTrue(fixture.platform.listenerUnregisterCallbacks().isEmpty())
                assertTrue(fixture.platform.windowUnregisterCallbacks().isEmpty())
                handle.close()
                fixture.platform.assertBothRegistrationsRemovedOnce()
            }
            fixture.platform.assertBothRegistrationsRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun firstEnteredReadFailurePublishesFailureAndFencesListener() {
        assertFirstReadFailure()
        assertFirstReadFailure { error("observer refused failure") }
    }

    private fun assertFirstReadFailure(failureHook: ((Throwable) -> Unit)? = null) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver().apply { onReportedFailure = failureHook }
            val readFailure = IllegalStateException("maximum bounds failed")
            fixture.platform.maximumBoundsFailure = readFailure

            fixture.source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                observer.assertFailure(readFailure)
                fixture.platform.assertBothRegistrationsRemovedOnce()

                fixture.platform.maximumBoundsFailure = null
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                fixture.platform.triggerChanged(fixture.displayId)
                fixture.platform.triggerContextConfigurationChanged()
                dispatcher.drainMetricsTasks()
                observer.assertFailure(readFailure)
            }
            fixture.platform.assertBothRegistrationsRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun throwingFailureObserverStillAllowsCleanupAfterRefreshDispatchThrows() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val failure = IllegalArgumentException("refresh dispatch")
            val observer = RecordingMetricsObserver().apply { onReportedFailure = { error("observer refused failure") } }
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                dispatcher.enqueueThrow(failure)
                fixture.platform.triggerChanged(fixture.displayId)
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertFailure(failure, CaptureMetrics(640, 480, 160))
                fixture.platform.assertBothRegistrationsRemovedOnce()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun observerRejectingAValueReceivesItsFailureAndBothRegistrationsAreRemoved() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            val failure = IllegalStateException("observer")
            val observer = RecordingMetricsObserver().apply { onValue = { throw failure } }
            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                assertSame(failure, observer.failures().single())
                fixture.platform.assertBothRegistrationsRemovedOnce()
                observer.onValue = null
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()
                observer.assertFailure(failure)
            }
        }
    }

    private fun assertRefreshSubmissionFailure(outcome: DispatchOutcome, expectedFailure: Throwable?) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use {
                dispatcher.drainMetricsTasks()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 600) }
                dispatcher.enqueue(outcome)

                fixture.platform.triggerChanged(fixture.displayId)
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()

                val failure = observer.failures().single()
                if (expectedFailure == null) {
                    assertIs<IllegalStateException>(failure)
                } else {
                    assertSame(expectedFailure, failure)
                }
                observer.assertFailure(failure, initial)
                fixture.platform.assertBothRegistrationsRemovedOnce()
            }
            fixture.platform.assertBothRegistrationsRemovedOnce()
        }
    }
}
