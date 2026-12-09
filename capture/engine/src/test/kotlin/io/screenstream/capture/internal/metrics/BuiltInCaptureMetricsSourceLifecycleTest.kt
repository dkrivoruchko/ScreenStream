package io.screenstream.capture.internal.metrics

import android.app.Application
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Looper
import android.view.Display
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class BuiltInCaptureMetricsSourceLifecycleTest {
    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.R])
    fun fixedDisplayPublishesInitialChangedAndUnavailableMetrics() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = displayManager(application)
        val displayId = ShadowDisplayManager.addDisplay(INITIAL_QUALIFIERS)
        val display = checkNotNull(displayManager.getDisplay(displayId))
        val observer = RecordingObserver()

        ControlledNonInlineDispatcher().use { dispatcher ->
            val source = BuiltInCaptureMetricsSource.forFixedDisplay(application, display, dispatcher)
            val handle = source.subscribe(observer)

            enterOne(dispatcher)
            assertEquals(listOf(INITIAL_METRICS), observer.changes())
            assertNull(observer.failure())

            ShadowDisplayManager.changeDisplay(displayId, CHANGED_QUALIFIERS)
            enterOne(dispatcher)
            assertEquals(listOf(INITIAL_METRICS, CHANGED_METRICS), observer.changes())
            assertNull(observer.failure())

            ShadowDisplayManager.removeDisplay(displayId)
            drain(dispatcher)
            assertEquals(listOf(INITIAL_METRICS, CHANGED_METRICS, null), observer.changes())
            assertNull(observer.failure())

            handle.close()
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.R])
    fun closingOneSubscriptionDoesNotStopAnotherOnTheSameDisplay() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayId = ShadowDisplayManager.addDisplay(INITIAL_QUALIFIERS)
        val display = checkNotNull(displayManager(application).getDisplay(displayId))
        val closedObserver = RecordingObserver()
        val survivingObserver = RecordingObserver()

        ControlledNonInlineDispatcher().use { dispatcher ->
            val source = BuiltInCaptureMetricsSource.forFixedDisplay(application, display, dispatcher)
            source.subscribe(closedObserver).use { firstHandle ->
                source.subscribe(survivingObserver).use {
                    drain(dispatcher)
                    assertEquals(listOf(INITIAL_METRICS), closedObserver.changes())
                    assertEquals(listOf(INITIAL_METRICS), survivingObserver.changes())

                    firstHandle.close()
                    ShadowDisplayManager.changeDisplay(displayId, CHANGED_QUALIFIERS)
                    shadowOf(Looper.getMainLooper()).idle()
                    drain(dispatcher)

                    assertEquals(listOf(INITIAL_METRICS), closedObserver.changes())
                    assertEquals(listOf(INITIAL_METRICS, CHANGED_METRICS), survivingObserver.changes())
                    assertNull(closedObserver.failure())
                    assertNull(survivingObserver.failure())
                    assertEquals(0, closedObserver.completionCount())
                    assertEquals(0, survivingObserver.completionCount())
                }
            }
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.S, Build.VERSION_CODES.CINNAMON_BUN])
    fun windowContextsPublishAvailabilitySequence() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = displayManager(application)
        val displayId = ShadowDisplayManager.addDisplay(INITIAL_QUALIFIERS)
        val display = checkNotNull(displayManager.getDisplay(displayId))
        val observer = RecordingObserver()

        // Robolectric models the display-context density, but not qualifier-derived maximum WindowContext bounds.
        ControlledNonInlineDispatcher().use { dispatcher ->
            val handle = BuiltInCaptureMetricsSource.forFixedDisplay(application, display, dispatcher).subscribe(observer)

            enterOne(dispatcher)
            assertEquals(listOf(true), observer.changes().map { it != null })
            assertEquals(listOf(DENSITY_DPI), observer.changes().mapNotNull { it?.densityDpi })

            ShadowDisplayManager.changeDisplay(displayId, WINDOW_CHANGED_QUALIFIERS)
            enterOne(dispatcher)
            assertEquals(listOf(true, true), observer.changes().map { it != null })
            assertEquals(
                listOf(DENSITY_DPI, CHANGED_DENSITY_DPI),
                observer.changes().mapNotNull { it?.densityDpi },
            )

            ShadowDisplayManager.removeDisplay(displayId)
            drain(dispatcher)
            assertEquals(listOf(true, true, false), observer.changes().map { it != null })
            assertNull(observer.failure())

            handle.close()
        }
    }

    // Verification: MET-02
    @Test
    @Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
    fun fixedAndDefaultSourcesFollowSelectedDisplay() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = displayManager(application)
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DEFAULT_INITIAL_QUALIFIERS)
        val fixedDisplayId = ShadowDisplayManager.addDisplay(SELECTED_FIXED_QUALIFIERS)
        val fixedDisplay = checkNotNull(displayManager.getDisplay(fixedDisplayId))
        val defaultObserver = RecordingObserver()
        val fixedObserver = RecordingObserver()

        ControlledNonInlineDispatcher().use { defaultDispatcher ->
            ControlledNonInlineDispatcher().use { fixedDispatcher ->
                val defaultHandle = BuiltInCaptureMetricsSource
                    .forDefaultDisplay(application, defaultDispatcher)
                    .subscribe(defaultObserver)
                val fixedHandle = BuiltInCaptureMetricsSource
                    .forFixedDisplay(application, fixedDisplay, fixedDispatcher)
                    .subscribe(fixedObserver)

                enterOne(defaultDispatcher)
                enterOne(fixedDispatcher)
                assertEquals(listOf(160), defaultObserver.densities())
                assertEquals(listOf(240), fixedObserver.densities())

                ShadowDisplayManager.changeDisplay(fixedDisplayId, SELECTED_FIXED_CHANGED_QUALIFIERS)
                drain(fixedDispatcher)
                drain(defaultDispatcher)
                assertEquals(listOf(160), defaultObserver.densities())
                assertEquals(listOf(240, 480), fixedObserver.densities())

                ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DEFAULT_CHANGED_QUALIFIERS)
                drain(defaultDispatcher)
                drain(fixedDispatcher)
                assertEquals(listOf(160, 320), defaultObserver.densities())
                assertEquals(listOf(240, 480), fixedObserver.densities())
                assertNull(defaultObserver.failure())
                assertNull(fixedObserver.failure())

                defaultHandle.close()
                fixedHandle.close()
            }
        }
    }

    private fun displayManager(application: Application): DisplayManager =
        checkNotNull(application.getSystemService(DisplayManager::class.java))

    private fun enterOne(dispatcher: ControlledNonInlineDispatcher) {
        val task = dispatcher.enterNext() ?: error("expected an accepted built-in Metrics task")
        task.awaitSuccessfulCompletion()
    }

    private fun drain(dispatcher: ControlledNonInlineDispatcher) {
        repeat(16) {
            val task = dispatcher.enterNext() ?: return
            task.awaitSuccessfulCompletion()
        }
        check(dispatcher.pendingCount() == 0) { "Metrics refresh did not quiesce" }
    }

    private class RecordingObserver : CaptureMetricsSource.Observer {
        private val gate = Any()
        private val recordedChanges = ArrayList<CaptureMetrics?>()
        private var recordedFailure: Throwable? = null
        private var completions = 0

        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            synchronized(gate) {
                recordedChanges += metrics
            }
        }

        override fun onComplete() {
            synchronized(gate) { completions++ }
        }

        override fun onFailure(cause: Throwable) {
            synchronized(gate) {
                recordedFailure = cause
            }
        }

        fun changes(): List<CaptureMetrics?> = synchronized(gate) { recordedChanges.toList() }

        fun densities(): List<Int?> = changes().map { it?.densityDpi }

        fun failure(): Throwable? = synchronized(gate) { recordedFailure }

        fun completionCount(): Int = synchronized(gate) { completions }
    }

    private companion object {
        const val INITIAL_QUALIFIERS = "w640dp-h480dp-mdpi"
        const val CHANGED_QUALIFIERS = "w800dp-h600dp-hdpi"
        const val WINDOW_CHANGED_QUALIFIERS = "w800dp-h600dp-hdpi"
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
