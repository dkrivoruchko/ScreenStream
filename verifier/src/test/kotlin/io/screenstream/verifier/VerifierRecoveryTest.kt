package io.screenstream.verifier

import android.security.KeyStoreException
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.play.core.integrity.StandardIntegrityException
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.security.KeyPair
import java.security.ProviderException
import java.security.cert.CertificateException
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
internal class VerifierRecoveryTest {
    // The SDK exposes the code but keeps its exception constructor package-private.
    private fun playError(code: Int): StandardIntegrityException = mockk {
        every { errorCode } returns code
        every { cause } returns null
        every { message } returns "Synthetic Play error"
    }

    @Test
    fun playErrorsReturnTheLastCodeAndOnlyRetryEligibleFailures() = runTest {
        suspend fun checkCodes(hint: RecoveryHint, attempts: Int, vararg codes: Int) {
            for (code in codes) {
                val fixture = VerifierFixture(this)
                val error = playError(code)
                fixture.requestToken = { Tasks.forException(error) }
                fixture.verifier.acquireToken().assertUnavailable(hint, code)
                assertEquals(attempts, fixture.requestHashes.size, "Play code $code")
                assertEquals(attempts, fixture.requestHashes.distinct().size, "Play code $code")
                assertTrue(fixture.posts.isEmpty())
            }
        }
        checkCodes(RecoveryHint.UpdatePlayStore, 1, -1, -9, -14)
        checkCodes(RecoveryHint.InstallPlayStore, 1, -2)
        checkCodes(RecoveryHint.InstallPlayServices, 1, -6)
        checkCodes(RecoveryHint.UpdatePlayServices, 1, -15)
        checkCodes(RecoveryHint.None, 1, -5, -7, -16, -17, 0, -999)
        checkCodes(RecoveryHint.CheckNetwork, 4, -3)
        checkCodes(RecoveryHint.TryLater, 4, -8, -12, -18, -100)
    }

    @Test
    fun invalidProviderGetsOneFreshPreparationPerIssuance() = runTest {
        val fixture = VerifierFixture(this)
        val invalid = playError(-19)
        var preparations = 0
        fixture.prepare = { provider ->
            preparations++
            Tasks.forResult(provider)
        }
        fixture.requestToken = { Tasks.forException(invalid) }
        fixture.verifier.acquireToken().assertUnavailable(RecoveryHint.TryLater, -19)
        assertEquals(2, preparations)
        assertEquals(2, fixture.requestHashes.size)
        assertTrue(fixture.posts.isEmpty())
        fixture.requestToken = { Tasks.forResult(evidence(EVIDENCE)) }
        fixture.acquire()
        assertEquals(3, preparations)
    }

    @Test
    fun transientFailuresShareOneBudgetAndOnlyReportTheFinalAttempt() = runTest {
        val fixture = VerifierFixture(this)
        val network = playError(-3)
        fixture.requestToken = {
            if (fixture.requestHashes.size == 1) Tasks.forException(network)
            else Tasks.forResult(evidence("evidence-${fixture.requestHashes.size}"))
        }
        fixture.respond = {
            when (fixture.posts.size) {
                1 -> reply(429)
                2 -> throw SocketTimeoutException()
                else -> reply(503)
            }
        }
        val explicit = async { fixture.verifier.acquireToken() }
        val prefetch = async { fixture.verifier.prefetchToken() }
        runCurrent()
        for ((index, delay) in listOf(5_000L, 10_000L, 20_000L).withIndex()) {
            advanceToEvent(delay - 1)
            assertEquals(index + 1, fixture.requestHashes.size)
            assertTrue(fixture.failures.isEmpty())
            advanceToEvent(1)
            assertEquals(index + 2, fixture.requestHashes.size)
        }
        assertTrue(explicit.isCompleted && prefetch.isCompleted)
        explicit.await().assertUnavailable(RecoveryHint.TryLater)
        prefetch.await().assertUnavailable(RecoveryHint.TryLater)
        assertEquals(4, fixture.requestHashes.distinct().size)
        assertEquals(503, fixture.failures.single().code)
        assertEquals(3, fixture.posts.size)
        for ((index, post) in fixture.posts.withIndex()) {
            // The first Play request failed before any POST.
            post.verifyIssuance(fixture.key.public as ECPublicKey, fixture.requestHashes[index + 1], "evidence-${index + 2}")
        }
        // A new issuance has its own retry budget.
        val next = async { fixture.acquire() }
        runCurrent()
        assertEquals(4, fixture.posts.size)
        fixture.respond = { reply() }
        advanceToEvent(4_999)
        assertEquals(4, fixture.posts.size)
        advanceToEvent(1)
        assertTrue(next.isCompleted)
        next.await()
        assertEquals(5, fixture.posts.size)
    }

    @Test
    fun certificateAndProtocolErrorsAreTerminal() = runTest {
        val fixture = VerifierFixture(this)
        val untrusted = SSLHandshakeException("untrusted").apply { initCause(CertificateException()) }
        for (error in listOf(SSLPeerUnverifiedException("hostname"), untrusted, ProtocolException())) {
            val before = fixture.posts.size
            fixture.respond = { throw error }
            fixture.verifier.acquireToken().assertUnavailable()
            assertEquals(before + 1, fixture.posts.size)
        }
    }

    @Test
    fun preparationAndTokenTimeoutsIgnoreLateCompletions() = runTest {
        val fixture = VerifierFixture(this)
        val prepare = TaskCompletionSource<StandardIntegrityTokenProvider>()
        val request = TaskCompletionSource<StandardIntegrityToken>()
        fixture.prepare = { prepare.task }
        fixture.requestToken = { request.task }
        val token = async { fixture.acquire() }
        runCurrent()
        advanceToEvent(60_000)
        fixture.prepare = { Tasks.forResult(it) }
        prepare.setResult(StandardIntegrityTokenProvider { Tasks.forResult(evidence("late-provider")) })
        advanceToEvent(4_999)
        assertTrue(fixture.requestHashes.isEmpty())
        advanceToEvent(1)
        assertEquals(1, fixture.requestHashes.size)

        // The token arrives at the elapsed deadline before the coroutine timer can run.
        sleepDevice(30_000)
        request.setResult(evidence("late-token"))
        runCurrent()
        assertTrue(fixture.posts.isEmpty())
        fixture.requestToken = { Tasks.forResult(evidence(EVIDENCE)) }
        advanceToEvent(9_999)
        assertEquals(1, fixture.requestHashes.size)
        advanceToEvent(1)
        assertTrue(token.isCompleted)
        token.await()
        assertEquals(2, fixture.requestHashes.size)
        fixture.posts.single().verifyIssuance(fixture.key.public as ECPublicKey, fixture.requestHashes.last(), EVIDENCE)
    }

    @Test
    fun sleepDuringSigningLeavesTimeForThePost() = runTest {
        val fixture = VerifierFixture(this)
        fixture.requestToken = {
            fixture.loadKey = {
                sleepDevice(if (fixture.requestHashes.size == 1) 100_000 else 99_999)
                fixture.loadKey = { fixture.key }
                fixture.key
            }
            Tasks.forResult(evidence("token-${fixture.requestHashes.size}"))
        }
        fixture.acquire()
        assertEquals(2, fixture.requestHashes.size)
        assertNotEquals(fixture.requestHashes.first(), fixture.requestHashes.last())
        fixture.posts.single().verifyIssuance(fixture.key.public as ECPublicKey, fixture.requestHashes.last(), "token-2")
    }

    private fun keystoreError(response: String): ProviderException {
        // The Android 35 constructor takes a hidden Keystore response code.
        val code = Class.forName("android.system.keystore2.ResponseCode").getField(response).getInt(null)
        return keystoreError(code)
    }

    private fun keystoreError(code: Int): ProviderException {
        val failure = KeyStoreException::class.java.getConstructor(Int::class.javaPrimitiveType, String::class.java)
            .newInstance(code, "Synthetic Keystore error")
        return ProviderException(failure)
    }

    private fun VerifierFixture.failNextKeyLoad(response: String) {
        val load = loadKey
        loadKey = {
            loadKey = load
            throw keystoreError(response)
        }
    }

    private fun failingSigningKey(failure: () -> ProviderException) = object : ECPrivateKey {
        override fun getAlgorithm() = "EC"
        override fun getS(): Nothing = throw failure()
        override fun getParams(): Nothing = throw failure()
        override fun getEncoded(): Nothing = throw failure()
        override fun getFormat(): Nothing = throw failure()
    }

    @Test
    fun onlyAnUnusedMlDsaCandidateCanFallBackAfterAnUnsupportedTrial() = runTest {
        val fixture = VerifierFixture(this, supportsMlDsa = true)
        fixture.deleteKey()
        // Use P-256 stand-ins on JDK 21. Fail inside the trial after Keystore has saved the pair.
        var failure = keystoreError("OUT_OF_KEYS_TRANSIENT_ERROR")
        val candidate = generatedKey()
        val privateKey = failingSigningKey { failure }
        val generate = fixture.replaceKey
        fixture.replaceKey = {
            fixture.replaceKey = generate
            KeyPair(candidate.public, privateKey).also { fixture.key = it }
        }
        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
        assertEquals(listOf("ML-DSA-65"), fixture.generatedAlgorithms)
        assertTrue(fixture.key.public === candidate.public)
        assertTrue(fixture.requestHashes.isEmpty())

        failure = keystoreError(-100) // KeyMint UNIMPLEMENTED
        fixture.acquire()
        assertEquals(listOf("ML-DSA-65", "EC"), fixture.generatedAlgorithms)
        assertTrue(fixture.key.public !== candidate.public)
        assertEquals(1, fixture.posts.size)
    }

    @Test
    fun unsupportedTrialCannotDowngradeAnActiveKey() = runTest {
        val fixture = VerifierFixture(this, supportsMlDsa = true)
        fixture.deleteKey()
        fixture.acquire()
        val active = fixture.key
        val privateKey = failingSigningKey { keystoreError(-100) }
        fixture.key = KeyPair(active.public, privateKey)
        sleepDevice(365.days.inWholeMilliseconds)
        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
        assertEquals(VerifierFailure.Stage.Key, fixture.failures.single().stage)
        assertEquals(1, fixture.requestHashes.size)
        assertEquals(KeyStoreException.ERROR_UNIMPLEMENTED, fixture.failures.single().code)
        assertEquals(listOf("ML-DSA-65"), fixture.generatedAlgorithms)
        assertTrue(fixture.key.public === active.public)
    }

    @Test
    fun persistentKeyMintErrorRequiresExplicitReplacement() = runTest {
        val fixture = VerifierFixture(this)
        val original = fixture.key
        val load = fixture.loadKey
        // KeyMint INVALID_KEY_BLOB (-33) maps to the general public KeyMint failure on API 35.
        fixture.loadKey = { if (fixture.key === original) throw keystoreError(-33) else load() }
        repeat(2) {
            assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
            assertEquals(KeyStoreException.ERROR_KEYMINT_FAILURE, fixture.failures.last().code)
            assertTrue(fixture.key === original)
        }
        assertTrue(fixture.requestHashes.isEmpty())
        assertTrue(fixture.verifier.replaceClientKeyPair())
        assertTrue(fixture.key !== original)
        fixture.acquire()
        assertEquals(1, fixture.posts.size)
    }

    @Test
    fun keystoreFailuresStopIssuanceAndProofWithoutRetiringTheKey() = runTest {
        for (response in listOf("PERMISSION_DENIED", "OUT_OF_KEYS_TRANSIENT_ERROR")) {
            val fixture = VerifierFixture(this)
            fixture.requestToken = {
                if (fixture.requestHashes.size == 1) fixture.failNextKeyLoad(response)
                Tasks.forResult(evidence(EVIDENCE))
            }
            assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
            assertEquals(1, fixture.requestHashes.size)
            assertTrue(fixture.posts.isEmpty())
            assertEquals((keystoreError(response).cause as KeyStoreException).numericErrorCode, fixture.failures.single().code)
            val token = fixture.acquire()
            fixture.failNextKeyLoad(response)
            assertEquals(ProofResult.SigningUnavailable, token.prove(serviceFields()))
            assertEquals(0L, testScheduler.currentTime)
            val signed = assertIs<ProofResult.Signed>(token.prove(serviceFields()))
            val key = fixture.posts.single().verifyIssuance(fixture.key.public as ECPublicKey, fixture.requestHashes.last(), EVIDENCE)
            assertTrue(signed.publicKeyJson == key)
        }
    }

    @Test
    fun aSingleMissingReadReopensTheStoreAndKeepsTheTokenUsable() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        val before = fixture.storeOpens
        val load = fixture.loadKey
        fixture.loadKey = {
            fixture.loadKey = load
            null
        }
        assertIs<ProofResult.Signed>(token.prove(serviceFields()))
        assertEquals(before + 2, fixture.storeOpens)
        assertTrue(token === fixture.acquire())
    }

    @Test
    fun failedDeletionOfALostKeyReportsTheDeletionErrorAndStopsRenewal() = runTest {
        val fixture = VerifierFixture(this)
        fixture.respond = { reply(json = issued(seconds = 59)) }
        val old = fixture.acquire()
        fixture.failNextKeyLoad("KEY_NOT_FOUND")
        fixture.deleteKey = { throw keystoreError("PERMISSION_DENIED") }
        fixture.replaceKey = { throw AssertionError("Unexpected generation over an unresolved entry") }

        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
        assertEquals(KeyStoreException.ERROR_PERMISSION_DENIED, fixture.failures.single().code)
        assertEquals(1, fixture.requestHashes.size)
        assertEquals(ProofResult.StaleToken, old.prove(serviceFields()))
    }

    @Test
    fun confirmedKeyLossAllowsReplacementOnTheNextRequest() = runTest {
        val fixture = VerifierFixture(this)
        fixture.respond = { reply(json = issued(seconds = 59)) }
        val old = fixture.acquire()
        val oldKey = fixture.key
        fixture.requestToken = {
            if (fixture.requestHashes.size == 2) {
                fixture.failNextKeyLoad("KEY_NOT_FOUND")
            }
            Tasks.forResult(evidence("token-${fixture.requestHashes.size}"))
        }
        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
        assertEquals(2, fixture.requestHashes.size)
        val renewed = fixture.acquire()
        assertTrue(oldKey.public != fixture.key.public)
        assertEquals(2, fixture.posts.size)
        assertEquals(3, fixture.requestHashes.size)
        val key = fixture.posts.last().verifyIssuance(fixture.key.public as ECPublicKey, fixture.requestHashes.last(), "token-3")
        assertEquals(ProofResult.StaleToken, old.prove(serviceFields()))
        val signed = assertIs<ProofResult.Signed>(renewed.prove(serviceFields()))
        assertTrue(signed.publicKeyJson == key)
    }

    @Test
    fun keyReplacementDuringPlayRequestRequiresFreshIssuance() = runTest {
        val fixture = VerifierFixture(this)
        fixture.requestToken = {
            if (fixture.requestHashes.size == 1) fixture.key = generatedKey()
            Tasks.forResult(evidence("token-${fixture.requestHashes.size}"))
        }
        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
        assertEquals(1, fixture.requestHashes.size)
        val token = fixture.acquire()
        assertEquals(2, fixture.requestHashes.size)
        val key = fixture.posts.single().verifyIssuance(fixture.key.public as ECPublicKey, fixture.requestHashes.last(), "token-2")
        val signed = assertIs<ProofResult.Signed>(token.prove(serviceFields()))
        assertTrue(signed.publicKeyJson == key)
    }

    @Test
    fun signingFailureCannotSendUnsignedEvidence() = runTest {
        val fixture = VerifierFixture(this)
        fixture.requestToken = {
            fixture.loadKey = {
                fixture.loadKey = { fixture.key }
                throw ProviderException()
            }
            Tasks.forResult(evidence(EVIDENCE))
        }
        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
        assertEquals(1, fixture.requestHashes.size)
        assertTrue(fixture.posts.isEmpty())
        assertEquals(VerifierFailure.Reason.Keystore, fixture.failures.single().reason)
    }

    @Test
    fun proofFailureDoesNotSpendTheRenewalBudget() = runTest {
        val fixture = VerifierFixture(this)
        fixture.respond = { reply(json = issued(seconds = 45)) }
        val token = fixture.acquire()
        fixture.failNextKeyLoad("OUT_OF_KEYS_TRANSIENT_ERROR")
        assertEquals(ProofResult.SigningUnavailable, token.prove(serviceFields()))
        fixture.respond = { reply(503) }
        fixture.verifier.acquireToken().assertUnavailable(RecoveryHint.TryLater)
        assertEquals(5, fixture.posts.size)
        assertEquals(35_000L, testScheduler.currentTime)
        assertIs<ProofResult.Signed>(token.prove(serviceFields()))
    }

    @Test
    fun cancellingQueuedProofPreservesTheToken() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        val opens = fixture.storeOpens
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { token.prove(serviceFields()) }
        cancelled.cancelAndJoin()
        assertEquals(opens, fixture.storeOpens)
        assertIs<ProofResult.Signed>(token.prove(serviceFields()))
    }
}
