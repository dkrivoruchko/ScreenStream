package io.screenstream.mjpeg.network

import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class AddressGroupTest {
    private val ip = InetAddress.getByName("192.168.1.2")
    private val mobile = NetworkAddress(ip, "rmnet0", InterfaceType.Mobile)
    private val vpn = NetworkAddress(ip, "tun0", InterfaceType.Vpn)
    private val wifi = NetworkAddress(ip, "wlan0", InterfaceType.Wifi)

    @Test
    fun representativeSurvivesReorderingAndReclassification() {
        val initial = AddressGroup.groupByIp(listOf(vpn, mobile), emptyMap())
        val shared = AddressGroup.groupByIp(listOf(wifi, mobile, vpn), initial)
        assertEquals(vpn, shared.values.single().representative)

        val reclassified = NetworkAddress(ip, "tun0", InterfaceType.Other)
        val updated = AddressGroup.groupByIp(listOf(mobile, reclassified), shared)
        assertEquals(reclassified, updated.values.single().representative)
        assertFalse(updated.values.single().isAllowed(granted = false))

        val remaining = AddressGroup.groupByIp(listOf(mobile), updated).values.single()
        assertEquals(mobile, remaining.representative)
        assertTrue(remaining.isAllowed(granted = false))
    }

    @Test
    fun losingAnyInterfaceBreaksRetention() {
        val initial = AddressGroup.groupByIp(listOf(vpn, mobile), emptyMap())
        val shared = AddressGroup.groupByIp(listOf(wifi, mobile, vpn), initial).values.single()
        assertTrue(shared.retainsInterfacesOf(initial.values.single()))
        assertEquals(setOf("wlan0", "rmnet0", "tun0"), shared.interfaceNames)
        for (removed in listOf(wifi, mobile, vpn)) {
            val retained = listOf(wifi, mobile, vpn) - removed
            val next = AddressGroup.groupByIp(retained, initial).values.single()
            assertFalse(next.retainsInterfacesOf(shared), removed.interfaceName)
            assertEquals(removed == wifi, next.retainsInterfacesOf(initial.values.single()), removed.interfaceName)
        }
        val reclassified = NetworkAddress(ip, "tun0", InterfaceType.Other)
        val next = AddressGroup.groupByIp(listOf(mobile, reclassified), initial).values.single()
        assertTrue(next.retainsInterfacesOf(initial.values.single()))
    }

    @Test
    fun anyLocalOwnerRequiresPermissionExceptOnLoopback() {
        val initial = AddressGroup.groupByIp(listOf(mobile), emptyMap())
        assertTrue(initial.values.single().isAllowed(granted = false))
        for (type in listOf(InterfaceType.Wifi, InterfaceType.Ethernet, InterfaceType.Vpn, InterfaceType.Other)) {
            val local = NetworkAddress(ip, "local", type)
            val shared = AddressGroup.groupByIp(listOf(local, mobile), initial).values.single()
            assertFalse(shared.isAllowed(granted = false), type.name)
            assertTrue(shared.isAllowed(granted = true), type.name)
        }
        for (host in listOf("127.0.0.1", "::1")) {
            val loopback = NetworkAddress(InetAddress.getByName(host), "lo", InterfaceType.Other)
            assertTrue(AddressGroup.groupByIp(listOf(loopback), emptyMap()).values.single().isAllowed(granted = false), host)
        }
    }

    @Test
    fun identicalIpv6BytesGroupOnlyWithinTheirZone() {
        val bytes = InetAddress.getByName("2001:db8::1").address
        fun row(scope: Int, name: String) = NetworkAddress(Inet6Address.getByAddress(null, bytes, scope), name, InterfaceType.Other)

        val endpoints = AddressGroup.groupByIp(listOf(row(3, "a"), row(4, "b"), row(3, "c")), emptyMap())
        assertEquals(listOf(setOf("a", "c"), setOf("b")), endpoints.values.map { it.interfaceNames })
    }
}
