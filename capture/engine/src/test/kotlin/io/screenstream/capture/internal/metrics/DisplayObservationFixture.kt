package io.screenstream.capture.internal.metrics

import android.app.Application
import android.hardware.display.DisplayManager
import android.view.Display
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowDisplayManager

internal const val DISPLAY_QUALIFIERS = "w640dp-h480dp-mdpi"
internal const val DENSITY_CHANGED_QUALIFIERS = "w640dp-h480dp-hdpi"
internal const val REPLACEMENT_DISPLAY_QUALIFIERS = "w320dp-h240dp-hdpi"

internal class DisplayObservationFixture(
    dispatcher: ControlledNonInlineDispatcher,
    displays: SimulatedDisplays,
    useDefaultDisplay: Boolean = false,
) {
    val application: Application = RuntimeEnvironment.getApplication()
    val displayManager: DisplayManager =
        checkNotNull(application.getSystemService(DisplayManager::class.java))
    val displayId: Int = if (useDefaultDisplay) {
        Display.DEFAULT_DISPLAY
    } else {
        displays.add(DISPLAY_QUALIFIERS)
    }
    val display: Display = checkNotNull(displayManager.getDisplay(displayId))
    val platform = ScriptedDisplayPlatform()
    val source: DisplayMetricsSource = DisplayMetricsSource.forFixedDisplay(
        context = application,
        display = display,
        workerDispatcher = dispatcher,
        platform = platform,
    )
}

internal class SimulatedDisplays : ExternalResource() {
    private val ids = mutableSetOf<Int>()

    fun add(qualifiers: String): Int = ShadowDisplayManager.addDisplay(qualifiers).also { ids += it }

    fun remove(id: Int) {
        ShadowDisplayManager.removeDisplay(id)
        ids.remove(id)
    }

    override fun after() {
        ids.forEach(ShadowDisplayManager::removeDisplay)
    }
}
