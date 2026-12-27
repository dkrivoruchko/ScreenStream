package io.screenstream.vnc.ui.settings.images

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.ui.VncTestTheme
import io.screenstream.vnc.ui.dismissEditor
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ImageEditorsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val initial = ImageSettings(
        scalePercent = 62.345,
        targetSize = OutputSize.TargetSize(640, 480, OutputSize.ContentMode.Stretch),
        frameRate = FrameRate.SamplingInterval(1.234.seconds),
    )
    private val edits = mutableListOf<ImageSettings.() -> ImageSettings>()

    @Test
    fun closingRoundedScaleDoesNotRewritePrecisionAndEditingPreservesDormantTarget() {
        compose.setContent {
            VncTestTheme { SizeSettingItem(initial, edits::add) }
        }
        val size = text(R.string.vnc_pref_image_size)
        size.performClick()
        compose.dismissEditor()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        size.performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("200.01")
        assertFieldError(R.string.vnc_pref_image_size_scale_error)
        compose.dismissEditor()
        size.performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("75,25")
        compose.dismissEditor()
        val latest = initial.copy(rotation = Rotation.Degrees90)
        compose.runOnIdle { assertEquals(latest.copy(scalePercent = 75.25), edits.single().invoke(latest)) }
    }

    @Test
    fun switchingToTargetSizeSavesBothDimensionsAndKeepsStretchAndInactiveScale() {
        compose.setContent {
            VncTestTheme { SizeSettingItem(initial, edits::add) }
        }
        text(R.string.vnc_pref_image_size).performClick()
        text(R.string.vnc_pref_image_size_target).performScrollTo().performClick()
        text(R.string.vnc_pref_image_size_width_label).performTextReplacement("1280")
        text(R.string.vnc_pref_image_size_height_label).performTextReplacement("720")
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        compose.dismissEditor()
        val expected = initial.copy(
            outputSelection = ImageSettings.OutputSelection.TargetSize,
            targetSize = OutputSize.TargetSize(1280, 720, OutputSize.ContentMode.Stretch),
        )
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(initial)) }
    }

    @Test
    fun roundedIntervalStaysExactUntilAValidChangeIsDismissed() {
        compose.setContent {
            VncTestTheme { FrameRateSettingItem(initial.frameRate, edits::add) }
        }
        val rate = text(R.string.vnc_pref_image_rate)
        rate.performClick()
        compose.dismissEditor()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        rate.performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("0.99")
        assertFieldError(R.string.vnc_pref_image_rate_interval_error)
        compose.dismissEditor()
        rate.performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("1.75")
        compose.dismissEditor()
        compose.runOnIdle {
            assertEquals(initial.copy(frameRate = FrameRate.SamplingInterval(1.75.seconds)), edits.single().invoke(initial))
        }
    }

    @Test
    fun emptyInsetRejectsTheWholeCropAndValidEditsDoNotEnableCropping() {
        compose.setContent {
            VncTestTheme { CropSettingItem(initial.cropEnabled, initial.cropInsets, edits::add) }
        }
        val crop = text(R.string.vnc_pref_image_crop)
        crop.performClick()
        text(R.string.vnc_pref_image_crop_left).performTextReplacement("20")
        text(R.string.vnc_pref_image_crop_right).performTextReplacement("")
        compose.dismissEditor()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        crop.performClick()
        text(R.string.vnc_pref_image_crop_right).performTextReplacement("13")
        text(R.string.vnc_pref_image_crop_bottom).performTextReplacement("7")
        compose.dismissEditor()
        compose.runOnIdle {
            assertEquals(initial.copy(cropInsets = CropInsetsPx(0, 0, 13, 7)), edits.single().invoke(initial))
        }
    }

    private fun assertFieldError(id: Int) {
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Error, compose.activity.getString(id))).assertExists()
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
}
