package io.screenstream.verifier.internal

import android.content.Context
import android.os.SystemClock.elapsedRealtime
import com.google.android.play.core.integrity.StandardIntegrityManager
import io.screenstream.verifier.ProofResult
import io.screenstream.verifier.RecoveryHint
import io.screenstream.verifier.TokenResult
import io.screenstream.verifier.TokenResult.VerificationToken
import io.screenstream.verifier.VerifierFailure
import io.screenstream.verifier.VerifierFailure.Reason
import io.screenstream.verifier.VerifierFailure.Stage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class VerifierPlatform(
    val io: CoroutineDispatcher = Dispatchers.IO,
    val play: StandardIntegrityManager? = null,
    val http: Call.Factory? = null,
    val keySlot: ClientSigner.KeySlot = ClientSigner.androidKeySlot,
)

internal class VerifierClient(
    context: Context,
    private val issuer: String,
    cloudProjectNumber: Long,
    private val platform: VerifierPlatform,
    private val onFailure: (VerifierFailure) -> Unit,
) {
    private val issuanceScope = CoroutineScope(SupervisorJob() + platform.io)
    private val signer = ClientSigner(context.packageManager, ::onKeyRetired, platform.keySlot)
    private val playIntegrity = PlayIntegrityClient(context, cloudProjectNumber, platform.play)
    private val issuanceHttpClient by lazy { IssuanceHttpClient(issuer, platform.http) }

    // Guard token state and shared issuance together. Never wait for
    // Keystore, the network or another coroutine while holding this lock.
    private val stateLock = Any()
    private var cachedToken: VerificationToken? = null
    private var latestGeneration = 0L
    private var prefetchBlocked = false
    private var activeIssuance: Deferred<IssuanceAttempt>? = null
    private var nextIssuance = IssuanceSlot()

    // Waiters on a retired key may resume after the next issuance has already failed.
    // Keep its result reachable by those waiters only, without chaining later issuances.
    private class IssuanceSlot {
        var result: Deferred<IssuanceAttempt>? = null
    }

    private class IssuanceAttempt(
        val value: TokenResult,
        val retryable: Boolean = false,
        val issuanceFailure: VerifierFailure? = null,
        val retiredKey: ClientPublicKey? = null,
    )

    suspend fun replaceClientKeyPair(): Boolean = withContext(platform.io) { signer.replaceClientKeyPair() }

    suspend fun acquireToken(prefetch: Boolean): TokenResult {
        currentCoroutineContext().ensureActive()
        val requestedKey = signer.currentKey
        val successor: IssuanceSlot
        val issuance = synchronized(stateLock) {
            reusableToken(prefetch)?.let { return it }
            val current = activeIssuance ?: reserveIssuance(prefetch) ?: return TokenResult.Denied
            successor = nextIssuance
            current
        }

        // Issuance belongs to the process so cancelling a waiter leaves the worker running.
        val completed = issuance.await()
        // A request made after replacement may have joined a POST for the retired pair.
        // Only start fresh for a discarded credential. Preserve the outcome of any POST failure.
        val issuedKey = (completed.value as? VerificationToken)?.publicKey ?: completed.retiredKey
        val result = if ((issuedKey != null) && (requestedKey != null) && (issuedKey !== requestedKey)) {
            val renewal = synchronized(stateLock) {
                if (!signer.isCurrent(requestedKey)) return@synchronized null
                reusableToken(prefetch)?.let { return it }
                successor.result ?: reserveIssuance(prefetch) ?: return TokenResult.Denied
            }
            renewal?.await()?.value ?: completed.value
        } else {
            completed.value
        }
        return synchronized(stateLock) {
            if ((result is VerificationToken) && !result.isUsable(elapsedRealtime())) {
                TokenResult.Unavailable(RecoveryHint.TryLater, null)
            } else {
                result
            }
        }
    }

    private fun reusableToken(prefetch: Boolean): VerificationToken? {
        val token = cachedToken ?: return null
        val now = elapsedRealtime()
        if (!token.isUsable(now)) {
            cachedToken = null
            return null
        }
        return token.takeIf { prefetch || (it.expiresAtElapsedMillis - now >= 1.minutes.inWholeMilliseconds) }
    }

    private fun reserveIssuance(prefetch: Boolean): Deferred<IssuanceAttempt>? {
        if (prefetch && prefetchBlocked) return null
        // Publish before dispatch, including for dispatchers that can run the whole job inline.
        val issuance = issuanceScope.async(start = CoroutineStart.LAZY) { runIssuance() }
        activeIssuance = issuance
        nextIssuance.result = issuance
        nextIssuance = IssuanceSlot()
        return issuance
    }

    private suspend fun runIssuance(): IssuanceAttempt = try {
        val session = playIntegrity.IssuanceSession()
        var result = attemptIssuance(session)
        for (backoff in listOf(5.seconds, 10.seconds, 20.seconds)) {
            if (!result.retryable) break
            delay(backoff)
            result = attemptIssuance(session)
        }
        result.issuanceFailure?.let { failure ->
            try {
                onFailure(failure)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // Ignore callback failures while preserving worker cancellation.
                currentCoroutineContext().ensureActive()
            }
        }
        result
    } finally {
        // A later caller must not reuse a completed issuance after its token has been rejected.
        synchronized(stateLock) { activeIssuance = null }
    }

    private suspend fun attemptIssuance(session: PlayIntegrityClient.IssuanceSession): IssuanceAttempt = try {
        val key = signer.ensureKey()
        val request = IssuanceRequest(issuer, key)
        val playToken = session.requestToken(request.requestHash)
        val body = signer.buildSignedIssuanceBody(request, playToken.value)
        val httpClient = issuanceHttpClient
        val postStartedAtElapsedMillis = elapsedRealtime()
        // Core checks freshness after decoding. Reserve the full POST timeout for delivery and decoding.
        val postCutoff = 120.seconds - IssuanceHttpClient.CALL_TIMEOUT
        if ((postStartedAtElapsedMillis - playToken.requestedAtElapsedMillis) >= postCutoff.inWholeMilliseconds) {
            throw PlayFailure(RecoveryHint.TryLater, retryable = true, reason = Reason.Stale)
        }
        val postResult = httpClient.post(body)
        synchronized(stateLock) {
            when (postResult) {
                is IssuancePostResult.Issued -> cacheIssuedToken(key, postResult, postStartedAtElapsedMillis)
                IssuancePostResult.Denied -> {
                    prefetchBlocked = true
                    IssuanceAttempt(TokenResult.Denied, issuanceFailure = VerifierFailure(Stage.Post, Reason.Denied, 403))
                }

                is IssuancePostResult.Failed -> {
                    val hint = if (postResult.retryable) RecoveryHint.TryLater else RecoveryHint.None
                    IssuanceAttempt(
                        TokenResult.Unavailable(hint, null),
                        retryable = postResult.retryable,
                        issuanceFailure = VerifierFailure(Stage.Post, postResult.reason, postResult.status),
                    )
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SigningFailure) {
        IssuanceAttempt(
            TokenResult.SigningUnavailable,
            issuanceFailure = VerifierFailure(failure.stage, Reason.Keystore, failure.code),
        )
    } catch (failure: PlayFailure) {
        IssuanceAttempt(
            TokenResult.Unavailable(failure.recoveryHint, failure.errorCode),
            retryable = failure.retryable,
            issuanceFailure = VerifierFailure(session.stage, failure.reason, failure.errorCode),
        )
    } catch (_: Exception) {
        IssuanceAttempt(
            TokenResult.Unavailable(RecoveryHint.None, null),
            issuanceFailure = VerifierFailure(Stage.Issuance, Reason.Unexpected),
        )
    }

    private fun cacheIssuedToken(
        key: ClientPublicKey,
        postResult: IssuancePostResult.Issued,
        postStartedAtElapsedMillis: Long,
    ): IssuanceAttempt {
        val expiresAtElapsedMillis = postStartedAtElapsedMillis + postResult.expiresInSeconds.seconds.inWholeMilliseconds
        // A retired key prevents caching a successful reply. POST failures still follow the usual retry policy.
        val retiredKey = key.takeUnless(signer::isCurrent)
        if ((retiredKey != null) || (elapsedRealtime() >= expiresAtElapsedMillis)) {
            return IssuanceAttempt(
                TokenResult.Unavailable(RecoveryHint.TryLater, null),
                issuanceFailure = VerifierFailure(Stage.Cache, Reason.Stale),
                retiredKey = retiredKey,
            )
        }
        latestGeneration++
        val token = VerificationToken(this, key, postResult.jwt, expiresAtElapsedMillis, latestGeneration)
        cachedToken = token
        prefetchBlocked = false
        return IssuanceAttempt(token)
    }

    suspend fun prove(token: VerificationToken, serviceFields: JsonObject): ProofResult {
        currentCoroutineContext().ensureActive()
        // JsonObject can wrap mutable collections. Freeze the checked input before dispatch.
        val unsigned = UnsignedProof(issuer, token.publicKey, token.jwt, serviceFields)
        val result = withContext(platform.io) {
            if (synchronized(stateLock) { !token.isUsable(elapsedRealtime()) }) return@withContext ProofResult.StaleToken
            try {
                ProofResult.Signed(token, signer.signProof(unsigned))
            } catch (_: SigningFailure) {
                ProofResult.SigningUnavailable
            }
        }
        // The token can expire or lose its key while the caller waits to resume.
        return synchronized(stateLock) {
            if (token.isUsable(elapsedRealtime())) result else ProofResult.StaleToken
        }
    }

    private fun VerificationToken.isUsable(now: Long): Boolean =
        !isRejected && (now < expiresAtElapsedMillis) && signer.isCurrent(publicKey)

    fun recordTokenRejection(token: VerificationToken, verifierDenied: Boolean) {
        synchronized(stateLock) {
            token.isRejected = true
            if (cachedToken === token) cachedToken = null
            // Compare generations because expiry may have evicted this token before the denial arrived.
            // A late denial must never block prefetch for a replacement token or key.
            if (verifierDenied && signer.isCurrent(token.publicKey) && (token.generation == latestGeneration)) prefetchBlocked = true
        }
    }

    private fun onKeyRetired(key: ClientPublicKey) {
        synchronized(stateLock) {
            if (cachedToken?.publicKey === key) cachedToken = null
        }
    }
}
