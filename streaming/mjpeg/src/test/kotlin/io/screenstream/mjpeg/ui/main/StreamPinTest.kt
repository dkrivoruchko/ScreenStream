package io.screenstream.mjpeg.ui.main

import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.font.FontFamily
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
    fun renderedPinMatchesTheMaskAfterCaptureStartsAndAfterReplacement() {
        val mask = text(R.string.mjpeg_pin_mask)
        compose.setContent {
            MjpegTestTheme {
                Column(Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                    StreamPinContent(pin.value, hidePinOnCapture = hideOnCapture.value, showAccessHint = false)
                    // The PIN overrides its text semantics, so verify the rendered glyphs independently.
                    for (reference in listOf(mask, "123456")) {
                        Text(
                            reference,
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            }
        }
        val masked = compose.onNodeWithText(mask).captureToImage().asAndroidBitmap()
        val visible = compose.onNodeWithText("123456").captureToImage().asAndroidBitmap()
        assertFalse(masked.sameAs(visible))
        val hidden = compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_pin_hidden))
        val show = compose.onNodeWithContentDescription(text(R.string.mjpeg_pin_show_description))
        val digits = compose.onNodeWithContentDescription("1 2 3 4 5 6")
        assertTrue(masked.sameAs(hidden.captureToImage().asAndroidBitmap()))
        show.performClick()
        assertTrue(visible.sameAs(digits.captureToImage().asAndroidBitmap()))
        compose.runOnIdle { hideOnCapture.value = true }
        assertTrue(masked.sameAs(hidden.captureToImage().asAndroidBitmap()))
        show.performClick()
        assertTrue(visible.sameAs(digits.captureToImage().asAndroidBitmap()))
        compose.runOnIdle { pin.value = SecretValue("654321") }
        assertTrue(masked.sameAs(hidden.captureToImage().asAndroidBitmap()))
    }

    @Test
    fun hideGestureDoesNotRevealPinAfterCaptureStarts() {
        checkHideGesture("1 2 3 4 5 6") { hideOnCapture.value = true }
    }

    @Test
    fun hideGestureDoesNotRevealReplacementPin() {
        checkHideGesture("6 5 4 3 2 1") { pin.value = SecretValue("654321") }
    }

    private fun checkHideGesture(expectedDigits: String, replace: () -> Unit) {
        showPin()
        val show = compose.onNodeWithContentDescription(text(R.string.mjpeg_pin_show_description))
        val hide = compose.onNodeWithContentDescription(text(R.string.mjpeg_pin_hide_description))
        val hidden = compose.onNodeWithContentDescription(text(R.string.mjpeg_stream_pin_hidden))
        show.performClick()
        val hideCenter = hide.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center
        compose.onRoot().performTouchInput { down(hideCenter) }
        compose.runOnIdle { replace() }
        hidden.assertIsDisplayed()
        compose.onRoot().performTouchInput { up() }
        hidden.assertIsDisplayed()
        show.performClick()
        compose.onNodeWithContentDescription(expectedDigits).assertIsDisplayed()
    }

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
        val label = text(R.string.mjpeg_stream_pin_copy_description)
        compose.onNodeWithContentDescription(label)
            .assertTextEquals(text(R.string.mjpeg_copy_label))
            .performClick()
        compose.runOnIdle { clipboard.assertSensitiveCopy(label, expected) }
    }

    private fun text(resource: Int): String = compose.activity.getString(resource)
}
