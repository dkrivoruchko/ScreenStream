package io.screenstream.mjpeg.ui.settings.access

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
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

    private val canEdit = mutableStateOf(true)
    private val edits = mutableListOf<AccessSettings.() -> AccessSettings>()

    private fun showLimit() {
        compose.setContent {
            MjpegTestTheme {
                LimitPinAttemptsSettingItem(limitWrongPins = true, blockMinutes = 3, canEditStreamSetup = canEdit.value) { edits += it }
            }
        }
    }

    @Test
    fun attemptSwitchHonorsLockAndFlipsLatestValueWithoutOpeningEditor() {
        canEdit.value = false
        showLimit()
        val switch = compose.onNodeWithContentDescription(compose.activity.getString(R.string.mjpeg_pref_access_pin_attempt_limit))
        switch.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertIsOn().assertIsNotEnabled()
        switch.performTouchInput { click() }
        compose.runOnIdle {
            assertTrue(edits.isEmpty())
            canEdit.value = true
        }
        switch.assertIsEnabled().performClick()
        compose.onNode(isDialog()).assertDoesNotExist()

        val latest = AccessSettings(limitWrongPins = false, blockMinutes = 18, pin = SecretValue("000123"))
        compose.runOnIdle {
            val toggle = edits.single()
            assertEquals(latest.copy(limitWrongPins = true), toggle(latest))
            assertEquals(latest, toggle(latest.copy(limitWrongPins = true)))
        }
    }

    @Test
    fun blockDurationRespectsEditorLimitsAndLatestAccess() {
        showLimit()
        val item = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_pin_attempt_limit))
        val field = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_access_pin_attempt_limit_label))
        val error = compose.activity.getString(R.string.mjpeg_pref_access_pin_attempt_limit_error)
        item.performClick()
        field.performTextReplacement("03")
        field.assertTextContains("03").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }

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

        val latest = AccessSettings(limitWrongPins = false, pin = SecretValue("000123"))
        for (minutes in listOf(1, 60)) {
            item.performClick()
            field.assertTextContains("3").performTextReplacement(minutes.toString())
            compose.closeTestModal()
            compose.runOnIdle {
                assertEquals(latest.copy(blockMinutes = minutes), edits.single().invoke(latest))
                edits.clear()
            }
        }
    }
}
