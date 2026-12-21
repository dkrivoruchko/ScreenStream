package io.screenstream.vnc.access

import android.os.SystemClock
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import io.screenstream.vnc.access.VncTlsIdentity.Loaded
import io.screenstream.vnc.access.VncTlsIdentity.Loss
import io.screenstream.vnc.access.VncTlsIdentity.Retry
import io.screenstream.vnc.access.VncTlsIdentity.Unavailable
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncIdentityRecoveryTest {
    private val recovery = VncIdentityRecovery()

    @Test
    fun missingFirstKeyNeedsProvisioningWithoutReportingFailure() {
        observe(Unavailable(Loss.Missing))
        assertTrue(recovery.needsProvisioning)
        assertFalse(recovery.hasFailed)
        assertNull(recovery.confirmedLoss)
        observe(Unavailable())
        assertTrue(recovery.hasFailed)
        assertTrue(recovery.needsProvisioning)

        recovery.applyLoadResult(Loaded(identity("A")), canReplaceCertificate = true)
        observe(Unavailable(Loss.Missing))
        assertTrue(recovery.hasFailed)
        assertFalse(recovery.needsProvisioning)
    }

    @Test
    fun onlyConsecutiveFailuresForTheSameCertificateConfirmLoss() {
        val second = Loss.InvalidSelfSignature("second")
        observe(Unavailable(Loss.InvalidSelfSignature("first")))
        assertNull(recovery.confirmedLoss)
        assertFalse(recovery.needsProvisioning)
        observe(Unavailable(second))
        assertNull(recovery.confirmedLoss)
        observe(Unavailable(Loss.InvalidSelfSignature("second")))
        assertEquals(second, recovery.confirmedLoss)
        assertFalse(recovery.needsProvisioning)

        observe(Unavailable(retry = Retry.Connectivity))
        assertEquals(Retry.Connectivity, recovery.retryPolicy)
        assertNull(recovery.confirmedLoss)
        assertTrue(recovery.needsProvisioning)
        observe(Unavailable(second))
        assertNull(recovery.confirmedLoss)
        observe(Unavailable(second))
        assertEquals(second, recovery.confirmedLoss)
    }

    @Test
    fun lossConfirmationPreservesBackoffUntilAKeyIsLoaded() {
        expectRetryAfter(5.seconds)
        expectRetryAfter(10.seconds)
        repeat(2) { expectRetryAfter(5.seconds, Unavailable(Loss.Missing)) }
        assertEquals(Loss.Missing, recovery.confirmedLoss)
        assertTrue(recovery.needsProvisioning)
        for (delay in listOf(20, 40, 80, 160, 300, 300)) {
            expectRetryAfter(delay.seconds)
            assertNull(recovery.confirmedLoss)
        }

        repeat(2) { observe(Unavailable(Loss.Missing)) }
        val loaded = identity("A")
        recovery.applyLoadResult(Loaded(loaded), canReplaceCertificate = true)
        assertSame(loaded, recovery.current)
        assertFalse(recovery.hasFailed)
        assertNull(recovery.confirmedLoss)
        assertFalse(recovery.needsProvisioning)
        assertEquals(Long.MAX_VALUE, recovery.retryAtElapsedMillis)
        expectRetryAfter(5.seconds)
    }

    @Test
    fun keystoreDelayExtendsBackoffWithoutOverflow() {
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        expectRetryAfter(80.seconds, Unavailable(retry = Retry.Unlock, minimumDelayMillis = 80_000))
        assertEquals(Retry.Unlock, recovery.retryPolicy)
        observe(Unavailable(minimumDelayMillis = Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, recovery.retryAtElapsedMillis)
        assertEquals(Retry.Backoff, recovery.retryPolicy)
        observe(Unavailable(retry = Retry.Stop))
        assertEquals(Long.MAX_VALUE, recovery.retryAtElapsedMillis)
        assertEquals(Retry.Stop, recovery.retryPolicy)
    }

    @Test
    fun lockedSetupAllowsANewHandleButDefersADifferentCertificate() {
        val first = identity("A")
        val refreshed = identity("A")
        val replacement = identity("B")
        recovery.applyLoadResult(Loaded(first), canReplaceCertificate = true)
        recovery.applyLoadResult(Loaded(refreshed), canReplaceCertificate = false)
        assertSame(refreshed, recovery.current)
        recovery.onUnavailable(first, Unavailable(retry = Retry.Stop))
        assertEquals(Retry.Backoff, recovery.retryPolicy)
        assertEquals(Long.MAX_VALUE, recovery.retryAtElapsedMillis)

        recovery.applyLoadResult(Loaded(replacement), canReplaceCertificate = false)
        assertSame(refreshed, recovery.current)
        assertEquals(5_000L, remainingDelayMillis())
        recovery.applyLoadResult(Loaded(replacement), canReplaceCertificate = true)
        assertSame(replacement, recovery.current)
        assertFalse(recovery.hasFailed)
    }

    @Test
    fun renewalDiscardsEarlierLossEvidence() {
        repeat(2) { observe(Unavailable(Loss.Missing)) }
        assertEquals(Loss.Missing, recovery.confirmedLoss)
        recovery.retireForRenewal()
        assertNull(recovery.confirmedLoss)
        observe(Unavailable(Loss.Missing))
        assertNull(recovery.confirmedLoss)
        observe(Unavailable(Loss.Missing))
        assertEquals(Loss.Missing, recovery.confirmedLoss)
    }

    @Test
    fun duplicateFailureCannotConfirmKeyLoss() {
        val key = identity("A")
        recovery.applyLoadResult(Loaded(key), canReplaceCertificate = true)
        recovery.onUnavailable(key, Unavailable(Loss.Missing))
        assertEquals(5_000L, remainingDelayMillis())
        recovery.onUnavailable(key, Unavailable(Loss.Missing))
        assertNull(recovery.confirmedLoss)
    }

    @Test
    fun retiredHandleCannotOverrideTheRetryAfterFailedRenewal() {
        val active = identity("A")
        every { active.retire() } just runs
        recovery.applyLoadResult(Loaded(active), canReplaceCertificate = true)
        recovery.retireForRenewal()
        observe(Unavailable(retry = Retry.Unlock))
        val deadline = recovery.retryAtElapsedMillis
        recovery.onUnavailable(active, Unavailable(retry = Retry.Stop))
        assertSame(active, recovery.current)
        assertEquals(Retry.Unlock, recovery.retryPolicy)
        assertEquals(deadline, recovery.retryAtElapsedMillis)
        verify(exactly = 1) { active.retire() }
    }

    @Test
    fun tlsActivationReloadsOnlyAnAvailableIdentity() {
        val key = identity("A")
        var available = true
        every { key.available } answers { available }
        every { key.retire() } answers { available = false }
        recovery.applyLoadResult(Loaded(key), canReplaceCertificate = true)
        recovery.retireForTlsActivation()
        assertFalse(available)
        assertEquals(0L, recovery.retryAtElapsedMillis)
        recovery.onUnavailable(key, Unavailable(retry = Retry.Stop))
        assertEquals(0L, recovery.retryAtElapsedMillis)

        observe(Unavailable())
        recovery.retireForTlsActivation()
        assertEquals(5_000L, remainingDelayMillis())
        verify(exactly = 1) { key.retire() }
    }

    private fun observe(failure: Unavailable) = recovery.applyLoadResult(failure, canReplaceCertificate = false)

    private fun expectRetryAfter(delay: Duration, failure: Unavailable = Unavailable()) {
        observe(failure)
        assertEquals(delay.inWholeMilliseconds, remainingDelayMillis())
        ShadowSystemClock.simulateDeepSleep(delay.toJavaDuration())
    }

    private fun remainingDelayMillis(): Long = recovery.retryAtElapsedMillis - SystemClock.elapsedRealtime()

    private fun identity(fingerprint: String): VncTlsIdentity = mockk {
        every { certificate } returns CertificateDetails(0L, 10L, fingerprint, "pin", "pem")
    }
}
