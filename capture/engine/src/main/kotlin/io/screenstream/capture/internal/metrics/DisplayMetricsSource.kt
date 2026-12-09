package io.screenstream.capture.internal.metrics

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import io.screenstream.capture.CaptureMetricsSource
import io.screenstream.capture.internal.runtime.NonInlineDispatcher
import java.lang.AutoCloseable

/**
 * Reusable display selection backed by an application context. Each public subscription owns its own listeners,
 * refresh state, and close outcome. A fixed selection samples through the exact supplied Display object.
 * A default selection resolves the current object for the default display ID.
 */
internal class DisplayMetricsSource private constructor(
    internal val applicationContext: Context,
    internal val displayManager: DisplayManager,
    internal val fixedDisplay: Display?,
    internal val selectedDisplayId: Int,
    internal val platform: DisplayMetricsPlatform,
    private val workerDispatcher: NonInlineDispatcher,
) : CaptureMetricsSource {

    override fun subscribe(observer: CaptureMetricsSource.Observer): AutoCloseable =
        DisplayMetricsObservation.subscribe(this, observer, workerDispatcher)

    internal fun resolveSelectedDisplay(): Display? =
        fixedDisplay ?: platform.getDisplay(displayManager, Display.DEFAULT_DISPLAY)

    internal fun isValidForSelection(display: Display): Boolean {
        // A same-ID association does not replace the caller's fixed sampling target.
        if ((fixedDisplay != null) && (display !== fixedDisplay)) return false
        if ((platform.displayId(display) != selectedDisplayId) || !platform.isValid(display)) return false
        val associatedDisplay = platform.getDisplay(displayManager, selectedDisplayId) ?: return false
        return (platform.displayId(associatedDisplay) == selectedDisplayId) && platform.isValid(associatedDisplay)
    }

    internal companion object {
        internal fun forFixedDisplay(
            context: Context,
            display: Display,
            workerDispatcher: NonInlineDispatcher,
            platform: DisplayMetricsPlatform = AndroidDisplayMetricsPlatform,
        ): DisplayMetricsSource {
            val applicationContext = requireApplicationContext(context)
            val displayManager = requireDisplayManager(applicationContext)
            val displayId = platform.displayId(display)
            require(platform.isValid(display)) { "display must be valid" }
            val associatedDisplay = platform.getDisplay(displayManager, displayId)
            require((associatedDisplay != null) && (platform.displayId(associatedDisplay) == displayId) && platform.isValid(associatedDisplay)) {
                "display must be associated with the application DisplayManager"
            }
            return DisplayMetricsSource(
                applicationContext = applicationContext,
                displayManager = displayManager,
                fixedDisplay = display,
                selectedDisplayId = displayId,
                platform = platform,
                workerDispatcher = workerDispatcher,
            )
        }

        internal fun forDefaultDisplay(
            context: Context,
            workerDispatcher: NonInlineDispatcher,
            platform: DisplayMetricsPlatform = AndroidDisplayMetricsPlatform,
        ): DisplayMetricsSource {
            val applicationContext = requireApplicationContext(context)
            val displayManager = requireDisplayManager(applicationContext)
            return DisplayMetricsSource(
                applicationContext = applicationContext,
                displayManager = displayManager,
                fixedDisplay = null,
                selectedDisplayId = Display.DEFAULT_DISPLAY,
                platform = platform,
                workerDispatcher = workerDispatcher,
            )
        }

        private fun requireApplicationContext(context: Context): Context =
            requireNotNull(context.applicationContext) { "context.applicationContext must be available" }

        private fun requireDisplayManager(applicationContext: Context): DisplayManager =
            requireNotNull(applicationContext.getSystemService(DisplayManager::class.java)) { "DisplayManager must be available" }
    }
}
