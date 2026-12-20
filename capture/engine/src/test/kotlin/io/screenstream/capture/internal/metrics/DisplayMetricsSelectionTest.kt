package io.screenstream.capture.internal.metrics

import android.app.Application
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class DisplayMetricsSelectionTest {
    @get:Rule
    val displays = SimulatedDisplays()

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun lostAssociationPublishesUnavailableBeforeAConcurrentChangeRestoresMetrics() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }

            fixture.source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                val retiredCallback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)
                fixture.platform.getDisplayOverride = { _, _ -> null }
                fixture.platform.onWindowCallbackUnregister = {
                    fixture.platform.onWindowCallbackUnregister = null
                    fixture.platform.getDisplayOverride = null
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                    // The matching Changed makes refresh pending before retirement can publish unavailable.
                    fixture.platform.triggerChanged(fixture.displayId)
                }

                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.drainMetricsTasks()

                val recovered = CaptureMetrics(800, 600, initial.densityDpi)
                observer.assertChanges(initial, null, recovered)
                assertEquals(listOf(retiredCallback), fixture.platform.windowUnregisterCallbacks())
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun invalidDisplayAfterReadReportsLossDespiteAConcurrentChange() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val displayValid = AtomicBoolean(true)
            fixture.platform.isValidOverride = { displayValid.get() }
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                val retiredCallback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)
                val unregisterEntered = CountDownLatch(1)
                val allowUnregisterReturn = CountDownLatch(1)

                // An ordinary Changed starts the read. Its positive bounds lose validation before publication.
                fixture.platform.maximumBoundsOverride = {
                    displayValid.set(false)
                    Rect(0, 0, 700, 500)
                }
                fixture.platform.onWindowCallbackUnregister = {
                    unregisterEntered.countDown()
                    assertTrue(allowUnregisterReturn.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS), "Window callback removal was not released")
                }
                fixture.platform.triggerChanged(fixture.displayId)
                val lostEpochTask = dispatcher.enterNext() ?: error("display change task was not retained")
                try {
                    assertTrue(unregisterEntered.await(METRICS_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                    displayValid.set(true)
                    // Only a matching Changed arrives during retirement. No Remove or Add supplies invalidation.
                    fixture.platform.triggerChanged(fixture.displayId)
                } finally {
                    allowUnregisterReturn.countDown()
                    lostEpochTask.awaitSuccessfulCompletion()
                }
                fixture.platform.onWindowCallbackUnregister = null

                dispatcher.drainMetricsTasks()
                assertEquals(listOf(retiredCallback), fixture.platform.windowUnregisterCallbacks())
                observer.assertChanges(initial, null, CaptureMetrics(800, 600, initial.densityDpi))
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun legacyReadDiscardsInvalidDisplayAndRecoversWithoutAnotherEvent() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            val displayValid = AtomicBoolean(true)
            fixture.platform.isValidOverride = { displayValid.get() }

            fixture.source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                fixture.platform.realMetricsOverride = { _, metrics ->
                    metrics.widthPixels = 800
                    metrics.heightPixels = 600
                    metrics.densityDpi = 240
                    displayValid.set(false)
                }
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.runNextMetricsTask()
                observer.assertChanges(initial, null)

                displayValid.set(true)
                fixture.platform.realMetricsOverride = { _, metrics ->
                    metrics.widthPixels = 1024
                    metrics.heightPixels = 768
                    metrics.densityDpi = 320
                }
                dispatcher.runNextMetricsTask()
                observer.assertChanges(initial, null, CaptureMetrics(1024, 768, 320))
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun pendingChangeSuppressesInvalidGeometryButPreservesObservedDisplayLoss() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val observer = RecordingMetricsObserver()
            fixture.platform.maximumBoundsOverride = { Rect(0, 0, 640, 480) }
            fixture.source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                val initial = CaptureMetrics(640, 480, 160)
                observer.assertChanges(initial)
                val initialCallback = checkNotNull(fixture.platform.lastRegisteredWindowCallback)

                fixture.platform.maximumBoundsOverride = {
                    fixture.platform.triggerChanged(fixture.displayId)
                    Rect()
                }
                fixture.platform.triggerChanged(fixture.displayId)
                dispatcher.runNextMetricsTask()
                observer.assertChanges(initial)
                assertTrue(fixture.platform.windowUnregisterCallbacks().isEmpty())

                // The first validity query after bounds reports a brief loss. Later queries already see recovery.
                val invalidOnNextCheck = AtomicBoolean()
                fixture.platform.isValidOverride = { !invalidOnNextCheck.getAndSet(false) }
                fixture.platform.maximumBoundsOverride = {
                    invalidOnNextCheck.set(true)
                    fixture.platform.triggerChanged(fixture.displayId)
                    Rect(0, 0, 700, 500)
                }
                dispatcher.runNextMetricsTask()
                observer.assertChanges(initial, null)
                assertEquals(listOf(initialCallback), fixture.platform.windowUnregisterCallbacks())

                fixture.platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                dispatcher.runNextMetricsTask()
                observer.assertChanges(initial, null, CaptureMetrics(800, 600, initial.densityDpi))
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun fixedDisplayRecoversOnMatchingAddAndKeepsItsOriginalReadTarget() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = checkNotNull(application.getSystemService(DisplayManager::class.java))
        val retainedDisplayId = displays.add(DISPLAY_QUALIFIERS)
        val retainedDisplay = checkNotNull(displayManager.getDisplay(retainedDisplayId))
        val replacementDisplayId = displays.add(REPLACEMENT_DISPLAY_QUALIFIERS)
        val replacementDisplay = checkNotNull(displayManager.getDisplay(replacementDisplayId))
        assertNotSame(retainedDisplay, replacementDisplay)

        val retainedValid = AtomicBoolean(true)
        val associatedDisplay = AtomicReference(retainedDisplay)
        val platform = ScriptedDisplayPlatform().apply {
            displayIdOverride = { display ->
                if (display === replacementDisplay) retainedDisplayId else AndroidDisplayMetricsPlatform.displayId(display)
            }
            isValidOverride = { display ->
                if (display === retainedDisplay) retainedValid.get() else AndroidDisplayMetricsPlatform.isValid(display)
            }
            getDisplayOverride = { _, displayId ->
                if (displayId == retainedDisplayId) associatedDisplay.get() else null
            }
        }

        ControlledNonInlineDispatcher().use { dispatcher ->
            val observer = RecordingMetricsObserver()
            val source = DisplayMetricsSource.forFixedDisplay(
                context = application,
                display = retainedDisplay,
                workerDispatcher = dispatcher,
                platform = platform,
            )
            source.subscribe(observer).use { handle ->
                dispatcher.runNextMetricsTask()
                observer.assertChanges(CaptureMetrics(640, 480, 160))

                retainedValid.set(false)
                platform.triggerRemoved(retainedDisplayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(CaptureMetrics(640, 480, 160), null)

                retainedValid.set(true)
                associatedDisplay.set(replacementDisplay)
                // Any refresh now would expose recovery before the selected display's own notification.
                platform.triggerChanged(replacementDisplayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(CaptureMetrics(640, 480, 160), null)

                platform.triggerRemoved(replacementDisplayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(CaptureMetrics(640, 480, 160), null)

                platform.triggerAdded(replacementDisplayId)
                dispatcher.drainMetricsTasks()
                observer.assertChanges(CaptureMetrics(640, 480, 160), null)

                platform.triggerAdded(retainedDisplayId)
                dispatcher.drainMetricsTasks()

                observer.assertChanges(CaptureMetrics(640, 480, 160), null, CaptureMetrics(640, 480, 160))
                handle.close()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.S])
    fun defaultDisplayUsesReplacementObjectWithSameLogicalId() {
        val application: Application = RuntimeEnvironment.getApplication()
        val manager = checkNotNull(application.getSystemService(DisplayManager::class.java))
        val original = checkNotNull(manager.getDisplay(Display.DEFAULT_DISPLAY))
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DISPLAY_QUALIFIERS)
        val replacementId = displays.add(REPLACEMENT_DISPLAY_QUALIFIERS)
        val replacement = checkNotNull(manager.getDisplay(replacementId))
        val selected = AtomicReference(original)
        val platform = ScriptedDisplayPlatform().apply {
            displayIdOverride = { display -> if (display === replacement) Display.DEFAULT_DISPLAY else display.displayId }
            getDisplayOverride = { _, id -> if (id == Display.DEFAULT_DISPLAY) selected.get() else null }
        }

        platform.maximumBoundsForDisplay = { display ->
            if (display === original) Rect(1, 2, 641, 482) else Rect(10, 20, 490, 380)
        }
        ControlledNonInlineDispatcher().use { dispatcher ->
            val observer = RecordingMetricsObserver()
            val source = DisplayMetricsSource.forDefaultDisplay(application, dispatcher, platform)
            source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                observer.assertChanges(CaptureMetrics(640, 480, 160))

                val oldCallback = platform.lastRegisteredWindowCallback
                selected.set(replacement)
                platform.triggerChanged(Display.DEFAULT_DISPLAY)
                dispatcher.runNextMetricsTask()

                observer.assertChanges(CaptureMetrics(640, 480, 160), CaptureMetrics(480, 360, 240))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    assertSame(checkNotNull(oldCallback), platform.removedWindows.single().callback)
                    platform.maximumBoundsOverride = { Rect(0, 0, 600, 450) }
                    platform.triggerContextConfigurationChanged(oldCallback)
                    dispatcher.drainMetricsTasks()
                    observer.assertChanges(CaptureMetrics(640, 480, 160), CaptureMetrics(480, 360, 240))
                    platform.triggerContextConfigurationChanged()
                    dispatcher.drainMetricsTasks()
                    observer.assertChanges(CaptureMetrics(640, 480, 160), CaptureMetrics(480, 360, 240), CaptureMetrics(600, 450, 240))
                }
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S])
    fun fixedDisplayRecoversWithoutAnotherEventAfterAssociationLossDuringSetupOrSampling() {
        ControlledNonInlineDispatcher().use { dispatcher ->
            val fixture = DisplayObservationFixture(dispatcher, displays)
            val platform = fixture.platform
            val observer = RecordingMetricsObserver()
            // Only the association disappears. The supplied Display remains valid throughout.
            platform.onWindowCallbackRegistration = {
                platform.onWindowCallbackRegistration = null
                platform.getDisplayOverride = { _, _ -> null }
            }
            platform.maximumBoundsOverride = { Rect(0, 0, 777, 600) }
            fixture.source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                observer.assertChanges(null)
                assertSame(platform.windowRegistrations.single().callback, platform.removedWindows.single().callback)

                platform.getDisplayOverride = null
                platform.maximumBoundsOverride = { Rect(0, 0, 800, 600) }
                dispatcher.drainMetricsTasks()
                val recovered = CaptureMetrics(800, 600, 160)
                observer.assertChanges(null, recovered)

                val registration = platform.windowRegistrations.last()
                platform.maximumBoundsOverride = {
                    platform.getDisplayOverride = { _, _ -> null }
                    Rect(0, 0, 900, 700)
                }
                platform.triggerChanged(fixture.displayId)
                dispatcher.runNextMetricsTask()
                observer.assertChanges(null, recovered, null)
                assertSame(registration.context, platform.removedWindows.last().context)
                assertSame(registration.callback, platform.removedWindows.last().callback)

                platform.getDisplayOverride = null
                platform.maximumBoundsOverride = { Rect(0, 0, 1024, 768) }
                dispatcher.drainMetricsTasks()
                observer.assertChanges(null, recovered, null, CaptureMetrics(1024, 768, 160))
            }
            assertEquals(platform.windowRegistrations.map { it.callback }, platform.removedWindows.map { it.callback })
        }
    }
}
