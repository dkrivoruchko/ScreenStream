package io.screenstream.mjpeg.ui.settings.images

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.capture.FrameRate
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-rDE")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class FrameRateTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val edits = mutableListOf<ImageSettings.() -> ImageSettings>()

    @Test
    fun intervalAndFpsDraftsSurviveSwitches() {
        showRate(FrameRate.Auto)
        selectMode(R.string.mjpeg_pref_image_rate_fps)
        fpsField().performTextReplacement("17")
        selectMode(R.string.mjpeg_pref_image_rate_interval)
        intervalField().assertTextContains("1").performTextReplacement("1.25")
        intervalField().assertTextContains("1,25")
        // A truncated paste must be distinguishable from a rejected paste.
        intervalField().performTextReplacement("2,351")
        intervalField().assertTextContains("1,25")
        selectMode(R.string.mjpeg_pref_image_rate_fps)
        fpsField().assertTextContains("17")
        selectMode(R.string.mjpeg_pref_image_rate_interval)
        intervalField().assertTextContains("1,25")
        compose.closeTestModal()

        assertSavedRate(FrameRate.SamplingInterval(1250.milliseconds))
    }

    @Test
    fun manualFpsRejectsOutOfRangeValuesAndSavesTheCorrectedLimit() {
        showRate(FrameRate.Auto)
        selectMode(R.string.mjpeg_pref_image_rate_fps)
        fpsField().assertTextContains("30")
        for (input in listOf("0", "121")) {
            fpsField().performTextReplacement(input)
            fpsField().assertTextContains(input).assert(
                SemanticsMatcher.expectValue(SemanticsProperties.Error, text(R.string.mjpeg_pref_image_rate_fps_error)),
            )
        }
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        for (limit in listOf(1, 120)) {
            openEditor()
            selectMode(R.string.mjpeg_pref_image_rate_fps)
            fpsField().performTextReplacement(limit.toString())
            compose.closeTestModal()
            assertSavedRate(FrameRate.MaxFps(limit))
            compose.runOnIdle { edits.clear() }
        }
    }

    @Test
    fun invalidIntervalBlocksOnlyItsOwnMode() {
        showRate(FrameRate.MaxFps(17))
        selectMode(R.string.mjpeg_pref_image_rate_interval)
        assertIntervalError(",")
        assertIntervalError("")
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        openEditor()
        fpsField().assertTextContains("17")
        selectMode(R.string.mjpeg_pref_image_rate_interval)
        intervalField().performTextReplacement("")
        val automatic = compose.activity.getString(R.string.mjpeg_pref_default_option, text(R.string.mjpeg_pref_value_automatic))
        compose.onNodeWithText(automatic).performScrollTo().performClick()
        compose.closeTestModal()

        assertSavedRate(FrameRate.Auto)
    }

    @Test
    fun intervalRangeIsCheckedAfterInput() {
        showRate(FrameRate.SamplingInterval(2.seconds))
        assertIntervalError("0,99")
        assertIntervalError("3600,01")
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        for (intervalSeconds in listOf(1, 3600)) {
            openEditor()
            intervalField().performTextReplacement("$intervalSeconds,00")
            compose.closeTestModal()
            assertSavedRate(FrameRate.SamplingInterval(intervalSeconds.seconds))
            compose.runOnIdle { edits.clear() }
        }
    }

    @Test
    fun unchangedIntervalKeepsStoredPrecision() {
        showRate(FrameRate.SamplingInterval(1234.milliseconds))
        intervalField().assertTextContains("1,23")
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    private fun showRate(rate: FrameRate) {
        compose.setContent {
            MjpegTestTheme { FrameRateSettingItem(rate) { edits += it } }
        }
        openEditor()
    }

    private fun assertIntervalError(input: String) {
        intervalField().performTextReplacement(input)
        intervalField().assertTextContains(input).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.Error, text(R.string.mjpeg_pref_image_rate_interval_error)),
        )
    }

    private fun assertSavedRate(expected: FrameRate) {
        val latest = ImageSettings(frameRate = FrameRate.MaxFps(17), jpegQuality = 43)
        compose.runOnIdle { assertEquals(latest.copy(frameRate = expected), edits.single().invoke(latest)) }
    }

    private fun openEditor() = compose.onNodeWithText(text(R.string.mjpeg_pref_image_rate)).performClick()
    private fun selectMode(resource: Int) = compose.onNodeWithText(text(resource)).performScrollTo().performClick()
    private fun fpsField() = compose.onNodeWithText(text(R.string.mjpeg_pref_image_rate_fps_label))
    private fun intervalField() = compose.onNodeWithText(text(R.string.mjpeg_pref_image_rate_interval_label))
    private fun text(resource: Int): String = compose.activity.getString(resource)
}
