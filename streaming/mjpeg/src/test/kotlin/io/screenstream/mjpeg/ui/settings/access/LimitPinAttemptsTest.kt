package io.screenstream.mjpeg.ui.settings.access

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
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
internal class LimitPinAttemptsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun blockDurationRespectsEditorLimitsAndLatestAccess() {
        val canEdit = mutableStateOf(true)
        val edits = mutableListOf<AccessSettings.() -> AccessSettings>()
        compose.setContent {
            MjpegTestTheme {
                LimitPinAttemptsSettingItem(limitWrongPins = true, blockMinutes = 3, canEditStreamSetup = canEdit.value) { edits += it }
            }
        }
        val item = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_wrong_pins))
        val field = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_wrong_pins_label))
        val error = compose.activity.getString(R.string.mjpeg_pref_access_wrong_pins_error)
        for (minutes in listOf("0", "61")) {
            item.performClick()
            field.performTextReplacement(minutes)
            field.assertTextContains(minutes).assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, error))
            compose.closeTestModal()
            compose.runOnIdle { assertTrue(edits.isEmpty()) }
        }

        item.performClick()
        field.performTextReplacement("60")
        compose.runOnIdle { canEdit.value = false }
        field.assertIsNotEnabled()
        compose.closeTestModal()
        compose.runOnIdle {
            assertTrue(edits.isEmpty())
            canEdit.value = true
        }

        item.performClick()
        field.assertTextContains("3").performTextReplacement("60")
        compose.closeTestModal()
        val latest = AccessSettings(limitWrongPins = false, pin = SecretValue("000123"))
        compose.runOnIdle { assertEquals(latest.copy(blockMinutes = 60), edits.single().invoke(latest)) }
    }
}
