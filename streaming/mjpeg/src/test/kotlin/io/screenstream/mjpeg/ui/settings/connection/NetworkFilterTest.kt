package io.screenstream.mjpeg.ui.settings.connection

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.networkaddress.AddressCategory
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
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
internal class NetworkFilterTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = MjpegKoinTestRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun revertingTheDraftLeavesAConcurrentFilterChangeAlone() {
        val initial = NetworkAddressFilter(setOf(AddressFamily.Ipv4), setOf(InterfaceType.Wifi), setOf(AddressCategory.Private))
        val filter = mutableStateOf(initial)
        var saves = 0
        compose.setContent {
            MjpegTestTheme {
                NetworkFilterSettingItem(filter.value) { saves++ }
            }
        }
        val item = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_connection_filter))
        item.performClick()
        val ipv6 = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_ipv6))
        ipv6.performScrollTo().performClick().assertIsSelected()
        compose.runOnIdle {
            filter.value = NetworkAddressFilter(setOf(AddressFamily.Ipv6), initial.interfaceTypes, initial.categories)
        }
        ipv6.performClick().assertIsNotSelected()
        compose.closeTestModal()
        item.performClick()
        ipv6.performScrollTo().assertIsSelected().assertIsNotEnabled()
        compose.closeTestModal()
        compose.runOnIdle { assertEquals(0, saves) }
    }

    @Test
    fun liveFilterEditPreservesLatestPort() {
        val scheduler = TestCoroutineScheduler()
        val settings = MjpegSettings(
            IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder()),
            StandardTestDispatcher(scheduler),
        )
        val initial = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
        compose.setContent {
            MjpegTestTheme {
                ConnectionSettingsGroup(
                    networkSettings = initial.network,
                    mjpegSettings = settings,
                    editPolicy = MjpegSettings.EditPolicy.LiveOnly,
                    visibleSettings = setOf(NetworkFilterSearch.info),
                    expanded = true,
                    onExpandedChange = {},
                )
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_pref_connection_filter)).performClick()
        val ipv4 = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_ipv4))
        val ipv6 = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_ipv6))
        ipv4.performScrollTo().assertIsSelected().assertIsNotEnabled()
        ipv6.performScrollTo().performClick().assertIsSelected()
        ipv4.assertIsEnabled().performClick().assertIsNotSelected()
        ipv6.assertIsSelected().assertIsNotEnabled()
        val ethernet = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_ethernet))
        val wifi = compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_wifi))
        ethernet.performScrollTo().assertIsSelected().assertIsEnabled()
        wifi.assertIsSelected().assertIsEnabled()
        // Deliver both enabled callbacks before recomposition can disable the last choice.
        val toggleWifi = checkNotNull(wifi.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ethernet.performSemanticsAction(SemanticsActions.OnClick) { toggleEthernet ->
            assertTrue(toggleEthernet())
            assertTrue(toggleWifi())
        }
        ethernet.assertIsNotSelected()
        wifi.assertIsSelected().assertIsNotEnabled()
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_loopback))
            .performScrollTo().assertIsNotSelected().performClick().assertIsSelected()

        compose.withPausedSettingsWrites(settings, scheduler, priorWrite = { copy(network = network.copy(httpPort = 9191)) }) {
            compose.closeTestModal()
            ipv6.assertDoesNotExist()
        }

        val expectedFilter = NetworkAddressFilter(
            families = setOf(AddressFamily.Ipv6),
            interfaceTypes = setOf(InterfaceType.Wifi),
            categories = setOf(AddressCategory.Private, AddressCategory.Loopback),
        )
        val expected = initial.copy(network = initial.network.copy(httpPort = 9191, filter = expectedFilter))
        assertEquals(expected, runBlocking { withTimeout(5.seconds) { settings.data.first() } })
        compose.runOnIdle { assertEquals(0, ShadowToast.shownToastCount()) }
    }
}
