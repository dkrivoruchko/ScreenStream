package io.screenstream.mjpeg.ui.settings.webpage

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.closeTestModal
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamNamePlacementTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val initial = WebPageSettings(
        titleLayout = WebPageSettings.BlockLayout(WebPageSettings.Edge.Top, WebPageSettings.Presentation.Overlay, autoHide = true),
        controlsLayout = WebPageSettings.BlockLayout(WebPageSettings.Edge.Bottom, WebPageSettings.Presentation.Overlay, autoHide = true),
    )
    private val edits = mutableListOf<WebPageSettings.() -> WebPageSettings>()

    @Test
    fun barHidesAutoHideSwitchAndReturningToOverlayRestoresTheDraft() {
        openPlacement()
        val autoHide = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_web_auto_hide_on))
        autoHide.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertIsOn()
            .performScrollTo().performClick()
        autoHide.assertIsOff()
        select(R.string.mjpeg_pref_web_presentation_bar)
        autoHide.assertDoesNotExist()
        select(R.string.mjpeg_pref_web_presentation_overlay)
        autoHide.assertIsOff().performScrollTo().performClick()
        autoHide.assertIsOn()
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    @Test
    fun movingTitlePreservesConcurrentLayoutChanges() {
        openPlacement()
        select(R.string.mjpeg_pref_web_position_bottom)
        compose.closeTestModal()

        val latest = initial.copy(
            titleLayout = initial.titleLayout.copy(presentation = WebPageSettings.Presentation.Bar, autoHide = false),
            controlsLayout = WebPageSettings.BlockLayout(WebPageSettings.Edge.Top, WebPageSettings.Presentation.Bar, autoHide = false),
        )
        val expected = latest.copy(titleLayout = latest.titleLayout.copy(position = WebPageSettings.Edge.Bottom))
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(latest)) }
    }

    @Test
    fun movingControlsPreservesNewTitleAndOtherControlProperties() {
        compose.setContent {
            MjpegTestTheme { ControlsPlacementSettingItem(initial.controlsLayout) { edits += it } }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_web_controls_placement)).performClick()
        select(R.string.mjpeg_pref_web_position_top)
        compose.closeTestModal()

        val latest = initial.copy(
            titleLayout = initial.titleLayout.copy(position = WebPageSettings.Edge.Bottom),
            controlsLayout = initial.controlsLayout.copy(presentation = WebPageSettings.Presentation.Bar, autoHide = false),
        )
        val expected = latest.copy(controlsLayout = latest.controlsLayout.copy(position = WebPageSettings.Edge.Top))
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(latest)) }
    }

    @Test
    fun changingPresentationAndAutoHidePreservesLatestPosition() {
        openPlacement()
        select(R.string.mjpeg_pref_web_auto_hide_on)
        select(R.string.mjpeg_pref_web_presentation_bar)
        compose.closeTestModal()

        val latest = initial.copy(titleLayout = initial.titleLayout.copy(position = WebPageSettings.Edge.Bottom))
        val expected = latest.copy(
            titleLayout = latest.titleLayout.copy(presentation = WebPageSettings.Presentation.Bar, autoHide = false),
        )
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(latest)) }
    }

    private fun openPlacement() {
        compose.setContent {
            MjpegTestTheme { StreamNamePlacementSettingItem(initial.titleLayout) { edits += it } }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_web_stream_name_placement)).performClick()
    }

    private fun select(resource: Int) = compose.onNodeWithText(compose.activity.getString(resource)).performScrollTo().performClick()
}
