package io.screenstream.vnc.access

import android.security.keystore.UserNotAuthenticatedException
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.vnc.access.VncTestIdentity.ALIAS
import io.screenstream.vnc.access.VncTlsIdentity.Loaded
import io.screenstream.vnc.access.VncTlsIdentity.Loss
import io.screenstream.vnc.access.VncTlsIdentity.Retry
import io.screenstream.vnc.access.VncTlsIdentity.Unavailable
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.ProviderException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.SSLException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
internal class VncTlsIdentityDeviceTest {
    @Test
    fun missingKeyIsCreatedOnlyAfterMatchingConfirmation() {
        VncTestIdentity.withEmptyStore { store ->
            for (loss in listOf(null, Loss.Invalidated)) {
                assertSame(Loss.Missing, assertIs<Unavailable>(load(confirmedLoss = loss)).loss)
                assertFalse(store.containsAlias(ALIAS))
            }
            val created = assertIs<Loaded>(load(confirmedLoss = Loss.Missing))
            assertFalse(created.renewed)
            val reloaded = assertIs<Loaded>(load())
            assertNotSame(created.identity, reloaded.identity)
            assertEquals(created.identity.certificate, reloaded.identity.certificate)

            val stale = assertIs<Loaded>(load(confirmedLoss = Loss.Missing))
            assertFalse(stale.renewed)
            assertEquals(created.identity.certificate, stale.identity.certificate)
            assertTrue(created.identity.verifyCurrentKey())
        }
    }

    @Test
    fun newIdentityExposesItsCertificateAndSecureServerEngine() {
        VncTestIdentity.withEmptyStore { store ->
            val identity = assertIs<Loaded>(load(regenerate = true)).identity
            val key = assertIs<PrivateKey>(store.getKey(ALIAS, null))
            assertNull(key.encoded)
            val certificate = assertIs<X509Certificate>(store.getCertificate(ALIAS))
            val details = identity.certificate
            val parsed = CertificateFactory.getInstance("X.509").generateCertificate(details.pem.byteInputStream())
            assertContentEquals(certificate.encoded, parsed.encoded)
            assertEquals(certificate.notBefore.time, details.notBeforeMillis)
            assertEquals(certificate.notAfter.time, details.notAfterMillis)
            assertEquals(365L * 24 * 60 * 60 * 1000, details.notAfterMillis - details.notBeforeMillis)
            val digest = MessageDigest.getInstance("SHA-256")
            val fingerprint = digest.digest(certificate.encoded).joinToString(":") { "%02X".format(Locale.ROOT, it) }
            assertEquals(fingerprint, details.fingerprint)
            val pin = Base64.encodeToString(digest.digest(certificate.publicKey.encoded), Base64.NO_WRAP)
            assertEquals("sha256/$pin", details.publicKeyPin)

            val engine = identity.newEngine()
            assertFalse(engine.useClientMode)
            val allowed = engine.supportedProtocols.toSet().intersect(setOf("TLSv1.2", "TLSv1.3"))
            assertTrue(allowed.isNotEmpty())
            assertEquals(allowed, engine.enabledProtocols.toSet())
        }
    }

    @Test
    fun deniedOrCancelledRenewalKeepsTheOriginalKey() {
        VncTestIdentity.withIdentity { original ->
            val denied = renewBeforeWrite(original.certificate) { false }
            assertNull(assertIs<Unavailable>(denied).loss)
            assertTrue(original.verifyCurrentKey())

            val cancellation = CancellationException("Renewal cancelled")
            val thrown = assertFailsWith<CancellationException> {
                renewBeforeWrite(original.certificate) { throw cancellation }
            }
            assertSame(cancellation, thrown)
            assertTrue(original.verifyCurrentKey())
            assertEquals(original.certificate, assertIs<Loaded>(load()).identity.certificate)
        }
    }

    @Test
    fun failedRenewalReloadsTheOriginalKeyWithoutClaimingRenewal() {
        VncTestIdentity.withIdentity { original ->
            original.retire()
            for (previous in listOf(original.certificate, null)) {
                val result = renewBeforeWrite(previous) { throw ProviderException("Generation setup failed") }
                val restored = assertIs<Loaded>(result)
                assertFalse(restored.renewed)
                assertNotSame(original, restored.identity)
                assertEquals(original.certificate, restored.identity.certificate)
                assertTrue(restored.identity.verifyCurrentKey())
                assertFalse(original.available)
            }
        }
    }

    @Test
    fun failedRenewalReportsAMissingKeyWithoutCreatingOne() {
        VncTestIdentity.withEmptyStore { store ->
            val result = renewBeforeWrite(null) { throw ProviderException("Generation setup failed") }
            assertSame(Loss.Missing, assertIs<Unavailable>(result).loss)
            assertFalse(store.containsAlias(ALIAS))
        }
    }

    @Test
    fun renewalRetiresThePreviousHandleOnce() {
        VncTestIdentity.withEmptyStore {
            val original = createIdentity()
            val result = assertIs<Loaded>(load(regenerate = true, previous = original.certificate))
            assertTrue(result.renewed)
            val rotated = result.identity
            assertNotEquals(original.certificate.publicKeyPin, rotated.certificate.publicKeyPin)
            assertNotEquals(original.certificate.fingerprint, rotated.certificate.fingerprint)
            assertFalse(original.verifyCurrentKey())
            assertFalse(original.available)
            assertFalse(original.verifyCurrentKey())
            assertFailsWith<IllegalStateException> { original.newEngine() }
            assertNull(failureFrom(original).loss)
            assertTrue(rotated.verifyCurrentKey())
        }
    }

    @Test
    fun onlyLocalKeystoreFailuresRetireTheIdentity() {
        VncTestIdentity.withEmptyStore {
            val original = createIdentity()
            original.onTlsFailure(SSLException("Peer alert"))
            assertTrue(original.verifyCurrentKey())
            assertTrue(failures.isEmpty())

            val local = SSLException(java.security.KeyStoreException("Signing failed"))
            repeat(2) { original.onTlsFailure(local) }
            assertFalse(original.available)
            val failure = failureFrom(original)
            assertNull(failure.loss)
            assertEquals(Retry.Backoff, failure.retry)
            assertEquals(original.certificate, assertIs<Loaded>(load()).identity.certificate)
        }
    }

    @Test
    fun authenticationFailureWaitsForUnlockWithoutConfirmingKeyLoss() {
        VncTestIdentity.withEmptyStore {
            val original = createIdentity()
            original.onTlsFailure(SSLException(UserNotAuthenticatedException()))
            assertFalse(original.available)
            val failure = failureFrom(original)
            assertEquals(Retry.Unlock, failure.retry)
            assertNull(failure.loss)
            assertEquals(original.certificate, assertIs<Loaded>(load()).identity.certificate)
        }
    }

    @Test
    fun deletedKeyCanBeReplacedWithoutRevivingItsOldHandle() {
        VncTestIdentity.withEmptyStore { store ->
            val original = createIdentity()
            store.deleteEntry(ALIAS)
            assertFailsWith<IllegalStateException> { original.newEngine() }
            assertSame(Loss.Missing, failureFrom(original).loss)
            val replacement = assertIs<Loaded>(load(confirmedLoss = Loss.Missing)).identity
            assertNotEquals(original.certificate.publicKeyPin, replacement.certificate.publicKeyPin)
            assertTrue(replacement.verifyCurrentKey())
            assertFalse(original.verifyCurrentKey())
            assertFalse(original.available)
            assertEquals(1, failures.size)
        }
    }

    private val failures = mutableListOf<Pair<VncTlsIdentity, Unavailable>>()

    private fun createIdentity(): VncTlsIdentity {
        val result = load(regenerate = true) { source, failure -> failures.add(source to failure) }
        return assertIs<Loaded>(result).identity
    }

    private fun failureFrom(identity: VncTlsIdentity): Unavailable {
        val (source, failure) = failures.single()
        assertSame(identity, source)
        return failure
    }

    private fun renewBeforeWrite(previous: CertificateDetails?, beforeWrite: () -> Boolean): VncTlsIdentity.LoadResult {
        var admissions = 0
        // Allow entry and any recovery read, intervening only immediately before generation.
        val result = load(regenerate = true, previous = previous, isAdmitted = { ++admissions != 2 || beforeWrite() })
        assertTrue(admissions >= 2)
        return result
    }

    private fun load(
        regenerate: Boolean = false,
        confirmedLoss: Loss? = null,
        previous: CertificateDetails? = null,
        isAdmitted: () -> Boolean = { true },
        onUnavailable: (VncTlsIdentity, Unavailable) -> Unit = { _, _ -> },
    ): VncTlsIdentity.LoadResult = VncTlsIdentity.load(regenerate, confirmedLoss, previous, isAdmitted, onUnavailable)
}
