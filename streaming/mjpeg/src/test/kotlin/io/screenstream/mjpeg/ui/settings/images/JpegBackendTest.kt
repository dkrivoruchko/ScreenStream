package io.screenstream.mjpeg.ui.settings.images

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import io.screenstream.capture.jpeg.JpegBackendMode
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
internal class JpegBackendTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val canEdit = mutableStateOf(false)
    private val edits = mutableListOf<ImageSettings.() -> ImageSettings>()

    @Test
    fun lockedEditorExplainsRestrictionAndAcceptsOneEditAfterUnlock() {
        openEncoder()
        assertEncoderLocked()
        compose.runOnIdle { canEdit.value = true }
        standard().assertIsEnabled().performScrollTo().performClick()
        standard().assertDoesNotExist()
        val latest = ImageSettings(jpegQuality = 43, scalePercent = 75.0)
        compose.runOnIdle { assertEquals(latest.copy(jpegBackendMode = JpegBackendMode.FrameworkOnly), edits.single().invoke(latest)) }
    }

    @Test
    fun reselectingCurrentEncoderAfterUnlockOverridesAnEarlierEdit() {
        openEncoder()
        assertEncoderLocked()
        compose.runOnIdle { canEdit.value = true }
        automatic().assertIsEnabled().performScrollTo().performClick()
        automatic().assertDoesNotExist()
        val latest = ImageSettings(jpegBackendMode = JpegBackendMode.FrameworkOnly, jpegQuality = 43)
        compose.runOnIdle { assertEquals(latest.copy(jpegBackendMode = JpegBackendMode.Auto), edits.single().invoke(latest)) }
    }

    @Test
    fun setupLockDisablesAnAlreadyOpenEncoderMenu() {
        canEdit.value = true
        openEncoder()
        standard().assertIsEnabled()
        compose.runOnIdle { canEdit.value = false }
        assertEncoderLocked()
    }

    private fun openEncoder() {
        compose.setContent {
            MjpegTestTheme { JpegBackendSettingItem(JpegBackendMode.Auto, canEdit.value) { edits += it } }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_encoder)).performClick()
    }

    private fun assertEncoderLocked() {
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_encoder_locked)).assertExists()
        automatic().assertIsNotEnabled()
        standard().assertIsNotEnabled().performScrollTo().performTouchInput { click() }
        standard().assertIsNotEnabled()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    private fun automatic() = compose.onNodeWithText(
        compose.activity.getString(R.string.mjpeg_pref_default_option, compose.activity.getString(R.string.mjpeg_pref_value_automatic)),
    )

    private fun standard() = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_image_encoder_standard))
}
