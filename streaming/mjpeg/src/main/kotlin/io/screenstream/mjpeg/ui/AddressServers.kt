package io.screenstream.mjpeg.ui

import android.net.Uri
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.settings.SecretValue
import java.net.Inet6Address

internal fun Collection<AddressGroup>.mapAddressServers(
    port: Int?,
    servers: List<HttpDelivery.ServerInfo>,
    localNetworkPermissionGranted: Boolean,
    appliedToken: SecretValue?,
): List<UiController.AddressServer> = if (port == null) emptyList() else map { address ->
    address.mapAddressServer(
        port = port,
        server = servers.firstOrNull { it.ip == address.ip },
        localNetworkPermissionGranted = localNetworkPermissionGranted,
        appliedToken = appliedToken,
    )
}

/** Advertise portable URLs from applied access only; saved preferences may still be unapplied. */
internal fun AddressGroup.mapAddressServer(
    port: Int,
    server: HttpDelivery.ServerInfo?,
    localNetworkPermissionGranted: Boolean,
    appliedToken: SecretValue?,
): UiController.AddressServer {
    val allowed = isAllowed(localNetworkPermissionGranted)
    val address = representative.ip
    val host = address.hostAddress.orEmpty()
    val status = if (!allowed) {
        UiController.ServerStatus.PermissionRequired
    } else {
        when (val state = server?.state) {
            null, HttpDelivery.ServerState.Pending -> UiController.ServerStatus.Pending
            HttpDelivery.ServerState.Listening -> UiController.ServerStatus.Listening
            is HttpDelivery.ServerState.Failed -> UiController.ServerStatus.Failed(state.reason)
        }
    }
    val portableHost = host.substringBefore('%')
    val category = representative.category
    val portable = portableHost.isNotBlank() && port in 1..65535 &&
            !address.isAnyLocalAddress && !address.isMulticastAddress &&
            !(address is Inet6Address && (category == AddressCategory.LinkLocal || address.isSiteLocalAddress))
    val accessUrl = if (status == UiController.ServerStatus.Listening && portable) {
        val builder = Uri.Builder()
            .scheme("http")
            .encodedAuthority(if (address is Inet6Address) "[$portableHost]:$port" else "$portableHost:$port")
            .path("/")
        appliedToken?.let { builder.appendQueryParameter("token", it.value) }
        SecretValue(builder.build().toString())
    } else {
        null
    }

    return UiController.AddressServer(
        ip = ip,
        serverId = if (allowed) server?.id else null,
        interfaceType = representative.interfaceType,
        family = representative.family,
        category = category,
        address = host,
        port = port,
        status = status,
        accessUrl = accessUrl,
        isPortable = portable,
    )
}
