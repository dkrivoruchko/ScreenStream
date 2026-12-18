package io.screenstream.mjpeg.networkaddress

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED
import android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN
import android.net.NetworkCapabilities.NET_CAPABILITY_TRUSTED
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkInfo
import android.net.NetworkRequest
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import android.os.SystemClock
import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.MjpegTestFailures
import io.screenstream.mjpeg.networkaddress.NetworkAddressMonitor.State
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowSystemClock
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketException
import java.time.Duration
import java.util.Collections
import java.util.Enumeration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [CallbackLinkAddressShadow::class, ObservationConnectivityShadow::class])
internal class AndroidNetworkAddressMonitorTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun repeatedStartsDiscoverBeforeCollectionAndSelectionsReuseTheObserver() = monitorTest {
        val address = ip("192.168.10.7")
        val scan = gate()
        native.enumeration = {
            scan.hold()
            Collections.enumeration(listOf(nativeInterface("wlan0", listOf(address)), nativeInterface("eth0", listOf(address))))
        }
        monitor.start()
        awaitEntry(scan)
        val observer = callback
        monitor.start()
        scan.release()
        val inventory = awaitInventory()
        val ethernet = inventory.select(filter()).single()
        assertEquals(NetworkAddress(ethernet.id, address, "eth0", InterfaceType.Ethernet), ethernet)
        assertEquals(
            listOf(NetworkAddress(ethernet.id, address, "wlan0", InterfaceType.Wifi)),
            inventory.select(filter(interfaceTypes = setOf(InterfaceType.Wifi))),
        )
        assertSame(observer, callback)
        assertEquals(1, connectivity.registrations.get())
        closeSuccessfully()
        monitor.start()
        scheduler.runCurrent()
        assertEquals(1, connectivity.registrations.get())
        assertEquals(1, connectivity.unregistrations.get())
        assertEquals(State.Closed, monitor.state.value)
    }

    @Test
    fun discoveryRejectsUnsupportedAddressesAndRemovesUnscopedAliasesOnlyOnTheSameInterface() = monitorTest {
        val literal = "fc00::7"
        val sameBytes = ip(literal)
        supply(
            nativeInterface("wlan0", listOf(sameBytes)),
            nativeInterface(
                "eth0",
                listOf(
                    scopedIp(literal, 12), ip("ff02::1"), ip("169.254.1.7"), sameBytes, ip("127.0.0.1"),
                    ip("0.0.0.0"), scopedIp(literal, 11), ip("8.8.8.8"), ip("224.0.0.1"), ip("::"),
                    ip("fe80::7"), scopedIp("fe80::7", 11), scopedIp("ff02::1", 12),
                ),
            ),
        )
        monitor.start()
        val inventory = awaitInventory()
        val all = inventory.select(filter())
        assertEquals(listOf(ip("8.8.8.8"), ip("127.0.0.1"), ip("169.254.1.7"), sameBytes, sameBytes, sameBytes), all.map { it.ip })
        assertEquals(all.size, all.map { it.id }.toSet().size)
        val privateV6 = inventory.select(filter(families = setOf(AddressFamily.Ipv6), categories = setOf(AddressCategory.Private)))
        assertEquals(listOf("eth0", "eth0", "wlan0"), privateV6.map { it.interfaceName })
        assertEquals(listOf(11, 12, 0), privateV6.map { (it.ip as Inet6Address).scopeId })
    }

    @Test
    fun staleScopedAliasReplacesTheUnscopedIdentityOnTheSameInterface() = monitorTest {
        val literal = "fd00::7"
        val unscoped = nativeInterface("eth0", listOf(ip(literal)))
        supply(unscoped)
        monitor.start()
        val original = awaitInventory().select(filter()).single()
        val stale = holdScan(nativeInterface("eth0", listOf(scopedIp(literal, 11))))
        refresh()
        awaitEntry(stale)
        val current = holdScan(unscoped)
        refresh()
        stale.release()
        awaitEntry(current)
        // Normalization runs after the stale scan is merged with retained candidates.
        val scoped = selected().single()
        assertEquals(11, (scoped.ip as Inet6Address).scopeId)
        assertNotEquals(original.id, scoped.id)
        current.release()
        val returned = awaitInventory { it.singleOrNull()?.ipKey == original.ipKey }.select(filter()).single()
        assertEquals(0, (returned.ip as Inet6Address).scopeId)
        assertNotEquals(original.id, returned.id)
        assertNotEquals(scoped.id, returned.id)
    }

    @Test
    fun freshAlternativeWinsOverAlphabeticallyEarlierRetainedAddressOnlyWhenItMatches() = monitorTest {
        val shared = ip("192.168.10.7")
        val ethernet = nativeInterface("eth0", listOf(shared))
        val wifi = nativeInterface("wlan0", listOf(shared))
        supply(ethernet, wifi)
        monitor.start()
        val original = awaitInventory().select(filter()).single()
        assertEquals("eth0", original.interfaceName)
        val witness = ip("10.0.0.1")
        supply(
            wifi,
            nativeInterface("eth0", readAddresses = { throw SocketException("Unreadable") }),
            nativeInterface("other0", listOf(witness)),
        )
        refresh()
        val retained = awaitInventory { it.any { address -> address.ip == witness } }
        val fresh = NetworkAddress(original.id, shared, "wlan0", InterfaceType.Wifi)
        assertEquals(fresh, retained.select(filter()).single { it.ip == shared })
        assertEquals(listOf(fresh), retained.select(filter(interfaceTypes = setOf(InterfaceType.Wifi))))
        val ethernetOnly = filter(interfaceTypes = setOf(InterfaceType.Ethernet))
        assertEquals(listOf(original), retained.select(ethernetOnly))
        supply(wifi)
        refresh()
        val remaining = awaitInventory { it.size == 1 }
        assertTrue(remaining.select(ethernetOnly).isEmpty())
        assertEquals(listOf(fresh), remaining.select(filter()))
    }

    @Test
    fun metadataFiltersAndUncertaintyPreserveIdentityUntilConfirmedAbsence() = monitorTest {
        val address = ip("192.168.10.7")
        val wifi = nativeInterface("wlan0", listOf(address))
        supply(wifi)
        monitor.start()
        val original = awaitInventory().select(filter()).single()
        assertEquals(InterfaceType.Wifi, original.interfaceType)
        val witness = ip("192.168.50.1")
        supply(
            nativeInterface("wlan0", readAddresses = { throw SocketException("Unreadable") }),
            nativeInterface("eth0", listOf(witness)),
        )
        report(1, "wlan0", TRANSPORT_VPN)
        val uncertain = awaitInventory { it.any { item -> item.ip == witness } }
        val vpn = NetworkAddress(original.id, address, "wlan0", InterfaceType.Vpn)
        assertTrue(uncertain.select(filter(interfaceTypes = setOf(InterfaceType.Wifi))).isEmpty())
        assertEquals(vpn, uncertain.select(filter()).single { it.ip == address })
        val highestId = uncertain.select(filter()).maxOf { it.id }
        supply(nativeInterface("wlan0"))
        refresh()
        awaitInventory { it.isEmpty() }
        supply(wifi)
        refresh()
        val returned = awaitInventory { it.isNotEmpty() }.select(filter()).single()
        assertTrue(returned.id > highestId)
        assertEquals(NetworkAddress(returned.id, address, "wlan0", InterfaceType.Vpn), returned)
    }

    @Test
    fun staleScanAddsAddressesButOnlyCurrentScanCanRetireMissingOnes() = monitorTest {
        val known = ip("192.168.10.7")
        val added = ip("192.168.10.8")
        supply(nativeInterface("wlan0", listOf(known)))
        monitor.start()
        val original = awaitInventory().select(filter()).single()
        val stale = holdScan(nativeInterface("wlan0"), nativeInterface("wlan1", listOf(added)))
        report(1, "wlan0", TRANSPORT_WIFI)
        awaitEntry(stale)
        val current = holdScan(nativeInterface("wlan0"))
        callback.onCapabilitiesChanged(network(1), capabilities(TRANSPORT_VPN))
        scheduler.runCurrent()
        val vpn = NetworkAddress(original.id, known, "wlan0", InterfaceType.Vpn)
        assertEquals(listOf(vpn), selected())
        assertFalse(current.entered)
        stale.release()
        awaitEntry(current)
        val merged = selected()
        assertEquals(listOf(known, added), merged.map { it.ip })
        assertEquals(vpn, merged.first())
        assertEquals(InterfaceType.Wifi, merged.last().interfaceType)
        current.release()
        awaitInventory { it.isEmpty() }
    }

    @Test
    fun equalStaleResultPreservesPublishedValueAndStillStartsAnotherScan() = monitorTest {
        val wifi = nativeInterface("wlan0", listOf(ip("192.168.10.7")))
        supply(wifi)
        monitor.start()
        awaitInventory()
        val before = monitor.state.value
        val stale = holdScan(wifi)
        refresh()
        awaitEntry(stale)
        val current = holdScan(wifi)
        refresh()
        stale.release()
        awaitEntry(current)
        assertSame(before, monitor.state.value)
    }

    @Test
    fun successfulNamedReadCanRetireTheLastAddressEvenAfterEnumerationFails() = monitorTest {
        val address = ip("192.168.10.7")
        supply(nativeInterface("wlan0", listOf(address)))
        monitor.start()
        val original = awaitInventory().select(filter()).single()
        native.enumeration = { throw SocketException("Incomplete enumeration") }
        native.lookup = { nativeInterface(it) }
        report(1, "wlan0", TRANSPORT_WIFI)
        awaitInventory { it.isEmpty() }
        native.lookup = { nativeInterface(it, listOf(address)) }
        refresh()
        val returned = awaitInventory { it.isNotEmpty() }.select(filter()).single()
        assertEquals(original.ipKey, returned.ipKey)
        assertTrue(returned.id > original.id)
    }

    @Test
    fun completeEnumerationUsesReportedIpsOnlyForUnreadableInterfaces() = monitorTest {
        monitor.start()
        awaitInventory()
        val names = listOf("empty0", "down0", "missing0", "failed0", "native0", "failed0")
        names.forEachIndexed { index, name -> reportAddress(10 + index, name, "10.0.0.${index + 1}") }
        val witness = ip("10.0.0.20")
        supply(
            nativeInterface("empty0"),
            nativeInterface("down0", readIsUp = { false }),
            nativeInterface("failed0", readAddresses = { interruptedEnumeration(ip("10.0.0.99")) }),
            nativeInterface("native0", listOf(witness)),
        )
        val result = awaitInventory { it.any { item -> item.ip == witness } }.select(filter())
        assertEquals(listOf(ip("10.0.0.4"), ip("10.0.0.6"), witness), result.map { it.ip })
        supply(nativeInterface("failed0"))
        refresh()
        awaitInventory { it.isEmpty() }
    }

    @Test
    fun interruptedEnumerationUsesReportedIpsOnlyForUnresolvedNames() = monitorTest {
        monitor.start()
        awaitInventory()
        val witness = ip("10.0.0.20")
        native.enumeration = { interruptedEnumeration(nativeInterface("first0", listOf(witness))) }
        native.lookup = { name ->
            when (name) {
                "retry0" -> nativeInterface(name, listOf(ip("10.0.0.21")))
                "failed0" -> throw SocketException("Lookup failed")
                "missing0" -> null
                else -> throw AssertionError("Unexpected lookup of $name")
            }
        }
        listOf("first0", "retry0", "failed0", "missing0").forEachIndexed { index, name -> reportAddress(10 + index, name, "10.0.0.${index + 1}") }
        val result = awaitInventory { it.any { item -> item.ip == witness } }.select(filter())
        assertEquals(listOf(ip("10.0.0.3"), witness, ip("10.0.0.4"), ip("10.0.0.21")), result.map { it.ip })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [CallbackLinkAddressShadow::class, ObservationConnectivityShadow::class])
internal class AndroidNetworkAddressMonitorPlatformTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    @Config(sdk = [24, 25, 26, 29, 30, 35])
    fun networkRequestAllowsLocalAndVpnNetworksWithoutRequiringInternet() = monitorTest {
        monitor.start()
        awaitInventory()
        val request = checkNotNull(connectivity.registeredRequest)
        when {
            Build.VERSION.SDK_INT >= 31 -> {
                assertEquals(setOf(NET_CAPABILITY_NOT_RESTRICTED), request.capabilities.toSet())
                assertTrue(request.transportTypes.isEmpty())
            }

            Build.VERSION.SDK_INT >= 28 -> {
                assertTrue(request.hasCapability(NET_CAPABILITY_NOT_RESTRICTED))
                for (capability in listOf(NET_CAPABILITY_TRUSTED, NET_CAPABILITY_NOT_VPN, NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED)) {
                    assertFalse(request.hasCapability(capability), "Unexpected required capability $capability")
                }
                for (transport in listOf(TRANSPORT_WIFI, TRANSPORT_ETHERNET, TRANSPORT_CELLULAR, TRANSPORT_VPN)) {
                    assertFalse(request.hasTransport(transport), "Unexpected required transport $transport")
                }
            }

            else -> {
                // Older Android has no public capability or transport getters on NetworkRequest.
                val expected = NetworkRequest.Builder().removeCapability(NET_CAPABILITY_TRUSTED).removeCapability(NET_CAPABILITY_NOT_VPN).build()
                assertEquals(expected, request)
            }
        }
        closeSuccessfully()
        assertEquals(1, connectivity.unregistrations.get())
    }

    @Test
    fun firstSpecificTransportWinsUnlessVpnOverridesItAndMissingMetadataKeepsTheEarlierType() = monitorTest {
        val names = listOf("wlan0", "shared0", "eth0", "mixed0")
        supply(*names.mapIndexed { index, name -> nativeInterface(name, listOf(ip("10.0.0.${index + 1}"))) }.toTypedArray())
        monitor.start()
        val ids = awaitInventory().select(filter()).associate { it.interfaceName to it.id }
        val scan = holdScan()
        report(1, "wlan0", TRANSPORT_CELLULAR)
        report(2, "shared0")
        report(3, "shared0", TRANSPORT_WIFI, TRANSPORT_ETHERNET, TRANSPORT_CELLULAR)
        report(4, "shared0", TRANSPORT_ETHERNET)
        report(5, "eth0")
        report(7, "mixed0", TRANSPORT_ETHERNET, TRANSPORT_CELLULAR)
        awaitEntry(scan)
        assertEquals(
            mapOf("wlan0" to InterfaceType.Mobile, "shared0" to InterfaceType.Wifi, "eth0" to InterfaceType.Ethernet, "mixed0" to InterfaceType.Ethernet),
            selected().associate { it.interfaceName to it.interfaceType },
        )
        report(6, "shared0", TRANSPORT_VPN, TRANSPORT_WIFI)
        callback.onLost(network(1))
        callback.onCapabilitiesChanged(network(7), capabilities(TRANSPORT_VPN))
        scheduler.runCurrent()
        val retained = selected()
        assertEquals(InterfaceType.Vpn, retained.single { it.interfaceName == "shared0" }.interfaceType)
        assertEquals(InterfaceType.Vpn, retained.single { it.interfaceName == "mixed0" }.interfaceType)
        assertEquals(InterfaceType.Mobile, retained.single { it.interfaceName == "wlan0" }.interfaceType)
        assertEquals(ids, retained.associate { it.interfaceName to it.id })
    }

    @Test
    fun namelessLinkCannotSupplyAnInterfaceButANamedEmptyLinkCanClassifyNativeAddresses() = monitorTest {
        monitor.start()
        awaitInventory()
        val address = ip("10.0.0.1")
        native.enumeration = { interruptedEnumeration(nativeInterface("opaque0", listOf(address))) }
        callback.onCapabilitiesChanged(network(11), capabilities(TRANSPORT_VPN))
        val nameless = LinkProperties().apply { setLinkAddresses(listOf(linkAddress(ip("10.0.0.2")))) }
        callback.onLinkPropertiesChanged(network(11), nameless)
        val first = awaitInventory { it.isNotEmpty() }.select(filter()).single()
        assertEquals(address, first.ip)
        assertEquals(InterfaceType.Other, first.interfaceType)

        callback.onLinkPropertiesChanged(network(11), linkProperties("opaque0"))
        val named = awaitInventory { it.singleOrNull()?.interfaceType == InterfaceType.Vpn }.select(filter()).single()
        assertEquals(first.id, named.id)
        assertEquals("opaque0", named.interfaceName)
    }

    @Test
    fun repeatedAvailabilityKeepsTheReportedInterfaceAndTransport() = monitorTest {
        monitor.start()
        awaitInventory()
        callback.onAvailable(network(12))
        report(12, "opaque0", TRANSPORT_VPN)
        callback.onAvailable(network(12))
        val address = ip("10.0.0.3")
        supply(nativeInterface("opaque0", listOf(address)))
        val fresh = awaitInventory { it.isNotEmpty() }.select(filter()).single()
        assertEquals(address, fresh.ip)
        assertEquals(InterfaceType.Vpn, fresh.interfaceType)
    }

    @Test
    fun callbackCopiesIpv6ZoneBeforeItsInputsChange() = monitorTest {
        native.enumeration = { throw SocketException("Unknown native state") }
        monitor.start()
        awaitInventory()
        val link = linkAddress(scopedIp("fd00::7", 23))
        val properties = linkProperties("callback0").apply { setLinkAddresses(listOf(link)) }
        callback.onCapabilitiesChanged(network(20), capabilities(TRANSPORT_WIFI))
        callback.onLinkPropertiesChanged(network(20), properties)
        Shadow.extract<CallbackLinkAddressShadow>(link).callbackAddress = scopedIp("fd00::7", 99)
        properties.clear()
        val first = awaitInventory { it.isNotEmpty() }
        val original = first.select(filter()).single()
        assertEquals("callback0", original.interfaceName)
        assertEquals(23, (original.ip as Inet6Address).scopeId)
        reportAddress(20, "replacement0", "10.0.0.8")
        awaitInventory { it.any { item -> item.interfaceName == "replacement0" } }
        assertEquals(listOf(original), first.select(filter()))
    }

    @Test
    @Config(sdk = [26, 37], shadows = [ObservationTetheringShadow::class])
    fun registeredModernObserverUsesCallbackAddressesWithoutQueryingOldNetworks() = monitorTest {
        addNetwork(45, "getter0", "10.0.0.8")
        native.enumeration = { throw SocketException("Unknown native state") }
        monitor.start()
        assertTrue(awaitInventory().select(filter()).isEmpty())
        callback.onAvailable(network(45))
        reportAddress(45, "callback0", "10.0.0.9")
        val result = awaitInventory { it.isNotEmpty() }.select(filter()).single()
        assertEquals(NetworkAddress(result.id, ip("10.0.0.9"), "callback0", InterfaceType.Wifi), result)
        assertEquals(0, connectivity.enumerations.get())
        assertEquals(0, connectivity.detailReads.get())
    }

    @Test
    @Config(sdk = [24, 25])
    fun legacyCallbacksReplaceIndividualFieldsOfGetterMetadata() = monitorTest {
        addNetwork(50, "getter0", "10.0.0.8")
        native.enumeration = { throw SocketException("Unknown native state") }
        monitor.start()
        val initial = awaitInventory().select(filter()).single()
        assertEquals("getter0", initial.interfaceName)
        assertEquals(InterfaceType.Wifi, initial.interfaceType)
        callback.onCapabilitiesChanged(network(50), capabilities(TRANSPORT_VPN))
        val updated = awaitInventory { it.singleOrNull()?.interfaceType == InterfaceType.Vpn }.select(filter()).single()
        assertEquals(NetworkAddress(initial.id, initial.ip, "getter0", InterfaceType.Vpn), updated)
        callback.onLinkPropertiesChanged(network(50), linkProperties("callback0", ip("10.0.0.9")))
        val result = awaitInventory { it.any { item -> item.ip == ip("10.0.0.9") } }.select(filter())
        val replacement = result.single { it.interfaceName == "callback0" }
        assertEquals(InterfaceType.Vpn, replacement.interfaceType)
        assertEquals(ip("10.0.0.9"), replacement.ip)
    }

    @Test
    @Config(sdk = [24, 25])
    fun networkLossDuringGetterReadDiscardsItsStaleAddress() = monitorTest {
        addNetwork(50, "getter0", "10.0.0.8")
        monitor.start()
        awaitInventory()
        val stale = ip("10.0.0.10")
        val witness = ip("10.0.0.11")
        connectivity.setLinkProperties(network(50), linkProperties("stale0", stale))
        connectivity.afterLinkPropertiesRead = { captured ->
            if (captured == network(50)) {
                connectivity.afterLinkPropertiesRead = null
                callback.onLost(captured)
                connectivity.removeNetwork(captured)
                native.enumeration = { interruptedEnumeration(nativeInterface("witness0", listOf(witness))) }
            }
        }
        refresh()
        val result = awaitInventory { it.any { item -> item.ip == witness } }.select(filter())
        assertFalse(result.any { it.ip == stale })
    }

    @Test
    @Config(sdk = [24, 25])
    fun failedNetworkListKeepsAllMetadataButPartialDetailsRetainOnlyListedUnrestrictedNetworks() = monitorTest {
        val names = listOf("opaque0", "updated0", "gone0", "restricted0")
        names.forEachIndexed { index, name -> addNetwork(index + 60, name, "10.0.0.${index + 1}", TRANSPORT_VPN) }
        fun freshAddresses(round: Int) {
            supply(*names.mapIndexed { index, name -> nativeInterface(name, listOf(ip("10.0.$round.${index + 1}"))) }.toTypedArray())
        }
        freshAddresses(1)
        monitor.start()
        val initial = awaitInventory().select(filter())
        assertEquals(4, initial.size)
        assertTrue(initial.all { it.interfaceType == InterfaceType.Vpn })

        connectivity.beforeEnumeration = { throw IllegalStateException("Network list unavailable") }
        freshAddresses(2)
        refresh()
        val afterFailure = awaitInventory { it.any { item -> item.ip == ip("10.0.2.1") } }.select(filter())
        assertEquals(4, afterFailure.size)
        assertTrue(afterFailure.all { it.interfaceType == InterfaceType.Vpn })

        connectivity.beforeEnumeration = null
        connectivity.afterLinkPropertiesRead = { if (it == network(60)) throw IllegalStateException("One getter failed") }
        connectivity.setNetworkCapabilities(network(61), unrestricted(TRANSPORT_WIFI))
        connectivity.setLinkProperties(network(61), linkProperties("updated0", ip("10.0.3.2")))
        connectivity.removeNetwork(network(62))
        val restricted = capabilities(TRANSPORT_VPN).also { shadowOf(it).removeCapability(NET_CAPABILITY_NOT_RESTRICTED) }
        connectivity.setNetworkCapabilities(network(63), restricted)
        // Fresh addresses distinguish retained getter metadata from retained address candidates.
        native.enumeration = {
            val entries = listOf("opaque0" to 1, "gone0" to 3, "restricted0" to 4)
            val handles = entries.map { (name, index) -> nativeInterface(name, listOf(ip("10.0.3.$index"))) }
            interruptedEnumeration(*handles.toTypedArray())
        }
        refresh()
        val result = awaitInventory { it.any { item -> item.ip == ip("10.0.3.1") } }.select(filter())
        val fresh = result.filter { it.ip.address[2].toInt() == 3 }
        assertEquals(
            mapOf("opaque0" to InterfaceType.Vpn, "updated0" to InterfaceType.Wifi, "gone0" to InterfaceType.Other, "restricted0" to InterfaceType.Other),
            fresh.associate { it.interfaceName to it.interfaceType },
        )
    }

    @Test
    @Config(sdk = [36, 37], shadows = [ObservationTetheringShadow::class])
    fun retryingTetherRegistrationCopiesEventsAndRespectsSpecificNetworkTypes() = monitorTest {
        val tether = tethering()
        tether.beforeRegistration = { throw IllegalStateException("Registration refused") }
        supply(
            nativeInterface("tether0", listOf(ip("10.0.0.1"))),
            nativeInterface("unknown0", listOf(ip("10.0.0.2"))),
            nativeInterface("shared0", listOf(ip("10.0.0.3"))),
        )
        monitor.start()
        val ids = awaitInventory().select(filter()).associate { it.interfaceName to it.id }
        assertNull(tether.registeredCallback)
        val registered = CountDownLatch(1)
        tether.afterRegistration = { registered.countDown() }
        tether.beforeRegistration = null
        report(70, "shared0", TRANSPORT_VPN)
        await("tethering callback registration") { registered.count == 0L }
        val event = checkNotNull(tether.registeredCallback)
        val executor = checkNotNull(tether.registeredExecutor)
        val interfaces = linkedSetOf(
            TetheringInterface(TetheringManager.TETHERING_WIFI, "tether0"),
            TetheringInterface(Int.MAX_VALUE, "unknown0"),
            TetheringInterface(TetheringManager.TETHERING_WIFI, "shared0"),
        )
        executor.execute { event.onTetheredInterfacesChanged(interfaces) }
        interfaces.clear()
        scheduler.runCurrent()
        val typed = selected()
        assertEquals(
            mapOf("tether0" to InterfaceType.Wifi, "unknown0" to InterfaceType.Other, "shared0" to InterfaceType.Vpn),
            typed.associate { it.interfaceName to it.interfaceType },
        )
        assertEquals(ids, typed.associate { it.interfaceName to it.id })
        supply(
            nativeInterface("tether0", listOf(ip("10.0.0.1"))),
            nativeInterface("shared0", listOf(ip("10.0.0.3"))),
            nativeInterface("fresh0", listOf(ip("10.0.0.4"))),
        )
        executor.execute { event.onTetheredInterfacesChanged(emptySet()) }
        val next = awaitInventory { it.any { item -> item.interfaceName == "fresh0" } }.select(filter())
        assertEquals(InterfaceType.Other, next.single { it.interfaceName == "tether0" }.interfaceType)
        closeSuccessfully()
        assertNull(tether.registeredCallback)
        executor.execute { event.onTetheredInterfacesChanged(emptySet()) }
        monitor.start()
        scheduler.runCurrent()
        assertEquals(State.Closed, monitor.state.value)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [CallbackLinkAddressShadow::class, ObservationConnectivityShadow::class])
internal class AndroidNetworkAddressMonitorCloseTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun closePreservesAScanFailureAlreadyPendingBehindACallback() = monitorTest(expectFailure = true) {
        val scan = gate()
        val discovery = DiscoveryFailure()
        native.enumeration = {
            scan.hold()
            throw discovery
        }
        monitor.start()
        awaitEntry(scan)
        scheduler.runCurrent()
        val active = observation.activeScan()
        // Reserve the callback branch of select, then finish the scan without resuming observation.
        callback.onAvailable(network(71))
        scan.release()
        withTimeoutOrNull(5.seconds) { active.join() } ?: error("Timed out waiting for scan failure before close")
        assertTrue(active.isCancelled)
        assertEquals(State.Loading, monitor.state.value)

        assertCause(discovery, finish(beginClose()))
        assertCause(discovery, finish(beginClose()))
        assertEquals(State.Failed, monitor.state.value)
        assertEquals(1, connectivity.unregistrations.get())
    }

    @Test
    fun scanFailureAfterCloseRemainsPrimaryOverObserverCleanupFailure() = monitorTest(expectFailure = true) {
        val scan = gate()
        val discovery = DiscoveryFailure()
        val cleanup = IllegalStateException("Network cleanup failed")
        connectivity.beforeUnregistration = { throw cleanup }
        native.enumeration = {
            scan.hold()
            throw discovery
        }
        monitor.start()
        awaitEntry(scan)
        val closing = beginClose()
        scheduler.runCurrent()
        assertFalse(closing.isCompleted)
        assertEquals(State.Loading, monitor.state.value)
        scan.release()
        assertCause(discovery, finish(closing))
        assertCause(discovery, finish(beginClose()))
        assertEquals(listOf<Throwable>(cleanup), discovery.suppressed.toList())
        assertEquals(State.Failed, monitor.state.value)
    }

    @Test
    fun timedOutCloseWaitCancelsItsPendingWaiter() = monitorTest {
        val never = CompletableDeferred<Result<Unit>>()
        assertNull(withTimeoutOrNull(100.milliseconds) { finish(never) })
        assertTrue(never.isCancelled)
    }

    @Test
    fun recoverableNativeFailureAfterCloseDoesNotFailCleanup() = monitorTest {
        val scan = gate()
        native.enumeration = {
            scan.hold()
            throw SocketException("Network disappeared")
        }
        monitor.start()
        awaitEntry(scan)
        val closing = beginClose()
        scheduler.runCurrent()
        assertFalse(closing.isCompleted)
        scan.release()
        finish(closing).getOrThrow()
        assertEquals(State.Closed, monitor.state.value)
        assertEquals(1, nativeEntries.get())
    }

    @Test
    fun closingBeforeStartSkipsLoadingRegistrationAndNativeReads() = monitorTest {
        val observed = CopyOnWriteArrayList<State>()
        val collector = launch(Dispatchers.Unconfined) { monitor.state.collect { observed += it } }
        try {
            val first = beginClose()
            val second = beginClose()
            finish(first).getOrThrow()
            finish(second).getOrThrow()
            monitor.start()
            scheduler.runCurrent()
            assertEquals(listOf(State.NotStarted, State.Closed), observed.toList())
            assertEquals(0, connectivity.registrations.get())
            assertEquals(0, nativeEntries.get())
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun cancellingOneCloseWaiterDoesNotReleaseTheOtherUntilTheHeldScanEnds() = monitorTest {
        val scan = holdScan(nativeInterface("wlan0", listOf(ip("10.0.0.1"))))
        monitor.start()
        awaitEntry(scan)
        assertEquals(State.Loading, monitor.state.value)
        val observer = callback
        val cancelled = beginClose()
        val surviving = beginClose()
        await("network callback retirement") { connectivity.unregistrations.get() == 1 }
        assertFalse(cancelled.isCompleted)
        cancelled.cancelAndJoin()
        monitor.start()
        observer.onCapabilitiesChanged(network(12), capabilities(TRANSPORT_VPN))
        scheduler.runCurrent()
        assertFalse(surviving.isCompleted)
        assertEquals(State.Loading, monitor.state.value)
        scan.release()
        finish(surviving).getOrThrow()
        observer.onAvailable(network(13))
        monitor.start()
        scheduler.runCurrent()
        assertEquals(State.Closed, monitor.state.value)
        assertEquals(1, nativeEntries.get())
        assertEquals(1, connectivity.unregistrations.get())
    }

    @Test
    fun lateNetworkRegistrationMustBeRetiredOnceBeforeCloseCompletes() = monitorTest {
        val registration = gate()
        val retirement = gate()
        connectivity.afterRegistration = registration::hold
        connectivity.beforeUnregistration = retirement::hold
        monitor.start()
        awaitEntry(registration)
        val observer = callback
        val closing = beginClose()
        assertFalse(closing.isCompleted)
        registration.release()
        awaitEntry(retirement)
        assertFalse(closing.isCompleted)
        retirement.release()
        finish(closing).getOrThrow()
        observer.onAvailable(network(91))
        observer.onLinkPropertiesChanged(network(91), linkProperties("late0", ip("10.0.0.9")))
        monitor.start()
        scheduler.runCurrent()
        assertEquals(State.Closed, monitor.state.value)
        assertEquals(0, nativeEntries.get())
        assertEquals(1, connectivity.unregistrations.get())
        assertTrue(connectivity.networkCallbacks.isEmpty())
    }

    @Test
    @Config(sdk = [36, 37], shadows = [ObservationTetheringShadow::class])
    fun lateTetheringRegistrationMustBeRetiredOnceBeforeCloseCompletes() = monitorTest {
        val registration = gate()
        val retirement = gate()
        val tether = tethering()
        tether.afterRegistration = registration::hold
        tether.beforeUnregistration = retirement::hold
        monitor.start()
        awaitEntry(registration)
        val event = checkNotNull(tether.registeredCallback)
        val closing = beginClose()
        assertFalse(closing.isCompleted)
        event.onTetheredInterfacesChanged(emptySet())
        registration.release()
        awaitEntry(retirement)
        assertFalse(closing.isCompleted)
        retirement.release()
        finish(closing).getOrThrow()
        assertEquals(State.Closed, monitor.state.value)
        assertEquals(0, nativeEntries.get())
        assertEquals(1, tether.retirements.get())
        assertNull(tether.registeredCallback)
        assertEquals(1, connectivity.unregistrations.get())
        assertTrue(connectivity.networkCallbacks.isEmpty())
    }

    @Test
    fun failedLateNetworkRetirementReachesEveryCloseWaiter() = monitorTest(expectFailure = true) {
        val registration = gate()
        val failure = IllegalStateException("Late network cleanup failed")
        val attempts = AtomicInteger()
        connectivity.afterRegistration = registration::hold
        connectivity.beforeUnregistration = {
            attempts.incrementAndGet()
            throw failure
        }
        monitor.start()
        awaitEntry(registration)
        val first = beginClose()
        val second = beginClose()
        registration.release()
        assertCause(failure, finish(first))
        assertCause(failure, finish(second))
        assertEquals(State.Failed, monitor.state.value)
        assertEquals(1, attempts.get())
        assertEquals(0, nativeEntries.get())
    }

    @Test
    @Config(sdk = [36, 37], shadows = [ObservationTetheringShadow::class])
    fun failedLateTetheringRetirementIsReportedAfterNetworkRetirement() = monitorTest(expectFailure = true) {
        val registration = gate()
        val tether = tethering()
        val failure = IllegalStateException("Late tethering cleanup failed")
        tether.afterRegistration = registration::hold
        tether.beforeUnregistration = { throw failure }
        monitor.start()
        awaitEntry(registration)
        val closing = beginClose()
        await("network callback retirement") { connectivity.unregistrations.get() == 1 }
        assertFalse(closing.isCompleted)
        registration.release()
        assertCause(failure, finish(closing))
        assertCause(failure, finish(beginClose()))
        assertEquals(State.Failed, monitor.state.value)
        assertEquals(1, tether.retirements.get())
        assertEquals(0, nativeEntries.get())
    }

    @Test
    @Config(sdk = [36], shadows = [ObservationTetheringShadow::class])
    fun registeredObserversRetireInOrderAndRepeatedCloseKeepsTheFirstCleanupFailure() = monitorTest(expectFailure = true) {
        monitor.start()
        awaitInventory()
        val first = gate()
        val order = CopyOnWriteArrayList<String>()
        val primary = IllegalStateException("Network cleanup failed")
        val later = IllegalArgumentException("Tether cleanup failed")
        connectivity.beforeUnregistration = {
            order += "network"
            first.hold()
            throw primary
        }
        tethering().beforeUnregistration = {
            order += "tethering"
            throw later
        }
        val closing = beginClose()
        awaitEntry(first)
        assertFalse(closing.isCompleted)
        assertEquals(listOf("network"), order.toList())
        order += "release"
        first.release()
        assertCause(primary, finish(closing))
        assertCause(primary, finish(beginClose()))
        assertEquals(listOf("network", "release", "tethering"), order.toList())
        assertEquals(listOf<Throwable>(later), primary.suppressed.toList())
        assertEquals(State.Failed, monitor.state.value)
    }

    @Test
    @Config(sdk = [36], shadows = [ObservationTetheringShadow::class])
    fun discoveryFailsBeforeBlockedCleanupAndRemainsPrimaryOverBothObserverFailures() = monitorTest(expectFailure = true) {
        monitor.start()
        awaitInventory()
        val cleanup = gate()
        // Ordinary exceptions are recoverable interface read failures.
        val discovery = DiscoveryFailure()
        val first = IllegalStateException("Network cleanup failed")
        val later = IllegalArgumentException("Tether cleanup failed")
        connectivity.beforeUnregistration = {
            cleanup.hold()
            throw first
        }
        tethering().beforeUnregistration = { throw later }
        native.enumeration = { throw discovery }
        refresh()
        awaitEntry(cleanup)
        assertEquals(State.Failed, monitor.state.value)
        val closing = beginClose()
        assertFalse(closing.isCompleted)
        cleanup.release()
        assertCause(discovery, finish(closing))
        assertEquals(listOf<Throwable>(first), discovery.suppressed.toList())
        assertEquals(listOf<Throwable>(later), first.suppressed.toList())
        assertEquals(State.Failed, monitor.state.value)
    }

    // Stack trace recovery can copy a plain Error before the monitor attaches cleanup failures.
    private class DiscoveryFailure : Error("Fatal discovery failure")

    private fun assertCause(expected: Throwable, outcome: Result<Unit>) {
        val failure = outcome.exceptionOrNull()
        assertTrue(generateSequence(failure) { it.cause }.any { it === expected }, "Expected $expected in $failure")
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    manifest = Config.NONE,
    sdk = [34],
    instrumentedPackages = ["io.screenstream.mjpeg.networkaddress"],
    shadows = [CallbackLinkAddressShadow::class, ObservationConnectivityShadow::class],
)
@LooperMode(LooperMode.Mode.PAUSED)
internal class AndroidNetworkAddressMonitorCadenceTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun incompleteScansBackOffUntilACompleteScanResetsTheSequence() = monitorTest {
        val scans = TimedScans(this)
        scans.start()
        for (delay in listOf(250L, 1_000L, 3_000L, 30_000L)) scans.next(delay)
        scans.next(30_000, complete = true)
        scans.next(30_000)
        scans.next(250)
    }

    @Test
    fun idlePlatformChangeRestartsExhaustedBackoff() = monitorTest {
        val scans = TimedScans(this)
        scans.start()
        for (delay in listOf(250L, 1_000L, 3_000L)) scans.next(delay)
        refresh()
        scans.next(0)
        scans.next(250)
    }

    @Test
    fun changeDuringScanQueuesImmediateRescanWithoutResettingBackoff() = monitorTest {
        val scans = TimedScans(this)
        scans.start()
        val previous = scans.next(250)
        val stale = scans.prepare()
        scans.enter(stale, 1_000)
        val current = scans.prepare()
        refresh()
        scheduler.runCurrent()
        assertFalse(current.gate.entered)
        scans.release(stale)
        scans.enter(current, 0)
        assertEquals(setOf(previous, stale.ip), selected().map { it.ip }.toSet())
        scans.release(current)
        scans.next(3_000)
    }

    @Test
    @Config(sdk = [36, 37], shadows = [ObservationTetheringShadow::class])
    fun completeScansRetryUntilFirstTetheringEventThenRefreshPeriodically() = monitorTest {
        val scans = TimedScans(this)
        scans.start(complete = true)
        scans.next(250, complete = true)
        val tether = tethering()
        val observer = checkNotNull(tether.registeredCallback)
        checkNotNull(tether.registeredExecutor).execute { observer.onTetheredInterfacesChanged(emptySet()) }
        scans.next(0, complete = true)
        scans.next(30_000, complete = true)
    }

    @Test
    @Config(sdk = [24, 25])
    fun legacyFallbackFailuresShortenRefreshUntilGettersRecover() = monitorTest {
        addNetwork(41, "wlan0", "10.0.1.1", TRANSPORT_VPN)
        val scans = TimedScans(this)
        scans.start(complete = true)
        assertEquals(InterfaceType.Vpn, selected().single().interfaceType)
        // A new onAvailable without metadata would independently make the snapshot incomplete.
        connectivity.beforeEnumeration = { throw IllegalStateException("Network list unavailable") }
        scans.next(30_000, complete = true)
        assertEquals(InterfaceType.Vpn, selected().single().interfaceType)
        connectivity.beforeEnumeration = null
        connectivity.afterLinkPropertiesRead = { throw IllegalStateException("Link properties unavailable") }
        scans.next(250, complete = true)
        assertEquals(InterfaceType.Vpn, selected().single().interfaceType)
        connectivity.afterLinkPropertiesRead = null
        connectivity.setNetworkCapabilities(network(41), unrestricted(TRANSPORT_ETHERNET))
        scans.next(1_000, complete = true)
        assertEquals(InterfaceType.Ethernet, selected().single().interfaceType)
        scans.next(30_000, complete = true)
        assertEquals(5, connectivity.enumerations.get())
    }

    @Test
    @Config(sdk = [24, 25, 34])
    fun namelessCallbackOverridesGetterInterfaceUntilNamedLinkArrives() = monitorTest {
        addNetwork(43, "wlan0", "10.0.1.1", TRANSPORT_VPN)
        val scans = TimedScans(this)
        scans.start(complete = true)
        val initialType = if (Build.VERSION.SDK_INT < 26) InterfaceType.Vpn else InterfaceType.Wifi
        assertEquals(initialType, selected().single().interfaceType)
        callback.onCapabilitiesChanged(network(43), capabilities(TRANSPORT_VPN))
        callback.onLinkPropertiesChanged(network(43), LinkProperties())
        scans.next(0, complete = true)
        // An explicit report with no named interface still counts as a received link report.
        assertEquals(InterfaceType.Wifi, selected().single().interfaceType)
        scans.next(30_000, complete = true)
        assertEquals(InterfaceType.Wifi, selected().single().interfaceType)
        callback.onLinkPropertiesChanged(network(43), linkProperties("wlan0"))
        scans.next(0, complete = true)
        assertEquals(InterfaceType.Vpn, selected().single().interfaceType)
        scans.next(30_000, complete = true)
    }

    @Test
    fun modernObserverRetriesMissingFieldsUntilANamedEmptyLinkCompletesTheReport() = monitorTest {
        val scans = TimedScans(this)
        scans.start(complete = true)
        callback.onAvailable(network(42))
        scans.next(0, complete = true)
        scans.next(250, complete = true)
        callback.onCapabilitiesChanged(network(42), capabilities(TRANSPORT_VPN))
        scans.next(0, complete = true)
        scans.next(250, complete = true)
        callback.onLinkPropertiesChanged(network(42), linkProperties("wlan0"))
        scans.next(0, complete = true)
        assertEquals(InterfaceType.Vpn, selected().single().interfaceType)
        scans.next(30_000, complete = true)
        assertEquals(0, connectivity.enumerations.get())
    }

    @Test
    fun successfulRegistrationRetryClearsOldGetterMetadataAndStopsPolling() = monitorTest {
        addNetwork(40, "native0", "10.0.0.8", TRANSPORT_VPN)
        connectivity.beforeRegistration = { throw IllegalStateException("Registration refused") }
        supply(nativeInterface("native0", listOf(ip("10.0.0.8"))))
        monitor.start()
        val original = awaitInventory().select(filter()).single()
        assertEquals(InterfaceType.Vpn, original.interfaceType)
        assertTrue(connectivity.networkCallbacks.isEmpty())
        val reads = connectivity.detailReads.get()
        assertTrue(reads > 0)
        connectivity.removeNetwork(network(40))
        connectivity.beforeRegistration = null
        advanceClocks(250)
        val recovered = awaitInventory { it.singleOrNull()?.interfaceType == InterfaceType.Other }.select(filter()).single()
        assertEquals(original.id, recovered.id)
        assertEquals(1, connectivity.registrations.get())
        assertEquals(1, connectivity.enumerations.get())
        assertEquals(reads, connectivity.detailReads.get())
    }

    private class TimedScans(private val scenario: MonitorScenario) {
        private val initialUptime = SystemClock.uptimeMillis()
        private var count = 0

        suspend fun start(complete: Boolean = false) {
            scenario.monitor.start()
            next(0, complete)
        }

        suspend fun next(delayMillis: Long, complete: Boolean = false): InetAddress {
            val step = prepare(complete)
            enter(step, delayMillis)
            release(step)
            return step.ip
        }

        fun prepare(complete: Boolean = false): Step {
            val step = Step(scenario.gate(), ip("10.0.0.${++count}"))
            scenario.native.enumeration = {
                step.uptime = SystemClock.uptimeMillis()
                step.gate.hold()
                val wifi = nativeInterface("wlan0", listOf(step.ip))
                if (complete) Collections.enumeration(listOf(wifi)) else interruptedEnumeration(wifi)
            }
            return step
        }

        suspend fun enter(step: Step, delayMillis: Long) {
            val timer = scenario.observation.takeTimeout()
            if (delayMillis > 0) {
                // IO may not enter the gate until after the final clock tick, even for an early timer.
                assertEquals(delayMillis, timer, "Scheduled scan delay")
                scenario.advanceClocks(delayMillis - 1)
                assertFalse(step.gate.entered, "Scan entered before its deadline")
                scenario.advanceClocks(1)
            }
            scenario.awaitEntry(step.gate)
            assertEquals(initialUptime + scenario.scheduler.currentTime, step.uptime)
            assertEquals(count, scenario.nativeEntries.get(), "Each input must be read once")
        }

        suspend fun release(step: Step) {
            step.gate.release()
            scenario.awaitInventory { it.any { address -> address.ip == step.ip } }
        }

        class Step(val gate: InputGate, val ip: InetAddress) {
            @Volatile
            var uptime: Long = -1
        }
    }
}

private fun monitorTest(expectFailure: Boolean = false, body: suspend MonitorScenario.() -> Unit): Unit = runBlocking {
    val scenario = MonitorScenario(this)
    val failures = MjpegTestFailures()
    try {
        failures.attempt { scenario.body() }
    } finally {
        scenario.releaseInputs()
        failures.attempt {
            withContext(NonCancellable) {
                val closing = this@withContext.async(start = CoroutineStart.UNDISPATCHED) { runCatching { scenario.monitor.close() } }
                val result = scenario.finish(closing)
                if (!expectFailure) result.getOrThrow()
            }
        }
    }
    failures.rethrow()
}

/** Observe timer registration and scan completion independently of IO thread scheduling. */
@OptIn(InternalCoroutinesApi::class, ExperimentalCoroutinesApi::class)
private class ObservationDispatcher(private val delegate: TestDispatcher) : CoroutineDispatcher(), Delay by delegate {
    private var timeoutMillis: Long? = null
    private var observerJob: Job? = null

    fun takeTimeout(): Long? = timeoutMillis.also { timeoutMillis = null }

    // The scan is the only deferred sibling of observation. Joining it leaves the test scheduler paused.
    fun activeScan(): Deferred<*> = checkNotNull(observerJob?.parent).children.filterIsInstance<Deferred<*>>().single()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (observerJob == null) observerJob = context[Job]
        delegate.dispatch(context, block)
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        timeoutMillis = timeMillis
        return delegate.invokeOnTimeout(timeMillis, block, context)
    }
}

/** Only observation is scheduled here. Native reads and cleanup run on the monitor's real IO dispatcher. */
private class MonitorScenario(scope: CoroutineScope) : CoroutineScope by scope {
    private val context: Context = if (Build.VERSION.SDK_INT >= 36) tetheringTestContext() else RuntimeEnvironment.getApplication()
    val connectivity: ObservationConnectivityShadow = Shadow.extract(context.getSystemService(ConnectivityManager::class.java))
    val callback: ConnectivityManager.NetworkCallback get() = connectivity.networkCallbacks.single()
    val scheduler = TestCoroutineScheduler()
    val observation = ObservationDispatcher(StandardTestDispatcher(scheduler))
    val native = NativeInterfaceFixture()
    val nativeEntries = AtomicInteger()
    private val activeReads = AtomicInteger()
    private val gates = mutableListOf<InputGate>()
    private val allAddresses = filter()
    private var nextNetwork = 800
    val monitor = AndroidNetworkAddressMonitor(
        context,
        object : NativeInterfaceAccess by native {
            override fun enumerate(): Enumeration<NativeInterfaceAccess.Handle>? {
                nativeEntries.incrementAndGet()
                if (activeReads.incrementAndGet() != 1) throw AssertionError("Overlapping native reads")
                return try {
                    native.enumerate()
                } finally {
                    activeReads.decrementAndGet()
                }
            }
        },
        observationDispatcher = observation,
    )

    init {
        connectivity.clearAllNetworks()
        connectivity.setStrictUnregistration(true)
    }

    fun tethering(): ObservationTetheringShadow = Shadow.extract(context.getSystemService(TetheringManager::class.java))

    fun gate(): InputGate = InputGate().also { gates += it }

    fun releaseInputs() = gates.forEach { it.release() }

    fun supply(vararg interfaces: NativeInterfaceAccess.Handle) {
        native.enumeration = { Collections.enumeration(interfaces.asList()) }
    }

    fun holdScan(vararg interfaces: NativeInterfaceAccess.Handle): InputGate = gate().also { scan ->
        native.enumeration = {
            scan.hold()
            Collections.enumeration(interfaces.asList())
        }
    }

    fun report(id: Int, name: String, vararg transports: Int) {
        callback.onCapabilitiesChanged(network(id), capabilities(*transports))
        callback.onLinkPropertiesChanged(network(id), linkProperties(name))
    }

    fun reportAddress(id: Int, name: String, literal: String) {
        callback.onCapabilitiesChanged(network(id), capabilities(TRANSPORT_WIFI))
        callback.onLinkPropertiesChanged(network(id), linkProperties(name, ip(literal)))
    }

    fun refresh() = callback.onAvailable(network(nextNetwork++))

    @Suppress("DEPRECATION")
    fun addNetwork(id: Int, name: String, literal: String, transport: Int = TRANSPORT_WIFI) {
        val info = ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, ConnectivityManager.TYPE_WIFI, 0, true, NetworkInfo.State.CONNECTED)
        val network = network(id)
        connectivity.addNetwork(network, info)
        connectivity.setNetworkCapabilities(network, unrestricted(transport))
        connectivity.setLinkProperties(network, linkProperties(name, ip(literal)))
    }

    fun selected(): List<NetworkAddress> = assertIs<State.Observed>(monitor.state.value).inventory.select(allAddresses)

    suspend fun awaitInventory(matches: (List<NetworkAddress>) -> Boolean = { true }): NetworkAddressInventory {
        await("matching address inventory") {
            when (val state = monitor.state.value) {
                is State.Observed -> matches(state.inventory.select(allAddresses))
                State.Closed, State.Failed -> error("Discovery ended before observation: $state")
                else -> false
            }
        }
        return assertIs<State.Observed>(monitor.state.value).inventory
    }

    suspend fun awaitEntry(gate: InputGate) = await("input gate ${gates.indexOf(gate) + 1}") { gate.entered }

    suspend fun await(event: String, condition: () -> Boolean) {
        withTimeoutOrNull(5.seconds) {
            while (true) {
                scheduler.runCurrent()
                if (condition()) break
                yield()
            }
        } ?: error("Timed out waiting for $event, state=${monitor.state.value}, nativeEntries=${nativeEntries.get()}")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun advanceClocks(millis: Long) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
        scheduler.advanceTimeBy(millis)
        scheduler.runCurrent()
    }

    fun beginClose(): Deferred<Result<Unit>> = async(start = CoroutineStart.UNDISPATCHED) { runCatching { monitor.close() } }

    suspend fun finish(closing: Deferred<Result<Unit>>): Result<Unit> {
        try {
            await("monitor.close() completion") { closing.isCompleted }
            return closing.await()
        } finally {
            // A timed-out waiter must not keep its enclosing scope alive.
            closing.cancel()
        }
    }

    suspend fun closeSuccessfully() {
        finish(beginClose()).getOrThrow()
        assertEquals(State.Closed, monitor.state.value)
        assertTrue(connectivity.networkCallbacks.isEmpty())
    }
}

private class InputGate {
    private val released = CountDownLatch(1)

    @Volatile
    var entered = false
        private set

    fun hold() {
        entered = true
        // Exceptions are recoverable network failures in production. A test barrier timeout must escape that path.
        if (!released.await(10, TimeUnit.SECONDS)) throw AssertionError("Input was not released")
    }

    fun release() = released.countDown()
}

private fun network(id: Int): Network = ShadowNetwork.newInstance(id)

private fun capabilities(vararg transports: Int): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
    for (transport in transports) shadowOf(it).addTransportType(transport)
}

private fun unrestricted(transport: Int): NetworkCapabilities = capabilities(transport).also {
    shadowOf(it).addCapability(NET_CAPABILITY_NOT_RESTRICTED)
}

private fun linkAddress(address: InetAddress): LinkAddress = Shadow.newInstanceOf(LinkAddress::class.java).also {
    Shadow.extract<CallbackLinkAddressShadow>(it).callbackAddress = address
}

private fun linkProperties(name: String, address: InetAddress? = null): LinkProperties = LinkProperties().apply {
    interfaceName = name
    if (address != null) setLinkAddresses(listOf(linkAddress(address)))
}

@Implements(LinkAddress::class)
internal class CallbackLinkAddressShadow {
    lateinit var callbackAddress: InetAddress

    @Implementation
    protected fun getAddress(): InetAddress = callbackAddress
}

@Implements(TetheringManager::class, minSdk = 36)
internal class ObservationTetheringShadow {
    @Volatile
    var registeredCallback: TetheringManager.TetheringEventCallback? = null
        private set

    @Volatile
    var registeredExecutor: Executor? = null
        private set

    @Volatile
    var beforeRegistration: (() -> Unit)? = null

    @Volatile
    var afterRegistration: (() -> Unit)? = null

    @Volatile
    var beforeUnregistration: (() -> Unit)? = null

    val retirements = AtomicInteger()

    @Implementation
    protected fun registerTetheringEventCallback(executor: Executor, callback: TetheringManager.TetheringEventCallback) {
        beforeRegistration?.invoke()
        check(registeredCallback == null) { "Observer already registered" }
        registeredExecutor = executor
        registeredCallback = callback
        afterRegistration?.invoke()
    }

    @Implementation
    protected fun unregisterTetheringEventCallback(callback: TetheringManager.TetheringEventCallback) {
        retirements.incrementAndGet()
        beforeUnregistration?.invoke()
        check(registeredCallback === callback) { "Observer was not registered" }
        registeredCallback = null
        registeredExecutor = null
    }
}

@Implements(ConnectivityManager::class)
internal class ObservationConnectivityShadow : ShadowConnectivityManager() {
    @Volatile
    var registeredRequest: NetworkRequest? = null
        private set

    @Volatile
    var beforeRegistration: (() -> Unit)? = null

    @Volatile
    var afterRegistration: (() -> Unit)? = null

    @Volatile
    var beforeEnumeration: (() -> Unit)? = null

    @Volatile
    var afterLinkPropertiesRead: ((Network) -> Unit)? = null

    @Volatile
    var beforeUnregistration: (() -> Unit)? = null

    val registrations = AtomicInteger()
    val unregistrations = AtomicInteger()
    val enumerations = AtomicInteger()
    val detailReads = AtomicInteger()

    @Implementation
    override fun registerNetworkCallback(request: NetworkRequest, callback: ConnectivityManager.NetworkCallback) {
        beforeRegistration?.invoke()
        super.registerNetworkCallback(request, callback)
        registeredRequest = request
        registrations.incrementAndGet()
        afterRegistration?.invoke()
    }

    @Implementation
    override fun getAllNetworks(): Array<Network> {
        enumerations.incrementAndGet()
        beforeEnumeration?.invoke()
        return super.getAllNetworks()
    }

    @Implementation
    override fun getNetworkCapabilities(network: Network): NetworkCapabilities? {
        detailReads.incrementAndGet()
        return super.getNetworkCapabilities(network)
    }

    @Implementation
    override fun getLinkProperties(network: Network): LinkProperties? {
        detailReads.incrementAndGet()
        val captured = super.getLinkProperties(network)
        afterLinkPropertiesRead?.invoke(network)
        return captured
    }

    @Implementation
    override fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
        beforeUnregistration?.invoke()
        super.unregisterNetworkCallback(callback)
        unregistrations.incrementAndGet()
    }
}

private fun tetheringTestContext(): Context {
    val application: Context = RuntimeEnvironment.getApplication()
    val manager = Shadow.newInstanceOf(TetheringManager::class.java)
    return object : ContextWrapper(application) {
        override fun getApplicationContext(): Context = this

        override fun getSystemServiceName(serviceClass: Class<*>): String? =
            if (serviceClass == TetheringManager::class.java) TETHERING_SERVICE else super.getSystemServiceName(serviceClass)

        override fun getSystemService(name: String): Any? =
            if (name == TETHERING_SERVICE) manager else super.getSystemService(name)
    }
}
