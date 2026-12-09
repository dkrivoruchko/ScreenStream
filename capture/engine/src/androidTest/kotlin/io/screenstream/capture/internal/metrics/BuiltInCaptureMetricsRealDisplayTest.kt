package io.screenstream.capture.internal.metrics

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.runner.RunWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class BuiltInCaptureMetricsRealDisplayTest {
    /** Uses the documented framework reads as the oracle for a stable real Display. */
    // Verification: MET-02
    @Test
    fun realDefaultDisplayPublishesFrameworkGeometryAndDensity() {
        val context = applicationContext()
        val displayManager = checkNotNull(context.getSystemService(DisplayManager::class.java))
        val display = checkNotNull(displayManager.getDisplay(Display.DEFAULT_DISPLAY))
        val windowManager = referenceWindowManager(context, display)
        val expectedBeforeRefresh = readFrameworkMetrics(context, display, windowManager)
        val observer = RecordingObserver()
        CaptureMetricsSource.fromDisplay(context, display).subscribe(observer).use {
            val published = assertNotNull(observer.awaitMetrics("initial default-display metrics") { it != null })
            val expectedAfterRefresh = readFrameworkMetrics(context, display, windowManager)
            check(expectedBeforeRefresh == expectedAfterRefresh) { "Display changed during the reference readings" }
            assertEquals(expectedAfterRefresh, published)
        }
    }

    // Verification: MET-02
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
    fun ownedDisplayResizeAndRemovalReachObserver() {
        val context = applicationContext()
        withPrivateDisplay(context) { virtualDisplay, releaseDisplay ->
            val display = checkNotNull(virtualDisplay.display)
            val windowManager = referenceWindowManager(context, display)
            val observer = RecordingObserver()
            CaptureMetricsSource.fromDisplay(context, display).subscribe(observer).use {
                val initial = assertNotNull(observer.awaitMetrics("initial virtual-display metrics") { it != null })
                assertEquals(INITIAL_DENSITY_DPI, initial.densityDpi)

                virtualDisplay.resize(DISPLAY_WIDTH_PX, DISPLAY_HEIGHT_PX, RESIZED_DENSITY_DPI)
                val resized = assertNotNull(observer.awaitMetrics("virtual-display metrics at the requested density") {
                    it?.densityDpi == RESIZED_DENSITY_DPI
                })
                assertEquals(readFrameworkMetrics(context, display, windowManager), resized)

                releaseDisplay()
                observer.awaitMetrics("unavailable metrics after display removal") { it == null }
            }
        }
    }

    // Verification: MET-02
    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
    fun closingOneRealObservationDoesNotBlockOrStopAnother() {
        val context = applicationContext()
        withPrivateDisplay(context) { virtualDisplay, _ ->
            val source = CaptureMetricsSource.fromDisplay(context, checkNotNull(virtualDisplay.display))
            val survivor = RecordingObserver()
            source.subscribe(survivor).use {
                survivor.awaitMetrics("initial metrics for the surviving subscription") {
                    it?.densityDpi == INITIAL_DENSITY_DPI
                }
                val observerEntered = CountDownLatch(1)
                val allowObserverReturn = CountDownLatch(1)
                val observerReturned = CountDownLatch(1)
                val heldObserver = RecordingObserver { metrics ->
                    if (metrics != null) {
                        observerEntered.countDown()
                        try {
                            check(allowObserverReturn.await(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS)) {
                                "The held observer was not released"
                            }
                        } finally {
                            observerReturned.countDown()
                        }
                    }
                }
                source.subscribe(heldObserver).use { handle ->
                    try {
                        assertTrue(observerEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        val close = FutureTask<Unit> { handle.close() }
                        Thread(close, "Metrics-Device-Close").apply { isDaemon = true }.start()
                        close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        assertFalse(observerReturned.await(0, TimeUnit.NANOSECONDS))
                    } finally {
                        allowObserverReturn.countDown()
                    }
                }

                virtualDisplay.resize(DISPLAY_WIDTH_PX, DISPLAY_HEIGHT_PX, RESIZED_DENSITY_DPI)
                survivor.awaitMetrics("updated metrics for the surviving subscription") {
                    it?.densityDpi == RESIZED_DENSITY_DPI
                }
            }
        }
    }

    private fun applicationContext(): Context =
        checkNotNull(InstrumentationRegistry.getInstrumentation().targetContext.applicationContext)

    private fun withPrivateDisplay(context: Context, exercise: (VirtualDisplay, () -> Unit) -> Unit) {
        val manager = checkNotNull(context.getSystemService(DisplayManager::class.java))
        ImageReader.newInstance(DISPLAY_WIDTH_PX, DISPLAY_HEIGHT_PX, PixelFormat.RGBA_8888, 2).use { reader ->
            val display = checkNotNull(
                manager.createVirtualDisplay(
                    "ScreenStream Metrics test",
                    DISPLAY_WIDTH_PX,
                    DISPLAY_HEIGHT_PX,
                    INITIAL_DENSITY_DPI,
                    reader.surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                ),
            ) { "Could not create the private virtual display" }
            var released = false
            val releaseDisplay = {
                if (!released) {
                    display.release()
                    released = true
                }
            }
            try {
                exercise(display, releaseDisplay)
            } finally {
                releaseDisplay()
            }
        }
    }

    private fun referenceWindowManager(context: Context, display: Display): WindowManager? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val windowContext = context.createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION, null)
        return checkNotNull(windowContext.getSystemService(WindowManager::class.java))
    }

    @Suppress("DEPRECATION")
    private fun readFrameworkMetrics(
        applicationContext: Context,
        display: Display,
        windowManager: WindowManager?,
    ): CaptureMetrics {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            val metrics = DisplayMetrics()
            display.getRealMetrics(metrics)
            return CaptureMetrics(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
        val bounds = checkNotNull(windowManager).maximumWindowMetrics.bounds
        val densityDpi = applicationContext.createDisplayContext(display).resources.configuration.densityDpi
        return CaptureMetrics(bounds.width(), bounds.height(), densityDpi)
    }

    private class RecordingObserver(
        private val onPublication: (CaptureMetrics?) -> Unit = {},
    ) : CaptureMetricsSource.Observer {
        private sealed interface Event {
            class Metrics(val value: CaptureMetrics?) : Event
            class Failure(val cause: Throwable) : Event
            data object Complete : Event
        }

        private val events = LinkedBlockingQueue<Event>()

        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            onPublication(metrics)
            events.add(Event.Metrics(metrics))
        }

        override fun onComplete() {
            events.add(Event.Complete)
        }

        override fun onFailure(cause: Throwable) {
            events.add(Event.Failure(cause))
        }

        fun awaitMetrics(description: String, matches: (CaptureMetrics?) -> Boolean): CaptureMetrics? {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
            while (true) {
                val remainingNanos = deadline - System.nanoTime()
                check(remainingNanos > 0L) { "Timed out waiting for $description" }
                val event = checkNotNull(events.poll(remainingNanos, TimeUnit.NANOSECONDS)) {
                    "Timed out waiting for $description"
                }
                when (event) {
                    is Event.Metrics -> if (matches(event.value)) return event.value
                    is Event.Failure -> throw AssertionError("Metrics failed while waiting for $description", event.cause)
                    Event.Complete -> error("Metrics completed while waiting for $description")
                }
            }
        }
    }

    private companion object {
        const val DISPLAY_WIDTH_PX = 640
        const val DISPLAY_HEIGHT_PX = 480
        const val INITIAL_DENSITY_DPI = 160
        const val RESIZED_DENSITY_DPI = 240
        const val TIMEOUT_SECONDS = 5L
    }
}
