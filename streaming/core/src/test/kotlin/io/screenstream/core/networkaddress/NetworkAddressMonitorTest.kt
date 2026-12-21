package io.screenstream.core.networkaddress

import io.screenstream.core.networkaddress.impl.AddressSource
import io.screenstream.core.networkaddress.impl.AndroidNetworkAddressMonitor
import io.screenstream.core.networkaddress.impl.InterfaceScan
import io.screenstream.core.networkaddress.impl.NetworkLink
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class NetworkAddressMonitorTest {
    private val all = NetworkAddressFilter(AddressFamily.entries.toSet(), InterfaceType.entries.toSet(), AddressCategory.entries.toSet())
    private val ip = InetAddress.getByName("192.168.1.4")
    private val other = InetAddress.getByName("192.168.1.5")
    private val bare = InetAddress.getByName("fd00::1")
    private val wifi = NetworkLink("wlan0", listOf(ip), InterfaceType.Wifi)
    private val empty = InterfaceScan(emptyMap())
    private val failed = InterfaceScan(emptyMap(), enumerationSucceeded = false)

    private fun scoped(zone: Int): Inet6Address = Inet6Address.getByAddress(null, bare.address, zone)
    private fun wlan(vararg ips: InetAddress): InterfaceScan = InterfaceScan(mapOf("wlan0" to ips.toList()))

    // Hold dispatched IO while the monitor's own clock and expiry wakeups keep running.
    private class PausableIo(private val dispatcher: CoroutineDispatcher) : CoroutineDispatcher() {
        private val queued = mutableListOf<() -> Unit>()
        var paused = false
        val pending get() = queued.isNotEmpty()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (paused) queued.add { dispatcher.dispatch(context, block) }
            else dispatcher.dispatch(context, block)
        }

        fun release() {
            paused = false
            queued.forEach { it() }
            queued.clear()
        }
    }

    private inner class Fixture(
        private val scheduler: TestCoroutineScheduler,
        initialFilter: NetworkAddressFilter,
        holdReads: Boolean,
    ) : AddressSource {
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val io = if (holdReads) PausableIo(dispatcher) else null
        private var nextHandle = 100L
        var clockOffset = 0L
        var result = wlan(ip)
        var duringNextScan: (() -> Unit)? = null
        var scans = 0
        var networkAttempts = 0
        var tetheringAttempts = 0
        var failNetworkOnce = false
        var failTetheringOnce = false
        lateinit var network: (Long, NetworkLink?) -> Unit
        lateinit var tethering: (Map<String, InterfaceType>) -> Unit

        val monitor = AndroidNetworkAddressMonitor(this, initialFilter, { scheduler.currentTime + clockOffset }, dispatcher, io ?: dispatcher)
        val state get() = monitor.state.value
        val addresses get() = state.addresses
        val ips get() = addresses.map { it.ip }
        val zones get() = addresses.map { (it.ip as Inet6Address).scopeId }

        override fun observeNetworks(onUpdate: (Long, NetworkLink?) -> Unit): () -> Unit {
            networkAttempts++
            if (failNetworkOnce && (networkAttempts == 1)) throw SecurityException()
            network = onUpdate
            return {}
        }

        override fun observeTethering(onUpdate: (Map<String, InterfaceType>) -> Unit): () -> Unit {
            tetheringAttempts++
            if (failTetheringOnce && (tetheringAttempts == 1)) throw SecurityException()
            tethering = onUpdate
            return {}
        }

        override fun scan(knownInterfaceNames: Set<String>): InterfaceScan {
            scans++
            val snapshot = result
            val action = duringNextScan
            duringNextScan = null
            action?.invoke()
            return snapshot
        }

        fun drain() = scheduler.runCurrent()

        fun at(millis: Long) {
            scheduler.advanceTimeBy(millis - scheduler.currentTime)
            drain()
        }

        fun rescan(scan: InterfaceScan) {
            result = scan
            // A change on an unrelated interface requests a read without supplying address evidence.
            network(nextHandle++, NetworkLink("rmnet0", emptyList(), InterfaceType.Mobile))
            drain()
        }

        fun pauseReads() {
            checkNotNull(io).paused = true
        }

        fun assertReadPending() = assertTrue(checkNotNull(io).pending, "Expected a queued scan")

        fun releaseReads() {
            io?.release()
            drain()
        }
    }

    private fun scenario(
        filter: NetworkAddressFilter = NetworkAddressFilter(),
        holdReads: Boolean = false,
        block: suspend Fixture.() -> Unit,
    ) = runTest {
        val fixture = Fixture(testScheduler, filter, holdReads)
        var failure: Throwable? = null
        try {
            fixture.block()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                withContext(NonCancellable) {
                    val closing = async(start = CoroutineStart.UNDISPATCHED) { fixture.monitor.close() }
                    fixture.releaseReads()
                    closing.await()
                }
            } catch (cleanup: Throwable) {
                val original = failure ?: throw cleanup
                if (original !== cleanup) original.addSuppressed(cleanup)
            }
        }
    }

    @Test
    fun completeEmptyReadSettlesWithoutCollectorsAndLaterFailureDoesNotRestartDiscovery() = scenario {
        assertTrue(state.isDiscovering)
        result = empty
        drain()
        assertFalse(state.isDiscovering)
        assertTrue(addresses.isEmpty())
        at(5_000)
        assertEquals(1, scans)
        rescan(failed)
        assertFalse(state.isDiscovering)
    }

    @Test
    fun partialResultsAppearImmediatelyAndDiscoveryEndsEvenWithTheNextReadPending() = scenario(holdReads = true) {
        result = wlan(ip).copy(enumerationSucceeded = false)
        drain()
        assertEquals(listOf(ip), ips)
        pauseReads()
        at(3_999)
        assertReadPending()
        assertTrue(state.isDiscovering)
        at(4_000)
        assertFalse(state.isDiscovering)
        assertEquals(listOf(ip), ips)
    }

    @Test
    fun onlyASupersededIncompleteFirstReadStartsTheDiscoveryDeadline() {
        for (complete in listOf(true, false)) scenario(holdReads = true) {
            result = wlan(ip).copy(enumerationSucceeded = complete)
            duringNextScan = {
                pauseReads()
                network(1, NetworkLink("eth0", emptyList(), InterfaceType.Ethernet))
            }
            drain()
            assertReadPending()
            assertTrue(addresses.isEmpty())
            at(3_999)
            assertTrue(state.isDiscovering)
            at(4_000)
            assertEquals(complete, state.isDiscovering)
            at(10_000)
            assertEquals(complete, state.isDiscovering)
            result = wlan(other)
            releaseReads()
            assertEquals(listOf(other), ips)
            assertFalse(state.isDiscovering)
        }
    }

    @Test
    fun sharedIpIsDistinctPerInterfaceAndFilterChangesApplyBeforeTheNextScan() = scenario {
        val interfaces = linkedMapOf("wlan0" to listOf(ip, ip), "tun0" to listOf(ip), "eth0" to listOf(ip))
        result = InterfaceScan(interfaces)
        drain()
        assertEquals(listOf("eth0", "wlan0"), addresses.map { it.interfaceName })
        monitor.updateFilter(all)
        assertEquals(listOf("eth0", "tun0", "wlan0"), addresses.map { it.interfaceName })
        val original = state
        drain()
        assertEquals(1, scans)
        rescan(InterfaceScan(interfaces.toList().asReversed().toMap()))
        assertEquals(original, state)

        monitor.updateFilter(NetworkAddressFilter(interfaceTypes = setOf(InterfaceType.Vpn)))
        assertEquals("tun0", addresses.single().interfaceName)
        rescan(InterfaceScan(mapOf("wlan0" to listOf(ip), "tun1" to listOf(other))))
        assertEquals(NetworkAddress(other, "tun1", InterfaceType.Vpn), addresses.single())
    }

    @Test
    fun nativeAndReportedAddressesHaveTheSameExclusionsAndClatBoundaries() {
        val unsupported = listOf("0.0.0.0", "::", "224.0.0.1", "ff02::2", "fe80::1").map(InetAddress::getByName)
        val translator = listOf("192.0.0.0", "192.0.0.7").map(InetAddress::getByName)
        val outside = InetAddress.getByName("192.0.0.8")
        val interfaces = mapOf("v4-rmnet0" to unsupported + translator + outside, "wlan0" to unsupported + translator)
        for (native in listOf(true, false)) scenario(all) {
            result = if (native) InterfaceScan(interfaces) else failed
            drain()
            if (!native) {
                network(1, NetworkLink("v4-rmnet0", interfaces.getValue("v4-rmnet0"), null))
                network(2, NetworkLink("wlan0", interfaces.getValue("wlan0"), null))
                assertTrue(addresses.isEmpty())
                drain()
            }
            val byInterface = addresses.groupBy({ it.interfaceName }, { it.ip })
            assertEquals(listOf(outside), byInterface.getValue("v4-rmnet0"))
            assertEquals(translator, byInterface.getValue("wlan0"))
        }
    }

    @Test
    fun nativeAliasesCollapseOnlyOnTheSameInterface() = scenario(all) {
        result = InterfaceScan(mapOf("wlan0" to listOf(bare, scoped(3)), "eth0" to listOf(bare)))
        drain()
        assertEquals(2, addresses.size)
        for ((name, zone) in mapOf("wlan0" to 3, "eth0" to 0)) {
            val address = addresses.single { it.interfaceName == name }.ip as Inet6Address
            assertContentEquals(bare.address, address.address, name)
            assertEquals(zone, address.scopeId, name)
        }
    }

    @Test
    fun nativeZoneFormWinsAndAnInconclusiveReadPreservesTheKnownZone() {
        for ((native, reported) in listOf(scoped(3) to bare, bare to scoped(3))) scenario(all) {
            result = wlan(native)
            drain()
            network(1, wifi.copy(addresses = listOf(reported)))
            drain()
            assertEquals(listOf((native as Inet6Address).scopeId), zones)
            rescan(failed)
            assertEquals(listOf(3), zones)
            network(1, null)
            assertTrue(addresses.isEmpty())
        }
    }

    @Test
    fun readableAbsenceRemovesOnlyItsInterfaceAndFailuresCannotProlongAnotherGrace() = scenario {
        result = InterfaceScan(mapOf("eth0" to listOf(ip), "wlan0" to listOf(ip)))
        drain()
        assertEquals(2, addresses.size)
        rescan(InterfaceScan(mapOf("eth0" to emptyList()), unreadableInterfaceNames = setOf("wlan0")))
        assertEquals("wlan0", addresses.single().interfaceName)
        result = failed
        at(3_999)
        assertEquals("wlan0", addresses.single().interfaceName)
        at(4_000)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun aFilterUpdateAppliesElapsedExpiryWithoutWaitingForTheScheduledWakeup() = scenario {
        drain()
        rescan(failed)
        clockOffset = 3_999
        monitor.updateFilter(all)
        assertEquals(listOf(ip), ips)
        clockOffset = 4_000
        monitor.updateFilter(NetworkAddressFilter())
        assertTrue(addresses.isEmpty())
    }

    private fun Fixture.holdReadAfterReport(native: InterfaceScan, report: NetworkLink) {
        result = native
        drain()
        rescan(failed)
        at(500)
        pauseReads()
        network(1, report)
        drain()
        assertReadPending()
    }

    @Test
    fun liveReportProtectsOnlyItsAddressAtExpiryUntilWithdrawn() = scenario(holdReads = true) {
        holdReadAfterReport(wlan(ip, other), wifi)
        at(3_999)
        assertEquals(listOf(ip, other), ips)
        at(4_000)
        assertEquals(listOf(ip), ips)
        at(20_000)
        assertReadPending()
        assertEquals(listOf(ip), ips)
        network(1, null)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun conclusiveLateAbsenceOverridesTheReportThatProtectedAnExpiredAddress() = scenario(holdReads = true) {
        holdReadAfterReport(wlan(ip), wifi)
        at(4_000)
        assertEquals(listOf(ip), ips)
        result = empty
        releaseReads()
        assertTrue(addresses.isEmpty())
        rescan(failed)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun reportWithdrawnBeforeExpiryLeavesTheOriginalGraceIntact() = scenario(holdReads = true) {
        holdReadAfterReport(wlan(ip), wifi)
        at(2_000)
        network(1, null)
        at(3_999)
        assertEquals(listOf(ip), ips)
        at(4_000)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun bareReportPreservesOneZoneAcrossExpiryAndALateFailedRead() = scenario(all, holdReads = true) {
        holdReadAfterReport(wlan(scoped(3)), wifi.copy(addresses = listOf(bare)))
        at(4_000)
        assertEquals(listOf(3), zones)
        releaseReads()
        assertEquals(listOf(3), zones)
    }

    @Test
    fun bareReportCannotChooseBetweenTwoSimultaneouslyExpiringZones() = scenario(all, holdReads = true) {
        // Synthetic ambiguity. Removing one expired zone must not make the other a unique match.
        holdReadAfterReport(wlan(scoped(2), scoped(1)), wifi.copy(addresses = listOf(bare)))
        at(3_999)
        assertEquals(listOf(1, 2), zones)
        at(4_000)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun previouslyContradictedBareReportCannotProtectTheLastRemainingZone() = scenario(all, holdReads = true) {
        result = wlan(scoped(1), scoped(2))
        drain()
        network(1, wifi.copy(addresses = listOf(bare)))
        drain() // The native scan contradicts the ambiguous report.
        result = failed
        network(2, wifi.copy(addresses = listOf(scoped(1))))
        drain()
        assertEquals(listOf(1, 2), zones)
        at(500)
        pauseReads()
        network(2, null)
        drain()
        assertReadPending()
        assertEquals(listOf(2), zones)
        at(3_999)
        assertEquals(listOf(2), zones)
        at(4_000)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun losingTheLastReportRemovesOnlyAddressesWithoutNativeSupport() {
        for (native in listOf(true, false)) scenario {
            result = if (native) wlan(ip) else failed
            drain()
            network(1, wifi)
            network(2, wifi)
            drain()
            val both = state
            assertEquals(listOf(ip), ips)
            network(1, null)
            assertEquals(both, state)
            network(2, null)
            if (native) assertEquals(both, state) else assertTrue(addresses.isEmpty())
        }
    }

    @Test
    fun failedReadsRequireNamedEvidenceAndCannotReviveAContradictedReport() = scenario(all) {
        result = failed
        drain()
        network(1, wifi.copy(interfaceName = null))
        drain()
        assertTrue(addresses.isEmpty())
        network(1, wifi)
        drain()
        assertEquals(listOf(ip), ips)
        rescan(empty)
        assertTrue(addresses.isEmpty())

        result = failed
        network(1, wifi)
        at(1_000)
        assertTrue(addresses.isEmpty())
        network(1, wifi.copy(interfaceType = InterfaceType.Vpn))
        drain()
        assertTrue(addresses.isEmpty())
        network(2, wifi)
        drain()
        assertEquals(listOf(ip), ips)
        network(2, null)
        assertTrue(addresses.isEmpty())
        network(1, null)
        network(1, wifi)
        drain()
        assertEquals(listOf(ip), ips)
    }

    @Test
    fun latestWithdrawalResetsTheFollowUpAndAnEarlierScanCannotConsumeIt() = scenario {
        drain()
        network(1, wifi)
        network(2, wifi)
        drain()
        network(1, null)
        drain()
        at(400)
        network(2, null)
        drain()
        at(450)
        rescan(wlan(ip))
        at(500)
        result = empty
        at(1_399)
        assertEquals(listOf(ip), ips)
        at(1_400)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun newContradictionMovesTheWithdrawalFollowUpButTypeChangesAndRepeatedAbsenceDoNot() = scenario(all) {
        // A surviving address keeps loss rescans out of this schedule.
        val ethernet = mapOf("eth0" to listOf(other))
        result = InterfaceScan(ethernet + ("wlan0" to listOf(ip)))
        drain()
        network(1, wifi)
        drain()
        network(1, null)
        drain()
        at(400)
        result = InterfaceScan(ethernet)
        network(2, wifi)
        drain()
        assertEquals(listOf(other), ips)
        at(700)
        network(2, wifi.copy(interfaceType = InterfaceType.Vpn))
        drain()
        val beforeFollowUp = scans
        at(1_399)
        assertEquals(beforeFollowUp, scans)
        at(1_400)
        assertEquals(beforeFollowUp + 1, scans)
        result = wlan(ip)
        at(31_399)
        assertEquals(listOf(other), ips)
        at(31_400)
        assertEquals(NetworkAddress(ip, "wlan0", InterfaceType.Vpn), addresses.single())
    }

    @Test
    fun losingTheLastMatchRescansFourTimesAndTheFirstAlsoServesTheFollowUp() = scenario(holdReads = true) {
        drain()
        network(1, wifi)
        drain()
        pauseReads()
        result = empty
        network(1, null)
        drain()
        assertReadPending()
        val lossAt = 300L
        at(lossAt)
        releaseReads()
        assertTrue(addresses.isEmpty())
        val afterLoss = scans
        for (count in 1..4) {
            val due = lossAt + count * 1_000L
            at(due - 1)
            assertEquals(afterLoss + count - 1, scans)
            at(due)
            assertEquals(afterLoss + count, scans)
        }
        result = wlan(ip)
        at(34_299)
        assertEquals(afterLoss + 4, scans)
        assertTrue(addresses.isEmpty())
        at(34_300)
        assertEquals(listOf(ip), ips)
    }

    @Test
    fun aNewMatchEndsTheLossRescans() = scenario {
        drain()
        rescan(empty)
        assertTrue(addresses.isEmpty())
        at(1_999)
        result = wlan(other)
        at(2_000)
        assertEquals(listOf(other), ips)
        val afterMatch = scans
        at(31_999)
        assertEquals(afterMatch, scans)
    }

    @Test
    fun aBlockedReadCoalescesMissedLossRescansWithoutExtendingTheSeries() = scenario(holdReads = true) {
        drain()
        rescan(empty)
        val afterLoss = scans
        pauseReads()
        at(3_500)
        assertReadPending()
        assertEquals(afterLoss, scans)
        releaseReads()
        assertEquals(afterLoss + 2, scans)
        at(3_999)
        assertEquals(afterLoss + 2, scans)
        at(4_000)
        assertEquals(afterLoss + 3, scans)
        at(33_999)
        assertEquals(afterLoss + 3, scans)
    }

    @Test
    fun aFilterChangeCancelsLossRescansAndCannotStartThem() = scenario {
        val vpn = NetworkAddressFilter(interfaceTypes = setOf(InterfaceType.Vpn))
        drain()
        monitor.updateFilter(vpn)
        assertTrue(addresses.isEmpty())
        at(5_000)
        assertEquals(1, scans)

        monitor.updateFilter(NetworkAddressFilter())
        assertEquals(listOf(ip), ips)
        rescan(empty)
        assertTrue(addresses.isEmpty())
        val afterLoss = scans
        at(6_000)
        assertEquals(afterLoss + 1, scans)
        monitor.updateFilter(vpn)
        at(10_000)
        assertEquals(afterLoss + 1, scans)
    }

    @Test
    fun earlyCompleteReadStopsRetriesBeforeTheWindowEnds() = scenario {
        result = failed
        drain()
        result = wlan(ip)
        at(1_000)
        assertFalse(state.isDiscovering)
        assertEquals(listOf(ip), ips)
        result = empty
        at(4_000)
        assertEquals(listOf(ip), ips)
    }

    @Test
    fun recoveryOnTheLastRetryEndsDiscoveryAndDelaysTheNextReadForThirtySeconds() = scenario {
        result = failed
        drain()
        at(999)
        assertEquals(1, scans)
        at(1_000)
        assertEquals(2, scans)
        at(2_001)
        assertEquals(3, scans)
        result = wlan(ip)
        at(2_999)
        assertTrue(addresses.isEmpty())
        at(3_000)
        assertEquals(listOf(ip), ips)
        assertFalse(state.isDiscovering)
        result = empty
        at(32_999)
        assertEquals(listOf(ip), ips)
        at(33_000)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun persistentFailuresStopRetryingUntilThePeriodicRead() = scenario {
        result = failed
        drain()
        at(3_001)
        result = wlan(ip)
        at(32_999)
        assertFalse(state.isDiscovering)
        assertTrue(addresses.isEmpty())
        at(33_000)
        assertEquals(listOf(ip), ips)
    }

    @Test
    fun laterGraceExtendsRetriesWithoutExtendingDiscoveryOrEarlierGrace() = scenario {
        val ethernet = InterfaceScan(mapOf("eth0" to listOf(other)), unreadableInterfaceNames = setOf("wlan0"))
        result = InterfaceScan(mapOf("wlan0" to listOf(ip), "eth0" to listOf(other)), unreadableInterfaceNames = setOf("tun0"))
        drain()
        rescan(ethernet)
        result = failed
        at(3_500)
        result = ethernet
        at(3_999)
        assertTrue(state.isDiscovering)
        assertEquals(listOf(other, ip), ips)
        at(4_000)
        assertFalse(state.isDiscovering)
        assertEquals(listOf(other), ips)
        at(5_000)
        assertEquals(listOf(other), ips)
    }

    @Test
    fun equivalentHintsPreserveTheHeldReadAndCoalesceIntoOneRefresh() = scenario(holdReads = true) {
        drain()
        val hint = NetworkLink("eth0", emptyList(), InterfaceType.Ethernet)
        pauseReads()
        network(1, hint)
        drain()
        assertReadPending()
        at(200)
        repeat(10) { network(1, hint) }
        result = wlan(other)
        duringNextScan = { result = wlan(ip) }
        releaseReads()
        assertEquals(listOf(other), ips)
        val beforeRefresh = scans
        at(999)
        assertEquals(listOf(other), ips)
        at(1_000)
        assertEquals(listOf(ip), ips)
        at(3_000)
        assertEquals(beforeRefresh + 1, scans)
    }

    @Test
    fun transportChangeImmediatelyRefiltersAndInvalidatesAnOutstandingRead() = scenario(holdReads = true) {
        drain()
        pauseReads()
        network(1, wifi)
        drain()
        assertReadPending()
        network(1, wifi.copy(interfaceType = InterfaceType.Vpn))
        assertTrue(addresses.isEmpty())
        monitor.updateFilter(all)
        assertEquals(InterfaceType.Vpn, addresses.single().interfaceType)
        // A stale conclusive absence would contradict the report and suppress the next fallback.
        result = empty
        duringNextScan = { result = failed }
        releaseReads()
        assertEquals(NetworkAddress(ip, "wlan0", InterfaceType.Vpn), addresses.single())
        network(1, null)
        assertTrue(addresses.isEmpty())
    }

    @Test
    fun inferredTypesDistinguishHotspotNamesFromUnrelatedInterfaces() = scenario(all) {
        val expected = mapOf(
            "ap12" to InterfaceType.Wifi,
            "softap0" to InterfaceType.Wifi,
            "apple" to InterfaceType.Other,
            "eth1" to InterfaceType.Ethernet,
            "rmnet0" to InterfaceType.Mobile,
            "tun1" to InterfaceType.Vpn,
        )
        result = InterfaceScan(expected.mapValues { listOf(ip) })
        drain()
        assertEquals(expected, addresses.associate { it.interfaceName to it.interfaceType })
    }

    @Test
    fun explicitTransportOverridesBothTetheringAndNameInference() = scenario(all) {
        result = InterfaceScan(mapOf("eth0" to listOf(ip)))
        drain()
        assertEquals(InterfaceType.Ethernet, addresses.single().interfaceType)
        tethering(mapOf("eth0" to InterfaceType.Wifi))
        assertEquals(InterfaceType.Wifi, addresses.single().interfaceType)
        network(1, NetworkLink("eth0", listOf(ip), InterfaceType.Other))
        assertEquals(InterfaceType.Other, addresses.single().interfaceType)
        network(2, NetworkLink("eth0", listOf(ip), InterfaceType.Vpn))
        assertEquals(InterfaceType.Vpn, addresses.single().interfaceType)
        network(2, null)
        network(1, null)
        assertEquals(InterfaceType.Wifi, addresses.single().interfaceType)
    }

    @Test
    fun tetheringGapPreservesOnlyExistingAddressesUntilClassificationExpires() = scenario {
        result = InterfaceScan(mapOf("bridge0" to listOf(ip)))
        drain()
        assertTrue(addresses.isEmpty())
        tethering(mapOf("bridge0" to InterfaceType.Wifi))
        assertEquals(listOf(ip), ips)
        tethering(emptyMap())
        result = InterfaceScan(mapOf("bridge0" to listOf(ip, other)))
        drain()
        at(3_999)
        assertEquals(listOf(ip), ips)
        at(4_000)
        assertTrue(addresses.isEmpty())
        monitor.updateFilter(all)
        assertEquals(listOf(ip, other), ips)
        assertTrue(addresses.all { it.interfaceType == InterfaceType.Other })
    }

    @Test
    fun contraryTransportEndsTetheringGraceEvenWhenWithdrawn() = scenario(all) {
        result = InterfaceScan(mapOf("bridge0" to listOf(ip)))
        drain()
        tethering(mapOf("bridge0" to InterfaceType.Wifi))
        tethering(emptyMap())
        assertEquals(InterfaceType.Wifi, addresses.single().interfaceType)
        network(1, NetworkLink("bridge0", emptyList(), InterfaceType.Ethernet))
        assertEquals(InterfaceType.Ethernet, addresses.single().interfaceType)
        network(1, null)
        assertEquals(InterfaceType.Other, addresses.single().interfaceType)
    }

    @Test
    fun failedRegistrationsRetryIndependentlyWhileTheOtherObserverAndScansWork() {
        for (failNetwork in listOf(true, false)) scenario(all) {
            failNetworkOnce = failNetwork
            failTetheringOnce = !failNetwork
            result = InterfaceScan(mapOf("bridge0" to listOf(ip)))
            drain()
            assertEquals(InterfaceType.Other, addresses.single().interfaceType)
            val bridgeWifi = mapOf("bridge0" to InterfaceType.Wifi)
            val bridgeLink = NetworkLink("bridge0", listOf(ip), InterfaceType.Ethernet)
            if (failNetwork) tethering(bridgeWifi) else network(1, bridgeLink)
            assertEquals(if (failNetwork) InterfaceType.Wifi else InterfaceType.Ethernet, addresses.single().interfaceType)
            at(29_999)
            assertEquals(1, networkAttempts)
            assertEquals(1, tetheringAttempts)
            at(30_000)
            assertEquals(if (failNetwork) 2 else 1, networkAttempts)
            assertEquals(if (failNetwork) 1 else 2, tetheringAttempts)
            if (failNetwork) {
                network(1, bridgeLink)
                assertEquals(InterfaceType.Ethernet, addresses.single().interfaceType)
            } else {
                network(1, null)
                tethering(bridgeWifi)
                assertEquals(InterfaceType.Wifi, addresses.single().interfaceType)
            }
        }
    }

    @Test
    fun lateCallbacksAndFilterChangesCannotReopenAClosedMonitor() = scenario {
        drain()
        assertEquals(listOf(ip), ips)
        monitor.close()
        val terminal = NetworkAddressMonitor.State(isDiscovering = false, isClosed = true)
        assertEquals(terminal, state)
        network(1, wifi)
        tethering(mapOf("wlan0" to InterfaceType.Wifi))
        monitor.updateFilter(all)
        at(30_000)
        assertEquals(terminal, state)
        monitor.close()
    }
}
