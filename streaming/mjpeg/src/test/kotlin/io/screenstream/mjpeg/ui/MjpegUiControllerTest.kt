package io.screenstream.mjpeg.ui

import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegStreamingModule
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.networkaddress.AddressFamily
import io.screenstream.mjpeg.networkaddress.InterfaceType
import io.screenstream.mjpeg.networkaddress.NetworkAddress
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.ui.UiController.ServerFailureReason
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
internal class MjpegUiControllerTest {
    private val instanceId = StreamingModule.InstanceId(MjpegStreamingModule().id)
    private val controller = MjpegUiController(
        instanceId = instanceId,
        onUiCommand = {},
        settings = lazy { error("Address projection should use applied settings") },
    )
    private val wifi = address(InetAddress.getByName("192.168.1.10"))
    private val serverId = Uuid.parse("00000000-0000-0000-0000-000000000017")

    @Test
    fun busyUntilTheFirstControllerUpdate() {
        assertEquals(UiController.State(instanceId, UiController.Action.Busy), controller.state.value)
        update()
        assertEquals(UiController.Action.Start(enabled = false), controller.state.value.action)
    }

    @Test
    fun openingAccessRemovesTheEncodedTokenFromTheListeningLink() {
        val protectedRow = update(token = SecretValue("a b+c/&?=#%")).single()
        assertEquals(wifi.id, protectedRow.addressId)
        assertEquals(serverId, protectedRow.serverId)
        assertEquals(ServerStatus.Listening, protectedRow.status)
        assertEquals("http://192.168.1.10:9000/?token=a%20b%2Bc%2F%26%3F%3D%23%25", protectedRow.accessUrl?.value)

        val open = update(token = null).single()
        assertEquals("http://192.168.1.10:9000/", open.accessUrl?.value)
    }

    @Test
    fun privateAddressBadgeDistinguishesPrivateNetworksFromOtherAddresses() {
        for ((host, expected) in listOf(
            "172.31.255.255" to true,
            "172.32.0.1" to false,
            "127.0.0.1" to false,
            "169.254.10.2" to false,
            "fc00::1" to true,
            "fdff::1" to true,
            "fec0::1" to false,
            "2001:db8::1" to false,
        )) {
            val endpoint = address(InetAddress.getByName(host))
            val row = update(addresses = listOf(endpoint), servers = emptyList()).single()
            assertEquals(expected, row.isPrivate, host)
        }
    }

    @Test
    fun portableIpv6UrlsOmitTheScopeButAddressMetadataKeepsIt() {
        val host = "fd12:3456:789a:1:2:3:4:5"
        val ip = InetAddress.getByName(host)
        val scoped = Inet6Address.getByAddress(null, ip.address, 7)
        for ((input, rawAddress) in listOf(ip to host, scoped to "$host%7")) {
            val endpoint = address(input)
            val row = update(addresses = listOf(endpoint), servers = listOf(server(endpoint))).single()
            assertEquals(AddressFamily.Ipv6, row.family)
            assertTrue(row.isPrivate)
            assertEquals(rawAddress, row.address)
            assertEquals("http://[$host]:9000/", row.publicUrl)
            assertEquals("http://[$host]:9000/?token=current", row.accessUrl?.value)

            val pending = update(addresses = listOf(endpoint), servers = emptyList()).single()
            assertNull(pending.accessUrl)
            assertEquals("http://[$host]:9000/", pending.publicUrl)
            assertEquals("http://[fd12::2]:9100/", pending.copy(address = "fd12::2%7", port = 9100).publicUrl)
        }
    }

    @Test
    fun nonportableIpv6FallbackKeepsItsScope() {
        for (host in listOf("fe80:1:2:3:4:5:6:7", "fec0:1:2:3:4:5:6:7")) {
            val endpoint = address(Inet6Address.getByAddress(null, InetAddress.getByName(host).address, 7))
            val row = update(addresses = listOf(endpoint), servers = listOf(server(endpoint))).single()
            assertNull(row.accessUrl)
            assertEquals("http://[$host%7]:9000/", row.publicUrl)
        }
    }

    @Test
    fun portChangeHidesTheLinkUntilTheMatchingListenerIsReady() {
        assertTrue(update(port = null).isEmpty())
        val oldListener = server(wifi)
        assertEquals("http://192.168.1.10:9000/?token=current", update(servers = listOf(oldListener)).single().accessUrl?.value)

        val otherListener = server(address(wifi.ip, id = 24), port = 9100)
        for (stale in listOf(oldListener, otherListener)) {
            val row = update(port = 9100, servers = listOf(stale)).single()
            assertEquals(9100, row.port)
            assertEquals(ServerStatus.Pending, row.status)
            assertNull(row.serverId)
            assertNull(row.accessUrl)
        }

        val current = server(wifi, port = 9100).copy(id = Uuid.parse("00000000-0000-0000-0000-000000000018"))
        val ready = update(port = 9100, servers = listOf(otherListener, current)).single()
        assertEquals(current.id, ready.serverId)
        assertEquals("http://192.168.1.10:9100/?token=current", ready.accessUrl?.value)
    }

    @Test
    fun pendingAndFailedRowsKeepOnlyPlannedServerIdentitiesAndNeverAdvertiseLinks() {
        val missing = update(servers = emptyList()).single()
        assertEquals(ServerStatus.Pending, missing.status)
        assertNull(missing.serverId)
        assertNull(missing.accessUrl)

        val pending = update(servers = listOf(server(wifi, HttpDelivery.ServerState.Pending))).single()
        assertEquals(ServerStatus.Pending, pending.status)
        assertEquals(serverId, pending.serverId)
        assertNull(pending.accessUrl)

        for ((failure, reason) in listOf(
            HttpDelivery.ServerFailure.AddressUnavailable to ServerFailureReason.AddressUnavailable,
            HttpDelivery.ServerFailure.PermissionDenied to ServerFailureReason.PermissionDenied,
            HttpDelivery.ServerFailure.IoFailure to ServerFailureReason.IoFailure,
            HttpDelivery.ServerFailure.Unknown to ServerFailureReason.Unknown,
        )) {
            val failed = server(wifi, HttpDelivery.ServerState.Failed(failure, attempts = 1))
            val row = update(servers = listOf(failed)).single()
            assertEquals(ServerStatus.Failed(reason), row.status)
            assertEquals(serverId, row.serverId)
            assertNull(row.accessUrl, failure.name)
        }
    }

    @Test
    fun deniedGrantHidesWifiLinkButKeepsLoopbackLink() {
        val loopback = address(InetAddress.getByName("127.0.0.1"), id = 24)
        val local = server(loopback).copy(id = Uuid.parse("00000000-0000-0000-0000-000000000019"))
        val rows = update(addresses = listOf(wifi, loopback), servers = listOf(server(wifi), local), granted = false)
        val blocked = rows.single { it.addressId == wifi.id }
        assertEquals(ServerStatus.Failed(ServerFailureReason.PermissionDenied), blocked.status)
        assertNull(blocked.serverId)
        assertNull(blocked.accessUrl)
        val available = rows.single { it.addressId == loopback.id }
        assertTrue(available.isLoopback)
        assertEquals(ServerStatus.Listening, available.status)
        assertEquals(local.id, available.serverId)
        assertEquals("http://127.0.0.1:9000/?token=current", available.accessUrl?.value)
    }

    @Test
    fun ipv4LinkLocalAddressKeepsItsListeningLink() {
        val endpoint = address(InetAddress.getByName("169.254.10.2"))
        val row = update(addresses = listOf(endpoint), servers = listOf(server(endpoint))).single()
        assertTrue(row.isLinkLocal)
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
            val row = update(addresses = listOf(endpoint), port = port, servers = listOf(listener)).single()
            assertEquals(ServerStatus.Listening, row.status)
            assertEquals(listener.id, row.serverId)
            assertNull(row.accessUrl, "address=${endpoint.ip.hostAddress} port=$port")
        }
    }

    private fun address(ip: InetAddress, id: Long = 23): NetworkAddress =
        NetworkAddress(id, ip, interfaceName = "wlan0", interfaceType = InterfaceType.Wifi)

    private fun server(
        address: NetworkAddress,
        state: HttpDelivery.ServerState = HttpDelivery.ServerState.Listening,
        port: Int = 9000,
    ) = HttpDelivery.ServerInfo(serverId, address, port, state)

    private fun update(
        addresses: List<NetworkAddress> = listOf(wifi),
        port: Int? = 9000,
        servers: List<HttpDelivery.ServerInfo> = listOf(server(wifi)),
        granted: Boolean = true,
        token: SecretValue? = SecretValue("current"),
    ): List<UiController.AddressServer> {
        controller.update(
            action = UiController.Action.Start(enabled = false),
            suspensionProblem = null,
            selectedAddresses = addresses,
            appliedPort = port,
            servers = servers,
            localNetworkPermissionGranted = granted,
            appliedToken = token,
            appliedPin = null,
            hidePinOnCapture = false,
            editPolicy = MjpegSettings.EditPolicy.All,
            statistics = UiController.Statistics(),
        )
        return controller.state.value.addressServers
    }
}
