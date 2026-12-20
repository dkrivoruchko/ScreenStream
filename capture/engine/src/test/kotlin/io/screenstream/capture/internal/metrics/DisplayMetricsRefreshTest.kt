package io.screenstream.capture.internal.metrics

import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class DisplayMetricsRefreshTest {
    @get:Rule
    val displays = SimulatedDisplays()

    @Test
    @Config(sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.S])
    fun displayChangeDuringFirstReadPublishesTheNewTuple() {
        assertChangeDuringFirstRead { it.platform.triggerChanged(it.displayId) }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun contextChangeDuringFirstReadPublishesTheNewTuple() {
        assertChangeDuringFirstRead { it.platform.triggerContextConfigurationChanged() }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.CINNAMON_BUN])
    fun invalidationDuringRefreshPublishesUnavailableBeforeRecovery() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val displayAvailable = AtomicBoolean(true)
            val initialRead = HeldMetricsOperation("Initial display read")
            fixture.platform.isValidOverride = { displayAvailable.get() }
            fixture.platform.getDisplayOverride = { manager, id ->
                if (displayAvailable.get()) manager.getDisplay(id) else null
            }
            fixture.platform.maximumBoundsOverride = {
                initialRead.hold()
                Rect(0, 0, 640, 480)
            }
            fixture.source.subscribe(observer).use {
                val retiredCallback = initialRead.whileHeld(dispatcher) {
                    val callback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)
                    displayAvailable.set(false)
                    fixture.platform.triggerRemoved(fixture.displayId)
                    callback
                }

                dispatcher.drainMetricsTasks()
                observer.assertChanges(null)
                assertEquals(listOf(retiredCallback), fixture.platform.windowUnregisterCallbacks())
                assertEquals(0, fixture.platform.listenerUnregisterAttempts.size)

                displayAvailable.set(true)
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                fixture.platform.triggerAdded(fixture.displayId)
                dispatcher.drainMetricsTasks()

                val recovered = CaptureMetrics(800, 600, 160)
                observer.assertChanges(null, recovered)

                // A matching Added can reach the listener after a positive sample, with no intervening Removed.
                val registration = fixture.platform.windowRegistrations.last()
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 900, 700) }
                fixture.platform.triggerAdded(fixture.displayId)
                dispatcher.drainMetricsTasks()

                observer.assertChanges(null, recovered, null, CaptureMetrics(900, 700, 160))
                assertSame(registration.context, fixture.platform.removedWindows.last().context)
                assertSame(registration.callback, fixture.platform.removedWindows.last().callback)
                assertEquals(listOf(retiredCallback, registration.callback), fixture.platform.windowUnregisterCallbacks())
            }
            fixture.platform.assertListenerRemovedOnce()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun windowContextConfigurationRefreshesMetricsWithoutDisplayEvent() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use { handle ->
                dispatcher.runNextMetricsTask()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                val callback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)

                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                fixture.platform.triggerContextConfigurationChanged(callback)
                dispatcher.drainMetricsTasks()

                observer.assertChanges(initial, CaptureMetrics(800, 600, initial.densityDpi))
                handle.close()
                fixture.platform.assertBothRegistrationsRemovedOnce()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R, Build.VERSION_CODES.S])
    fun changeDuringRefreshSuppressesTheObsoleteSampleUntilTheNextRead() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()

            fun setReadBounds(read: () -> Rect) {
                fixture.platform.maximumBoundsOverride = read
                fixture.platform.realMetricsOverride = { _, metrics ->
                    val bounds = read()
                    metrics.widthPixels = bounds.width()
                    metrics.heightPixels = bounds.height()
                    metrics.densityDpi = 160
                }
            }

            setReadBounds { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use { handle ->
                dispatcher.runNextMetricsTask()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)

                val refreshRead = HeldMetricsOperation("Display refresh")
                setReadBounds {
                    refreshRead.hold()
                    Rect(0, 0, 700, 500)
                }
                fixture.platform.triggerChanged(fixture.displayId)
                refreshRead.whileHeld(dispatcher) {
                    setReadBounds { Rect(0, 0, 900, 700) }
                    fixture.platform.triggerChanged(fixture.displayId)
                }

                observer.assertChanges(initial)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial, CaptureMetrics(900, 700, initial.densityDpi))
                handle.close()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun replacedAndClosedWindowCallbacksAreIgnoredAndUnregisteredOnce() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use { handle ->
                dispatcher.runNextMetricsTask()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                val oldCallback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)
                val oldContext = checkNotNull(fixture.platform.lastRegisteredWindowContext)

                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }

                // Unregister starts after the worker claims the invalidation, before it can publish unavailable.
                val removal = HeldMetricsOperation("Window callback removal")
                fixture.platform.onWindowCallbackUnregister = removal::hold
                fixture.platform.triggerRemoved(fixture.displayId)
                fixture.platform.triggerAdded(fixture.displayId)
                removal.whileHeld(dispatcher) {
                    // A callback already selected for delivery can return while unregistration is blocked.
                    fixture.platform.triggerContextConfigurationChanged(oldCallback)
                    fixture.platform.triggerChanged(fixture.displayId)
                }
                fixture.platform.onWindowCallbackUnregister = null
                observer.assertChanges(initial, null)
                assertSame(oldContext, fixture.platform.lastUnregisterContext)
                assertSame(oldCallback, fixture.platform.lastWindowUnregisterAttempt)

                val recoveryRead = HeldMetricsOperation("Recovery read")
                fixture.platform.onBoundsRead = recoveryRead::hold
                recoveryRead.whileHeld(dispatcher) {
                    // The successor has claimed the earlier Changed. Only the retired callback arrives during this read.
                    fixture.platform.triggerContextConfigurationChanged(oldCallback)
                }
                fixture.platform.onBoundsRead = null
                val recovered = CaptureMetrics(800, 600, 160)
                observer.assertChanges(initial, null, recovered)
                val currentCallback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)
                val currentContext = checkNotNull(fixture.platform.lastRegisteredWindowContext)
                assertEquals(listOf(oldCallback), fixture.platform.windowUnregisterCallbacks())

                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 920, 680) }
                fixture.platform.triggerContextConfigurationChanged(oldCallback)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial, null, recovered)

                fixture.platform.triggerContextConfigurationChanged(currentCallback)
                dispatcher.drainMetricsTasks()
                val changed = CaptureMetrics(920, 680, 160)
                observer.assertChanges(initial, null, recovered, changed)

                handle.close()
                assertSame(currentContext, fixture.platform.lastUnregisterContext)
                assertSame(currentCallback, fixture.platform.lastWindowUnregisterAttempt)
                assertEquals(listOf(oldCallback, currentCallback), fixture.platform.windowUnregisterCallbacks())
                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 1040, 760) }
                fixture.platform.triggerContextConfigurationChanged(currentCallback)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(initial, null, recovered, changed)
                handle.close()
                assertEquals(listOf(oldCallback, currentCallback), fixture.platform.windowUnregisterCallbacks())
                fixture.platform.assertListenerRemovedOnce()
            }
        }
    }

    private fun assertChangeDuringFirstRead(notifyChange: (DisplayObservationFixture) -> Unit) {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val initialRead = HeldMetricsOperation("Initial display read")
            val beforeChange = CaptureMetrics(640, 480, 160)
            val afterChange = CaptureMetrics(900, 600, 160)

            fixture.platform.maximumBoundsOverride = {
                initialRead.hold()
                Rect(0, 0, beforeChange.widthPx, beforeChange.heightPx)
            }
            fixture.platform.realMetricsOverride = { _, metrics ->
                initialRead.hold()
                metrics.setTuple(beforeChange)
            }

            fixture.source.subscribe(observer).use {
                initialRead.whileHeld(dispatcher) {
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, afterChange.widthPx, afterChange.heightPx) }
                    fixture.platform.realMetricsOverride = { _, metrics -> metrics.setTuple(afterChange) }
                    notifyChange(fixture)
                }

                dispatcher.drainMetricsTasks()
                observer.assertChanges(afterChange)
            }
        }
    }

    private fun DisplayMetrics.setTuple(metrics: CaptureMetrics) {
        widthPixels = metrics.widthPx
        heightPixels = metrics.heightPx
        densityDpi = metrics.densityDpi
    }
}
