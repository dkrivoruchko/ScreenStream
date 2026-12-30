package io.screenstream.verifier

import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.KeyPair
import java.security.ProviderException
import java.util.concurrent.Executor
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
@OptIn(ExperimentalCoroutinesApi::class)
internal class VerifierLifecycleTest {
    @Test
    fun replacementIsLocalAndRetiresThePairForAllClients() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        val old = assertIs<ProofResult.Signed>(token.prove(serviceFields()))
        val other = fixture.newClient()
        assertTrue(other.replaceClientKeyPair())
        assertEquals(ProofResult.StaleToken, token.prove(serviceFields()))
        assertEquals(1, fixture.requestHashes.size)
        assertEquals(1, fixture.posts.size)
        // Report before a newer token could hide a prefetch block.
        old.reportVerifierDenial()
        val fresh = fixture.prefetch()
        val signed = assertIs<ProofResult.Signed>(fresh.prove(serviceFields()))
        assertTrue(old.publicKeyJson != signed.publicKeyJson)
        assertEquals(2, fixture.posts.size)
    }

    @Test
    fun changingTheStoredPairMakesOutstandingTokensStale() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        fixture.key = generatedKey()
        assertEquals(ProofResult.StaleToken, token.prove(serviceFields()))
        val fresh = fixture.acquire()
        assertIs<ProofResult.Signed>(fresh.prove(serviceFields()))
        assertEquals(2, fixture.posts.size)
    }

    @Test
    fun failedReplacementBlocksTheSurvivingKeyUntilExplicitRecovery() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        val replace = fixture.replaceKey
        val delete = fixture.deleteKey
        fixture.deleteKey = { throw ProviderException() }
        assertFalse(fixture.verifier.replaceClientKeyPair())
        assertEquals(ProofResult.StaleToken, token.prove(serviceFields()))
        assertEquals(TokenResult.SigningUnavailable, fixture.newClient().acquireToken())
        assertEquals(0L, testScheduler.currentTime)

        // A mismatched pair cannot pass the trial signature.
        fixture.deleteKey = delete
        fixture.replaceKey = { KeyPair(generatedKey().public, generatedKey().private) }
        assertFalse(fixture.verifier.replaceClientKeyPair())
        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
        assertEquals(1, fixture.requestHashes.size)
        fixture.replaceKey = replace
        assertTrue(fixture.newClient().replaceClientKeyPair())
        assertIs<ProofResult.Signed>(fixture.acquire().prove(serviceFields()))
    }

    @Test
    fun cancellationDuringReplacementDoesNotRestoreTheRetiredKey() = runTest {
        val fixture = VerifierFixture(this)
        val old = fixture.acquire()
        lateinit var replacement: Deferred<Boolean>
        fixture.replaceKey = {
            replacement.cancel()
            throw ProviderException()
        }
        replacement = async { fixture.verifier.replaceClientKeyPair() }
        assertFailsWith<CancellationException> { replacement.await() }
        assertEquals(ProofResult.StaleToken, old.prove(serviceFields()))
        assertEquals(TokenResult.SigningUnavailable, fixture.verifier.acquireToken())
    }

    private fun CoroutineScope.replaceBeforeReply(other: Verifier) {
        // Both clients use an uncontended test key. Finish replacement inline while the old POST is pending.
        val replacement = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { other.replaceClientKeyPair() }
        assertTrue(replacement.isCompleted)
        assertTrue(replacement.getCompleted())
    }

    @Test
    fun acquisitionAfterReplacementWaitsForTheOldPostAndDiscardsItsCredential() = runTest {
        val fixture = VerifierFixture(this)
        val other = fixture.newClient(Dispatchers.Unconfined)
        lateinit var fresh: Deferred<TokenResult.VerificationToken>
        fixture.respond = {
            replaceBeforeReply(other)
            fresh = async(start = CoroutineStart.UNDISPATCHED) { fixture.acquire() }
            assertFalse(fresh.isCompleted)
            fixture.respond = { reply(json = issued(NEXT)) }
            reply()
        }
        fixture.verifier.acquireToken().assertUnavailable(RecoveryHint.TryLater)
        assertTrue(fresh.await().jwt == NEXT)
        assertTrue(fixture.prefetch().jwt == NEXT)
        assertEquals(2, fixture.posts.size)
    }

    @Test
    fun delayedWaiterSharesTheFirstDenialAfterReplacement() = runTest {
        for (independentRequest in listOf(false, true)) {
            val fixture = VerifierFixture(this)
            val other = fixture.newClient(Dispatchers.Unconfined)
            val pending = ArrayDeque<Runnable>()
            val paused = Executor { pending.addLast(it) }.asCoroutineDispatcher()
            lateinit var delayed: Deferred<TokenResult>
            var joined: Deferred<TokenResult>? = null
            fixture.respond = {
                replaceBeforeReply(other)
                delayed = async(paused, start = CoroutineStart.UNDISPATCHED) { fixture.verifier.acquireToken() }
                if (!independentRequest) {
                    joined = async(start = CoroutineStart.UNDISPATCHED) { fixture.verifier.acquireToken() }
                }
                fixture.respond = { reply(403, DENIED) }
                reply()
            }
            fixture.verifier.acquireToken().assertUnavailable(RecoveryHint.TryLater)
            // Either another waiter or a separate caller completes the next issuance first.
            assertEquals(TokenResult.Denied, joined?.await() ?: fixture.verifier.acquireToken())
            assertEquals(2, fixture.posts.size)
            pending.removeFirst().run()
            assertTrue(delayed.isCompleted)
            assertEquals(TokenResult.Denied, delayed.await())
            assertEquals(2, fixture.posts.size)
            assertEquals(2, fixture.requestHashes.size)
        }
    }

    @Test
    fun replacementPreservesDenialFromAnOutstandingPost() = runTest {
        val fixture = VerifierFixture(this)
        val other = fixture.newClient(Dispatchers.Unconfined)
        fixture.respond = {
            replaceBeforeReply(other)
            reply(403, DENIED)
        }
        assertEquals(TokenResult.Denied, fixture.verifier.acquireToken())
        assertEquals(TokenResult.Denied, fixture.verifier.prefetchToken())
        assertEquals(1, fixture.posts.size)
        fixture.respond = { reply() }
        fixture.acquire()
    }

    @Test
    fun sharedIssuanceSurvivesPrefetchCancellationAndExplicitTimeout() = runTest {
        val fixture = VerifierFixture(this)
        val play = TaskCompletionSource<StandardIntegrityToken>()
        fixture.requestToken = { play.task }
        val prefetch = async { fixture.prefetch() }
        runCurrent()
        val explicit = async { withTimeoutOrNull(1_000) { fixture.verifier.acquireToken() } }
        runCurrent()
        prefetch.cancelAndJoin()
        advanceToEvent(999)
        assertFalse(explicit.isCompleted)
        advanceToEvent(1)
        assertTrue(explicit.isCompleted)
        assertNull(explicit.await())
        assertTrue(fixture.posts.isEmpty())
        val next = async { fixture.acquire() }
        runCurrent()
        play.setResult(evidence(EVIDENCE))
        assertEquals(JWT, next.await().jwt)
        assertEquals(1, fixture.requestHashes.size)
        assertEquals(1, fixture.posts.size)
    }

    @Test
    fun issuanceReportsDenialOnceEvenAfterTheLastWaiterCancels() = runTest {
        val fixture = VerifierFixture(this)
        val play = TaskCompletionSource<StandardIntegrityToken>()
        fixture.requestToken = { play.task }
        fixture.respond = { reply(403, DENIED) }
        val waiter = async { fixture.verifier.acquireToken() }
        runCurrent()
        waiter.cancelAndJoin()
        play.setResult(evidence(EVIDENCE))
        runCurrent()

        fun assertSingleDenial() {
            assertEquals(1, fixture.requestHashes.size)
            assertEquals(1, fixture.posts.size)
            assertEquals(VerifierFailure.Reason.Denied, fixture.failures.single().reason)
        }
        assertSingleDenial()
        assertEquals(TokenResult.Denied, fixture.verifier.prefetchToken())
        assertSingleDenial()
    }

    @Test
    fun renewalCountsSleepAndPostTimeWhilePrefetchReusesShortTokens() = runTest {
        val fixture = VerifierFixture(this)
        fixture.respond = {
            sleepDevice(1_000)
            reply(json = issued(seconds = 61))
        }
        fixture.acquire()
        fixture.respond = { reply(json = issued(NEXT, 1)) }
        assertTrue(fixture.acquire().jwt == JWT)
        sleepDevice(1)
        assertTrue(fixture.prefetch().jwt == JWT)
        val renewed = fixture.acquire()
        assertTrue(renewed.jwt == NEXT)
        assertIs<ProofResult.Signed>(renewed.prove(serviceFields()))
        sleepDevice(1_000)
        assertEquals(ProofResult.StaleToken, renewed.prove(serviceFields()))
        assertEquals(2, fixture.posts.size)
    }

    @Test
    fun expiredReplyCannotBeDeliveredOrCached() = runTest {
        val fixture = VerifierFixture(this)
        fixture.respond = {
            sleepDevice(1_000)
            reply(json = issued(seconds = 1))
        }
        fixture.verifier.acquireToken().assertUnavailable(RecoveryHint.TryLater)
        assertEquals(1, fixture.posts.size)
        fixture.respond = { reply(json = issued(NEXT)) }
        assertTrue(fixture.prefetch().jwt == NEXT)
    }

    @Test
    fun issuanceDenialAllowsJoiningExplicitRecoveryAndSuccessUnblocksPrefetch() = runTest {
        val fixture = VerifierFixture(this)
        fixture.respond = { reply(403, DENIED) }
        fixture.onFailure = { error("Diagnostic callback failed") }
        assertEquals(TokenResult.Denied, fixture.verifier.acquireToken())
        assertEquals(TokenResult.Denied, fixture.verifier.prefetchToken())
        assertEquals(1, fixture.posts.size)
        assertEquals(403, fixture.failures.single().code)
        val play = TaskCompletionSource<StandardIntegrityToken>()
        fixture.requestToken = { play.task }
        fixture.respond = { reply(json = issued(seconds = 1)) }
        val explicit = async { fixture.acquire() }
        runCurrent()
        val joined = async { fixture.prefetch() }
        runCurrent()
        play.setResult(evidence(EVIDENCE))
        assertTrue(explicit.await().jwt == joined.await().jwt)
        assertEquals(2, fixture.posts.size)
        sleepDevice(1_000)
        fixture.respond = { reply(json = issued(NEXT)) }
        assertTrue(fixture.prefetch().jwt == NEXT)
    }

    @Test
    fun revocationAllowsPrefetchButAdmissionDenialBlocksItEvenAfterExpiry() = runTest {
        val fixture = VerifierFixture(this)
        val token = fixture.acquire()
        val revoked = assertIs<ProofResult.Signed>(token.prove(serviceFields()))
        revoked.reportTokenExpiredOrRevoked()
        assertEquals(ProofResult.StaleToken, token.prove(serviceFields()))
        assertTrue(token.jwt == JWT)
        fixture.respond = { reply(json = issued(NEXT, 1)) }
        val replacement = fixture.prefetch()
        assertTrue(replacement.jwt == NEXT)
        val denied = assertIs<ProofResult.Signed>(replacement.prove(serviceFields()))
        sleepDevice(1_000)
        // Evict the expired entry without issuing a successor or blocking prefetch.
        fixture.respond = { reply(400, """{"v":1,"code":"bad_request"}""") }
        fixture.verifier.acquireToken().assertUnavailable()
        assertEquals(400, fixture.failures.single().code)
        denied.reportVerifierDenial()
        assertEquals(TokenResult.Denied, fixture.verifier.prefetchToken())
        assertEquals(3, fixture.posts.size)
        fixture.respond = { reply() }
        assertTrue(fixture.acquire().jwt == JWT)
        assertEquals(1, fixture.failures.size)
    }

    @Test
    fun proofIsRecheckedWhenTheCallerResumes() = runTest {
        val token = VerifierFixture(this).acquire()
        val pending = ArrayDeque<Runnable>()
        val caller = Executor { pending.addLast(it) }.asCoroutineDispatcher()

        suspend fun proveWhilePaused(beforeDelivery: () -> Unit): ProofResult {
            // Start inline so only the return from the signing dispatcher waits in the queue.
            val result = async(caller, start = CoroutineStart.UNDISPATCHED) { token.prove(serviceFields()) }
            runCurrent()
            beforeDelivery()
            pending.removeFirst().run()
            return result.await()
        }

        val previous = assertIs<ProofResult.Signed>(proveWhilePaused {})
        assertEquals(ProofResult.StaleToken, proveWhilePaused { previous.reportTokenExpiredOrRevoked() })
    }

    @Test
    fun lateReportsCannotEvictOrBlockASuccessor() = runTest {
        val fixture = VerifierFixture(this)
        fixture.respond = { reply(json = issued(seconds = 59)) }
        val old = fixture.acquire()
        val denied = assertIs<ProofResult.Signed>(old.prove(serviceFields()))
        val revoked = assertIs<ProofResult.Signed>(old.prove(serviceFields()))
        fixture.respond = { reply(json = issued(NEXT, 1)) }
        assertTrue(fixture.acquire().jwt == NEXT)
        denied.reportVerifierDenial()
        revoked.reportTokenExpiredOrRevoked()
        assertTrue(fixture.prefetch().jwt == NEXT)
        assertEquals(2, fixture.posts.size)
        sleepDevice(1_000)
        fixture.respond = { reply() }
        assertTrue(fixture.prefetch().jwt == JWT)
    }

    private companion object {
        const val NEXT = "YQ.Yg.Yw"
    }
}
