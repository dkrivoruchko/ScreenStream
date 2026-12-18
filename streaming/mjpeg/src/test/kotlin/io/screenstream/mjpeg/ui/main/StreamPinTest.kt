package io.screenstream.mjpeg.ui.main

import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.RecordingClipboard
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamPinTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val pin = mutableStateOf(SecretValue("123456"))
    private val hideOnCapture = mutableStateOf(false)
    private val clipboard = RecordingClipboard()

    @Test
    fun captureHidingAndPinChangesResetRevealWithoutBlockingCopy() {
        showPin()
        val hidden = compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_pin_hidden))
        val reveal = compose.onNodeWithContentDescription(text(R.string.mjpeg_pin_show_description))
        val digits = compose.onNodeWithContentDescription("1 2 3 4 5 6")
        hidden.assertIsDisplayed()
        digits.assertDoesNotExist()
        compose.onNodeWithText("123456").assertDoesNotExist()
        reveal.performClick()
        digits.assertIsDisplayed()
        compose.onNodeWithContentDescription(text(R.string.mjpeg_pin_hide_description)).performClick()
        hidden.assertIsDisplayed()
        digits.assertDoesNotExist()

        reveal.performClick()
        digits.assertIsDisplayed()
        compose.runOnIdle { hideOnCapture.value = true }
        hidden.assertIsDisplayed()
        digits.assertDoesNotExist()

        reveal.performClick()
        digits.assertIsDisplayed()
        compose.runOnIdle { hideOnCapture.value = false }
        hidden.assertIsDisplayed()
        digits.assertDoesNotExist()

        reveal.performClick()
        digits.assertIsDisplayed()
        compose.runOnIdle { pin.value = SecretValue("654321") }
        hidden.assertIsDisplayed()
        digits.assertDoesNotExist()
        compose.onNodeWithContentDescription("6 5 4 3 2 1").assertDoesNotExist()
        copyPin("654321")
        hidden.assertIsDisplayed()
    }

    @Test
    @Config(sdk = [32, 33])
    fun copyingPinKeepsLeadingZerosAndShowsAppFeedbackOnlyBeforeAndroid13() {
        pin.value = SecretValue("000042")
        showPin()
        val before = ShadowToast.shownToastCount()
        copyPin("000042")
        if (Build.VERSION.SDK_INT == 32) {
            assertEquals(before + 1, ShadowToast.shownToastCount())
            assertEquals(text(R.string.mjpeg_stream_pin_copied), ShadowToast.getTextOfLatestToast())
            assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
        } else {
            assertEquals(before, ShadowToast.shownToastCount())
        }
    }

    private fun showPin() {
        compose.setContent {
            MjpegTestTheme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    StreamPinContent(pin.value, hidePinOnCapture = hideOnCapture.value, showAccessHint = false)
                }
            }
        }
    }

    private fun copyPin(expected: String) {
        val label = text(R.string.mjpeg_stream_pin_copy)
        compose.onNodeWithText(label).performClick()
        compose.runOnIdle { clipboard.assertSensitiveCopy(label, expected) }
    }

    private fun text(resource: Int): String = compose.activity.getString(resource)
}
