package io.screenstream.mjpeg.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.ui.PreviewPane
import io.screenstream.mjpeg.ui.UiController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.uuid.Uuid

private val wifi = UiController.AddressServer(
    addressId = 1L,
    serverId = null,
    interfaceName = "wlan0",
    interfaceType = InterfaceType.Wifi,
    family = AddressFamily.Ipv4,
    isPrivate = true,
    address = "192.168.1.5",
    port = 8080,
    status = UiController.ServerStatus.Failed(UiController.ServerFailureReason.PermissionDenied),
    accessUrl = null,
    isLoopback = false,
    isLinkLocal = false,
    isPortable = true,
)

@Preview(name = "LAN request and pending loopback · DE", widthDp = 280, locale = "de", fontScale = 1.5f)
@Composable
private fun AddressRequestPreview() {
    val loopback = wifi.copy(
        addressId = 3L,
        serverId = Uuid.parse("00000000-0000-4000-8000-000000000003"),
        interfaceName = "lo",
        interfaceType = InterfaceType.Other,
        isPrivate = false,
        address = "127.0.0.1",
        status = UiController.ServerStatus.Pending,
        isLoopback = true,
    )
    AddressStatusCard(PermissionState.Requestable, listOf(loopback, wifi))
}

@Preview(name = "LAN permission and VPN retry · DE", widthDp = 320, locale = "de", fontScale = 1.15f)
@Preview(name = "LAN settings · AR", widthDp = 280, locale = "ar", fontScale = 2f)
@Composable
private fun AddressStatusPreview() {
    val vpn = wifi.copy(
        addressId = 2L,
        serverId = Uuid.parse("00000000-0000-4000-8000-000000000002"),
        interfaceName = "tun0",
        interfaceType = InterfaceType.Vpn,
        address = "10.0.0.2",
        status = UiController.ServerStatus.Failed(UiController.ServerFailureReason.IoFailure),
    )
    AddressStatusCard(PermissionState.SettingsSuggested, listOf(wifi, vpn))
}

@Composable
private fun AddressStatusCard(permissionState: PermissionState, servers: List<UiController.AddressServer>) {
    val permissions = remember(permissionState) { PreviewPermissions(permissionState) }
    PreviewPane {
        CompositionLocalProvider(LocalRuntimePermissions provides permissions) {
            StreamAddressesContent(
                addressServers = servers,
                appliedPin = null,
                hidePinOnCapture = false,
                expanded = true,
                onExpandedChange = {},
                onRetry = {},
            )
        }
    }
}

private class PreviewPermissions(initial: PermissionState) : RuntimePermissions {
    private val denied = MutableStateFlow(initial)

    override fun state(permission: RuntimePermission): StateFlow<PermissionState> = denied
    override fun isGranted(permission: RuntimePermission): Boolean = false
    override fun tryRequest(permission: RuntimePermission): Boolean = false
}
