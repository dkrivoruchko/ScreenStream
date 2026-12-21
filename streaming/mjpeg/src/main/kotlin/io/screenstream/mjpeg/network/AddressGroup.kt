package io.screenstream.mjpeg.network

import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.core.networkaddress.NetworkAddress

/** All selected interfaces sharing one scoped IP, including those blocked by a missing grant. */
internal class AddressGroup private constructor(addresses: List<NetworkAddress>, previousName: String?) {
    val representative: NetworkAddress = addresses.firstOrNull { it.interfaceName == previousName } ?: addresses.first()
    val ip: IpKey get() = representative.ipKey
    val interfaceNames: Set<String> = addresses.mapTo(mutableSetOf()) { it.interfaceName }

    private val requiresLocalPermission = representative.category != AddressCategory.Loopback && addresses.any {
        when (it.interfaceType) {
            // Android 17 can block peers inside a VPN interface's own local prefix without the grant.
            InterfaceType.Wifi, InterfaceType.Ethernet, InterfaceType.Vpn, InterfaceType.Other -> true
            InterfaceType.Mobile -> false
        }
    }

    fun isAllowed(granted: Boolean): Boolean = granted || !requiresLocalPermission

    /** Losing even a secondary interface can invalidate an existing socket for this IP. */
    fun retainsInterfacesOf(previous: AddressGroup): Boolean = interfaceNames.containsAll(previous.interfaceNames)

    companion object {
        fun groupByIp(
            addresses: List<NetworkAddress>,
            previous: Map<IpKey, AddressGroup>,
        ): Map<IpKey, AddressGroup> = addresses.groupBy { it.ipKey }.mapValues { (ip, groupedAddresses) ->
            AddressGroup(groupedAddresses, previous[ip]?.representative?.interfaceName)
        }
    }
}
