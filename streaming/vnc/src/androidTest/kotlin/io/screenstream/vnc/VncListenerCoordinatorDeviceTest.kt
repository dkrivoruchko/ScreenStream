package io.screenstream.vnc

import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.UiController.ListenerStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
internal class VncListenerCoordinatorDeviceTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val filter = NetworkAddressFilter(interfaceTypes = InterfaceType.entries.toSet(), categories = setOf(AddressCategory.Loopback))

    @Test
    fun retryingAnOccupiedPortAcceptsConnectionsWithoutChangingTheRevision() = withLoopbackServer { coordinator, monitor, server ->
        val blocked = ServerSocket(0, 1, loopback).use { occupied ->
            coordinator.reconcile(server, monitor, settings(occupied.localPort), null, null)
            server.awaitSnapshot { it.failures.isNotEmpty() }
        }
        val row = coordinator.addressRows(blocked).single { it.host == loopback.hostAddress }
        val failure = blocked.failures.entries.single { it.key.ip == loopback }.value
        assertEquals(VncServer.FailureReason.AddressUnavailable, failure.reason)
        assertEquals(ListenerStatus.Failed(failure), row.status)
        assertFalse(coordinator.canStart(blocked, monitor))

        val accepted = CompletableDeferred<Long>()
        coordinator.retryListener(server, monitor, row) { accepted.complete(it) }
        assertEquals(blocked.appliedRevision, withTimeout(5.seconds) { accepted.await() })
        val ready = server.awaitSnapshot { snapshot -> snapshot.listening.any { it.ip == loopback } }
        assertEquals(blocked.appliedRevision, ready.appliedRevision)
        assertTrue(ready.failures.isEmpty())
        assertTrue(coordinator.canStart(ready, monitor))
        Socket().use { it.connectAndReadBanner(row.port) }
    }

    @Test
    fun removingLoopbackBlocksStartAndClosesTheListener() = withLoopbackServer { coordinator, monitor, server ->
        val ready = listen(coordinator, monitor, server)
        val row = coordinator.addressRows(ready).single { it.host == loopback.hostAddress }
        assertTrue(coordinator.canStart(ready, monitor))
        Socket().use { client ->
            client.connectAndReadBanner(row.port)

            val excludeLoopback = NetworkAddressFilter(
                interfaceTypes = filter.interfaceTypes - row.interfaceType,
                categories = filter.categories,
            )
            monitor.updateFilter(excludeLoopback)
            assertFalse(coordinator.canStart(ready, monitor))
            coordinator.onAddresses(monitor.state.value)
            coordinator.reconcile(server, monitor, settings(row.port, excludeLoopback), null, null)
            val withdrawn = server.awaitSnapshot { coordinator.isApplied(it) }
            assertTrue(withdrawn.listening.isEmpty())
            assertFalse(coordinator.canStart(withdrawn, monitor))
            assertEquals(-1, client.getInputStream().read())
            assertFailsWith<ConnectException> {
                Socket().use { it.connect(InetSocketAddress(loopback, row.port), 3_000) }
            }
        }

        monitor.updateFilter(filter)
        coordinator.onAddresses(monitor.state.value)
        coordinator.reconcile(server, monitor, settings(row.port), null, null)
        val restored = server.awaitSnapshot { snapshot -> coordinator.isApplied(snapshot) && snapshot.listening.any { it.ip == loopback } }
        val replacement = coordinator.addressRows(restored).single { it.host == row.host }
        assertNotEquals(row.addressId, replacement.addressId)
        assertTrue(coordinator.canStart(restored, monitor))
        Socket().use { it.connectAndReadBanner(row.port) }
    }

    private fun withLoopbackServer(block: suspend (VncListenerCoordinator, NetworkAddressMonitor, VncServer) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val monitor = NetworkAddressMonitor.create(context, filter)
        try {
            val observed = withTimeout(10.seconds) {
                monitor.state.first { state ->
                    check(!state.isClosed)
                    state.addresses.any { it.ip == loopback }
                }
            }
            val device = checkNotNull(NetworkInterface.getByInetAddress(loopback))
            assertTrue(observed.addresses.any { it.ip == loopback && it.interfaceName == device.name })
            val coordinator = VncListenerCoordinator(context)
            coordinator.refreshPermission()
            coordinator.onAddresses(observed)

            val logo = VncLogo(1, 1, intArrayOf(Color.WHITE), Color.BLACK)
            VncEncoder(1, logo).use { encoder ->
                val server = VncServer(encoder) { error("Unexpected VNC warning: $it") }
                try {
                    block(coordinator, monitor, server)
                } finally {
                    withTimeout(10.seconds) { server.stop() }
                }
            }
        } finally {
            withTimeout(10.seconds) { monitor.close() }
        }
        assertTrue(monitor.state.value.isClosed)
    }

    private suspend fun listen(
        coordinator: VncListenerCoordinator,
        monitor: NetworkAddressMonitor,
        server: VncServer,
    ): VncServer.Snapshot {
        // The port can be claimed by another process between releasing it and binding the listener.
        repeat(3) {
            val port = ServerSocket(0, 1, loopback).use { it.localPort }
            coordinator.reconcile(server, monitor, settings(port), null, null)
            val applied = server.awaitSnapshot { snapshot ->
                coordinator.isApplied(snapshot) && (snapshot.listening.any { it.ip == loopback } || snapshot.failures.isNotEmpty())
            }
            if (applied.listening.any { it.ip == loopback }) return applied
            assertEquals(VncServer.FailureReason.AddressUnavailable, applied.failures.values.single().reason)
        }
        error("Could not bind the loopback listener")
    }

    private suspend fun VncServer.awaitSnapshot(matches: (VncServer.Snapshot) -> Boolean) = withTimeout(10.seconds) {
        snapshot.first {
            it.fatalCause?.let { cause -> throw cause }
            matches(it)
        }
    }

    private fun settings(port: Int, selection: NetworkAddressFilter = filter) = VncSettings.Data(
        network = NetworkSettings(filter = selection, port = port),
        access = AccessSettings(vncAuth = PasswordSettings(password = SecretValue("abcd1234"))),
    )

    private fun Socket.connectAndReadBanner(port: Int) {
        connect(InetSocketAddress(loopback, port), 3_000)
        soTimeout = 3_000
        val banner = ByteArray(12)
        DataInputStream(getInputStream()).readFully(banner)
        assertEquals("RFB 003.008\n", banner.decodeToString())
    }
}
