package io.screenstream.vnc.ui.main

import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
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
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.shared.qr.generateQRBitmap
import io.screenstream.vnc.R
import io.screenstream.vnc.server.VncServer.FailureReason
import io.screenstream.vnc.server.VncServer.ListenerFailure
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.ui.RecordingClipboard
import io.screenstream.vnc.ui.UiController.Address
import io.screenstream.vnc.ui.UiController.ListenerStatus
import io.screenstream.vnc.ui.VncTestTheme
import kotlinx.coroutines.flow.MutableStateFlow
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
internal class StreamAddressesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val url = "vnc://[2001:db8::9]:5901"
    private val address = Address("2001:db8::9", 5901, "wlan0", ListenerStatus.Listening, addressId = 7)
    private val row = mutableStateOf(address)
    private val clipboard = RecordingClipboard()
    private val intents = mutableListOf<Intent>()
    private val retries = mutableListOf<Address>()
    private val permission = MutableStateFlow(PermissionState.Requestable)
    private val requests = mutableListOf<RuntimePermission>()

    @Test
    fun retryUsesTheLatestFailureAndOnlyAListeningAddressCanLaunchTheViewer() {
        row.value = address.copy(status = ListenerStatus.Pending)
        show()
        val open = compose.onNodeWithText(url)
        open.assertIsNotEnabled()
        val failed = address.copy(status = ListenerStatus.Failed(ListenerFailure(1, FailureReason.IoFailure)))
        compose.runOnIdle { row.value = failed }
        open.assertIsNotEnabled()
        val retry = compose.onNodeWithText(text(R.string.vnc_server_io_failure))
        retry.assertExists()
        val current = failed.copy(status = ListenerStatus.Failed(ListenerFailure(2, FailureReason.IoFailure)))
        compose.runOnIdle { row.value = current }
        retry.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(current), retries)
            row.value = address
        }
        retry.assertDoesNotExist()
        open.assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(Intent.ACTION_VIEW, intents.single().action)
            assertEquals(url, intents.single().dataString)
        }
    }

    @Test
    fun permissionPromptDisablesDuringRequestAndDisappearsBeforeListenerAcknowledgment() {
        row.value = address.copy(status = ListenerStatus.PermissionRequired)
        show()
        val request = compose.onNodeWithText(text(R.string.vnc_local_network_permission_request))
        request.performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(listOf(RuntimePermission.LocalNetwork), requests)
            permission.value = PermissionState.Requesting
        }
        request.assertIsNotEnabled()
        compose.runOnIdle { permission.value = PermissionState.SettingsSuggested }
        val settings = compose.onNodeWithText(text(R.string.vnc_local_network_permission_open_settings))
        settings.assertIsEnabled()
        compose.runOnIdle { permission.value = PermissionState.Granted }
        settings.assertDoesNotExist()
        compose.onNodeWithText(text(R.string.vnc_server_pending)).assertExists()
        compose.onNodeWithText(url).assertIsNotEnabled()
    }

    @Test
    fun ipv6ShareAndCopyKeepBracketsAndExcludeCredentials() {
        show()
        action(R.string.vnc_address_share_description).performClick()
        val chooser = compose.runOnIdle { intents.single() }
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val share = checkNotNull(chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java))
        assertEquals(Intent.ACTION_SEND, share.action)
        assertEquals(url, share.getStringExtra(Intent.EXTRA_TEXT))
        action(R.string.vnc_address_copy_description).performClick()
        for (label in listOf(R.string.vnc_address_copy_host_port, R.string.vnc_address_copy_host_double_colon_port)) {
            action(R.string.vnc_address_copy_options_description).performClick()
            compose.onNodeWithText(text(label)).performClick()
        }
        compose.runOnIdle {
            val copied = clipboard.writes.map { checkNotNull(it).clipData.getItemAt(0).text.toString() }
            assertEquals(listOf(url, "[2001:db8::9]:5901", "[2001:db8::9]::5901"), copied)
        }
    }

    @Test
    fun qrEncodesOnlyTheViewerUrlAndClosesWhenThePortChanges() {
        show()
        action(R.string.vnc_address_qr_code_description).performClick()
        val image = hasContentDescription(text(R.string.vnc_address_qr_image_description))
        compose.waitUntilExactlyOneExists(image, timeoutMillis = 5_000, useUnmergedTree = true)
        val actual = compose.onNode(image, useUnmergedTree = true).captureToImage(timeoutMillis = 5_000).asAndroidBitmap()
        val expected = url.generateQRBitmap(actual.width)
        // Compare the QR modules without the rounded corners of the dialog.
        val inset = actual.width / 8
        val side = actual.width - 2 * inset
        fun payload(bitmap: Bitmap) = Bitmap.createBitmap(bitmap, inset, inset, side, side)
        assertTrue(payload(actual).sameAs(payload(expected)))
        compose.runOnIdle { row.value = address.copy(port = 5902) }
        compose.onNode(isDialog()).assertDoesNotExist()
    }

    private fun text(id: Int) = compose.activity.getString(id)

    private fun action(id: Int) = compose.onNodeWithContentDescription(compose.activity.getString(id, url)).performScrollTo()

    private fun show() {
        val access = AccessSettings(vncAuth = PasswordSettings(password = SecretValue("Secret42")))
        val context = object : ContextWrapper(compose.activity) {
            override fun startActivity(intent: Intent) {
                intents += intent
            }
        }
        val permissions = object : RuntimePermissions {
            override fun state(permission: RuntimePermission) = this@StreamAddressesTest.permission

            override fun isGranted(permission: RuntimePermission) = state(permission).value == PermissionState.Granted

            override fun tryRequest(permission: RuntimePermission): Boolean = requests.add(permission)
        }
        compose.setContent {
            VncTestTheme {
                CompositionLocalProvider(
                    LocalClipboard provides clipboard,
                    LocalContext provides context,
                    LocalRuntimePermissions provides permissions,
                ) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        StreamAddressesContent(
                            addresses = listOf(row.value),
                            discovering = false,
                            access = access,
                            attempt = null,
                            certificateWarning = null,
                            certificate = null,
                            expanded = true,
                            onExpandedChange = {},
                            onRetry = retries::add,
                        )
                    }
                }
            }
        }
    }
}
