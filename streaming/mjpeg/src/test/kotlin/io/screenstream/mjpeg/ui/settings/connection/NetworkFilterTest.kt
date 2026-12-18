package io.screenstream.mjpeg.ui.settings.connection

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.networkaddress.AddressCategory
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddressFilter
import io.screenstream.mjpeg.settings.IsolatedSettingsContext
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.awaitSavedMjpegSettings
import io.screenstream.mjpeg.ui.closeTestModal
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
    fun liveFilterEditPreservesLatestPort() {
        val settings = MjpegSettings(IsolatedSettingsContext(compose.activity, temporaryFolder.newFolder()))
        val initial = runBlocking { withTimeout(5.seconds) { settings.data.first() } }
        compose.setContent {
            val data by settings.data.collectAsState(initial)
            MjpegTestTheme {
                ConnectionSettingsGroup(
                    networkSettings = data.network,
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
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_ethernet))
            .performScrollTo().assertIsSelected().performClick().assertIsNotSelected()
        compose.onNodeWithText(compose.activity.getString(R.string.mjpeg_network_loopback))
            .performScrollTo().assertIsNotSelected().performClick().assertIsSelected()

        runBlocking {
            withTimeout(5.seconds) { settings.updateData { copy(network = network.copy(httpPort = 9191)) } }
        }
        compose.closeTestModal()

        val expectedFilter = NetworkAddressFilter(
            families = setOf(AddressFamily.Ipv6),
            interfaceTypes = setOf(InterfaceType.Wifi),
            categories = setOf(AddressCategory.Private, AddressCategory.Loopback),
        )
        val expected = initial.copy(network = initial.network.copy(httpPort = 9191, filter = expectedFilter))
        assertEquals(expected, compose.awaitSavedMjpegSettings(settings))
        compose.runOnIdle { assertEquals(0, ShadowToast.shownToastCount()) }
    }
}
