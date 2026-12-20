package io.screenstream.mjpeg.ui.settings.automation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.settings.StreamBehaviorSettings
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
internal class StopAfterAddressLossTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun revertingTheTimeoutKeepsAConcurrentChangeAndReopensWithTheNewValue() {
        val timeout = mutableStateOf(60)
        var saves = 0
        compose.setContent {
            MjpegTestTheme { StopAfterAddressLossSettingItem(timeout.value) { saves++ } }
        }
        val item = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_automation_address_loss_timeout))
        val field = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_automation_address_loss_timeout_label))
        item.performClick()
        field.performTextReplacement("90")
        compose.runOnIdle { timeout.value = 120 }
        field.assertTextContains("90").performTextReplacement("60")
        compose.closeTestModal()

        item.performClick()
        field.assertTextContains("120")
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun addressLossDelaySavesSecondsOnlyOnValidDismissal() {
        val edits = mutableListOf<StreamBehaviorSettings.() -> StreamBehaviorSettings>()
        compose.setContent {
            MjpegTestTheme { StopAfterAddressLossSettingItem(timeoutSeconds = 60) { edits += it } }
        }
        val item = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_automation_address_loss_timeout))
        val field = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_automation_address_loss_timeout_label))
        val error = compose.activity.getString(R.string.mjpeg_pref_automation_address_loss_timeout_error)
        for (seconds in listOf("9", "1801")) {
            item.performClick()
            field.performTextReplacement(seconds)
            field.assertTextContains(seconds).assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, error))
            compose.closeTestModal()
            compose.runOnIdle { assertTrue(edits.isEmpty()) }
        }

        val latest = StreamBehaviorSettings(keepScreenAwake = true)
        for (seconds in listOf(10, 1800)) {
            item.performClick()
            field.performTextReplacement(seconds.toString())
            compose.runOnIdle { assertTrue(edits.isEmpty()) }
            compose.closeTestModal()
            compose.runOnIdle {
                assertEquals(latest.copy(addressLossTimeoutSeconds = seconds), edits.single().invoke(latest))
                edits.clear()
            }
        }
    }
}
