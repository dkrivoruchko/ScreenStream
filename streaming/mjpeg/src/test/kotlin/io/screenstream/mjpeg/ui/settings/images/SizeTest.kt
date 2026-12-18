package io.screenstream.mjpeg.ui.settings.images

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.window.layout.WindowMetricsCalculator
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class SizeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val initial = ImageSettings(
        outputSelection = ImageSettings.OutputSelection.Scale,
        scalePercent = 75.0,
        targetSize = OutputSize.TargetSize(320, 240, OutputSize.ContentMode.Stretch),
    )
    private val edits = mutableListOf<ImageSettings.() -> ImageSettings>()

    @Test
    fun savingScalePreservesLatestTarget() {
        showSize()
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().performTextReplacement("640")
        height().performTextReplacement("360")
        stretch().performScrollTo().performClick()
        selectMode(R.string.mjpeg_pref_image_size_scale)
        scale().performTextReplacement("62.5")
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().assertTextContains("640")
        height().assertTextContains("360")
        stretch().assertIsOff()
        selectMode(R.string.mjpeg_pref_image_size_scale)
        scale().assertTextContains("62.5")
        compose.closeTestModal()

        val latest = initial.copy(
            outputSelection = ImageSettings.OutputSelection.TargetSize,
            targetSize = OutputSize.TargetSize(800, 600, OutputSize.ContentMode.Stretch),
            rotation = Rotation.Degrees90,
            jpegQuality = 43,
        )
        val expected = latest.copy(outputSelection = ImageSettings.OutputSelection.Scale, scalePercent = 62.5)
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(latest)) }
    }

    @Test
    fun estimateWarnsOnlyWhenStretchEnlargesTheCroppedAndRotatedImage() {
        val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(compose.activity).bounds
        showSize(
            initial.copy(
                cropEnabled = true,
                cropInsets = CropInsetsPx(left = 0, top = 0, right = bounds.width() - 80, bottom = bounds.height() - 120),
                rotation = Rotation.Degrees90,
                outputSelection = ImageSettings.OutputSelection.TargetSize,
                targetSize = OutputSize.TargetSize(180, 80, OutputSize.ContentMode.AspectFit),
            ),
        )

        // The row behind the editor also shows the saved target dimensions.
        val inEditor = hasAnyAncestor(isDialog())
        val warning = compose.onNode(inEditor and hasText(text(R.string.mjpeg_pref_image_size_enlargement_warning)))
        val fitted = compose.activity.getString(R.string.mjpeg_pref_image_size_value, 120, 80)
        val stretched = compose.activity.getString(R.string.mjpeg_pref_image_size_value, 180, 80)
        compose.onNode(inEditor and hasText(fitted)).assertExists()
        warning.assertDoesNotExist()

        stretch().performScrollTo().performClick()
        compose.onNode(inEditor and hasText(stretched)).assertExists()
        warning.assertExists()
    }

    @Test
    fun incompleteTargetIsDiscarded() {
        showSize()
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().performTextReplacement("")
        height().performTextReplacement("360")
        width().assert(fieldError(R.string.mjpeg_pref_image_size_dimension_error))
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        openEditor()
        scale().assertTextContains("75")
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().assertTextContains("320")
        height().assertTextContains("240")
        stretch().assertIsOn()
    }

    @Test
    fun savingTargetPreservesLatestScale() {
        showSize()
        scale().performTextReplacement("99")
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().performTextReplacement("640")
        height().performTextReplacement("360")
        stretch().performScrollTo().performClick()
        compose.closeTestModal()

        assertTarget(640, 360, OutputSize.ContentMode.AspectFit)
    }

    @Test
    fun targetAcceptsTheMaximumDimensionAfterCorrection() {
        showSize()
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().performTextReplacement("8193")
        width().assert(fieldError(R.string.mjpeg_pref_image_size_dimension_error))
        width().performTextReplacement("8192")
        compose.closeTestModal()
        assertTarget(8192, 240, OutputSize.ContentMode.Stretch)
    }

    @Test
    fun unchangedScaleKeepsStoredPrecision() {
        showSize(initial.copy(scalePercent = 62.345))
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    @Test
    fun scaleRejectsValuesAboveMaximumAndAcceptsBothLimits() {
        showSize()
        scale().performTextReplacement("200.01")
        scale().assertTextContains("200.01").assert(fieldError(R.string.mjpeg_pref_image_size_scale_error))
        scale().performTextReplacement("200")
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(200.0, edits.single().invoke(initial).scalePercent) }

        openEditor()
        scale().performTextReplacement("0.01")
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(listOf(200.0, 0.01), edits.map { it(initial).scalePercent }) }
    }

    private fun showSize(image: ImageSettings = initial) {
        compose.setContent {
            MjpegTestTheme { SizeSettingItem(image) { edits += it } }
        }
        openEditor()
    }

    private fun assertTarget(width: Int, height: Int, mode: OutputSize.ContentMode) {
        val latest = initial.copy(scalePercent = 43.5, rotation = Rotation.Degrees90, jpegQuality = 42)
        val expected = latest.copy(
            outputSelection = ImageSettings.OutputSelection.TargetSize,
            targetSize = OutputSize.TargetSize(width, height, mode),
        )
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(latest)) }
    }

    private fun field(label: Int): SemanticsNodeInteraction {
        val name = text(label)
        return compose.onNode(hasSetTextAction() and (hasText(name) or SemanticsMatcher.expectValue(SemanticsProperties.HintText, name)))
    }

    private fun openEditor() = compose.onNodeWithText(text(R.string.mjpeg_pref_image_size)).performClick()
    private fun selectMode(resource: Int) = compose.onNodeWithText(text(resource)).performScrollTo().performClick()
    private fun width() = field(R.string.mjpeg_pref_image_size_width_label)
    private fun height() = field(R.string.mjpeg_pref_image_size_height_label)
    private fun scale() = field(R.string.mjpeg_pref_image_size_scale_label)
    private fun stretch() = compose.onNodeWithText(text(R.string.mjpeg_pref_image_size_stretch))
    private fun fieldError(resource: Int) = SemanticsMatcher.expectValue(SemanticsProperties.Error, text(resource))
    private fun text(resource: Int): String = compose.activity.getString(resource)
}
