package io.screenstream.mjpeg.ui

import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.UiController.ServerStatus
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class AddressServersTest {
    private val wifi = address(InetAddress.getByName("192.168.1.10"))
    private val serverId = Uuid.parse("00000000-0000-0000-0000-000000000017")

    @Test
    fun openingAccessRemovesTheEncodedTokenFromTheListeningLink() {
        val protectedRow = rowsFor(token = SecretValue("a b+c/&?=#%")).single()
        assertEquals(wifi.ipKey, protectedRow.ip)
        assertEquals(serverId, protectedRow.serverId)
        assertEquals(ServerStatus.Listening, protectedRow.status)
        assertEquals("http://192.168.1.10:9000/?token=a%20b%2Bc%2F%26%3F%3D%23%25", protectedRow.accessUrl?.value)

        val open = rowsFor(token = null).single()
        assertEquals("http://192.168.1.10:9000/", open.accessUrl?.value)
    }

    @Test
    fun addressRowsPreserveTheNetworkCategory() {
        for ((host, expected) in listOf(
            "172.31.255.255" to AddressCategory.Private,
            "172.32.0.1" to AddressCategory.NonPrivate,
            "127.0.0.1" to AddressCategory.Loopback,
            "169.254.10.2" to AddressCategory.LinkLocal,
            "fc00::1" to AddressCategory.Private,
            "fdff::1" to AddressCategory.Private,
            "fec0::1" to AddressCategory.NonPrivate,
            "2001:db8::1" to AddressCategory.NonPrivate,
            "::1" to AddressCategory.Loopback,
            "fe80::1" to AddressCategory.LinkLocal,
        )) {
            val endpoint = address(InetAddress.getByName(host))
            val row = rowsFor(addresses = listOf(endpoint), servers = emptyList()).single()
            assertEquals(expected, row.category, host)
        }
    }

    @Test
    fun portableIpv6UrlsOmitTheScopeButAddressMetadataKeepsIt() {
        val host = "fd12:3456:789a:1:2:3:4:5"
        val ip = InetAddress.getByName(host)
        val scoped = Inet6Address.getByAddress(null, ip.address, 7)
        for ((input, rawAddress) in listOf(ip to host, scoped to "$host%7")) {
            val endpoint = address(input)
            val row = rowsFor(addresses = listOf(endpoint), servers = listOf(server(endpoint))).single()
            assertEquals(AddressFamily.Ipv6, row.family)
            assertEquals(AddressCategory.Private, row.category)
            assertEquals(rawAddress, row.address)
            assertEquals("http://[$host]:9000/", row.publicUrl)
            assertEquals("http://[$host]:9000/?token=current", row.accessUrl?.value)

            val pending = rowsFor(addresses = listOf(endpoint), servers = emptyList()).single()
            assertNull(pending.accessUrl)
            assertEquals("http://[$host]:9000/", pending.publicUrl)
            assertEquals("http://[fd12::2]:9100/", pending.copy(address = "fd12::2%7", port = 9100).publicUrl)
        }
    }

    @Test
    fun nonportableIpv6FallbackKeepsItsScope() {
        for (host in listOf("fe80:1:2:3:4:5:6:7", "fec0:1:2:3:4:5:6:7")) {
            val endpoint = address(Inet6Address.getByAddress(null, InetAddress.getByName(host).address, 7))
            val row = rowsFor(addresses = listOf(endpoint), servers = listOf(server(endpoint))).single()
            assertNull(row.accessUrl)
            assertEquals("http://[$host%7]:9000/", row.publicUrl)
        }
    }

    @Test
    fun portChangeHidesTheLinkUntilTheMatchingListenerIsReady() {
        assertTrue(rowsFor(port = null).isEmpty())
        val oldListener = server(wifi)
        assertEquals("http://192.168.1.10:9000/?token=current", rowsFor(servers = listOf(oldListener)).single().accessUrl?.value)

        val otherListener = server(address(InetAddress.getByName("192.168.1.11")), port = 9100)
        val missing = rowsFor(port = 9100, servers = listOf(otherListener)).single()
        assertEquals(9100, missing.port)
        assertEquals(ServerStatus.Pending, missing.status)
        assertNull(missing.serverId)
        assertNull(missing.accessUrl)

        val current = server(wifi, port = 9100).copy(id = Uuid.parse("00000000-0000-0000-0000-000000000018"))
        val pending = rowsFor(port = 9100, servers = listOf(current.copy(state = HttpDelivery.ServerState.Pending))).single()
        assertEquals(current.id, pending.serverId)
        assertEquals(ServerStatus.Pending, pending.status)
        assertNull(pending.accessUrl)
        val ready = rowsFor(port = 9100, servers = listOf(otherListener, current)).single()
        assertEquals(current.id, ready.serverId)
        assertEquals("http://192.168.1.10:9100/?token=current", ready.accessUrl?.value)
    }

    @Test
    fun pendingAndFailedRowsKeepOnlyPlannedServerIdentitiesAndNeverAdvertiseLinks() {
        val missing = rowsFor(servers = emptyList()).single()
        assertEquals(ServerStatus.Pending, missing.status)
        assertNull(missing.serverId)
        assertNull(missing.accessUrl)

        val pending = rowsFor(servers = listOf(server(wifi, HttpDelivery.ServerState.Pending))).single()
        assertEquals(ServerStatus.Pending, pending.status)
        assertEquals(serverId, pending.serverId)
        assertNull(pending.accessUrl)

        for (failure in HttpDelivery.ServerFailure.entries) {
            val failed = server(wifi, HttpDelivery.ServerState.Failed(failure, attempts = 1))
            val row = rowsFor(servers = listOf(failed)).single()
            assertEquals(ServerStatus.Failed(failure), row.status)
            assertEquals(serverId, row.serverId)
            assertNull(row.accessUrl, failure.name)
        }
    }

    @Test
    fun deniedGrantHidesWifiLinkButKeepsLoopbackLink() {
        val loopback = address(InetAddress.getByName("127.0.0.1"))
        val local = server(loopback).copy(id = Uuid.parse("00000000-0000-0000-0000-000000000019"))
        val rows = rowsFor(addresses = listOf(wifi, loopback), servers = listOf(server(wifi), local), granted = false)
        val blocked = rows.single { it.ip == wifi.ipKey }
        assertEquals(ServerStatus.PermissionRequired, blocked.status)
        assertNull(blocked.serverId)
        assertNull(blocked.accessUrl)
        val available = rows.single { it.ip == loopback.ipKey }
        assertEquals(AddressCategory.Loopback, available.category)
        assertEquals(ServerStatus.Listening, available.status)
        assertEquals(local.id, available.serverId)
        assertEquals("http://127.0.0.1:9000/?token=current", available.accessUrl?.value)
    }

    @Test
    fun ipv4LinkLocalAddressKeepsItsListeningLink() {
        val endpoint = address(InetAddress.getByName("169.254.10.2"))
        val row = rowsFor(addresses = listOf(endpoint), servers = listOf(server(endpoint))).single()
        assertEquals(AddressCategory.LinkLocal, row.category)
        assertEquals("http://169.254.10.2:9000/?token=current", row.accessUrl?.value)
    }

    @Test
    fun nonportableEndpointsNeverReceiveAnAccessLink() {
        // Exercise the URL guard directly through projection, even for inputs normally rejected upstream.
        val linkLocal = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1").address, 7)
        val invalidHosts = listOf("0.0.0.0", "::", "239.1.2.3", "ff02::1", "fec0::1").map { InetAddress.getByName(it) } + linkLocal
        val endpoints = invalidHosts.map { address(it) to 9000 } + listOf(wifi to 0, wifi to 65536)
        for ((endpoint, port) in endpoints) {
            val listener = server(endpoint, port = port)
            val row = rowsFor(addresses = listOf(endpoint), port = port, servers = listOf(listener)).single()
            assertEquals(ServerStatus.Listening, row.status)
            assertEquals(listener.id, row.serverId)
            assertNull(row.accessUrl, "address=${endpoint.ip.hostAddress} port=$port")
        }
    }

    private fun address(ip: InetAddress): NetworkAddress =
        NetworkAddress(ip, interfaceName = "wlan0", interfaceType = InterfaceType.Wifi)

    private fun server(
        address: NetworkAddress,
        state: HttpDelivery.ServerState = HttpDelivery.ServerState.Listening,
        port: Int = 9000,
    ) = HttpDelivery.ServerInfo(serverId, address.ipKey, port, state)

    private fun rowsFor(
        addresses: List<NetworkAddress> = listOf(wifi),
        port: Int? = 9000,
        servers: List<HttpDelivery.ServerInfo> = listOf(server(wifi)),
        granted: Boolean = true,
        token: SecretValue? = SecretValue("current"),
    ): List<UiController.AddressServer> = AddressGroup.groupByIp(addresses, emptyMap()).values.mapAddressServers(
        port = port,
        servers = servers,
        localNetworkPermissionGranted = granted,
        appliedToken = token,
    )
}
