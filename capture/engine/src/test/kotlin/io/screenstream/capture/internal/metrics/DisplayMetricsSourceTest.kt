package io.screenstream.capture.internal.metrics

import android.app.Application
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Looper
import android.view.Display
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class DisplayMetricsSourceTest {
    @get:Rule
    val displays = SimulatedDisplays()

    @Test
    @Config(sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.R, Build.VERSION_CODES.S, Build.VERSION_CODES.CINNAMON_BUN])
    fun fixedDisplayPublishesInitialChangedAndUnavailableMetrics() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = displayManager(application)
        val displayId = displays.add(INITIAL_QUALIFIERS)
        val display = checkNotNull(displayManager.getDisplay(displayId))
        val observer = RecordingMetricsObserver()

        ControlledNonInlineDispatcher().use { dispatcher ->
            val source = DisplayMetricsSource.forFixedDisplay(application, display, dispatcher)
            source.subscribe(observer).use {
                dispatcher.runNextMetricsTask()
                observer.assertDisplayHistory(INITIAL_METRICS)
                ShadowDisplayManager.changeDisplay(displayId, CHANGED_QUALIFIERS)
                dispatcher.runNextMetricsTask()
                observer.assertDisplayHistory(INITIAL_METRICS, CHANGED_METRICS)
                displays.remove(displayId)
                dispatcher.drainMetricsTasks()
                observer.assertDisplayHistory(INITIAL_METRICS, CHANGED_METRICS, null)
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun closingOneSubscriptionDoesNotStopAnotherOnTheSameDisplay() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayId = displays.add(INITIAL_QUALIFIERS)
        val display = checkNotNull(displayManager(application).getDisplay(displayId))
        val closedObserver = RecordingMetricsObserver()
        val survivingObserver = RecordingMetricsObserver()

        ControlledNonInlineDispatcher().use { dispatcher ->
            val source = DisplayMetricsSource.forFixedDisplay(application, display, dispatcher)
            source.subscribe(closedObserver).use { firstHandle ->
                source.subscribe(survivingObserver).use {
                    dispatcher.drainMetricsTasks()
                    closedObserver.assertChanges(INITIAL_METRICS)
                    survivingObserver.assertChanges(INITIAL_METRICS)

                    firstHandle.close()
                    ShadowDisplayManager.changeDisplay(displayId, CHANGED_QUALIFIERS)
                    shadowOf(Looper.getMainLooper()).idle()
                    dispatcher.drainMetricsTasks()

                    closedObserver.assertChanges(INITIAL_METRICS)
                    survivingObserver.assertChanges(INITIAL_METRICS, CHANGED_METRICS)
                }
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun fixedAndDefaultSourcesIgnoreChangesToOtherDisplays() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = displayManager(application)
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DEFAULT_INITIAL_QUALIFIERS)
        val fixedDisplayId = displays.add(SELECTED_FIXED_QUALIFIERS)
        val fixedDisplay = checkNotNull(displayManager.getDisplay(fixedDisplayId))
        val defaultObserver = RecordingMetricsObserver()
        val fixedObserver = RecordingMetricsObserver()

        ControlledNonInlineDispatcher().use { defaultDispatcher ->
            ControlledNonInlineDispatcher().use { fixedDispatcher ->
                val defaultSource = DisplayMetricsSource.forDefaultDisplay(application, defaultDispatcher)
                val fixedSource = DisplayMetricsSource.forFixedDisplay(application, fixedDisplay, fixedDispatcher)
                defaultSource.subscribe(defaultObserver).use {
                    fixedSource.subscribe(fixedObserver).use {
                        defaultDispatcher.runNextMetricsTask()
                        fixedDispatcher.runNextMetricsTask()
                        assertEquals(listOf(160), defaultObserver.densities())
                        assertEquals(listOf(240), fixedObserver.densities())

                        ShadowDisplayManager.changeDisplay(fixedDisplayId, SELECTED_FIXED_CHANGED_QUALIFIERS)
                        fixedDispatcher.drainMetricsTasks()
                        defaultDispatcher.drainMetricsTasks()
                        assertEquals(listOf(160), defaultObserver.densities())
                        assertEquals(listOf(240, 480), fixedObserver.densities())

                        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DEFAULT_CHANGED_QUALIFIERS)
                        defaultDispatcher.drainMetricsTasks()
                        fixedDispatcher.drainMetricsTasks()
                        assertEquals(listOf(160, 320), defaultObserver.densities())
                        assertEquals(listOf(240, 480), fixedObserver.densities())
                    }
                }
            }
        }
    }

    private fun displayManager(application: Application): DisplayManager =
        checkNotNull(application.getSystemService(DisplayManager::class.java))

    private fun RecordingMetricsObserver.assertDisplayHistory(vararg expected: CaptureMetrics?) {
        // Robolectric models display density but does not derive maximum window bounds from qualifiers.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            assertChanges(*expected)
        } else {
            assertEquals(expected.map { it?.densityDpi }, densities())
        }
    }

    private fun RecordingMetricsObserver.densities(): List<Int?> {
        assertTrue(failures().isEmpty())
        assertEquals(0, completionCount())
        return changes().map { it?.densityDpi }
    }

    private companion object {
        const val INITIAL_QUALIFIERS = "w640dp-h480dp-mdpi"
        const val CHANGED_QUALIFIERS = "w800dp-h600dp-hdpi"
        const val DEFAULT_INITIAL_QUALIFIERS = "w360dp-h640dp-mdpi"
        const val DEFAULT_CHANGED_QUALIFIERS = "w480dp-h800dp-xhdpi"
        const val SELECTED_FIXED_QUALIFIERS = "w640dp-h480dp-hdpi"
        const val SELECTED_FIXED_CHANGED_QUALIFIERS = "w800dp-h600dp-xxhdpi"
        const val DENSITY_DPI = 160
        const val CHANGED_DENSITY_DPI = 240

        val INITIAL_METRICS = CaptureMetrics(widthPx = 640, heightPx = 480, densityDpi = DENSITY_DPI)
        val CHANGED_METRICS = CaptureMetrics(widthPx = 1200, heightPx = 900, densityDpi = CHANGED_DENSITY_DPI)
    }
}
