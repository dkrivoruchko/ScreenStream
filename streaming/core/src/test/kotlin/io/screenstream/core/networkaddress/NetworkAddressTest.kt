package io.screenstream.core.networkaddress

import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal class NetworkAddressTest {
    private fun address(ip: String, type: InterfaceType = InterfaceType.Wifi): NetworkAddress =
        NetworkAddress(InetAddress.getByName(ip), "net0", type)

    @Test
    fun categoriesDistinguishPrivateRangesFromOtherUnicastAndLocalAddresses() {
        val examples = mapOf(
            AddressCategory.Private to listOf("10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.5.4", "fc00::1", "fdff::2"),
            AddressCategory.NonPrivate to listOf("172.15.255.255", "172.32.0.1", "100.64.1.1", "fec0::1", "2001:db8::1"),
            AddressCategory.Loopback to listOf("127.0.0.2", "::1"),
            AddressCategory.LinkLocal to listOf("169.254.3.1", "fe80::1"),
        )
        for ((expected, ips) in examples) {
            for (ip in ips) assertEquals(expected, address(ip).category, ip)
        }
    }

    @Test
    fun defaultFilterRequiresPrivateIpv4AndEitherWifiOrEthernet() {
        val filter = NetworkAddressFilter()
        val privateIp = "192.168.1.1"
        assertTrue(filter.matches(address(privateIp)))
        assertTrue(filter.matches(address(privateIp, InterfaceType.Ethernet)))
        assertFalse(filter.matches(address(privateIp, InterfaceType.Mobile)))
        assertFalse(filter.matches(address(privateIp, InterfaceType.Vpn)))
        assertFalse(filter.matches(address(privateIp, InterfaceType.Other)))
        assertFalse(filter.matches(address("fd00::1")))
        assertFalse(filter.matches(address("100.64.1.1")))
        assertFalse(filter.matches(address("127.0.0.1")))
        assertFalse(filter.matches(address("169.254.3.1")))
    }

    @Test
    fun anyEmptySelectionRejectsAnOtherwiseMatchingAddress() {
        val wifi = address("10.1.2.3")
        assertFalse(NetworkAddressFilter(families = emptySet()).matches(wifi))
        assertFalse(NetworkAddressFilter(interfaceTypes = emptySet()).matches(wifi))
        assertFalse(NetworkAddressFilter(categories = emptySet()).matches(wifi))
    }

    @Test
    fun filterCopiesAllSelectionsAndComparesThemWithoutOrder() {
        val families = mutableSetOf(AddressFamily.Ipv4, AddressFamily.Ipv6)
        val types = mutableSetOf(InterfaceType.Mobile, InterfaceType.Vpn)
        val categories = mutableSetOf(AddressCategory.Private, AddressCategory.LinkLocal)
        val filter = NetworkAddressFilter(families, types, categories)
        families.clear()
        types.clear()
        categories.clear()

        val reversed = NetworkAddressFilter(
            setOf(AddressFamily.Ipv6, AddressFamily.Ipv4),
            setOf(InterfaceType.Vpn, InterfaceType.Mobile),
            setOf(AddressCategory.LinkLocal, AddressCategory.Private),
        )
        assertEquals(reversed, filter)
        assertEquals(reversed.hashCode(), filter.hashCode())
        assertTrue(filter.matches(address("10.1.2.3", InterfaceType.Mobile)))
        // The monitor excludes IPv6 link-local addresses separately from filtering.
        assertTrue(filter.matches(address("fe80::1", InterfaceType.Vpn)))
        assertFalse(filter.matches(address("2001:db8::1", InterfaceType.Vpn)))
        assertNotEquals(filter, NetworkAddressFilter(filter.families, filter.interfaceTypes, emptySet()))
        assertNotEquals(filter, NetworkAddressFilter(filter.families, emptySet(), filter.categories))
        assertNotEquals(filter, NetworkAddressFilter(emptySet(), filter.interfaceTypes, filter.categories))
    }

    @Test
    fun ipKeyGroupsTheSameIpAcrossInterfacesAndTransports() {
        val wifi = address("10.1.2.3")
        val vpn = NetworkAddress(InetAddress.getByAddress("alias", wifi.ip.address), "tun0", InterfaceType.Vpn)
        val other = address("10.1.2.4")

        assertNotEquals(wifi, vpn)
        assertEquals(wifi.ipKey, vpn.ipKey)
        assertEquals(wifi.ipKey.hashCode(), vpn.ipKey.hashCode())
        assertNotEquals(wifi.ipKey, other.ipKey)
        val groups = listOf(wifi, vpn, other).groupBy(NetworkAddress::ipKey)
        assertEquals(listOf(wifi, vpn), groups[vpn.ipKey])
        assertEquals(listOf(other), groups[other.ipKey])
    }

    @Test
    fun ipKeyDistinguishesIpv6ZonesAndTreatsZeroAsUnscoped() {
        val bare = address("fd00::1")
        fun key(zone: Int, name: String): IpKey =
            NetworkAddress(Inet6Address.getByAddress(null, bare.ip.address, zone), name, InterfaceType.Wifi).ipKey

        val scoped = key(1, "wlan0")
        val equivalent = key(1, "wlan1")
        assertEquals(bare.ipKey, key(0, "wlan0"))
        assertEquals(scoped, equivalent)
        assertEquals(scoped.hashCode(), equivalent.hashCode())
        assertNotEquals(scoped, key(2, "wlan0"))
        assertNotEquals(scoped, bare.ipKey)
    }

    @Test
    fun addressIdentityIncludesIpBytesZoneInterfaceAndTransport() {
        val ip = InetAddress.getByName("fd00::1")
        fun scoped(zone: Int): Inet6Address = Inet6Address.getByAddress(null, ip.address, zone)

        val original = NetworkAddress(scoped(1), "wlan0", InterfaceType.Wifi)
        val equivalent = NetworkAddress(scoped(1), "wlan0", InterfaceType.Wifi)
        assertEquals(original, equivalent)
        assertEquals(original.hashCode(), equivalent.hashCode())
        assertNotEquals(original, NetworkAddress(scoped(2), "wlan0", InterfaceType.Wifi))
        assertNotEquals(original, NetworkAddress(ip, "wlan0", InterfaceType.Wifi))
        assertNotEquals(original, NetworkAddress(scoped(1), "wlan1", InterfaceType.Wifi))
        assertNotEquals(original, NetworkAddress(scoped(1), "wlan0", InterfaceType.Vpn))
        assertNotEquals(address("10.1.2.3"), address("10.1.2.4"))
    }
}
