package io.screenstream.vnc

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.verify
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.access.VncTlsIdentity.Loaded
import io.screenstream.vnc.access.VncTlsIdentity.Loss
import io.screenstream.vnc.access.VncTlsIdentity.Unavailable
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.ui.UiController.Action
import io.screenstream.vnc.ui.UiController.ListenerStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncStreamingModuleControllerIdentityTest {
    private val certificate = CertificateDetails(0L, 10L, "fingerprint", "pin", "pem")
    private val unavailable = slot<(VncTlsIdentity, Unavailable) -> Unit>()

    @Test
    fun changingSettingsDuringKeyVerificationDiscardsTheProof() = withTls { host, tls ->
        val proof = KeyOperation()
        every { tls.verifyCurrentKey() } answers {
            proof.hold()
            true
        }
        try {
            host.controller.start()
            proof.started.await()
            val newer = checkNotNull(host.state.value.settings).copy(name = "Changed during verification")
            host.observations.send(newer)
            host.state.first { it.settings == newer }
        } finally {
            proof.release()
        }
        host.awaitReady()
        assertTrue(host.consent.tryReceive().isFailure)
        val accepted = host.startCapture()
        host.controller.stop(accepted.attempt)
        host.awaitReady()
        verify(exactly = 2) { tls.verifyCurrentKey() }
    }

    @Test
    fun failedKeyVerificationBlocksTlsAdmissionBeforeConsent() = withTls { host, tls ->
        every { tls.verifyCurrentKey() } answers {
            tls.retire()
            unavailable.captured(tls, Unavailable())
            false
        }
        host.controller.start()
        val blocked = host.state.first {
            it.certificateWarning == R.string.vnc_certificate_unavailable &&
                    it.addresses.singleOrNull()?.status == ListenerStatus.AccessBlocked
        }
        assertEquals(Action.Start(false), blocked.action)
        assertNull(blocked.certificate)
        assertTrue(host.consent.tryReceive().isFailure)
    }

    @Test
    fun retriedTlsListenerWaitsForKeyVerificationBeforeStart() = withTls { host, tls ->
        val proof = KeyOperation()
        every { tls.verifyCurrentKey() } answers {
            proof.hold()
            true
        }
        val failed = ServerSocket(0, 1, host.ip).use { reservation ->
            val current = checkNotNull(host.state.value.settings)
            val blocked = current.copy(network = current.network.copy(port = reservation.localPort))
            host.observations.send(blocked)
            host.state.first { it.settings == blocked && it.setupEditable }
            // Each of the first two failed binds schedules a retry. A name edit wakes the selector and
            // acknowledges that tick without replacing the listener or resetting its retry budget.
            repeat(2) { retry ->
                ShadowSystemClock.advanceBy(250, TimeUnit.MILLISECONDS)
                val changed = blocked.copy(name = "Bind retry ${retry + 1}")
                host.observations.send(changed)
                host.state.first { it.settings == changed && it.setupEditable }
            }
            val row = host.state.value.addresses.single()
            assertEquals(reservation.localPort, row.port)
            assertIs<ListenerStatus.Failed>(row.status)
            row
        }
        try {
            host.controller.retryListener(failed)
            proof.started.await()
            host.state.first {
                it.action == Action.Start(false) && it.addresses.singleOrNull()?.status == ListenerStatus.Listening
            }
        } finally {
            proof.release()
        }
        assertEquals(failed.port, host.awaitReady().addresses.single().port)
        assertTrue(host.consent.tryReceive().isFailure)
    }

    @Test
    fun certificateRenewalBlocksStartAndConflictingSetupUntilApplied() = withTls { host, _ ->
        val replacement = certificate.copy(fingerprint = "renewed", publicKeyPin = "new pin", pem = "new pem")
        val renewed = identity(replacement)
        val operation = KeyOperation()
        every { VncTlsIdentity.load(true, null, certificate, any(), any()) } answers {
            operation.hold()
            Loaded(renewed, renewed = true)
        }
        val renewal = async { host.controller.regenerateCertificate() }
        try {
            operation.started.await()
            host.controller.start()
            assertFalse(host.controller.editSetup { copy(name = "Conflict") })
            assertFalse(host.controller.regenerateCertificate())
            val pending = host.state.value
            assertFalse(pending.setupEditable)
            assertEquals(Action.Start(false), pending.action)
            assertNull(pending.certificate)
            assertFalse(renewal.isCompleted)
        } finally {
            operation.release()
        }
        assertTrue(renewal.await())
        val applied = host.state.value
        assertEquals(replacement, applied.certificate)
        assertTrue(applied.setupEditable)
        assertEquals(Action.Start(true), applied.action)
        assertTrue(host.consent.tryReceive().isFailure)
    }

    @Test
    fun failedCertificateRenewalLeavesTlsBlockedAndSetupEditable() = withTls { host, _ ->
        every { VncTlsIdentity.load(true, null, certificate, any(), any()) } returns Unavailable()
        assertFalse(host.controller.regenerateCertificate())
        val failed = host.state.value
        assertEquals(Action.Start(false), failed.action)
        assertTrue(failed.setupEditable)
        assertNull(failed.certificate)
        assertEquals(R.string.vnc_certificate_unavailable, failed.certificateWarning)
        assertEquals(ListenerStatus.AccessBlocked, failed.addresses.single().status)
    }

    @Test
    fun vncAuthCanStartWhileAMissingKeyIsBeingCreated() {
        val operation = KeyOperation()
        val created = identity(certificate)
        mockkObject(VncTlsIdentity.Companion)
        try {
            every { VncTlsIdentity.load(false, null, null, any(), any()) } returns Unavailable(Loss.Missing)
            every { VncTlsIdentity.load(false, Loss.Missing, null, any(), any()) } answers {
                operation.hold()
                Loaded(created)
            }
            withVncController { host ->
                try {
                    while (!operation.started.isCompleted) {
                        ShadowSystemClock.advanceBy(5.seconds.toJavaDuration())
                        val current = checkNotNull(host.state.value.settings)
                        val next = current.copy(behavior = current.behavior.copy(keepScreenAwake = !current.behavior.keepScreenAwake))
                        host.observations.send(next)
                        host.state.first { it.settings == next }
                    }
                    val pending = host.state.first { !it.setupEditable && it.action == Action.Start(true) }
                    assertNull(pending.certificate)
                    assertNull(pending.certificateWarning)
                    val request = host.startCapture()
                    operation.release()
                    val active = host.state.first { it.certificate == certificate }
                    assertEquals(request.attempt, active.attempt)
                    assertNull(active.certificateWarning)
                    host.controller.stop(request.attempt)
                    host.awaitReady()
                } finally {
                    operation.release()
                }
            }
            verify(exactly = 2) { VncTlsIdentity.load(false, null, null, any(), any()) }
            verify(exactly = 1) { VncTlsIdentity.load(false, Loss.Missing, null, any(), any()) }
        } finally {
            unmockkObject(VncTlsIdentity.Companion)
        }
    }

    private fun withTls(test: suspend CoroutineScope.(VncControllerFixture, VncTlsIdentity) -> Unit) {
        val cached = identity(certificate)
        val tls = identity(certificate)
        mockkObject(VncTlsIdentity.Companion)
        try {
            every { VncTlsIdentity.load(false, null, null, any(), any()) } returns Loaded(cached)
            every { VncTlsIdentity.load(false, null, certificate, any(), capture(unavailable)) } returns Loaded(tls)
            withVncController { host ->
                host.state.first { it.certificate == certificate && it.setupEditable }
                val saved = host.store.saved
                val secure = saved.copy(access = saved.access.copy(profile = AccessProfile.X509Plain))
                host.observations.send(secure)
                host.state.first { it.settings == secure && it.certificate == certificate && it.action == Action.Start(true) }
                verify(exactly = 1) { cached.retire() }
                verify(exactly = 0) { cached.verifyCurrentKey() }
                test(host, tls)
            }
        } finally {
            unmockkObject(VncTlsIdentity.Companion)
        }
    }

    private fun identity(details: CertificateDetails): VncTlsIdentity {
        val active = AtomicBoolean(true)
        return mockk {
            every { this@mockk.certificate } returns details
            every { available } answers { active.get() }
            every { retire() } answers { active.set(false) }
        }
    }

    // The key provider is synchronous, so the IO worker must stay inside the call until the test releases it.
    private class KeyOperation {
        val started = CompletableDeferred<Unit>()
        private val latch = CountDownLatch(1)

        fun hold() {
            started.complete(Unit)
            check(latch.await(10, TimeUnit.SECONDS))
        }

        fun release() = latch.countDown()
    }
}
