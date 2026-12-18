package io.screenstream.mjpeg.ui.settings.images

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.LayoutDirection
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    private val fullHd = initial.copy(
        outputSelection = ImageSettings.OutputSelection.TargetSize,
        targetSize = OutputSize.TargetSize(1920, 1080, OutputSize.ContentMode.Stretch),
    )
    private val edits = mutableListOf<ImageSettings.() -> ImageSettings>()

    @Test
    @Config(qualifiers = "ru-w320dp")
    fun largeFontShowsCompleteSourceAndTargetDimensions() = withLargeFont {
        val screen = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(compose.activity).bounds
        showSize(fullHd)
        assertSummaryFits(screen.width(), screen.height())
        assertEquals(2f, assertSummaryFits(1920, 1080).layoutInput.density.fontScale)
        width().performTextReplacement("8192")
        height().performTextReplacement("8192")
        assertSummaryFits(8192, 8192)
        width().performTextReplacement("")
        assertSummaryFits(text(R.string.mjpeg_pref_image_size_estimate_unavailable))
    }

    @Test
    fun ordinarySizeSummariesFitOnOneLine() {
        val screen = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(compose.activity).bounds
        showSize(fullHd)
        assertEquals(1, assertSummaryFits(screen.width(), screen.height()).lineCount)
        assertEquals(1, assertSummaryFits(1920, 1080).lineCount)
    }

    private fun assertSummaryFits(width: Int, height: Int): TextLayoutResult =
        assertSummaryFits(compose.activity.getString(R.string.mjpeg_pref_image_size_value, width, height))

    private fun assertSummaryFits(value: String): TextLayoutResult {
        val node = compose.onNode(hasAnyAncestor(isDialog()) and hasText(value)).performScrollTo()
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(results)) }
        val layout = results.single()
        assertFalse(layout.hasVisualOverflow, "Clipped value: $value in ${layout.size}")
        val visible = node.fetchSemanticsNode().boundsInRoot
        assertTrue(visible.width >= layout.size.width && visible.height >= layout.size.height, "Partly hidden value: $value")
        return layout
    }

    @Test
    fun rtlKeepsWidthBeforeHeightInRowAndEditor() = assertRtlDimensions()

    @Test
    @Config(qualifiers = "ar-rEG")
    fun arabicIndicDigitsKeepWidthBeforeHeightInRowAndEditor() = assertRtlDimensions(expectArabicDigits = true)

    private fun assertRtlDimensions(expectArabicDigits: Boolean = false) {
        val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(compose.activity).bounds
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MjpegTestTheme { SizeSettingItem(fullHd) { edits += it } }
            }
        }

        fun assertDimensions(w: Int, h: Int, inEditor: Boolean) {
            val expected = compose.activity.getString(R.string.mjpeg_pref_image_size_value, w, h)
            if (expectArabicDigits) assertTrue(expected.any { it in '\u0660'..'\u0669' })
            val value = SemanticsMatcher("Dimensions $expected") { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text?.replace("\u200E", "") == expected
            }
            val node = compose.onNode(if (inEditor) value and hasAnyAncestor(isDialog()) else value, useUnmergedTree = true)
            val results = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { get -> assertTrue(get(results)) }
            val layout = results.single()
            assertEquals(LayoutDirection.Rtl, layout.layoutInput.layoutDirection)
            assertEquals(ResolvedTextDirection.Ltr, layout.getParagraphDirection(0))
            val text = layout.layoutInput.text.text
            if (!expectArabicDigits) assertEquals(expected, text)
            // At bidi run boundaries a glyph box can extend to the paragraph edge. Compare interior digits.
            val widthX = layout.getBoundingBox(text.indexOfFirst { it.isDigit() } + 1).left
            val heightX = layout.getBoundingBox(text.indexOfLast { it.isDigit() } - 1).left
            assertTrue(widthX < heightX, "Width at $widthX should precede height at $heightX for '$text'")
        }

        assertDimensions(1920, 1080, inEditor = false)
        openEditor()
        assertDimensions(bounds.width(), bounds.height(), inEditor = true)
        assertDimensions(1920, 1080, inEditor = true)
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    @Test
    fun targetStartsAtHalfMaximumBoundsAndSwitchingBackDoesNotSaveTheSeed() {
        val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(compose.activity).bounds
        val expectedWidth = (bounds.width() + 1) / 2
        val expectedHeight = (bounds.height() + 1) / 2
        showSize(initial.copy(targetSize = null))
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().assertTextContains(expectedWidth.toString())
        height().assertTextContains(expectedHeight.toString())
        stretch().assertIsOff()
        selectMode(R.string.mjpeg_pref_image_size_scale)
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        openEditor()
        selectMode(R.string.mjpeg_pref_image_size_target)
        compose.closeTestModal()
        assertTarget(expectedWidth, expectedHeight, OutputSize.ContentMode.AspectFit)
    }

    @Test
    fun largeFontKeepsAboveFieldLabelsAccessibleDuringValidation() = withLargeFont {
        showSize()
        scale().assert(hint(R.string.mjpeg_pref_image_size_scale_label))
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().assert(hint(R.string.mjpeg_pref_image_size_width_label)).performTextReplacement("0")
        width().assert(fieldError(R.string.mjpeg_pref_image_size_dimension_error))
        width().performTextReplacement("1600")
        height().assert(hint(R.string.mjpeg_pref_image_size_height_label)).performTextReplacement("1200")
        compose.closeTestModal()
        assertTarget(1600, 1200, OutputSize.ContentMode.Stretch)
    }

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
    fun scaleEstimateRoundsHalfPixelsUpAndKeepsAtLeastOnePixel() {
        val bounds = WindowMetricsCalculator.getOrCreate().computeMaximumWindowMetrics(compose.activity).bounds
        showSize(
            initial.copy(
                cropEnabled = true,
                cropInsets = CropInsetsPx(left = 0, top = 0, right = bounds.width() - 81, bottom = bounds.height() - 121),
                scalePercent = 50.0,
            ),
        )
        val inEditor = hasAnyAncestor(isDialog())
        val rounded = compose.activity.getString(R.string.mjpeg_pref_image_size_value, 41, 61)
        compose.onNode(inEditor and hasText(rounded)).assertExists()
        scale().performTextReplacement("0.01")
        val minimum = compose.activity.getString(R.string.mjpeg_pref_image_size_value, 1, 1)
        compose.onNode(inEditor and hasText(minimum)).assertExists()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(0.01, edits.single().invoke(initial).scalePercent) }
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
    fun targetAcceptsBothDimensionLimitsAfterCorrection() {
        showSize()
        selectMode(R.string.mjpeg_pref_image_size_target)
        width().performTextReplacement("8193")
        width().assert(fieldError(R.string.mjpeg_pref_image_size_dimension_error))
        width().performTextReplacement("8192")
        height().performTextReplacement("0")
        height().assert(fieldError(R.string.mjpeg_pref_image_size_dimension_error))
        height().performTextReplacement("1")
        compose.closeTestModal()
        assertTarget(8192, 1, OutputSize.ContentMode.Stretch)
    }

    @Test
    fun unchangedScaleKeepsStoredPrecision() {
        showSize(initial.copy(scalePercent = 62.345))
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    @Test
    fun restoringDisplayedScaleWhenSwitchingFromTargetKeepsInRangePrecision() {
        val original = initial.copy(outputSelection = ImageSettings.OutputSelection.TargetSize, scalePercent = 62.344)
        showSize(original)
        selectMode(R.string.mjpeg_pref_image_size_scale)
        scale().assertTextContains("62.34").performTextReplacement("50")
        scale().performTextReplacement("62.34")
        compose.closeTestModal()
        val expected = original.copy(outputSelection = ImageSettings.OutputSelection.Scale)
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(original)) }
    }

    @Test
    fun switchingFromTargetRequiresAnActualEditToCorrectAnOutOfRangeScale() {
        val original = initial.copy(outputSelection = ImageSettings.OutputSelection.TargetSize, scalePercent = 200.001)
        showSize(original)
        selectMode(R.string.mjpeg_pref_image_size_scale)
        scale().performSemanticsAction(SemanticsActions.SetSelection) { select -> assertTrue(select(1, 1, false)) }
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        openEditor()
        selectMode(R.string.mjpeg_pref_image_size_scale)
        scale().performTextReplacement("20")
        scale().performTextReplacement("200")
        selectMode(R.string.mjpeg_pref_image_size_target)
        selectMode(R.string.mjpeg_pref_image_size_scale)
        compose.closeTestModal()
        val expected = original.copy(outputSelection = ImageSettings.OutputSelection.Scale, scalePercent = 200.0)
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(original)) }
    }

    @Test
    fun retypingRoundedMaximumCorrectsAnOutOfRangeScale() = assertScaleCorrection(200.001, "200", 200.0)

    @Test
    fun retypingRoundedMinimumCorrectsAnOutOfRangeScale() = assertScaleCorrection(0.009, "0.01", 0.01)

    private fun assertScaleCorrection(saved: Double, draft: String, expected: Double) {
        val original = initial.copy(scalePercent = saved)
        showSize(original)
        scale().assertTextContains(draft)
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        openEditor()
        scale().performTextReplacement("")
        scale().performTextReplacement(draft)
        compose.closeTestModal()
        compose.runOnIdle {
            assertEquals(listOf(original.copy(scalePercent = expected)), edits.map { it(original) })
        }
    }

    @Test
    fun scaleRejectsValuesAboveMaximumAndAcceptsBothLimits() {
        showSize()
        scale().performTextReplacement("0")
        scale().assertTextContains("0").assert(fieldError(R.string.mjpeg_pref_image_size_scale_error))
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

    private fun withLargeFont(block: () -> Unit) {
        // Dialog creates a separate composition with its own density.
        val original = compose.activity.resources.configuration.fontScale
        try {
            RuntimeEnvironment.setFontScale(2f)
            block()
        } finally {
            RuntimeEnvironment.setFontScale(original)
        }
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
    private fun hint(resource: Int) = SemanticsMatcher.expectValue(SemanticsProperties.HintText, text(resource))
    private fun fieldError(resource: Int) = SemanticsMatcher.expectValue(SemanticsProperties.Error, text(resource))
    private fun text(resource: Int): String = compose.activity.getString(resource)
}
