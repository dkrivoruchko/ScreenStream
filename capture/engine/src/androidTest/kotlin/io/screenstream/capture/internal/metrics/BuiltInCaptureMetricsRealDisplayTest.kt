package io.screenstream.capture.internal.metrics

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.WindowManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.testutil.QueuedNonInlineDispatcher
import org.junit.runner.RunWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Uses the device's real default Display as the fixed read target. The queued dispatcher gives the test explicit
 * control of refresh entry, including when close fences the initial refresh before entry.
 */
@RunWith(AndroidJUnit4::class)
internal class BuiltInCaptureMetricsRealDisplayTest {
    // Verification: MET-02
    @Test
    fun realDefaultDisplayPublishesFrameworkGeometryAndDensity() {
        val applicationContext = checkNotNull(
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext,
        )
        val displayManager = checkNotNull(applicationContext.getSystemService(DisplayManager::class.java))
        val display = checkNotNull(displayManager.getDisplay(Display.DEFAULT_DISPLAY))
        assertTrue(display.isValid)

        val windowManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val windowContext = applicationContext.createWindowContext(
                display,
                WindowManager.LayoutParams.TYPE_APPLICATION,
                null,
            )
            checkNotNull(windowContext.getSystemService(WindowManager::class.java))
        } else {
            null
        }
        val expectedBeforeRefresh = readFrameworkMetrics(applicationContext, display, windowManager)
        val dispatcher = QueuedNonInlineDispatcher()
        val observer = RecordingObserver()
        val handle = BuiltInCaptureMetricsSource
            .forFixedDisplay(applicationContext, display, dispatcher)
            .subscribe(observer)
        try {
            var completedTaskCount = 0
            while ((observer.publications.none { it != null }) && observer.failures.isEmpty()) {
                check(completedTaskCount < MAX_COMPLETED_TASKS) {
                    "Real-display Metrics did not produce a positive tuple or failure within the accepted-work bound"
                }
                check(dispatcher.hasPendingWork()) {
                    "Real-display Metrics had no accepted work before producing a positive tuple or failure"
                }
                dispatcher.runNext()
                completedTaskCount += 1
            }
            observer.failures.singleOrNull()?.let { failure ->
                throw AssertionError("Real-display Metrics failed before producing a positive tuple", failure)
            }
            val published = assertNotNull(
                observer.publications.lastOrNull { it != null },
                "Expected a positive tuple from real-display Metrics",
            )
            val expectedAfterRefresh = readFrameworkMetrics(applicationContext, display, windowManager)
            assertEquals(expectedBeforeRefresh, expectedAfterRefresh, "Display changed during the reference readings")
            assertEquals(expectedAfterRefresh, published)
            assertEquals(emptyList(), observer.failures)
            assertEquals(0, observer.completionCount)
        } finally {
            handle.close()
            dispatcher.drain()
        }
    }

    // Verification: MET-02
    @Test
    fun closeBeforeInitialRefreshSuppressesMetricsPublication() {
        val applicationContext = checkNotNull(
            InstrumentationRegistry.getInstrumentation().targetContext.applicationContext,
        )
        val displayManager = checkNotNull(applicationContext.getSystemService(DisplayManager::class.java))
        val display = checkNotNull(displayManager.getDisplay(Display.DEFAULT_DISPLAY))
        assertTrue(display.isValid)

        val dispatcher = QueuedNonInlineDispatcher()
        val observer = RecordingObserver()
        val handle = BuiltInCaptureMetricsSource
            .forFixedDisplay(applicationContext, display, dispatcher)
            .subscribe(observer)
        try {
            assertTrue(dispatcher.hasPendingWork())
            assertEquals(emptyList(), observer.publications)
            handle.close()
            handle.close()
            dispatcher.runNext()
            assertEquals(emptyList(), observer.publications)
            assertEquals(emptyList(), observer.failures)
            assertEquals(0, observer.completionCount)
            assertFalse(dispatcher.hasPendingWork())
        } finally {
            handle.close()
            dispatcher.drain()
        }
    }

    @Suppress("DEPRECATION")
    private fun readFrameworkMetrics(
        applicationContext: Context,
        display: Display,
        windowManager: WindowManager?,
    ): CaptureMetrics {
        val size = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val bounds = checkNotNull(windowManager).maximumWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            Point().also(display::getRealSize)
        }
        val densityDpi = applicationContext.createDisplayContext(display).resources.configuration.densityDpi
        return CaptureMetrics(size.x, size.y, densityDpi)
    }

    private class RecordingObserver : CaptureMetricsSource.Observer {
        val publications: MutableList<CaptureMetrics?> = ArrayList()
        val failures: MutableList<Throwable> = ArrayList()
        var completionCount: Int = 0

        override fun onMetricsChanged(metrics: CaptureMetrics?) {
            publications.add(metrics)
        }

        override fun onComplete() {
            completionCount += 1
        }

        override fun onFailure(cause: Throwable) {
            failures.add(cause)
        }
    }

    private companion object {
        const val MAX_COMPLETED_TASKS = 16
    }
}
