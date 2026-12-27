package io.screenstream.vnc.ui.settings.connection

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.vnc.R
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
internal class ConnectionEditorsTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun invalidPortOrCaptureStartedBeforeDismissalCannotSubmitADraft() {
        val locked = mutableStateOf(false)
        val writes = mutableListOf<Int>()
        compose.setContent {
            VncTestTheme {
                PortSettingItem(5900, setupEditable = !locked.value, lockedByStream = locked.value, onPortChange = writes::add)
            }
        }
        val row = text(R.string.vnc_pref_connection_tcp_port)
        row.performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("1023")
        val error = compose.activity.getString(R.string.vnc_pref_connection_tcp_port_error)
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Error, error)).assertExists()
        compose.dismissEditor()
        row.performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("6001")
        compose.runOnIdle { locked.value = true }
        text(R.string.vnc_pref_connection_tcp_port_label).assertIsNotEnabled()
        compose.dismissEditor()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
    }

    @Test
    fun filterKeepsOneFamilyAndCommitsTheWholeDraftOnlyOnDismissal() {
        val original = NetworkAddressFilter()
        val writes = mutableListOf<NetworkAddressFilter>()
        compose.setContent {
            VncTestTheme { NetworkFilterEditor(original, onFilterChange = writes::add, onDismiss = {}) }
        }
        val ipv4 = text(R.string.vnc_network_ipv4)
        val ipv6 = text(R.string.vnc_network_ipv6)
        ipv4.assertIsNotEnabled()
        ipv6.performScrollTo().performClick()
        ipv4.performScrollTo().performClick()
        ipv6.assertIsNotEnabled()
        text(R.string.vnc_pref_connection_filter_private).assertIsNotEnabled()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.dismissEditor()
        compose.runOnIdle { assertEquals(NetworkAddressFilter(families = setOf(AddressFamily.Ipv6)), writes.single()) }
    }

    @Test
    fun pastingAnOverlongNameDropsTheSplitSurrogateBeforeSubmission() {
        val writes = mutableListOf<String>()
        compose.setContent {
            VncTestTheme { StreamNameEditor("Tablet", writes::add, onDismiss = {}) }
        }
        val prefix = "a".repeat(63)
        compose.onNode(hasSetTextAction()).performTextReplacement(prefix + "\uD83D\uDCF1XYZ")
        compose.dismissEditor()
        compose.runOnIdle { assertEquals(listOf(prefix), writes) }
    }

    private fun text(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
}
