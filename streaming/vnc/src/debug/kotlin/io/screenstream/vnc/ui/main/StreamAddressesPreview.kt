package io.screenstream.vnc.ui.main

import android.content.res.Configuration.UI_MODE_NIGHT_NO
import android.content.res.Configuration.UI_MODE_NIGHT_YES
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.shared.qr.generateQRBitmap
import io.screenstream.vnc.server.VncServer.FailureReason
import io.screenstream.vnc.server.VncServer.ListenerFailure
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.ui.PreviewOverview
import io.screenstream.vnc.ui.PreviewPane
import io.screenstream.vnc.ui.UiController
import io.screenstream.vnc.ui.UiController.Action
import io.screenstream.vnc.ui.UiController.Address
import io.screenstream.vnc.ui.UiController.ListenerStatus
import io.screenstream.vnc.ui.VncCompactPreviews
import io.screenstream.vnc.ui.VncPreviewTheme
import io.screenstream.vnc.ui.VncPreviews
import io.screenstream.vnc.ui.VncTallCompactPreviews
import io.screenstream.vnc.ui.previewCertificate
import io.screenstream.vnc.ui.previewReady
import io.screenstream.vnc.ui.previewTls
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal val previewWifi = Address(
    host = "192.168.231.16",
    port = NetworkSettings.DEFAULT_PORT,
    interfaceName = "wlan0",
    status = ListenerStatus.Listening,
    addressId = 1L,
    interfaceType = InterfaceType.Wifi,
    category = AddressCategory.Private,
)
internal val previewBlockedWifi = previewWifi.copy(status = ListenerStatus.AccessBlocked, category = AddressCategory.Private)
internal val previewIpv6Wifi = previewWifi.copy(
    host = "2001:db8:abcd:ef01:2345:6789:abcd:1234",
    family = AddressFamily.Ipv6,
    category = AddressCategory.NonPrivate,
)

private val failedEthernet = previewWifi.copy(
    interfaceName = "eth0",
    interfaceType = InterfaceType.Ethernet,
    category = AddressCategory.Private,
    status = ListenerStatus.Failed(ListenerFailure(1L, FailureReason.PermissionDenied)),
)
private val failedVpn = previewIpv6Wifi.copy(
    host = "fd12:3456:789a:bcde:f012:3456:789a:bcde",
    interfaceName = "tun0",
    interfaceType = InterfaceType.Vpn,
    category = AddressCategory.Private,
    status = ListenerStatus.Failed(ListenerFailure(3L, FailureReason.AddressUnavailable)),
    addressId = 3L,
)
internal val previewFailedListeners = listOf(
    failedEthernet,
    failedEthernet.copy(
        host = "169.254.1.2",
        interfaceName = "eth1",
        category = AddressCategory.LinkLocal,
        addressId = 2L,
        status = ListenerStatus.Failed(ListenerFailure(2L, FailureReason.Unknown)),
    ),
    failedVpn,
)

internal fun UiController.State.withAddresses(rows: List<Address>): UiController.State {
    val data = checkNotNull(settings)
    val filter = NetworkAddressFilter(
        families = rows.map { it.family }.toSet(),
        interfaceTypes = rows.map { it.interfaceType }.toSet(),
        categories = rows.map { it.category }.toSet(),
    )
    return copy(settings = data.copy(network = data.network.copy(filter = filter)), addresses = rows)
}

@VncPreviews
@Composable
private fun VncOverviewPartialBindFailurePreview() {
    PreviewOverview(previewReady.withAddresses(listOf(failedVpn, previewWifi)))
}

@VncPreviews
@Composable
private fun VncOverviewMobileListeningDuringPermissionRequestPreview() {
    val mobile = previewIpv6Wifi.copy(
        interfaceName = "rmnet0",
        interfaceType = InterfaceType.Mobile,
        category = AddressCategory.NonPrivate,
        addressId = 2L,
    )
    val usb = previewWifi.copy(
        interfaceName = "usb0",
        interfaceType = InterfaceType.Other,
        category = AddressCategory.Private,
        status = ListenerStatus.PermissionRequired,
    )
    PermissionOverview(PermissionState.Requesting, listOf(mobile, usb))
}

@VncTallCompactPreviews
@Composable
private fun VncOverviewLoopbackPendingWithWifiPermissionRequestPreview() {
    val loopback = Address(
        host = "127.0.0.1",
        port = NetworkSettings.DEFAULT_PORT,
        interfaceName = "lo",
        status = ListenerStatus.Pending,
        addressId = 2L,
        category = AddressCategory.Loopback,
    )
    val wifi = previewWifi.copy(status = ListenerStatus.PermissionRequired, category = AddressCategory.Private)
    PermissionOverview(PermissionState.Requestable, listOf(loopback, wifi))
}

@VncTallCompactPreviews
@Composable
private fun VncOverviewMobileFailedWithVpnPermissionSettingsPreview() {
    val mobile = failedEthernet.copy(
        host = "100.64.1.2",
        status = ListenerStatus.Failed(ListenerFailure(1L, FailureReason.IoFailure)),
        interfaceName = "rmnet0",
        interfaceType = InterfaceType.Mobile,
        category = AddressCategory.NonPrivate,
    )
    val vpn = previewWifi.copy(
        host = "10.0.0.2",
        interfaceName = "tun0",
        interfaceType = InterfaceType.Vpn,
        category = AddressCategory.Private,
        addressId = 2L,
        status = ListenerStatus.PermissionRequired,
    )
    PermissionOverview(PermissionState.SettingsSuggested, listOf(mobile, vpn))
}

@Composable
private fun PermissionOverview(state: PermissionState, rows: List<Address>) {
    val permissions = remember(state) { PreviewPermissions(state) }
    CompositionLocalProvider(LocalRuntimePermissions provides permissions) {
        PreviewOverview(
            previewReady.withAddresses(rows).copy(
                setupEditable = rows.none { it.status == ListenerStatus.Pending },
                action = Action.Start(enabled = rows.any { it.status == ListenerStatus.Listening }),
            ),
        )
    }
}

private class PreviewPermissions(initial: PermissionState) : RuntimePermissions {
    private val status = MutableStateFlow(initial)
    override fun state(permission: RuntimePermission): StateFlow<PermissionState> = status
    override fun isGranted(permission: RuntimePermission): Boolean = false
    override fun tryRequest(permission: RuntimePermission): Boolean = false
}

@VncCompactPreviews
@Composable
private fun VncStreamAccessPasswordRevealedPreview() {
    PreviewPane {
        StreamAccessContent(
            access = previewTls,
            certificateWarning = null,
            certificate = previewCertificate,
            showAccessHint = true,
            revealed = true,
            onToggleVisibility = {},
        )
    }
}

@Preview(name = "208dp · 100% · English LTR · Light", widthDp = 208, heightDp = 208, locale = "en", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "208dp · 100% · English LTR · Dark", widthDp = 208, heightDp = 208, locale = "en", uiMode = UI_MODE_NIGHT_YES)
@Preview(name = "208dp · 100% · Urdu RTL · Light", widthDp = 208, heightDp = 208, locale = "ur", uiMode = UI_MODE_NIGHT_NO)
@Preview(name = "208dp · 100% · Urdu RTL · Dark", widthDp = 208, heightDp = 208, locale = "ur", uiMode = UI_MODE_NIGHT_YES)
private annotation class QrPreviews

@QrPreviews
@Composable
private fun VncAddressQrDialogGenerationFailedPreview() {
    VncPreviewTheme { AddressQrContent(qrResult = Result.failure(IllegalArgumentException()), onDismiss = {}) }
}

@QrPreviews
@Composable
private fun VncAddressQrDialogReadyPreview() {
    val size = with(LocalDensity.current) { 208.dp.roundToPx() }
    val bitmap = remember(size) { previewWifi.url.generateQRBitmap(size).asImageBitmap() }
    VncPreviewTheme { AddressQrContent(qrResult = Result.success(bitmap), onDismiss = {}) }
}
