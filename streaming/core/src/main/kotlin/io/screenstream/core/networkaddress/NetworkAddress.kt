package io.screenstream.core.networkaddress

import java.net.Inet4Address
import java.net.InetAddress
import java.util.Collections

/** Protocol family of a local address. */
public enum class AddressFamily {
    /** Four-byte IPv4 address. */
    Ipv4,

    /** IPv6 address, preserving its zone when present. */
    Ipv6,
}

/** Android transport or the best available classification of a native interface. */
public enum class InterfaceType {
    /** Wi-Fi, including identified hotspot and Wi-Fi Direct interfaces. */
    Wifi,

    /** Wired Ethernet. */
    Ethernet,

    /** Cellular data, including interfaces inferred from cellular device names. */
    Mobile,

    /** Virtual private network, even when the underlying transport is Wi-Fi or mobile. */
    Vpn,

    /** Unclassified interfaces, including some tethering devices. */
    Other,
}

/** Address category used for filtering. */
public enum class AddressCategory {
    /** RFC 1918 IPv4 or unique-local IPv6 (fc00::/7). */
    Private,

    /** Addresses outside the private, loopback and link-local categories. This includes carrier-grade NAT addresses. */
    NonPrivate,

    /** Local device only, including 127.0.0.0/8 and ::1. */
    Loopback,

    /** Link-local addresses. The monitor excludes IPv6 link-local addresses before filtering. */
    LinkLocal,
}

/**
 * Allows any selected value within each group and requires a match in all three groups.
 * An empty group selects nothing. Defaults to private IPv4 over Wi-Fi and Ethernet.
 *
 * @constructor Copies the input sets. Later changes to them do not affect this filter.
 * @param families Allowed IP families.
 * @param interfaceTypes Allowed interface classifications.
 * @param categories Allowed address categories.
 */
public class NetworkAddressFilter(
    families: Set<AddressFamily> = setOf(AddressFamily.Ipv4),
    interfaceTypes: Set<InterfaceType> = setOf(InterfaceType.Wifi, InterfaceType.Ethernet),
    categories: Set<AddressCategory> = setOf(AddressCategory.Private),
) {
    /** Immutable family selection. */
    public val families: Set<AddressFamily> = Collections.unmodifiableSet(HashSet(families))

    /** Immutable interface type selection. */
    public val interfaceTypes: Set<InterfaceType> = Collections.unmodifiableSet(HashSet(interfaceTypes))

    /** Immutable address category selection. */
    public val categories: Set<AddressCategory> = Collections.unmodifiableSet(HashSet(categories))

    /** Returns whether [address] matches all three selections. This does not apply the monitor’s exclusions. */
    public fun matches(address: NetworkAddress): Boolean =
        (address.family in families) && (address.interfaceType in interfaceTypes) && (address.category in categories)

    /** Filters are equal when all three selections match, regardless of set order. */
    override fun equals(other: Any?): Boolean =
        (other is NetworkAddressFilter) &&
                (families == other.families) &&
                (interfaceTypes == other.interfaceTypes) &&
                (categories == other.categories)

    /** Combines the three order-independent selection hashes. */
    override fun hashCode(): Int =
        (31 * ((31 * families.hashCode()) + interfaceTypes.hashCode())) + categories.hashCode()
}

/**
 * One observation of an IP on a local interface. The same IP may occur on several interfaces.
 *
 * @property ip Local address, including its IPv6 zone when present.
 * @property interfaceName Native interface name.
 * @property interfaceType Best available classification used by [NetworkAddressFilter].
 */
public class NetworkAddress(
    public val ip: InetAddress,
    public val interfaceName: String,
    public val interfaceType: InterfaceType,
) {
    /** IP protocol family of [ip]. */
    public val family: AddressFamily = if (ip is Inet4Address) AddressFamily.Ipv4 else AddressFamily.Ipv6

    /** Address classification used by [NetworkAddressFilter]. */
    public val category: AddressCategory = when {
        ip.isLoopbackAddress -> AddressCategory.Loopback
        ip.isLinkLocalAddress -> AddressCategory.LinkLocal
        ip is Inet4Address -> if (ip.isSiteLocalAddress) AddressCategory.Private else AddressCategory.NonPrivate
        (ip.address[0].toInt() and 0xfe) == 0xfc -> AddressCategory.Private
        else -> AddressCategory.NonPrivate
    }

    /** Identity of [ip] including its IPv6 zone, independent of [interfaceName] and [interfaceType]. */
    public val ipKey: IpKey = IpKey(ip)

    /** Compares the interface name, its classification and the IP including its IPv6 zone. */
    override fun equals(other: Any?): Boolean =
        (other is NetworkAddress) &&
                (ipKey == other.ipKey) &&
                (interfaceName == other.interfaceName) &&
                (interfaceType == other.interfaceType)

    /** Hash of the same address fields used by [equals]. */
    override fun hashCode(): Int =
        (31 * ((31 * ipKey.hashCode()) + interfaceName.hashCode())) + interfaceType.hashCode()
}
