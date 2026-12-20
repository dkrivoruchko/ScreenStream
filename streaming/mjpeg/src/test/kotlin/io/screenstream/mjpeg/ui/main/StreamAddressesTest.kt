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
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.mjpeg.R
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.MjpegTestTheme
import io.screenstream.mjpeg.ui.RecordingClipboard
import io.screenstream.mjpeg.ui.UiController.AddressServer
import io.screenstream.mjpeg.ui.UiController.ServerFailureReason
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
        addressId = 1,
        serverId = serverId,
        interfaceName = "wlan0",
        interfaceType = InterfaceType.Wifi,
        family = AddressFamily.Ipv4,
        isPrivate = true,
        address = "192.168.1.10",
        port = 9000,
        status = ServerStatus.Pending,
        accessUrl = null,
        isLoopback = false,
        isLinkLocal = false,
        isPortable = true,
    )
    private val listening = pending.copy(status = ServerStatus.Listening, accessUrl = SecretValue(PROTECTED_URL))
    private val addresses = mutableStateOf(listOf(pending))
    private val pin = mutableStateOf<SecretValue?>(null)
    private val permissions = RecordingRuntimePermissions(PermissionState.Requestable)
    private val retries = mutableListOf<Uuid>()
    private val clipboard = RecordingClipboard()
    private val intents = mutableListOf<Intent>()
    private var launchFailure: RuntimeException? = null

    @Test
    fun openingUsesThePublicAddressAndSharingAndCopyingUseTheCurrentLink() {
        showAddresses(listening)
        compose.onNodeWithText(PROTECTED_URL).assertDoesNotExist()
        assertOpenShareAndCopy(PROTECTED_URL)
        copyFromMenu(R.string.mjpeg_address_copy_page, PROTECTED_URL)
        copyFromMenu(R.string.mjpeg_address_copy_jpeg, "${PUBLIC_URL}jpeg?token=$ENCODED_TOKEN")
        copyFromMenu(R.string.mjpeg_address_copy_mjpeg, "${PUBLIC_URL}mjpeg?token=$ENCODED_TOKEN")

        action(R.string.mjpeg_address_copy_options_description).performClick()
        val jpeg = compose.onNodeWithText(text(R.string.mjpeg_address_copy_jpeg))
        jpeg.assertIsDisplayed()
        replaceAddresses(pending)
        jpeg.assertDoesNotExist()
        assertOpenShareAndCopy(PUBLIC_URL)
        copyFromMenu(R.string.mjpeg_address_copy_jpeg, "${PUBLIC_URL}jpeg")
    }

    @Test
    fun failedOpenAndShareEachShowOneShortMessageForTheAttemptedAction() {
        showAddresses(pending)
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
        showAddresses(listening)
        val qr = action(R.string.mjpeg_address_qr_code_description)
        qr.performSemanticsAction(SemanticsActions.OnClick) { click ->
            // Deliver the old click in the same turn as a link change, before the new row can compose.
            addresses.value = listOf(pending)
            click()
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        qr.performClick()
        compose.onNode(isDialog()).assertIsDisplayed()
        replaceAddresses(pending.copy(addressId = 2, serverId = replacementId))
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    @Test
    fun retryFollowsTheScopedServerWhenPortableUrlsCoincideAndRowsReorder() {
        val host = "2001:db8::89"
        val first = pending.copy(
            family = AddressFamily.Ipv6,
            address = "$host%7",
            isPrivate = false,
            status = ServerStatus.Failed(ServerFailureReason.AddressUnavailable),
        )
        val second = first.copy(addressId = 2, serverId = replacementId, address = "$host%8", interfaceName = "wlan1")
        val url = "http://[$host]:9000/"
        val retry = hasContentDescription(compose.activity.getString(R.string.mjpeg_server_retry_description, url))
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
        showAddresses(pending.copy(status = ServerStatus.Failed(ServerFailureReason.AddressUnavailable)))
        val retry = action(R.string.mjpeg_server_retry_description)
        retry.performClick()
        compose.runOnIdle { assertEquals(listOf(serverId), retries) }

        replaceAddresses(pending.copy(serverId = replacementId, status = ServerStatus.Failed(ServerFailureReason.PermissionDenied)))
        compose.onNodeWithText(text(R.string.mjpeg_server_permission_denied)).assertIsDisplayed()
        retry.performClick()
        compose.runOnIdle {
            assertEquals(listOf(serverId, replacementId), retries)
            assertTrue(permissions.requests.isEmpty())
        }
    }

    @Test
    fun freshGrantHidesTheRequestWhileTheHostIsStillRequesting() {
        showAddresses(pending.copy(serverId = null, status = ServerStatus.Failed(ServerFailureReason.PermissionDenied)))
        val request = compose.onNodeWithText(text(R.string.mjpeg_local_network_permission_request))
        val settings = compose.onNodeWithText(text(R.string.mjpeg_local_network_permission_open_settings))
        val retry = action(R.string.mjpeg_server_retry_description)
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
            addressId = 2,
            serverId = replacementId,
            address = "127.0.0.1",
            isPrivate = false,
            isLoopback = true,
            accessUrl = SecretValue("http://127.0.0.1:9000/?token=$ENCODED_TOKEN"),
        )
        pin.value = SecretValue("123456")
        showAddresses(loopback, pending)
        val pinLabel = compose.onNodeWithText(text(R.string.mjpeg_stream_pin_label))
        val hint = compose.onNodeWithText(text(R.string.mjpeg_stream_pin_hint_access))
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

    private fun assertOpenShareAndCopy(expectedLink: String) {
        compose.onNodeWithText(PUBLIC_URL).assertIsDisplayed().performClick()
        val open = takeIntent(Intent.ACTION_VIEW)
        assertEquals(PUBLIC_URL, open.dataString)
        assertTrue(open.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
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
        compose.runOnIdle { clipboard.assertSensitiveCopy(text(R.string.mjpeg_address_copy_url), expected) }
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

    private fun action(description: Int) = compose.onNodeWithContentDescription(compose.activity.getString(description, PUBLIC_URL))
    private fun text(resource: Int): String = compose.activity.getString(resource)

    private companion object {
        const val PUBLIC_URL = "http://192.168.1.10:9000/"
        const val ENCODED_TOKEN = "a%20b%2Bc%2F%26%3F%3D%23%25"
        const val PROTECTED_URL = "$PUBLIC_URL?token=$ENCODED_TOKEN"
    }
}
