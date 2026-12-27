package io.screenstream.core.networkaddress

import io.screenstream.core.networkaddress.impl.AddressSource
import io.screenstream.core.networkaddress.impl.AndroidNetworkAddressMonitor
import io.screenstream.core.networkaddress.impl.InterfaceScan
import io.screenstream.core.networkaddress.impl.NetworkLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class NetworkAddressMonitorCloseTest {
    private val terminal = NetworkAddressMonitor.State(isDiscovering = false, isClosed = true)
    private val ip = InetAddress.getByName("192.168.1.4")
    private val scanResult = InterfaceScan(mapOf("wlan0" to listOf(ip)))

    private fun CountDownLatch.awaitEvent(event: String) {
        check(await(5, TimeUnit.SECONDS)) { "Timed out waiting for $event" }
    }

    private fun monitor(source: AddressSource): NetworkAddressMonitor =
        AndroidNetworkAddressMonitor(source, NetworkAddressFilter(), { 0L }, Dispatchers.Default, Dispatchers.IO)

    private suspend fun verifyThenClose(verify: suspend () -> Unit, cleanup: suspend () -> Unit) {
        var failure: Throwable? = null
        try {
            verify()
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                cleanup()
            } catch (error: Throwable) {
                val original = failure ?: throw error
                if (original !== error) original.addSuppressed(error)
            }
        }
    }

    @Test
    fun cancellingACloseWaiterLeavesLateRegistrationCleanupAndBlockedReadOwnedByMonitor() = runBlocking {
        val entered = CountDownLatch(3)
        val releaseRegistration = CountDownLatch(1)
        val networkRemoved = CountDownLatch(1)
        val tetheringRemoved = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val source = object : AddressSource {
            override fun observeNetworks(onUpdate: (Long, NetworkLink?) -> Unit): () -> Unit {
                entered.countDown()
                releaseRegistration.awaitEvent("permission to finish network registration")
                onUpdate(1, NetworkLink("wlan0", listOf(ip), InterfaceType.Wifi))
                return { networkRemoved.countDown() }
            }

            override fun observeTethering(onUpdate: (Map<String, InterfaceType>) -> Unit): () -> Unit {
                entered.countDown()
                return { tetheringRemoved.countDown() }
            }

            override fun scan(knownInterfaceNames: Set<String>): InterfaceScan {
                entered.countDown()
                releaseRead.awaitEvent("permission to finish native read")
                return scanResult
            }
        }
        val monitor = monitor(source)
        verifyThenClose(
            verify = {
                entered.awaitEvent("both registrations and native read")
                val first = this@runBlocking.async(start = CoroutineStart.UNDISPATCHED) { monitor.close() }
                assertEquals(terminal, monitor.state.value)
                assertFalse(first.isCompleted)
                withTimeout(5.seconds) { first.cancelAndJoin() }
                assertTrue(first.isCancelled)

                releaseRegistration.countDown()
                networkRemoved.awaitEvent("late network observer removal")
                tetheringRemoved.awaitEvent("tethering observer removal")
                val second = this@runBlocking.async(start = CoroutineStart.UNDISPATCHED) { monitor.close() }
                assertFalse(second.isCompleted)
                releaseRead.countDown()
                withTimeout(5.seconds) { second.await() }
                assertEquals(terminal, monitor.state.value)
            },
            cleanup = {
                releaseRegistration.countDown()
                releaseRead.countDown()
                withTimeout(5.seconds) { monitor.close() }
            },
        )
    }

    @Test
    fun unexpectedScanFailureClosesBeforeBlockedCleanupAndReachesClose() = runBlocking {
        val registered = CountDownLatch(1)
        val unregistering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = object : AddressSource {
            override fun observeNetworks(onUpdate: (Long, NetworkLink?) -> Unit): () -> Unit {
                registered.countDown()
                return {
                    unregistering.countDown()
                    release.awaitEvent("permission to finish network removal")
                }
            }

            override fun observeTethering(onUpdate: (Map<String, InterfaceType>) -> Unit): () -> Unit = {}

            override fun scan(knownInterfaceNames: Set<String>): InterfaceScan {
                registered.awaitEvent("network registration")
                error("Scan failed")
            }
        }
        val monitor = monitor(source)
        verifyThenClose(
            verify = {
                unregistering.awaitEvent("network removal after failure")
                assertEquals(terminal, monitor.state.value)
            },
            cleanup = {
                release.countDown()
                val failure = assertFailsWith<IllegalStateException> { withTimeout(5.seconds) { monitor.close() } }
                assertEquals("Scan failed", failure.message)
            },
        )
    }

    @Test
    fun sourceCancellationAndUnregisterFailureAreNeverSwallowedAsNormalClosure() = runBlocking {
        val cases = listOf(
            true to CancellationException("Read cancelled"),
            false to CancellationException("Removal cancelled"),
            false to IllegalArgumentException("Removal failed"),
        )
        for ((failScan, cause) in cases) {
            val registered = CountDownLatch(1)
            val removed = CountDownLatch(1)
            val source = object : AddressSource {
                override fun observeNetworks(onUpdate: (Long, NetworkLink?) -> Unit): () -> Unit {
                    registered.countDown()
                    return {
                        removed.countDown()
                        if (!failScan) throw cause
                    }
                }

                override fun observeTethering(onUpdate: (Map<String, InterfaceType>) -> Unit): () -> Unit = {}

                override fun scan(knownInterfaceNames: Set<String>): InterfaceScan {
                    if (failScan) {
                        registered.awaitEvent("network registration before cancelled scan")
                        throw cause
                    }
                    return scanResult
                }
            }
            val monitor = monitor(source)
            verifyThenClose(
                verify = {
                    registered.awaitEvent("network observer registration")
                    if (failScan) removed.awaitEvent("observer removal after cancelled scan")
                },
                cleanup = {
                    val failure = assertFailsWith<Exception> { withTimeout(5.seconds) { monitor.close() } }
                    assertFalse(failure is CancellationException)
                    val sourceFailure = generateSequence<Throwable>(failure) { it.cause }.last()
                    assertEquals(cause::class, sourceFailure::class)
                    assertEquals(cause.message, sourceFailure.message)
                    assertEquals(terminal, monitor.state.value)
                },
            )
        }
    }
}
