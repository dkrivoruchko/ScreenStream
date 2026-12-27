package io.screenstream.vnc.ui.settings.automation

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.vnc.R
import io.screenstream.vnc.settings.StreamBehaviorSettings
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StopAfterAddressLossTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun invalidTimeoutsAreDiscardedAndValidTimeoutKeepsConcurrentBehaviorChanges() {
        val edits = mutableListOf<StreamBehaviorSettings.() -> StreamBehaviorSettings>()
        compose.setContent {
            VncTestTheme { StopAfterAddressLossSettingItem(60, edits::add) }
        }
        val timeout = compose.onNodeWithText(compose.activity.getString(R.string.vnc_pref_automation_address_loss_timeout))
        for (invalid in listOf("9", "1801")) {
            timeout.performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement(invalid)
            val error = compose.activity.getString(R.string.vnc_pref_automation_address_loss_timeout_error)
            compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Error, error)).assertExists()
            compose.dismissEditor()
        }
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
        timeout.performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("10")
        compose.dismissEditor()
        val current = StreamBehaviorSettings(keepScreenAwake = true, warnOnViewerDisconnect = false)
        compose.runOnIdle { assertEquals(current.copy(addressLossTimeoutSeconds = 10), edits.single().invoke(current)) }
    }
}
