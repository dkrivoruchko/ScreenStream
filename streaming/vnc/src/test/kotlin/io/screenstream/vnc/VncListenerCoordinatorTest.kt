package io.screenstream.vnc

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Size
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor.State
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.server.VncServer.FailureReason
import io.screenstream.vnc.server.VncServer.ListenerFailure
import io.screenstream.vnc.server.VncServer.Snapshot
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.NetworkSettings
import io.screenstream.vnc.settings.PasswordSettings
import io.screenstream.vnc.settings.SecretValue
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.UiController.Address
import io.screenstream.vnc.ui.UiController.ListenerStatus
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncListenerCoordinatorTest {
    @Test
    fun oneListeningAddressAllowsStartDuringDiscoveryEvenIfAnotherBindFailed() = VncListenerFixture().run {
        observe(wifi, ethernet, discovering = true)
        reconcile()
        val working = configuration.permitted.single { it.ip == wifi.ip }
        val blocked = configuration.permitted.single { it.ip == ethernet.ip }
        val failure = ListenerFailure(7, FailureReason.AddressUnavailable)
        val pending = Snapshot(appliedRevision = revision, failures = mapOf(blocked to failure))

        assertTrue(coordinator.isDiscovering)
        assertFalse(coordinator.canStart(pending, monitor))
        val partial = pending.copy(listening = setOf(working))
        assertTrue(coordinator.canStart(partial, monitor))
        assertEquals(listOf(ListenerStatus.Listening, ListenerStatus.Failed(failure)), coordinator.addressRows(partial).map { it.status })
    }

    @Test
    fun changingThePortBlocksStartUntilTheServerAppliesIt() = VncListenerFixture().run {
        observe(wifi)
        reconcile()
        val original = listening()
        assertTrue(coordinator.canStart(original, monitor))

        reconcile(settings.copy(network = settings.network.copy(port = 5901)))

        assertFalse(coordinator.canStart(original, monitor))
        val row = coordinator.addressRows(original).single()
        assertEquals(5901, row.port)
        assertEquals(ListenerStatus.Pending, row.status)
        assertEquals(5901, configuration.port)
        assertTrue(coordinator.canStart(listening(), monitor))
    }

    @Test
    fun missingCredentialsPreventBinding() = VncListenerFixture().run {
        observe(wifi)
        val tls = settings.access.copy(profile = AccessProfile.X509Plain, x509Plain = settings.access.vncAuth)
        for (access in listOf(AccessSettings(), tls)) {
            reconcile(settings.copy(access = access))
            assertTrue(configuration.permitted.isEmpty())
            assertEquals(ListenerStatus.AccessBlocked, coordinator.addressRows(listening()).single().status)
            assertFalse(coordinator.canStart(listening(), monitor))
        }
    }

    @Test
    fun anImpossibleCropFallsBackToHalfTheDisplaySizeBeforeCapture() = VncListenerFixture().run {
        observe(wifi)
        val full = settings.image.copy(scalePercent = 100.0)
        reconcile(settings.copy(image = full))
        assertEquals(FramebufferSize(800, 600), configuration.fallbackSize)

        val cropped = full.copy(cropEnabled = true, cropInsets = CropInsetsPx(800, 0, 0, 0))
        reconcile(settings.copy(image = cropped))
        assertEquals(FramebufferSize(400, 300), configuration.fallbackSize)
    }

    @Test
    fun addingAnAliasKeepsTheOriginalInterfaceAndUpdatesItsType() = VncListenerFixture().run {
        observe(wifi)
        reconcile()
        val original = listening()

        observe(NetworkAddress(wifi.ip, "tun0", InterfaceType.Vpn), NetworkAddress(wifi.ip, wifi.interfaceName, InterfaceType.Other))
        reconcile()

        val row = coordinator.addressRows(original).single()
        assertEquals(wifi.interfaceName, row.interfaceName)
        assertEquals(InterfaceType.Other, row.interfaceType)
        assertEquals(original.listening.single().id, row.addressId)
        assertTrue(coordinator.canStart(original, monitor))
        verify(exactly = 1) { server.configure(any()) }
    }

    @Test
    fun aBriefWithdrawalOfEitherInterfaceReplacesOnlyTheSharedListener() = VncListenerFixture().run {
        val vpn = NetworkAddress(wifi.ip, "tun0", InterfaceType.Vpn)
        for (remaining in listOf(wifi, vpn)) {
            observe(wifi, vpn, ethernet)
            reconcile()
            val original = listening()
            val unchanged = original.listening.single { it.ip == ethernet.ip }

            // The monitor already shows both names again when the queued withdrawal is processed.
            coordinator.onAddresses(State(listOf(remaining, ethernet), isDiscovering = false))
            coordinator.onAddresses(monitor.state.value)
            reconcile()

            val replacement = listening()
            assertEquals(setOf(unchanged), original.listening.intersect(replacement.listening))
            assertEquals(setOf(wifi.ip, ethernet.ip), replacement.listening.map { it.ip }.toSet())
            assertEquals(remaining.interfaceName, coordinator.addressRows(replacement).first().interfaceName)
            assertFalse(coordinator.canStart(original, monitor))
            assertTrue(coordinator.canStart(replacement, monitor))
        }
    }

    @Test
    fun ipv6ZonesSeparateListenersButStayOutOfViewerAddresses() = VncListenerFixture().run {
        val ip = InetAddress.getByName("fd00::20")
        fun scoped(zone: Int, name: String) = NetworkAddress(Inet6Address.getByAddress(null, ip.address, zone), name, InterfaceType.Wifi)
        observe(scoped(2, "wlan0"), scoped(2, "wlan1"), scoped(12, "wlan2"))
        reconcile()

        val ready = listening()
        val rows = coordinator.addressRows(ready)
        assertEquals(setOf(2, 12), ready.listening.map { (it.ip as Inet6Address).scopeId }.toSet())
        assertEquals(listOf(ip.hostAddress, ip.hostAddress), rows.map { it.host })
        assertNotEquals(rows.first().addressId, rows.last().addressId)
        assertTrue(coordinator.canStart(ready, monitor))

        monitor.state.value = State(listOf(scoped(2, "wlan2")), isDiscovering = false)
        assertFalse(coordinator.canStart(ready, monitor))
    }

    @Test
    @Config(sdk = [37])
    fun onlyMobileAndLoopbackCanListenWithoutLocalNetworkPermission() {
        val context = LocalNetworkContext().apply { granted = false }
        VncListenerFixture(context).run {
            val vpn = NetworkAddress(InetAddress.getByName("10.0.0.1"), "tun0", InterfaceType.Vpn)
            val other = NetworkAddress(InetAddress.getByName("10.0.0.2"), "usb0", InterfaceType.Other)
            val mobile = NetworkAddress(InetAddress.getByName("10.0.0.3"), "rmnet0", InterfaceType.Mobile)
            val loopback = NetworkAddress(InetAddress.getByName("127.0.0.1"), "lo", InterfaceType.Other)
            val local = listOf(wifi, ethernet, vpn, other)
            observe(wifi, ethernet, vpn, other, mobile, loopback)
            reconcile()

            val ready = listening()
            assertEquals(setOf(mobile.ip, loopback.ip), ready.listening.map { it.ip }.toSet())
            val blocked = coordinator.addressRows(ready).filter { it.status == ListenerStatus.PermissionRequired }
            assertEquals(local.map { it.interfaceName }, blocked.map { it.interfaceName })
            assertTrue(coordinator.canStart(ready, monitor))

            context.granted = true
            coordinator.refreshPermission()
            reconcile()
            assertEquals((local + mobile + loopback).map { it.ip }.toSet(), configuration.permitted.map { it.ip }.toSet())
            assertTrue(coordinator.addressRows(listening()).all { it.status == ListenerStatus.Listening })
        }
    }

    @Test
    @Config(sdk = [37])
    fun aWifiAliasBlocksTheMobileListenerBeforeTheControllerProcessesIt() {
        val context = LocalNetworkContext().apply { granted = false }
        VncListenerFixture(context).run {
            val mobile = NetworkAddress(wifi.ip, "rmnet0", InterfaceType.Mobile)
            observe(mobile)
            reconcile()
            val ready = listening()
            assertTrue(coordinator.canStart(ready, monitor))

            monitor.state.value = State(listOf(mobile, wifi), isDiscovering = false)
            assertFalse(coordinator.canStart(ready, monitor))
            coordinator.onAddresses(monitor.state.value)
            reconcile()
            assertTrue(configuration.permitted.isEmpty())
            assertEquals(ListenerStatus.PermissionRequired, coordinator.addressRows(listening()).single().status)
        }
    }

    @Test
    fun retryIgnoresAReplacedFailureAndAStaleAddressRow() = VncListenerFixture().run {
        observe(wifi)
        reconcile()
        val endpoint = configuration.permitted.single()
        val failure = ListenerFailure(8, FailureReason.IoFailure)
        val previous = failed(failure.copy(id = 7))
        val current = failed(failure)
        val accepted = slot<() -> Unit>()
        every { server.retryListener(any(), any(), any(), capture(accepted)) } just runs
        var acknowledged: Long? = null

        coordinator.retryListener(server, monitor, previous) { error("Replaced failure") }
        val mismatched = current.copy(status = ListenerStatus.Failed(failure.copy(reason = FailureReason.Unknown)))
        coordinator.retryListener(server, monitor, mismatched) { error("Wrong reason") }
        coordinator.retryListener(server, monitor, current.copy(port = 5901)) { error("Wrong port") }
        verify(exactly = 0) { server.retryListener(any(), any(), any(), any()) }

        val requested = revision
        coordinator.retryListener(server, monitor, current) { acknowledged = it }
        verify(exactly = 1) { server.retryListener(endpoint, requested, failure, any()) }
        assertNull(acknowledged)
        reconcile(settings.copy(name = "Tablet"))
        coordinator.retryListener(server, monitor, current) { error("Unapplied configuration") }
        verify(exactly = 1) { server.retryListener(any(), any(), any(), any()) }
        accepted.captured.invoke()
        assertEquals(requested, acknowledged)
    }

    @Test
    fun closingTheMonitorBlocksStartAndRetryBeforeTheNextUpdate() = VncListenerFixture().run {
        observe(wifi)
        reconcile()
        val ready = listening()
        val row = failed()
        assertTrue(coordinator.canStart(ready, monitor))

        val renamed = NetworkAddress(wifi.ip, "wlan1", wifi.interfaceType)
        for (latest in listOf(State(listOf(renamed), false), State(isDiscovering = false), State(isDiscovering = false, isClosed = true))) {
            monitor.state.value = latest
            assertFalse(coordinator.canStart(ready, monitor))
            coordinator.retryListener(server, monitor, row) { error("Address is no longer available") }
        }
        verify(exactly = 0) { server.retryListener(any(), any(), any(), any()) }
    }
}

internal class VncListenerFixture(context: Context = RuntimeEnvironment.getApplication()) {
    val wifi = NetworkAddress(InetAddress.getByName("192.168.1.20"), "wlan0", InterfaceType.Wifi)
    val ethernet = NetworkAddress(InetAddress.getByName("192.168.1.21"), "eth0", InterfaceType.Ethernet)
    val settings = VncSettings.Data(
        name = "Phone",
        network = NetworkSettings(
            filter = NetworkAddressFilter(AddressFamily.entries.toSet(), InterfaceType.entries.toSet(), AddressCategory.entries.toSet()),
        ),
        access = AccessSettings(vncAuth = PasswordSettings(password = SecretValue("abcd1234"))),
    )
    val coordinator = VncListenerCoordinator(context).apply {
        refreshPermission()
        updateDisplay(Size(800, 600))
    }
    val server = mockk<VncServer>()
    val monitor = VncTestMonitor()
    val snapshot = MutableStateFlow(Snapshot())
    private val configurations = mutableListOf<VncServer.Configuration>()
    val configuration get() = configurations.last()
    val revision get() = configurations.size.toLong()

    init {
        every { server.configure(capture(configurations)) } answers { revision }
        every { server.snapshot } returns snapshot
    }

    fun observe(vararg addresses: NetworkAddress, discovering: Boolean = false) {
        monitor.state.value = State(addresses.toList(), isDiscovering = discovering)
        coordinator.onAddresses(monitor.state.value)
    }

    fun reconcile(data: VncSettings.Data = settings, attempt: VncCaptureAttempt? = null, identity: VncTlsIdentity? = null) =
        coordinator.reconcile(server, monitor, data, identity, attempt)

    fun listening() = Snapshot(appliedRevision = revision, listening = configuration.permitted)

    fun failed(failure: ListenerFailure = ListenerFailure(1, FailureReason.PermissionDenied)): Address {
        snapshot.value = Snapshot(appliedRevision = revision, failures = mapOf(configuration.permitted.single() to failure))
        return coordinator.addressRows(snapshot.value).single()
    }
}

internal class LocalNetworkContext : ContextWrapper(RuntimeEnvironment.getApplication()) {
    var granted = true
    private val info = ApplicationInfo(baseContext.applicationInfo).apply { targetSdkVersion = 37 }

    override fun getApplicationInfo(): ApplicationInfo = info

    override fun checkSelfPermission(permission: String): Int {
        check(permission == Manifest.permission.ACCESS_LOCAL_NETWORK)
        return if (granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
    }
}
