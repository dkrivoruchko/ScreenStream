package io.screenstream.vnc.server

import android.os.SystemClock
import io.mockk.every
import io.mockk.mockk
import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.PendingWrite
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.PixelFormat
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.UpdateRect
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.server.VncServer.FailureReason
import io.screenstream.vnc.server.VncServerFixture.Companion.TIMEOUT
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.SecretValue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class VncServerTest {
    @Test
    fun freedPortStartsAcceptingViewersAfterTheRetryDelay() = VncServerFixture().use { fixture ->
        ServerSocket(0, 1, fixture.address.ip).use { blocker ->
            val pending = fixture.configure(fixture.configuration.copy(port = blocker.localPort))
            assertTrue(pending.listening.isEmpty())
            assertTrue(pending.failures.isEmpty())
        }

        assertTrue(fixture.advanceBy(249).listening.isEmpty())
        assertEquals(setOf(fixture.address), fixture.advanceBy(1).listening)
        fixture.connect().use { it.authenticate() }
    }

    @Test
    fun threeFailedBindsStopAutomaticRetriesEvenAfterAnUnrelatedEdit() = VncServerFixture().use { fixture ->
        val failure = ServerSocket(0, 1, fixture.address.ip).use { blocker ->
            fixture.exhaustBindAttempts(blocker.localPort)
        }
        assertEquals(FailureReason.AddressUnavailable, failure.reason)
        assertTrue(fixture.advanceBy(10_000).listening.isEmpty())
        val edited = fixture.configure(fixture.configuration.copy(blockMinutes = 4))
        assertEquals(mapOf(fixture.address to failure), edited.failures)
        assertTrue(edited.listening.isEmpty())
    }

    @Test
    fun retryAcceptsOnlyTheCurrentFailureAndOnlyOnce() = VncServerFixture().use { fixture ->
        val failure = ServerSocket(0, 1, fixture.address.ip).use { blocker ->
            fixture.exhaustBindAttempts(blocker.localPort)
        }
        val previous = fixture.server.snapshot.value.appliedRevision
        val edited = fixture.configure(fixture.configuration.copy(blockMinutes = 4))
        val accepted = AtomicInteger()
        fun retry(revision: Long, reported: VncServer.ListenerFailure) {
            fixture.server.retryListener(fixture.address, revision, reported) { accepted.incrementAndGet() }
        }

        retry(previous, failure)
        retry(edited.appliedRevision, failure.copy(id = failure.id + 1))
        retry(edited.appliedRevision, failure.copy(reason = FailureReason.Unknown))
        val current = fixture.configure()
        assertEquals(edited.failures, current.failures)
        assertEquals(0, accepted.get())

        repeat(2) { retry(current.appliedRevision, failure) }
        val recovered = fixture.configure()
        assertEquals(1, accepted.get())
        assertEquals(setOf(fixture.address), recovered.listening)
        assertTrue(recovered.failures.isEmpty())
        fixture.connect().use { it.authenticate() }
    }

    @Test
    fun manualRetryRestoresBothAutomaticAttemptsOnAnOccupiedPort() = VncServerFixture().use { fixture ->
        ServerSocket(0, 1, fixture.address.ip).use { blocker ->
            val failure = fixture.exhaustBindAttempts(blocker.localPort)
            val revision = fixture.server.snapshot.value.appliedRevision
            fixture.server.retryListener(fixture.address, revision, failure) {}
            val pending = fixture.configure()
            assertTrue(pending.failures.isEmpty())
            assertTrue(pending.listening.isEmpty())
            assertTrue(fixture.advanceBy(250).failures.isEmpty())
        }
        assertEquals(setOf(fixture.address), fixture.advanceBy(250).listening)
        fixture.connect().use { it.authenticate() }
    }

    @Test
    fun missingCredentialsRefuseViewersWithoutStoppingTheListener() = VncServerFixture().use { fixture ->
        fixture.listen()
        val valid = fixture.configuration
        for (invalid in listOf(valid.copy(password = null), valid.copy(profile = AccessProfile.X509Plain))) {
            assertEquals(setOf(fixture.address), fixture.configure(invalid).listening)
            fixture.connect().use { it.assertClosed() }
            assertTrue(fixture.configure().viewers.isEmpty())
        }
        fixture.configure(valid)
        fixture.connect().use { it.authenticate() }
    }

    @Test
    fun replacingTheEndpointAtTheSameIpClosesPendingAndAdmittedConnections() = VncServerFixture().use { fixture ->
        fixture.listen()
        val replacement = VncServer.Endpoint(2, fixture.address.ip)
        fixture.withViewerAndPendingLogin { viewer, pending ->
            val admitted = fixture.server.snapshot.value.viewers
            val retained = fixture.configure(fixture.configuration.copy(blockMinutes = 4))
            assertEquals(admitted, retained.viewers)
            viewer.request()
            viewer.assertRawUpdate()
            pending.sendVersion()

            val replaced = fixture.configure(fixture.configuration.copy(permitted = setOf(replacement)))
            assertTrue(replaced.viewers.isEmpty())
            assertEquals(setOf(replacement), replaced.listening)
            pending.assertClosed()
            viewer.assertClosed()
        }
        fixture.connect().use { it.authenticate() }
    }

    @Test
    fun changingThePortClosesPendingAndAdmittedConnections() = VncServerFixture().use { fixture ->
        fixture.listen()
        val original = fixture.configuration.port
        fixture.withViewerAndPendingLogin { viewer, pending ->
            // The old port is still bound while listen reserves a new one.
            fixture.listen()
            assertTrue(fixture.configuration.port != original)
            assertTrue(fixture.server.snapshot.value.viewers.isEmpty())
            pending.assertClosed()
            viewer.assertClosed()
        }
        fixture.connect().use { it.authenticate() }
    }

    @Test
    fun restoringAnAddressImmediatelyDoesNotRestoreItsViewer() = VncServerFixture().use { fixture ->
        fixture.listen()
        val current = fixture.configuration
        fixture.connect().use { viewer ->
            viewer.authenticate()
            fixture.awaitSnapshot { it.viewers.size == 1 }
            // The selector must apply both revisions even if StateFlow publishes only the second.
            fixture.server.configure(current.copy(permitted = emptySet()))
            val restored = fixture.configure(current)
            assertEquals(setOf(fixture.address), restored.listening)
            assertTrue(restored.viewers.isEmpty())
            viewer.assertClosed()
        }
        fixture.connect().use { it.authenticate() }
    }

    @Test
    fun renewingTheTlsCertificateKeepsVncAuthViewersConnected() = VncServerFixture().use { fixture ->
        fixture.listen()
        fixture.configure(fixture.configuration.copy(identity = mockk<VncTlsIdentity>(), keyAvailable = true))
        fixture.connect().use { viewer ->
            viewer.authenticate()
            val admitted = fixture.awaitSnapshot { it.viewers.size == 1 }.viewers
            val renewed = fixture.configure(fixture.configuration.copy(identity = mockk<VncTlsIdentity>()))
            assertEquals(admitted, renewed.viewers)
            viewer.request()
            viewer.assertRawUpdate()
        }
        assertTrue(fixture.warnings.isEmpty())
    }

    @Test
    fun changingThePasswordClearsViewerHistoryButKeepsTheByteTotal() = VncServerFixture().use { fixture ->
        fixture.listen()
        fixture.connect().use { previous ->
            previous.authenticate()
            fixture.awaitSnapshot { it.viewers.size == 1 }
            previous.request()
            previous.assertRawUpdate()
        }
        fixture.awaitSnapshot { it.viewers.isEmpty() }
        assertEquals(RAW_UPDATE_BYTES, fixture.server.traffic().viewers.single().bytesSent)

        fixture.connect().use { current ->
            current.authenticate()
            fixture.awaitSnapshot { it.viewers.size == 1 }
            val changed = fixture.configuration.copy(password = SecretValue("87654321"))
            assertTrue(fixture.configure(changed).viewers.isEmpty())
            current.assertClosed()
        }
        assertEquals(VncServer.Traffic(RAW_UPDATE_BYTES, emptyList()), fixture.server.traffic())
    }

    @Test
    fun trafficCountsEachRawUpdateOnceAfterTheViewerDisconnects() = VncServerFixture().use { fixture ->
        fixture.listen()
        val active = fixture.connect().use { viewer ->
            viewer.authenticate()
            val admitted = fixture.awaitSnapshot { it.viewers.size == 1 }.viewers.single()
            val initial = fixture.server.traffic().viewers.single()
            assertEquals(admitted.id, initial.id)
            assertEquals(fixture.address.ip.hostAddress, initial.ip)
            assertEquals(viewer.localPort, initial.remotePort)
            assertEquals(AccessProfile.VncAuth, initial.profile)
            assertEquals(0L, initial.bytesSent)
            assertNull(initial.lastPixelEncoding)
            assertNull(initial.disconnectedAtElapsedMillis)

            repeat(2) { index ->
                viewer.request()
                viewer.assertRawUpdate()
                // Receiving the last byte can precede publication of the encoding on the selector.
                fixture.configure()
                val total = RAW_UPDATE_BYTES * (index + 1)
                val expected = initial.copy(bytesSent = total, lastPixelEncoding = PixelEncoding.Raw)
                assertEquals(VncServer.Traffic(total, listOf(expected)), fixture.server.traffic())
            }
            fixture.server.traffic().viewers.single()
        }

        fixture.awaitSnapshot { it.viewers.isEmpty() }
        val disconnected = active.copy(disconnectedAtElapsedMillis = SystemClock.elapsedRealtime())
        val retained = VncServer.Traffic(active.bytesSent, listOf(disconnected))
        assertEquals(retained, fixture.server.traffic())
        fixture.advanceBy(4_999)
        assertEquals(retained, fixture.server.traffic())
        fixture.advanceBy(1)
        assertEquals(VncServer.Traffic(active.bytesSent, emptyList()), fixture.server.traffic())
    }

    @Test
    fun stopDeadlinesUseTheOriginalTimestampEvenWhenPostedLateAndOutOfOrder() = VncServerFixture().use { fixture ->
        val expiries = LinkedBlockingQueue<String>()
        fun pending(name: String) = object : PendingWrite {
            override val viewer: Viewer = mockk()
            override fun expire(): Boolean {
                expiries.add(name)
                return false
            }
        }

        val idle = fixture.configuration.copy(permitted = emptySet())
        fixture.configure(idle)
        val firstStop = SystemClock.elapsedRealtime()
        ShadowSystemClock.advanceBy(1_000, TimeUnit.MILLISECONDS)
        fixture.server.trackStop(listOf(pending("later")), SystemClock.elapsedRealtime())
        fixture.server.trackStop(listOf(pending("first")), firstStop)
        fixture.configure()

        fixture.advanceBy(1_999)
        assertTrue(expiries.isEmpty())
        fixture.advanceBy(1)
        assertEquals(listOf("first"), expiries.toList())
        fixture.advanceBy(1_000)
        assertEquals(listOf("first", "later"), expiries.toList())
    }

    @Test
    fun stopDeadlineExpiresAnUnfinishedStandbyWriteAtThreeSeconds() = VncServerFixture().use { fixture ->
        fixture.configure(fixture.configuration.copy(permitted = emptySet()))
        val ready = CountDownLatch(1)
        val closures = LinkedBlockingQueue<CloseReason>()
        val run = fixture.encoder.newRun()
        fixture.encoder.openViewer(fixture.configuration.fallbackSize) { reason ->
            if (reason == null) ready.countDown() else closures.add(reason)
        }.use { viewer ->
            viewer.request(UpdateRect(0, 0, 1, 1), incremental = false)
            assertTrue(ready.await(TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS))
            val claim = assertIs<PollResult.Prepared>(viewer.poll())
            try {
                assertIs<WriteResult.Ready>(claim.beginWrite())
                val stoppedAt = SystemClock.elapsedRealtime()
                val pending = run.stop().single()
                fixture.server.trackStop(listOf(pending), stoppedAt)
                fixture.advanceBy(2_999)
                assertTrue(closures.isEmpty())
                fixture.advanceBy(1)
                assertEquals(listOf(CloseReason.Expired), closures.toList())
            } finally {
                // Expiry closes the viewer, but the writer still owns the claim.
                claim.finish(DeliveryOutcome.Failed)
            }
        }
    }

    @Test
    fun firstViewerReleaseFailureIsReportedBeforeServerShutdown() {
        val encoder = mockk<VncEncoder>(relaxUnitFun = true)
        val fixture = VncServerFixture(encoder)
        val failure = IllegalStateException("Viewer release failed")
        try {
            val viewer = mockk<Viewer> {
                every { initialSize } returns fixture.configuration.fallbackSize
                every { initialFormat } returns PixelFormat(32, 24, false, true, 255, 255, 255, 0, 8, 16)
                every { poll() } returns PollResult.Wait
                every { close() } throws failure
            }
            every { encoder.openViewer(any(), any()) } returns viewer
            fixture.listen()
            repeat(2) {
                fixture.connect().use { peer ->
                    peer.authenticate()
                    fixture.awaitSnapshot { it.viewers.size == 1 }
                }
                fixture.awaitSnapshot { it.viewers.isEmpty() }
            }
            assertEquals("connection" to failure, fixture.cleanupFailures.single())
        } finally {
            assertFailsWith<IllegalStateException> { fixture.close() }
        }
    }

    @Test
    fun cancellingAStopWaiterCannotAbandonWorkerCleanup() = VncServerFixture().use { fixture ->
        fixture.listen()
        fixture.connect().use { pending ->
            pending.readBanner()
            val entered = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val exited = CountDownLatch(1)
            val timeoutMillis = TIMEOUT.inWholeMilliseconds
            fixture.server.execute({
                entered.countDown()
                try {
                    release.await(timeoutMillis, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    release.await(timeoutMillis, TimeUnit.MILLISECONDS)
                } finally {
                    exited.countDown()
                }
            }, handshake = true)
            try {
                assertTrue(entered.await(timeoutMillis, TimeUnit.MILLISECONDS))
                runBlocking {
                    withTimeout(TIMEOUT) {
                        val first = async(start = CoroutineStart.UNDISPATCHED) { fixture.server.stop() }
                        assertTrue(interrupted.await(timeoutMillis, TimeUnit.MILLISECONDS))
                        assertFalse(first.isCompleted)
                        first.cancelAndJoin()
                        pending.assertClosed()
                        val second = async(start = CoroutineStart.UNDISPATCHED) { fixture.server.stop() }
                        assertFalse(second.isCompleted)
                        release.countDown()
                        second.await()
                        assertEquals(0L, exited.count)
                        assertEquals(VncServer.Snapshot(), fixture.server.snapshot.value)
                    }
                }
            } finally {
                release.countDown()
            }
        }
    }

    private fun VncServerFixture.exhaustBindAttempts(port: Int): VncServer.ListenerFailure {
        val pending = configure(configuration.copy(port = port))
        assertTrue(pending.failures.isEmpty())
        assertTrue(advanceBy(250).failures.isEmpty())
        assertTrue(advanceBy(249).failures.isEmpty())
        val failed = advanceBy(1)
        assertTrue(failed.listening.isEmpty())
        return failed.failures.getValue(address)
    }

    private fun VncServerFixture.advanceBy(millis: Long): VncServer.Snapshot {
        ShadowSystemClock.advanceBy(millis, TimeUnit.MILLISECONDS)
        // The host selector needs a wakeup. A published revision also confirms the timer check ran.
        return configure()
    }

    private fun VncServerFixture.withViewerAndPendingLogin(test: (VncServerFixture.Peer, VncServerFixture.Peer) -> Unit) {
        connect().use { viewer ->
            viewer.authenticate()
            awaitSnapshot { it.viewers.size == 1 }
            connect().use { pending ->
                pending.readBanner()
                test(viewer, pending)
            }
        }
    }

    private companion object {
        const val RAW_UPDATE_BYTES = 16L + 257 * 257 * 4
    }
}
