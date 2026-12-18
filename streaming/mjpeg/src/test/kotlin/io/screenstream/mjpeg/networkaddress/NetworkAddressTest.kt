package io.screenstream.mjpeg.networkaddress

import org.junit.AssumptionViolatedException
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

internal class NetworkAddressTest {
    @Test
    fun filterSelectionSurvivesChangesToOriginalCriteria() {
        val families = mutableSetOf(AddressFamily.Ipv4)
        val types = mutableSetOf(InterfaceType.Wifi)
        val categories = mutableSetOf(AddressCategory.Private)
        val criteria = NetworkAddressFilter(families, types, categories)
        val wifi = NetworkAddress(1, ip("192.168.1.2"), "wlan0", InterfaceType.Wifi)
        val vpn = NetworkAddress(2, ip("10.0.0.2"), "tun0", InterfaceType.Vpn)
        families.clear()
        types += InterfaceType.Vpn
        categories.clear()
        assertEquals(listOf(wifi), inventory(wifi, vpn).select(criteria))
        assertFailsWith<UnsupportedOperationException> { (criteria.families as MutableSet).clear() }
        assertFailsWith<UnsupportedOperationException> { (criteria.interfaceTypes as MutableSet).clear() }
        assertFailsWith<UnsupportedOperationException> { (criteria.categories as MutableSet).clear() }
    }

    @Test
    fun localPermissionDependsOnInterfaceTypeExceptForLoopback() {
        val localTypes = setOf(InterfaceType.Wifi, InterfaceType.Ethernet, InterfaceType.Other)
        for (type in InterfaceType.entries) {
            for (literal in listOf("192.168.1.2", "8.8.8.8", "fd00::1", "2001:db8::1")) {
                val address = NetworkAddress(1, ip(literal), "net0", type)
                assertEquals(type in localTypes, address.requiresLocalNetworkPermission, "$type $literal")
            }
            for (literal in listOf("127.0.0.2", "::1")) {
                assertFalse(NetworkAddress(1, ip(literal), "net0", type).requiresLocalNetworkPermission, "$type $literal")
            }
        }
    }

    @Test
    fun inventoryOwnsItsAlternativesAndChoosesTheFirstMatchingInterfacePerIp() {
        val mobile = NetworkAddress(7, ip("192.168.1.2"), "rmnet0", InterfaceType.Mobile)
        val wifi = NetworkAddress(7, mobile.ip, "wlan1", InterfaceType.Wifi)
        val other = NetworkAddress(1, ip("10.0.0.9"), "wlan0", InterfaceType.Wifi)
        val alternatives = mutableListOf(mobile, wifi)
        val input = linkedMapOf(mobile.ipKey to alternatives, other.ipKey to mutableListOf(other))
        val addresses = NetworkAddressInventory(input)
        alternatives.clear()
        input.clear()
        assertEquals(listOf(mobile, other), addresses.select(filter()))
        val selected = addresses.select(filter(interfaceTypes = setOf(InterfaceType.Wifi)))
        assertEquals(listOf(other, wifi), selected)
        assertFailsWith<UnsupportedOperationException> { (selected as MutableList).clear() }
    }

    @Test
    fun everyGroupMustMatchAndAnEmptyGroupExcludesAllAddresses() {
        val selected = NetworkAddress(1, ip("10.0.0.1"), "wlan0", InterfaceType.Wifi)
        val otherFamily = NetworkAddress(2, ip("fd00::1"), "wlan0", InterfaceType.Wifi)
        val otherType = NetworkAddress(3, ip("10.0.0.2"), "rmnet0", InterfaceType.Mobile)
        val otherCategory = NetworkAddress(4, ip("8.8.8.8"), "wlan0", InterfaceType.Wifi)
        val addresses = inventory(selected, otherFamily, otherCategory, otherType)
        val wifi = setOf(InterfaceType.Wifi)
        val privateOnly = setOf(AddressCategory.Private)
        assertEquals(listOf(selected), addresses.select(filter(setOf(AddressFamily.Ipv4), wifi, privateOnly)))
        assertEquals(listOf(otherType, selected, otherFamily), addresses.select(filter(categories = privateOnly)))
        assertTrue(addresses.select(filter(families = emptySet())).isEmpty())
        assertTrue(addresses.select(filter(interfaceTypes = emptySet())).isEmpty())
        assertTrue(addresses.select(filter(categories = emptySet())).isEmpty())
    }

    @Test
    fun selectionOrdersByInterfaceThenAddressBytesAndIpv6Zone() {
        val addresses = inventory(
            NetworkAddress(1, ip("8.8.8.8"), "wlan0", InterfaceType.Wifi),
            NetworkAddress(2, scopedIp("fd00::1", 9), "eth0", InterfaceType.Ethernet),
            NetworkAddress(3, ip("192.168.1.2"), "eth0", InterfaceType.Ethernet),
            NetworkAddress(4, scopedIp("fd00::1", 2), "eth0", InterfaceType.Ethernet),
            NetworkAddress(5, ip("10.0.0.2"), "eth0", InterfaceType.Ethernet),
        )
        val ordered = addresses.select(filter())
        assertEquals(listOf(5L, 3L, 4L, 2L, 1L), ordered.map { it.id })
        assertEquals(listOf(2, 9), ordered.mapNotNull { (it.ip as? Inet6Address)?.scopeId })
    }

    @Test
    fun scopedInterfaceNameDistinguishesEqualBytesAndNumericZones() {
        val loopback = ip("::1")
        val device = NetworkInterface.getByInetAddress(loopback) ?: throw AssumptionViolatedException("Requires IPv6 loopback")
        val namedIp = Inet6Address.getByAddress(null, loopback.address, device)
        val named = NetworkAddress(1, namedIp, "lo", InterfaceType.Other)
        val numeric = NetworkAddress(2, scopedIp("::1", namedIp.scopeId), "lo", InterfaceType.Other)
        assertEquals(device.name, named.ipKey.scopeInterface)
        assertEquals(named.ipKey.scopeId, numeric.ipKey.scopeId)
        assertNotEquals(named.ipKey, numeric.ipKey)
        assertEquals(listOf(2L, 1L), inventory(named, numeric).select(filter()).map { it.id })
    }

    @Test
    fun categoryFiltersRecognizeRangeEndpointsAndTheirNeighbors() {
        val expectedByCategory = mapOf(
            AddressCategory.Private to listOf(
                "10.0.0.0", "10.255.255.255", "172.16.0.0", "172.31.255.255",
                "192.168.0.0", "192.168.255.255", "fc00::", "fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff",
            ),
            AddressCategory.NonPrivate to listOf(
                "9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0",
                "192.167.255.255", "192.169.0.0", "100.64.0.1", "fbff::1", "fe00::1",
                "169.253.255.255", "169.255.0.0",
                "fec0::1", "2001:db8::1",
            ),
            AddressCategory.Loopback to listOf("127.0.0.0", "127.255.255.255", "::1"),
            AddressCategory.LinkLocal to listOf("169.254.0.0", "169.254.255.255"),
        )
        val candidates = expectedByCategory.values.flatten().mapIndexed { index, literal ->
            NetworkAddress(index.toLong(), ip(literal), "eth0", InterfaceType.Ethernet)
        }
        val addresses = NetworkAddressInventory(candidates.groupBy { it.ipKey })
        for ((category, expected) in expectedByCategory) {
            val selected = addresses.select(filter(categories = setOf(category)))
            assertEquals(expected.size, selected.size, category.name)
            assertEquals(expected.map(::ip).toSet(), selected.map { it.ip }.toSet(), category.name)
        }
    }

    private fun inventory(vararg addresses: NetworkAddress) = NetworkAddressInventory(addresses.groupBy { it.ipKey })
}

internal fun ip(literal: String): InetAddress = InetAddress.getByName(literal)

internal fun scopedIp(literal: String, scopeId: Int): Inet6Address = Inet6Address.getByAddress(null, ip(literal).address, scopeId)

internal fun filter(
    families: Set<AddressFamily> = AddressFamily.entries.toSet(),
    interfaceTypes: Set<InterfaceType> = InterfaceType.entries.toSet(),
    categories: Set<AddressCategory> = AddressCategory.entries.toSet(),
): NetworkAddressFilter = NetworkAddressFilter(families, interfaceTypes, categories)
