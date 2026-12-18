package io.screenstream.mjpeg.ui.settings.images

import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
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
internal class JpegQualityTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val quality = mutableIntStateOf(73)
    private val edits = mutableListOf<ImageSettings.() -> ImageSettings>()

    @Test
    fun changedQualitySurvivesUpdatesAndCommitsOnlyOnDismissal() {
        showQuality()
        for (limit in listOf(0, 100)) {
            row().performClick()
            slider().assertIsFocused().assert(progress(quality.intValue))
            setQuality(limit)
            compose.runOnIdle { quality.intValue -= 1 }
            slider().assert(progress(limit))
            compose.runOnIdle { assertTrue(edits.isEmpty()) }
            dismissPopup()
            val latest = ImageSettings(jpegQuality = quality.intValue, scalePercent = 42.0)
            compose.runOnIdle {
                assertEquals(latest.copy(jpegQuality = limit), edits.single().invoke(latest))
                edits.clear()
            }
        }
    }

    @Test
    fun returningToOpeningQualityDoesNotOverwriteANewerValue() {
        showQuality()
        row().performClick()
        setQuality(44)
        compose.runOnIdle { quality.intValue = 91 }
        setQuality(73)
        dismissPopup()
        row().performClick()
        slider().assert(progress(91))
        dismissPopup()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    private fun showQuality() {
        lateinit var inputMode: InputModeManager
        compose.setContent {
            inputMode = LocalInputModeManager.current
            MjpegTestTheme { JpegQualitySettingItem(quality.intValue) { edits += it } }
        }
        compose.runOnIdle { assertTrue(inputMode.requestInputMode(InputMode.Keyboard)) }
    }

    private fun setQuality(value: Int) {
        slider().performSemanticsAction(SemanticsActions.SetProgress) { set -> assertTrue(set(value.toFloat())) }
        slider().assert(progress(value))
    }

    private fun dismissPopup() {
        // Outside touches are delivered to the popup window, not the activity or the slider.
        val popup = (slider().fetchSemanticsNode().root as ViewRootForTest).view.rootView
        compose.runOnIdle {
            val outside = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
            try {
                assertTrue(popup.dispatchTouchEvent(outside))
            } finally {
                outside.recycle()
            }
        }
        slider().assertDoesNotExist()
        row().assertIsFocused()
    }

    private fun progress(value: Int) =
        SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(value.toFloat(), 0f..100f, 99))

    private fun row() = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_quality))
    private fun slider() = compose.onNodeWithContentDescription(compose.activity.getString(R.string.mjpeg_pref_image_quality))
}
