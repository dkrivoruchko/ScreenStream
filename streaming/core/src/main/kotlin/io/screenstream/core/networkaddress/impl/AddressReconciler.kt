package io.screenstream.core.networkaddress.impl

import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.impl.AndroidNetworkAddressMonitor.Companion.ADDRESS_GRACE_MILLIS
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Collections

/** The monitor serializes all access, including expiry before applying new evidence. */
internal class AddressReconciler {
    enum class Change { Unchanged, Changed, Withdrawn }

    data class ScanChanges(val enteredGrace: Boolean, val hasNewContradiction: Boolean)

    private data class AddressKey(val interfaceName: String, val ipKey: IpKey) {
        val hasZone: Boolean get() = ipKey.scopeId != 0 || ipKey.scopeInterfaceName != null
        fun withoutZone(): AddressKey = if (hasZone) AddressKey(interfaceName, ipKey.withoutZone()) else this
    }

    private data class Report(val handle: Long, val key: AddressKey)

    private class Observation(var ip: InetAddress) {
        var seenNatively = false
        var expiresAt = Long.MAX_VALUE
        var wifiGraceUntil = Long.MAX_VALUE
    }

    private val links = mutableMapOf<Long, NetworkLink>()
    private var tetheredTypes = emptyMap<String, InterfaceType>()
    private val observations = mutableMapOf<AddressKey, Observation>()
    private val contradictedReports = mutableSetOf<Report>()

    fun knownInterfaceNames(): Set<String> = buildSet {
        links.values.mapNotNullTo(this) { it.interfaceName }
        addAll(tetheredTypes.keys)
        observations.keys.mapTo(this) { it.interfaceName }
    }

    fun updateNetwork(handle: Long, link: NetworkLink?): Change {
        val previous = links[handle]
        if ((previous?.interfaceName == link?.interfaceName) && (previous?.interfaceType == link?.interfaceType) &&
            (previous?.addressesByKey?.keys == link?.addressesByKey?.keys)
        ) return Change.Unchanged

        if (link == null) links.remove(handle) else links[handle] = link
        if (link?.interfaceName != null && link.interfaceType != null && link.interfaceType != InterfaceType.Wifi) {
            for ((key, observation) in observations) if (key.interfaceName == link.interfaceName) observation.wifiGraceUntil = Long.MAX_VALUE
        }
        val removed = previous?.addressesByKey?.keys.orEmpty().filter { ipKey ->
            previous?.interfaceName != link?.interfaceName || link == null || ipKey !in link.addressesByKey
        }
        val name = previous?.interfaceName
        if (name != null) for (ipKey in removed) {
            val reported = AddressKey(name, ipKey)
            contradictedReports.remove(Report(handle, reported))
            val key = observations.keys.resolve(reported) ?: continue
            // A withdrawn callback cannot invalidate a native address or another current report.
            if (observations[key]?.seenNatively == true) continue
            if (links.none { (networkHandle, networkLink) -> networkLink.reports(networkHandle, key) }) observations.remove(key)
        }
        return if (removed.isEmpty()) Change.Changed else Change.Withdrawn
    }

    // A missing zone can match one explicit zone on this interface, never two different zones.
    private fun Set<AddressKey>.resolve(key: AddressKey): AddressKey? {
        if (key in this) return key
        return singleOrNull { it.interfaceName == key.interfaceName && it.ipKey.addressHex == key.ipKey.addressHex && it.hasZone != key.hasZone }
    }

    private fun NetworkLink.reports(handle: Long, address: AddressKey): Boolean =
        interfaceName == address.interfaceName && addressesByKey.keys.any { ipKey ->
            val reported = AddressKey(address.interfaceName, ipKey)
            Report(handle, reported) !in contradictedReports && observations.keys.resolve(reported) == address
        }

    fun updateTethering(types: Map<String, InterfaceType>, now: Long): Change {
        if (tetheredTypes == types) return Change.Unchanged
        val removed = tetheredTypes.keys - types.keys
        for ((key, observation) in observations) {
            if (key.interfaceName in types) observation.wifiGraceUntil = Long.MAX_VALUE
            else if (key.interfaceName in removed && tetheredTypes[key.interfaceName] == InterfaceType.Wifi &&
                links.values.none { it.interfaceName == key.interfaceName && it.interfaceType != null && it.interfaceType != InterfaceType.Wifi }
            ) observation.wifiGraceUntil = now + ADDRESS_GRACE_MILLIS
        }
        tetheredTypes = types
        return if (removed.isEmpty()) Change.Changed else Change.Withdrawn
    }

    fun applyScan(scan: InterfaceScan, now: Long): ScanChanges {
        val current = mutableMapOf<AddressKey, InetAddress>()
        for ((name, addresses) in scan.addressesByInterface) {
            for (ip in addresses) if (isSupported(ip, name)) current[AddressKey(name, IpKey(ip))] = ip
        }
        val hasNewContradiction = mergeReports(scan, current)
        for (key in current.keys.toList()) if (key.hasZone) current.remove(key.withoutZone())
        val enteredGrace = reconcile(scan, current, now)
        return ScanChanges(enteredGrace, hasNewContradiction)
    }

    private fun mergeReports(scan: InterfaceScan, current: MutableMap<AddressKey, InetAddress>): Boolean {
        var hasNewContradiction = false
        for ((handle, link) in links) {
            val name = link.interfaceName ?: continue
            for ((ipKey, ip) in link.addressesByKey) {
                if (!isSupported(ip, name)) continue
                val key = AddressKey(name, ipKey)
                val report = Report(handle, key)
                if (scan.isConclusiveFor(name)) {
                    // A negative applies only to the handle and address actually contradicted.
                    if (current.keys.resolve(key) != null) contradictedReports.remove(report)
                    else if (contradictedReports.add(report)) hasNewContradiction = true
                } else if (report !in contradictedReports) {
                    current[key] = ip
                }
            }
        }
        return hasNewContradiction
    }

    private fun reconcile(scan: InterfaceScan, current: Map<AddressKey, InetAddress>, now: Long): Boolean {
        val previous = observations.toMap()
        observations.clear()
        for ((key, ip) in current) {
            val previousKey = previous.keys.resolve(key)?.takeIf { current.keys.resolve(it) == key }
            val observation = previous[previousKey] ?: Observation(ip)
            val keepZone = !scan.isConclusiveFor(key.interfaceName) && !key.hasZone && previousKey?.hasZone == true
            if (!keepZone) observation.ip = ip
            observation.seenNatively = scan.isConclusiveFor(key.interfaceName)
            observation.expiresAt = Long.MAX_VALUE
            observations[if (keepZone) previousKey else key] = observation
        }
        var enteredGrace = false
        for ((key, observation) in previous) {
            if (scan.isConclusiveFor(key.interfaceName) || current.keys.resolve(key) != null) continue
            if (!key.hasZone && current.keys.any { it.withoutZone() == key }) continue
            if (observation.expiresAt == Long.MAX_VALUE) {
                observation.expiresAt = now + ADDRESS_GRACE_MILLIS
                enteredGrace = true
            }
            observations[key] = observation
        }
        return enteredGrace
    }

    fun expire(now: Long): Boolean {
        // Resolve reports against all zones before removing any expired observations.
        for ((key, observation) in observations) {
            if (observation.expiresAt > now) continue
            if (links.any { (handle, link) -> link.reports(handle, key) }) {
                observation.seenNatively = false
                observation.expiresAt = Long.MAX_VALUE
            }
        }
        var changed = observations.values.removeAll { it.expiresAt <= now }
        for (observation in observations.values) {
            if (observation.wifiGraceUntil <= now) {
                observation.wifiGraceUntil = Long.MAX_VALUE
                changed = true
            }
        }
        return changed
    }

    fun nextExpiry(): Long =
        observations.values.minOfOrNull { minOf(it.expiresAt, it.wifiGraceUntil) } ?: Long.MAX_VALUE

    fun select(filter: NetworkAddressFilter): List<NetworkAddress> {
        val addresses = observations.map { (key, observation) ->
            val reportedTypes = links.entries.filter { (handle, link) -> link.reports(handle, key) }
                .ifEmpty { links.entries.filter { it.value.interfaceName == key.interfaceName } }
                .mapNotNull { it.value.interfaceType }
            val type = when {
                InterfaceType.Vpn in reportedTypes -> InterfaceType.Vpn
                InterfaceType.Wifi in reportedTypes -> InterfaceType.Wifi
                InterfaceType.Ethernet in reportedTypes -> InterfaceType.Ethernet
                InterfaceType.Mobile in reportedTypes -> InterfaceType.Mobile
                InterfaceType.Other in reportedTypes -> InterfaceType.Other
                tetheredTypes[key.interfaceName] == InterfaceType.Wifi || observation.wifiGraceUntil != Long.MAX_VALUE -> InterfaceType.Wifi
                else -> inferType(key.interfaceName)
            }
            NetworkAddress(observation.ip, key.interfaceName, type)
        }.filter(filter::matches).sortedWith(
            compareBy({ it.interfaceName }, { it.ip.address.size }, { it.ipKey.addressHex }, { it.ipKey.scopeId }, { it.ipKey.scopeInterfaceName }),
        )
        return Collections.unmodifiableList(addresses)
    }

    private fun isSupported(ip: InetAddress, name: String): Boolean {
        if (ip.isAnyLocalAddress || ip.isMulticastAddress || (ip is Inet6Address && ip.isLinkLocalAddress)) return false
        // Exclude only the translator address on CLAT interfaces, not ordinary uses of this range.
        if (ip !is Inet4Address || !name.startsWith("v4-")) return true
        val bytes = ip.address
        return !(bytes[0] == 192.toByte() && bytes[1] == 0.toByte() && bytes[2] == 0.toByte() && bytes[3].toInt() in 0..7)
    }

    private fun inferType(name: String): InterfaceType = when {
        name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") -> InterfaceType.Vpn
        name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("softap") ||
                name.startsWith("ap_br_") || name.startsWith("p2p") || hotspotName.matches(name) -> InterfaceType.Wifi

        name.startsWith("eth") -> InterfaceType.Ethernet
        name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") -> InterfaceType.Mobile
        else -> InterfaceType.Other
    }

    private companion object {
        val hotspotName = Regex("ap\\d+")
    }
}
