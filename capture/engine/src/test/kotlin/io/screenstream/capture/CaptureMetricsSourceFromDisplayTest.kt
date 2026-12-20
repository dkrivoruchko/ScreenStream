package io.screenstream.capture

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.Display
import io.screenstream.capture.internal.metrics.SimulatedDisplays
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDisplayManager
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class CaptureMetricsSourceFromDisplayTest {
    @get:Rule
    val displays = SimulatedDisplays()

    @Test
    @Config(sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.S])
    fun fixedDisplayUpdatesAndRemovalUseOnlyTheApplicationContext() {
        val application: Application = RuntimeEnvironment.getApplication()
        ShadowDisplayManager.changeDisplay(Display.DEFAULT_DISPLAY, DEFAULT_DISPLAY_QUALIFIERS)
        val displayManager = checkNotNull(application.getSystemService(DisplayManager::class.java))
        val fixedDisplayId = displays.add(FIXED_DISPLAY_QUALIFIERS)
        val fixedDisplay = checkNotNull(displayManager.getDisplay(fixedDisplayId))
        assertEquals(DEFAULT_DENSITY_DPI, application.resources.configuration.densityDpi)
        assertEquals(
            FIXED_DENSITY_DPI,
            application.createDisplayContext(fixedDisplay).resources.configuration.densityDpi,
        )

        val callerContext = SingleUseCallerContext(application)
        val source = CaptureMetricsSource.fromDisplay(callerContext, fixedDisplay)
        callerContext.forbidFurtherLookups()
        val observer = QueuedMetricsObserver()
        source.subscribe(observer).use {
            // Robolectric models display density but does not derive maximum window bounds from qualifiers.
            val initial = observer.awaitPositive()
            assertEquals(FIXED_DENSITY_DPI, initial.densityDpi)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                assertEquals(CaptureMetrics(960, 720, FIXED_DENSITY_DPI), initial)
            }

            ShadowDisplayManager.changeDisplay(fixedDisplayId, CHANGED_FIXED_DISPLAY_QUALIFIERS)
            shadowOf(Looper.getMainLooper()).idle()

            val changed = observer.awaitPositive()
            assertEquals(CHANGED_DENSITY_DPI, changed.densityDpi)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                assertEquals(CaptureMetrics(1280, 960, CHANGED_DENSITY_DPI), changed)
            }

            displays.remove(fixedDisplayId)
            shadowOf(Looper.getMainLooper()).idle()
            observer.awaitUnavailable()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun fromDisplayRejectsARemovedDisplay() {
        val application: Application = RuntimeEnvironment.getApplication()
        val displayManager = checkNotNull(application.getSystemService(DisplayManager::class.java))
        val displayId = displays.add(FIXED_DISPLAY_QUALIFIERS)
        val display = checkNotNull(displayManager.getDisplay(displayId))

        displays.remove(displayId)

        check(!display.isValid) { "The removed display remained valid" }
        assertFailsWith<IllegalArgumentException> { CaptureMetricsSource.fromDisplay(application, display) }
    }

    private class SingleUseCallerContext(
        private val application: Context,
    ) : ContextWrapper(application) {
        @Volatile
        private var rejected = false

        override fun getApplicationContext(): Context {
            check(!rejected) { "caller context was consulted after normalization" }
            return application
        }

        override fun getSystemService(name: String): Any? {
            error("caller context service lookup must be normalized")
        }

        override fun createDisplayContext(display: Display): Context {
            error("caller context display lookup must be normalized")
        }

        override fun createWindowContext(display: Display, type: Int, options: Bundle?): Context {
            error("caller context window lookup must be normalized")
        }

        fun forbidFurtherLookups() {
            rejected = true
        }
    }

    private class QueuedMetricsObserver : CaptureMetricsSource.Observer {
        private val callbacks = LinkedBlockingQueue<Callback>()

        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            if (metrics == null) {
                callbacks.add(Callback.Unavailable)
            } else {
                callbacks.add(Callback.Available(metrics))
            }
        }

        override fun onComplete() {
            callbacks.add(Callback.Complete)
        }

        override fun onFailure(cause: Throwable) {
            callbacks.add(Callback.Failure(cause))
        }

        fun awaitUnavailable() {
            assertEquals(Callback.Unavailable, nextCallback())
        }

        fun awaitPositive(): CaptureMetrics = when (val callback = nextCallback()) {
            is Callback.Available -> callback.metrics
            else -> error("Expected available display metrics, got $callback")
        }

        private fun nextCallback(): Callback {
            val callback = checkNotNull(callbacks.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                "Timed out waiting for display metrics"
            }
            if (callback is Callback.Failure) throw AssertionError("Display observation failed", callback.cause)
            if (callback is Callback.Complete) error("Display observation completed unexpectedly")
            return callback
        }
    }

    private sealed interface Callback {
        data class Available(val metrics: CaptureMetrics) : Callback

        data class Failure(val cause: Throwable) : Callback

        data object Complete : Callback

        data object Unavailable : Callback
    }

    private companion object {
        const val DEFAULT_DISPLAY_QUALIFIERS = "w360dp-h640dp-mdpi"
        const val FIXED_DISPLAY_QUALIFIERS = "w640dp-h480dp-hdpi"
        const val CHANGED_FIXED_DISPLAY_QUALIFIERS = "w640dp-h480dp-xhdpi"
        const val DEFAULT_DENSITY_DPI = 160
        const val FIXED_DENSITY_DPI = 240
        const val CHANGED_DENSITY_DPI = 320
        const val TIMEOUT_SECONDS = 5L
    }
}
