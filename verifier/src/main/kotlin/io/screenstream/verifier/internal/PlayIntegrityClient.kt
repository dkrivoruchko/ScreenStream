package io.screenstream.verifier.internal

import android.content.Context
import android.os.RemoteException
import android.os.SystemClock.elapsedRealtime
import com.google.android.gms.tasks.Task
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityException
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenProvider
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import io.screenstream.verifier.RecoveryHint
import io.screenstream.verifier.VerifierFailure.Reason
import io.screenstream.verifier.VerifierFailure.Stage
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal class PlayFailure(
    val recoveryHint: RecoveryHint,
    val errorCode: Int? = null,
    val retryable: Boolean = false,
    val reason: Reason = Reason.Play,
) : Exception()

internal class PlayToken(val value: String, val requestedAtElapsedMillis: Long)

/** One issuance at a time owns the cached provider. SDK callbacks only resume the waiting coroutine. */
internal class PlayIntegrityClient(
    context: Context,
    private val cloudProjectNumber: Long,
    play: StandardIntegrityManager?,
) {
    private val manager by lazy { play ?: IntegrityManagerFactory.createStandard(context) }
    private var provider: StandardIntegrityTokenProvider? = null

    inner class IssuanceSession {
        private var canRecreateProvider = true
        var stage: Stage = Stage.PlayPrepare
            private set

        suspend fun requestToken(requestHash: String): PlayToken = try {
            stage = Stage.PlayPrepare
            val activeProvider = provider ?: prepareProvider().also { provider = it }
            stage = Stage.PlayRequest
            val request = StandardIntegrityTokenRequest.builder().setRequestHash(requestHash).build()
            withPlayTimeout(30.seconds) {
                val requestedAt = elapsedRealtime()
                val token = activeProvider.request(request).awaitResult().token()
                PlayToken(token, requestedAt)
            }
        } catch (error: StandardIntegrityException) {
            throw handleError(error.errorCode)
        } catch (_: RemoteException) {
            throw PlayFailure(RecoveryHint.TryLater, retryable = true)
        }

        private fun handleError(errorCode: Int): PlayFailure = when (errorCode) {
            StandardIntegrityErrorCode.PLAY_STORE_NOT_FOUND -> PlayFailure(RecoveryHint.InstallPlayStore, errorCode)
            StandardIntegrityErrorCode.API_NOT_AVAILABLE,
            StandardIntegrityErrorCode.CANNOT_BIND_TO_SERVICE,
            StandardIntegrityErrorCode.PLAY_STORE_VERSION_OUTDATED,
                -> PlayFailure(RecoveryHint.UpdatePlayStore, errorCode)

            StandardIntegrityErrorCode.PLAY_SERVICES_NOT_FOUND -> PlayFailure(RecoveryHint.InstallPlayServices, errorCode)
            StandardIntegrityErrorCode.PLAY_SERVICES_VERSION_OUTDATED -> PlayFailure(RecoveryHint.UpdatePlayServices, errorCode)
            StandardIntegrityErrorCode.NETWORK_ERROR -> PlayFailure(RecoveryHint.CheckNetwork, errorCode, retryable = true)
            StandardIntegrityErrorCode.GOOGLE_SERVER_UNAVAILABLE,
            StandardIntegrityErrorCode.CLIENT_TRANSIENT_ERROR,
            StandardIntegrityErrorCode.INTERNAL_ERROR,
            StandardIntegrityErrorCode.TOO_MANY_REQUESTS,
                -> PlayFailure(RecoveryHint.TryLater, errorCode, retryable = true)

            StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID -> {
                provider = null
                // Clear every invalid provider but spend at most one retry per issuance on recovery.
                val retryWithNewProvider = canRecreateProvider
                canRecreateProvider = false
                PlayFailure(RecoveryHint.TryLater, errorCode, retryable = retryWithNewProvider)
            }

            else -> PlayFailure(RecoveryHint.None, errorCode)
        }
    }

    private suspend fun prepareProvider(): StandardIntegrityTokenProvider {
        val request = PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(cloudProjectNumber).build()
        return withPlayTimeout(60.seconds) { manager.prepareIntegrityToken(request).awaitResult() }
    }

    private suspend fun <T : Any> withPlayTimeout(timeout: Duration, block: suspend () -> T): T {
        val startedAt = elapsedRealtime()
        val result: Result<T>? = withTimeoutOrNull(timeout) {
            try {
                Result.success(block())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        }
        // The timer may pause in deep sleep. Discard late errors too, or they could clear the cached provider.
        if ((result == null) || ((elapsedRealtime() - startedAt) >= timeout.inWholeMilliseconds)) {
            throw PlayFailure(RecoveryHint.TryLater, retryable = true, reason = Reason.Timeout)
        }
        return result.getOrThrow()
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
        addOnCompleteListener(Runnable::run) { completed ->
            if (completed.isSuccessful) {
                continuation.resume(completed.result)
            } else {
                // Treat SDK cancellation as a retryable failure of this attempt.
                val error = if (completed.isCanceled) null else completed.exception
                continuation.resumeWithException(error ?: PlayFailure(RecoveryHint.TryLater, retryable = true))
            }
        }
    }
}
