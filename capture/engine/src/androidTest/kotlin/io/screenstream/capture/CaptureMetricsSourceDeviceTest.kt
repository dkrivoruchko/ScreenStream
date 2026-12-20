package io.screenstream.capture

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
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
import org.junit.runner.RunWith
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class CaptureMetricsSourceDeviceTest {
    /** Uses the documented framework reads as the oracle for a stable real Display. */
    @Test
    fun fixedDefaultDisplayPublishesFrameworkDimensionsAndDensity() {
        val context = applicationContext()
        val displayManager = checkNotNull(context.getSystemService(DisplayManager::class.java))
        val display = checkNotNull(displayManager.getDisplay(Display.DEFAULT_DISPLAY))
        val windowManager = referenceWindowManager(context, display)
        val expectedBeforeRefresh = readFrameworkMetrics(context, display, windowManager)
        val observer = QueuedMetricsObserver()
        CaptureMetricsSource.fromDisplay(context, display).subscribe(observer).use {
            val published = assertNotNull(observer.awaitMetrics("initial default-display metrics") { it != null })
            val expectedAfterRefresh = readFrameworkMetrics(context, display, windowManager)
            assertEquals(expectedBeforeRefresh, expectedAfterRefresh, "Display changed during the reference readings")
            assertEquals(expectedAfterRefresh, published)
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
    fun privateDisplayPublishesChangedDensityThenBecomesUnavailableOnRelease() {
        val context = applicationContext()
        withPrivateDisplay(context) { virtualDisplay, releaseDisplay ->
            val display = checkNotNull(virtualDisplay.display)
            val reference = PrivateDisplayReference(context, display)
            val observer = QueuedMetricsObserver()
            CaptureMetricsSource.fromDisplay(context, display).subscribe(observer).use {
                val initial = assertNotNull(observer.awaitMetrics("initial virtual-display metrics") { it != null })
                reference.assertMatches(initial, INITIAL_DENSITY_DPI)

                val beforeResize = observer.lastStartedSequence
                virtualDisplay.resize(DISPLAY_WIDTH_PX, DISPLAY_HEIGHT_PX, RESIZED_DENSITY_DPI)
                val resized = assertNotNull(observer.awaitMetrics("virtual-display metrics at the requested density", after = beforeResize) {
                    it?.densityDpi == RESIZED_DENSITY_DPI
                })
                reference.assertMatches(resized, RESIZED_DENSITY_DPI)

                // Include callbacks entering during release, but exclude earlier ones still being queued.
                val beforeRelease = observer.lastStartedSequence
                releaseDisplay()
                observer.awaitMetrics("unavailable metrics after display removal", after = beforeRelease) { it == null }
            }
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.S)
    fun closeReturnsDuringCallbackAndAnotherSubscriptionReceivesDensityChanges() {
        val context = applicationContext()
        withPrivateDisplay(context) { virtualDisplay, _ ->
            val display = checkNotNull(virtualDisplay.display)
            val reference = PrivateDisplayReference(context, display)
            val source = CaptureMetricsSource.fromDisplay(context, display)
            val survivor = QueuedMetricsObserver()
            source.subscribe(survivor).use {
                val initial = assertNotNull(survivor.awaitMetrics("initial metrics for the surviving subscription") { it != null })
                reference.assertMatches(initial, INITIAL_DENSITY_DPI)
                val heldObserver = HeldMetricsObserver()
                val handle = source.subscribe(heldObserver)
                val close = FutureTask<Unit> { handle.close() }
                val closer = Thread(close, "Metrics-Device-Close").apply { isDaemon = true }
                var closeStarted = false
                try {
                    assertEquals(initial, heldObserver.awaitEntry(), "First positive sample of the held subscription")
                    closer.start()
                    closeStarted = true
                    close.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    assertFalse(heldObserver.hasReturned, "Close waited for the held callback")
                } finally {
                    heldObserver.release()
                    if (closeStarted) {
                        closer.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS))
                        check(!closer.isAlive) { "Observation close did not return after callback release" }
                        heldObserver.awaitReturn()
                    } else {
                        handle.close()
                    }
                }

                val beforeResize = survivor.lastStartedSequence
                virtualDisplay.resize(DISPLAY_WIDTH_PX, DISPLAY_HEIGHT_PX, RESIZED_DENSITY_DPI)
                val resized = assertNotNull(survivor.awaitMetrics("updated metrics for the surviving subscription", after = beforeResize) {
                    it?.densityDpi == RESIZED_DENSITY_DPI
                })
                reference.assertMatches(resized, RESIZED_DENSITY_DPI)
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
                    released = true
                    display.release()
                }
            }
            try {
                exercise(display, releaseDisplay)
            } finally {
                releaseDisplay()
            }
        }
    }

    private inner class PrivateDisplayReference(private val context: Context, private val display: Display) {
        init {
            check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        }

        private val windowContext = context.createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION, null)
        private val windowManager = checkNotNull(windowContext.getSystemService(WindowManager::class.java))

        fun assertMatches(published: CaptureMetrics, densityDpi: Int) {
            // Keep the original sample even if a later callback corrects it. Maximum bounds may be smaller than the display.
            assertTrue(published.fitsDisplay(), "Published bounds exceed ${DISPLAY_WIDTH_PX}x$DISPLAY_HEIGHT_PX: $published")
            assertEquals(densityDpi, published.densityDpi, "Unexpected density in $published")

            // The reference window may still be receiving its initial configuration on API 31.
            // Only recheck the reference, never replace the published sample.
            val changes = LinkedBlockingQueue<Unit>()
            val callback = object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    changes.add(Unit)
                }

                @Suppress("OVERRIDE_DEPRECATION")
                override fun onLowMemory() = Unit
            }
            try {
                windowContext.registerComponentCallbacks(callback)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
                while (true) {
                    val reference = readFrameworkMetrics(context, display, windowManager)
                    if (reference.fitsDisplay() && reference.densityDpi == densityDpi) {
                        assertEquals(reference, published, "Private display at $densityDpi dpi")
                        return
                    }
                    val remaining = deadline - System.nanoTime()
                    check(remaining > 0 && changes.poll(remaining, TimeUnit.NANOSECONDS) != null) {
                        "Private display reference did not settle: reference=$reference, published=$published"
                    }
                }
            } finally {
                windowContext.unregisterComponentCallbacks(callback)
            }
        }

        private fun CaptureMetrics.fitsDisplay(): Boolean = widthPx <= DISPLAY_WIDTH_PX && heightPx <= DISPLAY_HEIGHT_PX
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

    private class HeldMetricsObserver : CaptureMetricsSource.Observer {
        private val entered = CompletableFuture<CaptureMetrics>()
        private val allowReturn = CountDownLatch(1)
        private val returned = CompletableFuture<Unit>()
        val hasReturned: Boolean get() = returned.isDone

        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            if (metrics == null || !entered.complete(metrics)) return
            try {
                check(allowReturn.await(TIMEOUT_SECONDS * 2, TimeUnit.SECONDS)) { "Held callback was not released" }
                returned.complete(Unit)
            } catch (cause: Throwable) {
                returned.completeExceptionally(cause)
            }
        }

        override fun onComplete() {
            entered.completeExceptionally(AssertionError("Subscription completed before a positive sample"))
        }

        override fun onFailure(cause: Throwable) {
            entered.completeExceptionally(cause)
        }

        fun awaitEntry(): CaptureMetrics = entered.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

        fun release() = allowReturn.countDown()

        fun awaitReturn() = returned.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private class QueuedMetricsObserver : CaptureMetricsSource.Observer {
        private sealed interface Event {
            class Metrics(val sequence: Long, val value: CaptureMetrics?) : Event
            class Failure(val cause: Throwable) : Event
            data object Complete : Event
        }

        private val events = LinkedBlockingQueue<Event>()
        private val publicationsStarted = AtomicLong()
        val lastStartedSequence: Long get() = publicationsStarted.get()

        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            val sequence = publicationsStarted.incrementAndGet()
            events.add(Event.Metrics(sequence, metrics))
        }

        override fun onComplete() {
            events.add(Event.Complete)
        }

        override fun onFailure(cause: Throwable) {
            events.add(Event.Failure(cause))
        }

        fun awaitMetrics(description: String, after: Long = 0, matches: (CaptureMetrics?) -> Boolean): CaptureMetrics? {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS)
            while (true) {
                val remainingNanos = deadline - System.nanoTime()
                check(remainingNanos > 0L) { "Timed out waiting for $description" }
                val event = checkNotNull(events.poll(remainingNanos, TimeUnit.NANOSECONDS)) {
                    "Timed out waiting for $description"
                }
                when (event) {
                    is Event.Metrics -> if (event.sequence > after && matches(event.value)) return event.value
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
