package io.screenstream.mjpeg.ui.main

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import io.screenstream.core.compose.LocalRuntimePermissions
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.permission.PermissionState
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.core.permission.RuntimePermissions
import io.screenstream.mjpeg.http.HttpDelivery.ServerFailure
import io.screenstream.mjpeg.http.HttpDelivery.ServerInfo
import io.screenstream.mjpeg.http.HttpDelivery.ServerState
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.NetworkSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.MjpegCompactPreviews
import io.screenstream.mjpeg.ui.MjpegPreviews
import io.screenstream.mjpeg.ui.MjpegTallCompactPreviews
import io.screenstream.mjpeg.ui.PreviewOverview
import io.screenstream.mjpeg.ui.UiController
import io.screenstream.mjpeg.ui.UiController.AddressServer
import io.screenstream.mjpeg.ui.mapAddressServer
import io.screenstream.mjpeg.ui.previewInstanceId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.InetAddress
import kotlin.uuid.Uuid

internal fun previewListeningWifi(ip: String, appliedToken: SecretValue? = null): AddressServer =
    NetworkAddress(InetAddress.getByName(ip), "wlan0", InterfaceType.Wifi).planned(ServerState.Listening, appliedToken)

private fun NetworkAddress.planned(state: ServerState?, appliedToken: SecretValue? = null): AddressServer {
    val port = NetworkSettings.DEFAULT_HTTP_PORT
    val address = AddressGroup.groupByIp(listOf(this), emptyMap()).values.single()
    val server = state?.let { ServerInfo(Uuid.random(), ipKey, port, it) }
    return address.mapAddressServer(port, server, localNetworkPermissionGranted = server != null, appliedToken = appliedToken)
}

// A missing grant excludes these groups from the plan. A denied bind keeps its UUID and Retry.
private val blockedWifi = NetworkAddress(InetAddress.getByName("192.168.1.5"), "wlan0", InterfaceType.Wifi)
    .planned(state = null)
private val blockedVpn = NetworkAddress(InetAddress.getByName("10.0.0.2"), "tun0", InterfaceType.Vpn)
    .planned(state = null)

// Mobile-only groups do not need the grant.
private val mobile = NetworkAddress(InetAddress.getByName("100.64.1.2"), "rmnet0", InterfaceType.Mobile)

@MjpegPreviews
@Composable
private fun MobileListeningWhileRequestingPermissionPreview() {
    val listening = remember { mobile.planned(ServerState.Listening) }
    PermissionOverview(PermissionState.Requesting, listOf(listening, blockedWifi))
}

@MjpegTallCompactPreviews
@Composable
private fun PendingLoopbackWithPermissionRequestPreview() {
    val loopback = remember {
        NetworkAddress(InetAddress.getByName("127.0.0.1"), "lo", InterfaceType.Other).planned(ServerState.Pending)
    }
    PermissionOverview(PermissionState.Requestable, listOf(loopback, blockedWifi), appliedPin = SecretValue("012345"))
}

@MjpegCompactPreviews
@Composable
private fun FailedMobileWithVpnPermissionSettingsPreview() {
    val failed = remember { mobile.planned(ServerState.Failed(ServerFailure.IoFailure, attempts = 1)) }
    PermissionOverview(PermissionState.SettingsSuggested, listOf(failed, blockedVpn))
}

internal val previewFailedListeners = listOf(
    NetworkAddress(InetAddress.getByName("192.168.1.8"), "eth0", InterfaceType.Ethernet)
        .planned(ServerState.Failed(ServerFailure.AddressUnavailable, attempts = 1)),
    NetworkAddress(InetAddress.getByName("169.254.1.2"), "eth1", InterfaceType.Ethernet)
        .planned(ServerState.Failed(ServerFailure.PermissionDenied, attempts = 1)),
    NetworkAddress(InetAddress.getByName("fd01:2345:6789::1"), "wlan0", InterfaceType.Wifi)
        .planned(ServerState.Failed(ServerFailure.Unknown, attempts = 1)),
)

@Composable
private fun PermissionOverview(state: PermissionState, servers: List<AddressServer>, appliedPin: SecretValue? = null) {
    val permissions = remember(state) { PreviewPermissions(state) }
    CompositionLocalProvider(LocalRuntimePermissions provides permissions) {
        PreviewOverview(
            UiController.State(
                instanceId = previewInstanceId,
                action = UiController.Action.Start(enabled = servers.any { it.status == UiController.ServerStatus.Listening }),
                addressServers = servers,
                editPolicy = MjpegSettings.EditPolicy.All,
                appliedPin = appliedPin,
                statistics = UiController.Statistics(outgoingBytesPerSecond = 0.0),
            ),
        )
    }
}

private class PreviewPermissions(initial: PermissionState) : RuntimePermissions {
    private val denied = MutableStateFlow(initial)

    override fun state(permission: RuntimePermission): StateFlow<PermissionState> = denied
    override fun isGranted(permission: RuntimePermission): Boolean = false
    override fun tryRequest(permission: RuntimePermission): Boolean = false
}
