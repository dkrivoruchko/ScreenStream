package io.screenstream.core.networkaddress

import java.net.Inet6Address
import java.net.InetAddress

/**
 * IP identity across interfaces, available from [NetworkAddress.ipKey].
 * An IPv6 zone uses its numeric ID when nonzero and otherwise its scoped interface name, if present.
 */
public class IpKey private constructor(
    internal val addressHex: String,
    internal val scopeId: Int,
    internal val scopeInterfaceName: String?,
) {
    internal constructor(ip: InetAddress) : this(
        addressHex = ip.address.toHexString(),
        scopeId = (ip as? Inet6Address)?.scopeId ?: 0,
        scopeInterfaceName = if ((ip is Inet6Address) && (ip.scopeId == 0)) ip.scopedInterface?.name else null,
    )

    internal fun withoutZone(): IpKey = IpKey(addressHex, 0, null)

    /** Compares address bytes and the IPv6 zone, which [Inet6Address.equals] ignores. */
    override fun equals(other: Any?): Boolean =
        (other is IpKey) &&
                (addressHex == other.addressHex) &&
                (scopeId == other.scopeId) &&
                (scopeInterfaceName == other.scopeInterfaceName)

    /** Hash of the address bytes and normalized zone. */
    override fun hashCode(): Int =
        (31 * ((31 * addressHex.hashCode()) + scopeId)) + scopeInterfaceName.hashCode()
}
