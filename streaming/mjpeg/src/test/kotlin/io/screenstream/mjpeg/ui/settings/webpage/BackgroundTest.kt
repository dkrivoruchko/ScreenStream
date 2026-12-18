package io.screenstream.mjpeg.ui.settings.webpage

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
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
internal class BackgroundTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val edits = mutableListOf<WebPageSettings.() -> WebPageSettings>()

    @Test
    fun restoringOpeningColorWithDifferentHexCaseDoesNotSave() {
        openBackground("#ABCDEF")
        hexField().performTextReplacement("112233")
        assertPreview("#112233")
        hexField().performTextReplacement("abcdef")
        assertPreview("#ABCDEF")
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    @Test
    fun hexSliderAndPaletteUpdateTheSameColor() {
        openBackground()
        hexField().performTextReplacement("1122aa")
        assertPreview("#1122AA")
        assertChannels(17, 34, 170)

        setChannel(R.string.mjpeg_pref_web_background_red, 187)
        hexField().assertTextContains("BB22AA")
        assertPreview("#BB22AA")
        setChannel(R.string.mjpeg_pref_web_background_green, 51)
        hexField().assertTextContains("BB33AA")
        setChannel(R.string.mjpeg_pref_web_background_blue, 68)
        hexField().assertTextContains("BB3344")
        assertPreview("#BB3344")
        assertChannels(187, 51, 68)

        compose.onNodeWithContentDescription(text(R.string.mjpeg_pref_web_background_color_option, "#03A9F4"))
            .performScrollTo().performClick().assertIsSelected()
        hexField().assertTextContains("03A9F4")
        assertPreview("#03A9F4")
        assertChannels(3, 169, 244)
        compose.closeTestModal()

        val latest = WebPageSettings(title = "Updated title")
        compose.runOnIdle { assertEquals(latest.copy(background = "#03A9F4"), edits.single().invoke(latest)) }
    }

    @Test
    fun invalidHexRetainsPreviewButDoesNotSave() {
        openBackground()
        hexField().performTextReplacement("aabbcc")
        assertPreview("#AABBCC")
        for (invalid in listOf("aabbcG", "aab")) {
            hexField().performTextReplacement(invalid)
            hexField().assert(
                SemanticsMatcher.expectValue(SemanticsProperties.Error, text(R.string.mjpeg_pref_web_background_hex_error)),
            )
            assertPreview("#AABBCC")
        }
        assertChannels(170, 187, 204)
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    private fun openBackground(background: String = "#101418") {
        compose.setContent {
            MjpegTestTheme { BackgroundSettingItem(background) { edits += it } }
        }
        compose.onNodeWithText(text(R.string.mjpeg_pref_web_background)).performClick()
    }

    private fun setChannel(resource: Int, value: Int) {
        channelSlider(resource).performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { setProgress ->
            assertTrue(setProgress(value.toFloat()))
        }
    }

    private fun assertPreview(color: String) {
        compose.onNodeWithContentDescription(text(R.string.mjpeg_pref_web_background_color_preview, color)).assertExists()
    }

    private fun assertChannels(red: Int, green: Int, blue: Int) {
        for ((resource, expected) in listOf(
            R.string.mjpeg_pref_web_background_red to red,
            R.string.mjpeg_pref_web_background_green to green,
            R.string.mjpeg_pref_web_background_blue to blue,
        )) {
            channelSlider(resource).assert(SemanticsMatcher("Channel progress is $expected") { node ->
                node.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current == expected.toFloat()
            })
        }
    }

    private fun hexField() = compose.onNodeWithText(text(R.string.mjpeg_pref_web_background_hex_label))
    private fun channelSlider(resource: Int) = compose.onNodeWithContentDescription(text(resource))
    private fun text(resource: Int, vararg arguments: Any): String = compose.activity.getString(resource, *arguments)
}
