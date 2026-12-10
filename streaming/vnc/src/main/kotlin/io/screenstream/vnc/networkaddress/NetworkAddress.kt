package io.screenstream.vnc.networkaddress

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Collections

@Serializable
internal enum class AddressFamily { Ipv4, Ipv6 }

@Serializable
internal enum class InterfaceType { Wifi, Ethernet, Mobile, Vpn, Other }

@Serializable
internal enum class AddressCategory { Private, NonPrivate, Loopback, LinkLocal }

/** Address selection criteria match one selected value in each group. */
@Immutable
internal class NetworkAddressFilter(
    families: Set<AddressFamily>,
    interfaceTypes: Set<InterfaceType>,
    categories: Set<AddressCategory>,
) {
    val families: Set<AddressFamily> = Collections.unmodifiableSet(families.toSet())
    val interfaceTypes: Set<InterfaceType> = Collections.unmodifiableSet(interfaceTypes.toSet())
    val categories: Set<AddressCategory> = Collections.unmodifiableSet(categories.toSet())

    fun copy(
        families: Set<AddressFamily> = this.families,
        interfaceTypes: Set<InterfaceType> = this.interfaceTypes,
        categories: Set<AddressCategory> = this.categories,
    ): NetworkAddressFilter = NetworkAddressFilter(families, interfaceTypes, categories)

    override fun equals(other: Any?): Boolean =
        other is NetworkAddressFilter && families == other.families && interfaceTypes == other.interfaceTypes && categories == other.categories

    override fun hashCode(): Int =
        31 * (31 * families.hashCode() + interfaceTypes.hashCode()) + categories.hashCode()
}

/** InetAddress equality omits IPv6 scope, which is part of the listening endpoint. */
internal class IpAddressKey(ip: InetAddress) {
    val bytes: List<Byte> = Collections.unmodifiableList(ip.address.toList())

    private val scopeId: Int? = (ip as? Inet6Address)?.scopeId
    private val scopeInterface: String? = (ip as? Inet6Address)?.scopedInterface?.name

    val hasIpv6Scope: Boolean get() = (scopeId != null && scopeId != 0) || scopeInterface != null

    override fun equals(other: Any?): Boolean =
        other is IpAddressKey && bytes == other.bytes && scopeId == other.scopeId && scopeInterface == other.scopeInterface

    override fun hashCode(): Int = 31 * (31 * bytes.hashCode() + scopeId.hashCode()) + scopeInterface.hashCode()
}

internal class NetworkAddress(
    val ip: InetAddress,
    val interfaceName: String,
    val interfaceType: InterfaceType,
) {
    val requiresLocalNetworkPermission: Boolean
        get() = !ip.isLoopbackAddress && interfaceType != InterfaceType.Mobile && interfaceType != InterfaceType.Vpn

    val ipKey: IpAddressKey = IpAddressKey(ip)
    val family: AddressFamily get() = if (ip is Inet4Address) AddressFamily.Ipv4 else AddressFamily.Ipv6
    val category: AddressCategory get() = ip.category()

    override fun equals(other: Any?): Boolean = other is NetworkAddress &&
            ipKey == other.ipKey &&
            interfaceName == other.interfaceName &&
            interfaceType == other.interfaceType

    override fun hashCode(): Int {
        var result = ipKey.hashCode()
        result = 31 * result + interfaceName.hashCode()
        return 31 * result + interfaceType.hashCode()
    }

    companion object {
        val ORDER: Comparator<NetworkAddress> = compareBy(
            { it.interfaceName },
            { it.ip.hostAddress },
            { it.interfaceType.ordinal },
        )
    }
}

/** Selects one interface for each bindable IP and scope after applying the filter and permission. */
internal fun List<NetworkAddress>.select(
    filter: NetworkAddressFilter,
    allowLocalNetwork: Boolean = true,
): List<NetworkAddress> = Collections.unmodifiableList(
    filter { candidate ->
        (allowLocalNetwork || !candidate.requiresLocalNetworkPermission) &&
                candidate.family in filter.families &&
                candidate.interfaceType in filter.interfaceTypes &&
                candidate.category in filter.categories
    }.sortedWith(NetworkAddress.ORDER).distinctBy { it.ipKey },
)

internal fun InetAddress.isSupportedAddress(): Boolean =
    !isAnyLocalAddress && !isMulticastAddress && !(this is Inet6Address && isLinkLocalAddress)

private fun InetAddress.category(): AddressCategory {
    val bytes = address
    val first = bytes[0].toInt() and 0xff
    val second = bytes[1].toInt() and 0xff
    val isPrivate = if (this is Inet4Address) {
        first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168
    } else {
        first and 0xfe == 0xfc
    }
    return when {
        isLoopbackAddress -> AddressCategory.Loopback
        isLinkLocalAddress -> AddressCategory.LinkLocal
        isPrivate -> AddressCategory.Private
        else -> AddressCategory.NonPrivate
    }
}
