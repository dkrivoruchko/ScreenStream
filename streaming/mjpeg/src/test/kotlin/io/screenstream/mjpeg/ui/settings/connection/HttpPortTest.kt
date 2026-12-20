package io.screenstream.mjpeg.ui.settings.connection

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.closeTestModal
import io.screenstream.mjpeg.ui.settings.withPausedSettingsWrites
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class HttpPortTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun invalidPortIsDiscardedAndValidPortCommitsOnDismiss() {
        val network = mutableStateOf(NetworkSettings(httpPort = 8080))
        val savedPorts = mutableListOf<Int>()
        compose.setContent {
            MjpegTestTheme {
                HttpPortSettingItem(network.value.httpPort, canEditStreamSetup = true) { edit ->
                    network.value = edit(network.value)
                    savedPorts += network.value.httpPort
                }
            }
        }
        openPort()
        portField().performTextReplacement("2147483648")
        portField().assertTextContains("8080")
        assertInvalidPort("")
        assertInvalidPort("1023")
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(savedPorts.isEmpty()) }

        openPort()
        portField().performTextReplacement("1024")
        compose.runOnIdle { assertTrue(savedPorts.isEmpty()) }
        compose.closeTestModal()
        compose.onNodeWithText("1024").assertIsDisplayed()

        openPort()
        assertInvalidPort("65536")
        portField().performTextReplacement("65535")
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(listOf(1024, 65535), savedPorts) }
    }

    @Test
    fun revertingThePortKeepsAConcurrentChangeAndReopensWithTheNewValue() {
        val port = mutableStateOf(8080)
        var saves = 0
        compose.setContent {
            MjpegTestTheme { HttpPortSettingItem(port.value, canEditStreamSetup = true) { saves++ } }
        }
        openPort()
        portField().performTextReplacement("8181")
        compose.runOnIdle { port.value = 9191 }
        portField().assertTextContains("8181").performTextReplacement("8080")
        compose.closeTestModal()

        openPort()
        portField().assertTextContains("9191")
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun setupLockDiscardsOpenPortDraft() {
        val policy = mutableStateOf(MjpegSettings.EditPolicy.All)
        val edits = mutableListOf<NetworkSettings.() -> NetworkSettings>()
        compose.setContent {
            MjpegTestTheme {
                HttpPortSettingItem(8080, policy.value.canEditStreamSetup) { edits += it }
            }
        }
        openPort()
        portField().performTextReplacement("9191")
        compose.runOnIdle { policy.value = MjpegSettings.EditPolicy.LiveOnly }
        portField().assertIsNotEnabled()
        compose.closeTestModal()
        compose.runOnIdle { assertTrue(edits.isEmpty()) }
    }

    @Test
    fun queuedPortEditRespectsLiveOnly() {
        assertQueuedPortEdit(policyAtExecution = MjpegSettings.EditPolicy.LiveOnly, expectedPort = 8080)
    }

    @Test
    fun dismissedPortEditSurvivesGroupRemovalAndKeepsNewFilter() {
        assertQueuedPortEdit(policyAtExecution = MjpegSettings.EditPolicy.All, expectedPort = 9191)
    }

    private fun assertQueuedPortEdit(policyAtExecution: MjpegSettings.EditPolicy, expectedPort: Int) {
        val scheduler = TestCoroutineScheduler()
        val settings = MjpegSettings(
            IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder()),
            StandardTestDispatcher(scheduler),
        )
        val initial = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
        val policy = mutableStateOf(MjpegSettings.EditPolicy.All)
        val visible = mutableStateOf(true)
        compose.setContent {
            if (visible.value) MjpegTestTheme {
                ConnectionSettingsGroup(
                    networkSettings = initial.network,
                    mjpegSettings = settings,
                    editPolicy = policy.value,
                    visibleSettings = setOf(HttpPortSearch.info),
                    expanded = true,
                    onExpandedChange = {},
                )
            }
        }
        openPort()
        portField().performTextReplacement("9191")

        val filter = NetworkAddressFilter(
            families = setOf(AddressFamily.Ipv6),
            interfaceTypes = initial.network.filter.interfaceTypes,
            categories = initial.network.filter.categories,
        )
        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(network = network.copy(filter = filter)) }) {
            compose.closeTestModal()
            portField().assertDoesNotExist()
            compose.runOnIdle {
                policy.value = policyAtExecution
                if (policyAtExecution == MjpegSettings.EditPolicy.All) visible.value = false
            }
            compose.waitForIdle()
            if (!visible.value) compose.onNodeWithText(text(R.string.mjpeg_pref_connection_http_port)).assertDoesNotExist()
        }

        val expected = initial.copy(network = initial.network.copy(filter = filter, httpPort = expectedPort))
        assertEquals(expected, runBlocking { withTimeout(5.seconds) { settings.data.first() } })
        compose.runOnIdle { assertEquals(0, ShadowToast.shownToastCount()) }
    }

    private fun assertInvalidPort(input: String) {
        portField().performTextReplacement(input)
        portField().assertTextContains(input).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.Error, text(R.string.mjpeg_pref_connection_http_port_error)),
        )
    }

    private fun openPort() = compose.onNodeWithText(text(R.string.mjpeg_pref_connection_http_port)).performClick()
    private fun portField() = compose.onNodeWithText(text(R.string.mjpeg_pref_connection_http_port_label))
    private fun text(resource: Int): String = compose.activity.getString(resource)
}
