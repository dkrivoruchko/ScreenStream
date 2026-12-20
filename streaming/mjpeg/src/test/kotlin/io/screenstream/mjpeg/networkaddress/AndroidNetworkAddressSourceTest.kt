package io.screenstream.mjpeg.networkaddress

import io.screenstream.mjpeg.MjpegKoinTestRule
import io.screenstream.mjpeg.networkaddress.AndroidNetworkAddressSource.InterfaceAddresses
import io.screenstream.mjpeg.networkaddress.AndroidNetworkAddressSource.PlatformSnapshot
import io.screenstream.mjpeg.networkaddress.AndroidNetworkAddressSource.ScanResult
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections
import java.util.Enumeration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
internal class AndroidNetworkAddressSourceTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun completeEnumerationConfirmsEmptyDownAndMissingInterfacesButNotFailedReads() {
        val reads = mutableListOf<String>()
        val native = NativeInterfaceFixture(
            enumeration = {
                Collections.enumeration(
                    listOf(
                        nativeInterface("empty0"),
                        nativeInterface("down0", readIsUp = { false }, readAddresses = { throw AssertionError("Read a down interface") }),
                        nativeInterface("failed0", readIsUp = { throw SocketException("Status unavailable") }),
                    )
                )
            },
            lookup = { name ->
                reads += name
                throw SocketException("Retry failed")
            },
        )
        val snapshot = platformSnapshot("empty0", "down0", "failed0", "missing0")
        val result = AndroidNetworkAddressSource(native).scan(snapshot)
        assertEquals(listOf("failed0"), reads)
        assertEquals(snapshot, result.platformSnapshot)
        assertEquals(listOf(InterfaceAddresses("empty0", emptyList()), InterfaceAddresses("down0", emptyList())), result.nativeInterfaces)
        assertEquals(setOf("empty0", "down0"), result.successfulInterfaces)
        assertEquals(setOf("failed0"), result.failedInterfaces)
        assertTrue(result.enumerationComplete)
        assertFalse(result.complete)
        for (name in listOf("empty0", "down0", "missing0")) assertTrue(result.canConfirmAbsence(name), name)
        assertFalse(result.canConfirmAbsence("failed0"))
    }

    @Test
    fun interruptedEnumerationRetriesOnlyUncheckedKnownInterfacesOnce() {
        val firstIp = ip("10.0.0.9")
        val retryIp = ip("10.0.0.10")
        val lookups = mutableListOf<String>()
        val native = NativeInterfaceFixture(
            enumeration = { interruptedEnumeration(nativeInterface("first0", listOf(firstIp))) },
            lookup = { name ->
                lookups += name
                when (name) {
                    "retry0" -> nativeInterface(name, listOf(retryIp))
                    "failed0" -> throw SocketException("Lookup failed")
                    "missing0" -> null
                    else -> throw AssertionError("Unexpected retry of $name")
                }
            },
        )
        val result = AndroidNetworkAddressSource(native).scan(platformSnapshot("first0", "retry0", "failed0", "missing0"))
        assertEquals(listOf("failed0", "missing0", "retry0"), lookups.sorted())
        assertEquals(listOf(InterfaceAddresses("first0", listOf(firstIp)), InterfaceAddresses("retry0", listOf(retryIp))), result.nativeInterfaces)
        assertEquals(setOf("first0", "retry0"), result.successfulInterfaces)
        assertEquals(setOf("failed0"), result.failedInterfaces)
        assertFalse(result.enumerationComplete)
        assertFalse(result.complete)
        for (name in listOf("first0", "retry0")) assertTrue(result.canConfirmAbsence(name), name)
        for (name in listOf("failed0", "missing0", "unknown0")) assertFalse(result.canConfirmAbsence(name), name)
        assertFailsWith<UnsupportedOperationException> { (result.nativeInterfaces as MutableList).clear() }
        assertFailsWith<UnsupportedOperationException> { (result.nativeInterfaces.first().addresses as MutableList).clear() }
        assertFailsWith<UnsupportedOperationException> { (result.successfulInterfaces as MutableSet).clear() }
        assertFailsWith<UnsupportedOperationException> { (result.failedInterfaces as MutableSet).clear() }
    }

    @Test
    fun interruptedAddressListIsDiscardedUntilNamedRetrySucceeds() {
        val native = NativeInterfaceFixture(enumeration = {
            val partial = nativeInterface("partial0", readAddresses = { interruptedEnumeration(ip("10.0.0.11")) })
            Collections.enumeration(listOf(partial))
        })
        val source = AndroidNetworkAddressSource(native)
        val snapshot = platformSnapshot("partial0")
        val uncertain = source.scan(snapshot)
        assertTrue(uncertain.nativeInterfaces.isEmpty())
        assertFalse(uncertain.canConfirmAbsence("partial0"))
        native.lookup = { name -> nativeInterface(name) }
        val recovered = source.scan(snapshot)
        assertEquals(listOf(InterfaceAddresses("partial0", emptyList())), recovered.nativeInterfaces)
        assertEquals(setOf("partial0"), recovered.successfulInterfaces)
        assertTrue(recovered.failedInterfaces.isEmpty())
        assertTrue(recovered.complete)
        assertTrue(recovered.canConfirmAbsence("partial0"))
        assertEquals(setOf("partial0"), uncertain.failedInterfaces)
        assertTrue(uncertain.successfulInterfaces.isEmpty())
        assertTrue(uncertain.nativeInterfaces.isEmpty())
    }

    @Test
    fun nullEnumerationConfirmsAbsenceWithoutLookingUpReportedNames() {
        val native = NativeInterfaceFixture(enumeration = { null }, lookup = { throw AssertionError("Unexpected retry of $it") })
        val result = AndroidNetworkAddressSource(native).scan(platformSnapshot("known0"))
        assertTrue(result.complete)
        assertTrue(result.nativeInterfaces.isEmpty())
        assertTrue(result.canConfirmAbsence("known0"))
    }

    @Test
    fun nameReadFailureLeavesOnlySuccessfullyRetriedNamesChecked() {
        val unnamed = object : NativeInterfaceAccess.Handle {
            override val name: String get() = throw SocketException("Name unavailable")
            override val isUp: Boolean get() = throw AssertionError("Name failed")
            override val inetAddresses: Enumeration<InetAddress> get() = throw AssertionError("Name failed")
        }
        val native = NativeInterfaceFixture(
            enumeration = { Collections.enumeration(listOf(unnamed)) },
            lookup = { nativeInterface(it) },
        )
        val result = AndroidNetworkAddressSource(native).scan(platformSnapshot("known0"))
        assertFalse(result.enumerationComplete)
        assertFalse(result.complete)
        assertEquals(setOf("known0"), result.successfulInterfaces)
        assertEquals(listOf(InterfaceAddresses("known0", emptyList())), result.nativeInterfaces)
        assertTrue(result.canConfirmAbsence("known0"))
        assertFalse(result.canConfirmAbsence("unknown0"))
    }

    private fun platformSnapshot(vararg names: String) = PlatformSnapshot(
        revision = 17,
        reportedInterfaces = names.mapIndexed { index, name -> InterfaceAddresses(name, listOf(ip("10.1.0.${index + 1}"))) },
        interfaceTypes = names.associateWith { InterfaceType.Wifi },
        ready = true,
    )
}

internal class SystemNativeInterfaceAccessTest {
    @Test
    fun enumerationAndLookupExposeTheHostLoopback() {
        val loopback = ip("127.0.0.1")
        val device = checkNotNull(NetworkInterface.getByInetAddress(loopback))
        val fromList = checkNotNull(SystemNativeInterfaceAccess.enumerate()).toList().single { it.name == device.name }
        val fromLookup = checkNotNull(SystemNativeInterfaceAccess.getByName(device.name))
        for (handle in listOf(fromList, fromLookup)) {
            assertEquals(device.name, handle.name)
            assertEquals(device.isUp, handle.isUp)
            assertTrue(loopback in handle.inetAddresses.toList())
        }
    }
}

internal class AndroidNetworkAddressSourceEvidenceTest {
    @Test
    fun interfaceNamesIdentifyKnownTransportsWithoutMatchingEmbeddedPrefixes() {
        val namesByType = mapOf(
            InterfaceType.Vpn to listOf("tun0", "tap1", "ppp0"),
            InterfaceType.Wifi to listOf("wlan0", "wifi1", "p2p0", "softap0", "softap.0", "ap_br_wlan0", "ap_br_softap0", "ap12"),
            InterfaceType.Ethernet to listOf("eth0"),
            InterfaceType.Mobile to listOf("rmnet_data0", "ccmni0", "pdp0"),
            InterfaceType.Other to listOf("ap", "ap2_extra", "usb0", "v4-rmnet_data0", "v4-wlan0", "unknown0"),
        )
        for ((type, names) in namesByType) {
            for (name in names) assertEquals(type, inferInterfaceType(name), name)
        }
    }

    @Test
    fun platformReadinessChangesRefreshTimingWithoutChangingAbsenceEvidence() {
        for (ready in listOf(false, true)) {
            for (enumerated in listOf(false, true)) {
                for (failures in listOf(emptySet(), setOf("failed0"))) {
                    val result = ScanResult(
                        platformSnapshot = PlatformSnapshot(4, emptyList(), emptyMap(), ready),
                        nativeInterfaces = listOf(InterfaceAddresses("checked0", emptyList())),
                        successfulInterfaces = setOf("checked0"),
                        failedInterfaces = failures,
                        enumerationComplete = enumerated,
                    )
                    assertEquals(ready && enumerated && failures.isEmpty(), result.complete, result.toString())
                    assertTrue(result.canConfirmAbsence("checked0"), result.toString())
                    assertEquals(enumerated, result.canConfirmAbsence("unknown0"), result.toString())
                    if (failures.isNotEmpty()) assertFalse(result.canConfirmAbsence("failed0"), result.toString())
                }
            }
        }
    }
}

/** The monitor can request the next enumeration on a different IO thread. */
internal class NativeInterfaceFixture(
    @Volatile var enumeration: () -> Enumeration<NativeInterfaceAccess.Handle>? = { Collections.emptyEnumeration() },
    @Volatile var lookup: (String) -> NativeInterfaceAccess.Handle? = { null },
) : NativeInterfaceAccess {
    override fun enumerate(): Enumeration<NativeInterfaceAccess.Handle>? = enumeration()
    override fun getByName(name: String): NativeInterfaceAccess.Handle? = lookup(name)
}

internal fun nativeInterface(
    interfaceName: String,
    addresses: List<InetAddress> = emptyList(),
    readIsUp: () -> Boolean = { true },
    readAddresses: () -> Enumeration<InetAddress> = { Collections.enumeration(addresses) },
): NativeInterfaceAccess.Handle = object : NativeInterfaceAccess.Handle {
    override val name: String = interfaceName
    override val isUp: Boolean get() = readIsUp()
    override val inetAddresses: Enumeration<InetAddress> get() = readAddresses()
}

internal fun <T> interruptedEnumeration(vararg values: T): Enumeration<T> = object : Enumeration<T> {
    private val iterator = values.iterator()
    override fun hasMoreElements(): Boolean = if (iterator.hasNext()) true else throw SocketException("Enumeration interrupted")
    override fun nextElement(): T = iterator.next()
}
