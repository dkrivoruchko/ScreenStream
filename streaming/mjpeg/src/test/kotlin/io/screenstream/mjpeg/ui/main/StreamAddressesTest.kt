package io.screenstream.mjpeg.ui.main

import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.http.HttpDelivery.ServerFailure
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.RecordingClipboard
import io.screenstream.mjpeg.ui.UiController.AddressServer
import io.screenstream.mjpeg.ui.UiController.ServerStatus
import io.screenstream.shared.qr.generateQRBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private class RecordingRuntimePermissions(initial: PermissionState) : RuntimePermissions {
    val localNetworkState = MutableStateFlow(initial)
    var localNetworkGranted = initial == PermissionState.Granted
    val requests = mutableListOf<RuntimePermission>()
    private val granted = MutableStateFlow(PermissionState.Granted)

    override fun state(permission: RuntimePermission) = if (permission == RuntimePermission.LocalNetwork) localNetworkState else granted

    override fun isGranted(permission: RuntimePermission): Boolean =
        permission != RuntimePermission.LocalNetwork || localNetworkGranted

    override fun tryRequest(permission: RuntimePermission): Boolean {
        requests += permission
        return true
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class StreamAddressesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val serverId = Uuid.parse("00000000-0000-0000-0000-000000000001")
    private val replacementId = Uuid.parse("00000000-0000-0000-0000-000000000002")
    private val pending = AddressServer(
        ip = NetworkAddress(InetAddress.getByName("192.168.1.10"), "wlan0", InterfaceType.Wifi).ipKey,
        serverId = serverId,
        interfaceType = InterfaceType.Wifi,
        family = AddressFamily.Ipv4,
        category = AddressCategory.Private,
        address = "192.168.1.10",
        port = 9000,
        status = ServerStatus.Pending,
        accessUrl = null,
        isPortable = true,
    )
    private val listening = pending.copy(status = ServerStatus.Listening, accessUrl = SecretValue(PROTECTED_URL))
    private val scoped = pending.copy(
        ip = NetworkAddress(InetAddress.getByName("2001:db8::89%7"), "wlan0", InterfaceType.Wifi).ipKey,
        family = AddressFamily.Ipv6,
        address = "2001:db8::89%7",
        category = AddressCategory.NonPrivate,
    )
    private val otherZone = scoped.copy(
        ip = NetworkAddress(InetAddress.getByName("2001:db8::89%8"), "wlan1", InterfaceType.Wifi).ipKey,
        serverId = replacementId,
        address = "2001:db8::89%8",
    )
    private val addresses = mutableStateOf(listOf(pending))
    private val discovering = mutableStateOf(false)
    private val pin = mutableStateOf<SecretValue?>(null)
    private val permissions = RecordingRuntimePermissions(PermissionState.Requestable)
    private val retries = mutableListOf<Uuid>()
    private val clipboard = RecordingClipboard()
    private val intents = mutableListOf<Intent>()
    private var launchFailure: RuntimeException? = null

    @Test
    fun emptySelectionIsReportedOnlyAfterDiscoverySettles() {
        discovering.value = true
        showAddresses()
        val waiting = compose.onNodeWithText(text(R.string.mjpeg_server_pending))
        val empty = compose.onNodeWithText(text(R.string.mjpeg_address_list_empty))
        waiting.assertIsDisplayed()
        empty.assertDoesNotExist()
        compose.runOnIdle { discovering.value = false }
        waiting.assertDoesNotExist()
        empty.assertIsDisplayed()
        replaceAddresses(listening)
        empty.assertDoesNotExist()
    }

    @Test
    fun addressDetailsDistinguishNetworkScopeAndSameDeviceLinks() {
        showAddresses(pending)
        val sameDevice = compose.onNodeWithText(text(R.string.mjpeg_address_same_device))
        for ((host, scopeLabel) in listOf(
            "192.168.1.10" to R.string.mjpeg_address_private_ipv4,
            "192.0.2.1" to R.string.mjpeg_address_non_private_ipv4,
            "169.254.1.1" to R.string.mjpeg_network_ipv4_link_local,
            "fd00::1" to R.string.mjpeg_address_ipv6_ula,
            "2001:db8::1" to R.string.mjpeg_address_non_private_ipv6,
            "127.0.0.1" to R.string.mjpeg_network_ipv4,
            "::1" to R.string.mjpeg_network_ipv6,
        )) {
            val ip = InetAddress.getByName(host)
            val row = NetworkAddress(ip, "wlan0", InterfaceType.Wifi)
            replaceAddresses(pending.copy(ip = row.ipKey, address = host, family = row.family, category = row.category))
            val label = if (ip.isLoopbackAddress) R.string.mjpeg_network_loopback else R.string.mjpeg_network_wifi
            val details = compose.activity.getString(R.string.mjpeg_address_network_details, text(label), text(scopeLabel))
            compose.onNodeWithText(details).performScrollTo().assertIsDisplayed()
            if (ip.isLoopbackAddress) sameDevice.performScrollTo().assertIsDisplayed() else sameDevice.assertDoesNotExist()
        }
    }

    @Test
    fun failedListenerShowsItsReasonAndOffersRetryUntilRecovery() {
        showAddresses(pending)
        val retry = compose.onNode(retryAction())
        retry.assertDoesNotExist()
        for ((reason, message) in listOf(
            ServerFailure.AddressUnavailable to R.string.mjpeg_server_address_unavailable,
            ServerFailure.IoFailure to R.string.mjpeg_server_io_failure,
            ServerFailure.Unknown to R.string.mjpeg_server_unknown_failure,
        )) {
            replaceAddresses(pending.copy(status = ServerStatus.Failed(reason)))
            retry.performScrollTo().assertIsDisplayed().assertIsEnabled().assertTextEquals(text(message))
            replaceAddresses(listening)
            compose.onNodeWithText(text(message)).assertDoesNotExist()
            retry.assertDoesNotExist()
        }
    }

    @Test
    fun openingUsesThePublicAddressAndSharingAndCopyingUseTheCurrentLink() {
        showAddresses(listening)
        compose.onNodeWithText(PROTECTED_URL).assertDoesNotExist()
        val address = compose.onNodeWithText(PUBLIC_URL)
        address.assertIsDisplayed().assertIsEnabled().performClick()
        val open = takeIntent(Intent.ACTION_VIEW)
        assertEquals(PUBLIC_URL, open.dataString)
        assertTrue(open.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertShareAndCopy(PROTECTED_URL)
        copyFromMenu(R.string.mjpeg_address_copy_page, PROTECTED_URL)
        copyFromMenu(R.string.mjpeg_address_copy_jpeg, "${PUBLIC_URL}jpeg?token=$ENCODED_TOKEN")
        copyFromMenu(R.string.mjpeg_address_copy_mjpeg, "${PUBLIC_URL}mjpeg?token=$ENCODED_TOKEN")

        action(R.string.mjpeg_address_copy_options_description).performClick()
        val jpeg = compose.onNodeWithText(text(R.string.mjpeg_address_copy_jpeg))
        jpeg.assertIsDisplayed()
        replaceAddresses(pending)
        jpeg.assertDoesNotExist()
        address.assertIsDisplayed().assertIsNotEnabled()
        assertShareAndCopy(PUBLIC_URL)
        copyFromMenu(R.string.mjpeg_address_copy_jpeg, "${PUBLIC_URL}jpeg")

        replaceAddresses(pending.copy(status = ServerStatus.Failed(ServerFailure.AddressUnavailable)))
        address.assertIsNotEnabled()
        replaceAddresses(pending.copy(serverId = null, status = ServerStatus.PermissionRequired))
        address.assertIsNotEnabled()
    }

    @Test
    fun failedOpenAndShareEachShowOneShortMessageForTheAttemptedAction() {
        showAddresses(listening)
        val open = compose.onNodeWithText(PUBLIC_URL)
        val share = action(R.string.mjpeg_address_share_description)
        for (failure in listOf(ActivityNotFoundException(), SecurityException())) {
            val openError = if (failure is ActivityNotFoundException) {
                R.string.mjpeg_address_error_browser_not_found
            } else {
                R.string.mjpeg_address_error_open
            }
            compose.runOnIdle { launchFailure = failure }
            assertLaunchFailure(open, Intent.ACTION_VIEW, openError)
            assertLaunchFailure(share, Intent.ACTION_CHOOSER, R.string.mjpeg_address_error_share)
        }
    }

    @Test
    fun rotatingOrLosingTheLinkClosesTheQrDialogAndReopeningUsesTheCurrentUrl() {
        showAddresses(listening)
        val qr = action(R.string.mjpeg_address_qr_code_description)
        val image = hasContentDescription(text(R.string.mjpeg_address_qr_image_description))
        qr.performClick()
        compose.waitUntilExactlyOneExists(image, timeoutMillis = 5_000, useUnmergedTree = true)
        compose.onNode(image, useUnmergedTree = true).assertIsDisplayed()

        val rotated = "$PUBLIC_URL?token=rotated%2Btoken"
        replaceAddresses(listening.copy(accessUrl = SecretValue(rotated)))
        compose.onNode(isDialog()).assertDoesNotExist()
        qr.performClick()
        compose.waitUntilExactlyOneExists(image, timeoutMillis = 5_000, useUnmergedTree = true)
        val actual = compose.onNode(image, useUnmergedTree = true).captureToImage(timeoutMillis = 5_000).asAndroidBitmap()
        val expected = rotated.generateQRBitmap(actual.width)
        // Compare the payload area without including the dialog's rounded corners.
        val inset = actual.width / 8
        val size = actual.width - 2 * inset
        fun center(bitmap: Bitmap) = Bitmap.createBitmap(bitmap, inset, inset, size, size)
        assertTrue(center(actual).sameAs(center(expected)), "The reopened QR must encode the rotated URL")

        replaceAddresses(pending)
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun queuedQrClickCannotOpenThePreviousLinkAfterReplacement() {
        val url = "http://[2001:db8::89]:9000/"
        showAddresses(scoped.copy(status = ServerStatus.Listening, accessUrl = SecretValue("$url?token=$ENCODED_TOKEN")))
        val qr = compose.onNodeWithContentDescription(compose.activity.getString(R.string.mjpeg_address_qr_code_description, url))
        qr.performSemanticsAction(SemanticsActions.OnClick) { click ->
            // Deliver the old click in the same turn as a link change, before the new row can compose.
            addresses.value = listOf(scoped)
            click()
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        qr.performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        // The portable URL stays the same, but a different IPv6 zone replaces the row.
        replaceAddresses(otherZone)
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun retryFollowsTheScopedServerWhenPortableUrlsCoincideAndRowsReorder() {
        val failed = ServerStatus.Failed(ServerFailure.AddressUnavailable)
        val first = scoped.copy(status = failed)
        val second = otherZone.copy(status = failed)
        val url = "http://[2001:db8::89]:9000/"
        val retry = retryAction(url)
        showAddresses(first, second)
        compose.onAllNodes(retry)[0].performScrollTo().performClick()
        replaceAddresses(second, first)
        compose.onAllNodes(retry)[0].performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf(serverId, replacementId), retries) }
    }

    @Test
    @Config(sdk = [32, 33])
    fun directAndMenuCopiesShowAppFeedbackOnlyBeforeAndroid13() {
        showAddresses(pending)
        val before = ShadowToast.shownToastCount()
        copyPage(PUBLIC_URL)
        assertCopyFeedback(before, copies = 1)
        copyFromMenu(R.string.mjpeg_address_copy_jpeg, "${PUBLIC_URL}jpeg")
        assertCopyFeedback(before, copies = 2)
    }

    @Test
    fun retryTargetsTheDisplayedServerEvenWhenTheBindWasDenied() {
        showAddresses(pending.copy(status = ServerStatus.Failed(ServerFailure.AddressUnavailable)))
        val retry = compose.onNode(retryAction())
        retry.performClick()
        compose.runOnIdle { assertEquals(listOf(serverId), retries) }

        replaceAddresses(pending.copy(serverId = replacementId, status = ServerStatus.Failed(ServerFailure.PermissionDenied)))
        retry.assertIsDisplayed().assertTextEquals(text(R.string.mjpeg_server_permission_denied)).performClick()
        compose.runOnIdle {
            assertEquals(listOf(serverId, replacementId), retries)
            assertTrue(permissions.requests.isEmpty())
        }
    }

    @Test
    fun replacingTheFailedServerDuringPressCancelsRetryAtTheSameAddress() {
        val failed = pending.copy(status = ServerStatus.Failed(ServerFailure.AddressUnavailable))
        showAddresses(failed)
        val retry = compose.onNode(retryAction())
        val buttonCenter = retry.performScrollTo().assertIsEnabled().fetchSemanticsNode().boundsInRoot.center

        compose.onRoot().performTouchInput { down(buttonCenter) }
        replaceAddresses(failed.copy(serverId = replacementId))
        retry.assertIsEnabled()
        compose.onRoot().performTouchInput { up() }
        compose.runOnIdle { assertTrue(retries.isEmpty()) }

        retry.performClick()
        compose.runOnIdle { assertEquals(listOf(replacementId), retries) }
    }

    @Test
    fun freshGrantHidesTheRequestWhileTheHostIsStillRequesting() {
        showAddresses(pending.copy(serverId = null, status = ServerStatus.PermissionRequired))
        val request = compose.onNodeWithText(text(R.string.mjpeg_local_network_permission_request))
        val settings = compose.onNodeWithText(text(R.string.mjpeg_local_network_permission_open_settings))
        val retry = compose.onNode(retryAction())
        retry.assertDoesNotExist()
        request.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(RuntimePermission.LocalNetwork), permissions.requests)
            permissions.localNetworkState.value = PermissionState.Requesting
        }
        request.assertIsNotEnabled()
        compose.runOnIdle { permissions.localNetworkState.value = PermissionState.SettingsSuggested }
        settings.assertIsEnabled().performClick()
        compose.runOnIdle {
            permissions.localNetworkGranted = true
            permissions.localNetworkState.value = PermissionState.Requesting
        }

        compose.onNodeWithText(text(R.string.mjpeg_server_pending)).assertIsDisplayed()
        retry.assertDoesNotExist()
        request.assertDoesNotExist()
        settings.assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(listOf(RuntimePermission.LocalNetwork, RuntimePermission.LocalNetwork), permissions.requests)
            assertTrue(retries.isEmpty())
        }
    }

    @Test
    fun pinHintRequiresAListeningAddressBeyondLoopback() {
        val loopback = listening.copy(
            ip = NetworkAddress(InetAddress.getByName("127.0.0.1"), "lo", InterfaceType.Other).ipKey,
            serverId = replacementId,
            address = "127.0.0.1",
            category = AddressCategory.Loopback,
            accessUrl = SecretValue("http://127.0.0.1:9000/?token=$ENCODED_TOKEN"),
        )
        pin.value = SecretValue("123456")
        showAddresses(loopback, pending)
        val pinLabel = compose.onNodeWithText(text(R.string.mjpeg_stream_pin_label))
        val hint = compose.onNodeWithText(text(R.string.mjpeg_stream_access_hint))
        pinLabel.assertExists()
        hint.assertDoesNotExist()
        replaceAddresses(loopback, listening)
        hint.performScrollTo().assertIsDisplayed()
        compose.runOnIdle { pin.value = null }
        pinLabel.assertDoesNotExist()
        hint.assertDoesNotExist()
    }

    private fun showAddresses(vararg rows: AddressServer) {
        addresses.value = rows.toList()
        val context = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent) {
                intents += Intent(intent)
                launchFailure?.let { throw it }
            }
        }
        compose.setContent {
            MjpegTestTheme {
                CompositionLocalProvider(
                    LocalClipboard provides clipboard,
                    LocalContext provides context,
                    LocalRuntimePermissions provides permissions,
                ) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        StreamAddressesContent(
                            addressServers = addresses.value,
                            isDiscovering = discovering.value,
                            appliedPin = pin.value,
                            hidePinOnCapture = false,
                            expanded = true,
                            onExpandedChange = {},
                            onRetry = retries::add,
                        )
                    }
                }
            }
        }
    }

    private fun replaceAddresses(vararg rows: AddressServer) {
        compose.runOnIdle { addresses.value = rows.toList() }
    }

    private fun assertShareAndCopy(expectedLink: String) {
        action(R.string.mjpeg_address_share_description).performClick()
        val chooser = takeIntent(Intent.ACTION_CHOOSER)
        val share = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, share.action)
        assertEquals("text/plain", share.type)
        assertEquals(expectedLink, share.getStringExtra(Intent.EXTRA_TEXT))
        copyPage(expectedLink)
    }

    private fun takeIntent(expectedAction: String): Intent = compose.runOnIdle {
        val intent = intents.single()
        intents.clear()
        assertEquals(expectedAction, intent.action)
        intent
    }

    private fun assertLaunchFailure(button: SemanticsNodeInteraction, action: String, error: Int) {
        val before = ShadowToast.shownToastCount()
        button.performClick()
        takeIntent(action)
        assertShortToast(before + 1, error)
    }

    private fun copyPage(expected: String) {
        action(R.string.mjpeg_address_copy_description).performClick()
        assertCopied(expected)
    }

    private fun copyFromMenu(item: Int, expected: String) {
        action(R.string.mjpeg_address_copy_options_description).performClick()
        compose.onNodeWithText(text(item)).performClick()
        assertCopied(expected)
    }

    private fun assertCopied(expected: String) {
        compose.runOnIdle { clipboard.assertSensitiveCopy(text(R.string.mjpeg_address_link), expected) }
    }

    private fun assertCopyFeedback(before: Int, copies: Int) {
        if (Build.VERSION.SDK_INT == 32) {
            assertShortToast(before + copies, R.string.mjpeg_address_copied)
        } else {
            assertEquals(before, ShadowToast.shownToastCount())
        }
    }

    private fun assertShortToast(expectedCount: Int, message: Int) {
        assertEquals(expectedCount, ShadowToast.shownToastCount())
        assertEquals(text(message), ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_SHORT, ShadowToast.getLatestToast().duration)
    }

    private fun retryAction(url: String = PUBLIC_URL): SemanticsMatcher {
        val label = compose.activity.getString(R.string.mjpeg_server_retry_description, url)
        return SemanticsMatcher("Retry action: $label") { it.config.getOrNull(SemanticsActions.OnClick)?.label == label }
    }

    private fun action(description: Int) = compose.onNodeWithContentDescription(compose.activity.getString(description, PUBLIC_URL))
    private fun text(resource: Int): String = compose.activity.getString(resource)

    private companion object {
        const val PUBLIC_URL = "http://192.168.1.10:9000/"
        const val ENCODED_TOKEN = "a%20b%2Bc%2F%26%3F%3D%23%25"
        const val PROTECTED_URL = "$PUBLIC_URL?token=$ENCODED_TOKEN"
    }
}
