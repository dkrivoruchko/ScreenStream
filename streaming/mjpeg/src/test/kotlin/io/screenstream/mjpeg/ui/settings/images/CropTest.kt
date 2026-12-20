package io.screenstream.mjpeg.ui.settings.images

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.LayoutDirection
import io.screenstream.capture.CropInsetsPx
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
internal class CropTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rtlKeyboardTraversalKeepsInsetsOnTheirPhysicalEdges() {
        val initial = ImageSettings(cropEnabled = true, cropInsets = CropInsetsPx(1, 2, 3, 4))
        val edits = mutableListOf<ImageSettings.() -> ImageSettings>()
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MjpegTestTheme { CropSettingItem(initial.cropEnabled, initial.cropInsets) { edits += it } }
            }
        }
        openEditor()
        val left = field(R.string.mjpeg_pref_image_crop_left)
        val right = field(R.string.mjpeg_pref_image_crop_right)
        assertEquals(LayoutDirection.Rtl, left.fetchSemanticsNode().layoutInfo.layoutDirection)
        left.assertTextContains("1").performClick().performTextReplacement("11")
        left.performImeAction()
        right.assertIsFocused().assertTextContains("3").performTextReplacement("33")
        right.performImeAction()
        field(R.string.mjpeg_pref_image_crop_top).assertIsFocused().performImeAction()
        field(R.string.mjpeg_pref_image_crop_bottom).assertIsFocused()
        compose.closeTestModal()
        val expected = initial.copy(cropInsets = CropInsetsPx(left = 11, top = 2, right = 33, bottom = 4))
        compose.runOnIdle { assertEquals(expected, edits.single().invoke(initial)) }
    }

    @Test
    fun cropInsetsCommitTogether() {
        val initial = ImageSettings(cropEnabled = false, cropInsets = CropInsetsPx(1, 2, 3, 4))
        val edits = mutableListOf<ImageSettings.() -> ImageSettings>()
        compose.setContent {
            MjpegTestTheme { CropSettingItem(initial.cropEnabled, initial.cropInsets) { edits += it } }
        }
        openEditor()
        field(R.string.mjpeg_pref_image_crop_left).performTextReplacement("11")
        field(R.string.mjpeg_pref_image_crop_top).performTextReplacement("22")
        field(R.string.mjpeg_pref_image_crop_right).performTextReplacement("33")
        field(R.string.mjpeg_pref_image_crop_bottom).performTextReplacement("")
        field(R.string.mjpeg_pref_image_crop_bottom).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.Error, compose.activity.getString(R.string.mjpeg_pref_image_crop_required)),
        )
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

        openEditor()
        field(R.string.mjpeg_pref_image_crop_left).assertTextContains("1").performTextReplacement("0")
        field(R.string.mjpeg_pref_image_crop_top).assertTextContains("2").performTextReplacement("12")
        field(R.string.mjpeg_pref_image_crop_right).assertTextContains("3").performTextReplacement("23")
        field(R.string.mjpeg_pref_image_crop_bottom).assertTextContains("4").performTextReplacement("34")
        compose.closeTestModal()

        val latest = initial.copy(cropEnabled = true, jpegQuality = 43)
        val expected = latest.copy(cropInsets = CropInsetsPx(left = 0, top = 12, right = 23, bottom = 34))
        compose.runOnIdle {
            assertEquals(expected, edits.single().invoke(latest))
            edits.clear()
        }

        compose.onNodeWithContentDescription(compose.activity.getString(R.string.mjpeg_pref_image_crop_enabled))
            .assertIsOff().performClick()
        compose.runOnIdle { assertEquals(expected.copy(cropEnabled = false), edits.single().invoke(expected)) }
    }

    private fun openEditor() = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_crop)).performClick()
    private fun field(label: Int) = compose.onNodeWithText(compose.activity.getString(label))
}
