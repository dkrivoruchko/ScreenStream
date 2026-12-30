package io.screenstream.verifier.fieldtest

import android.app.Application
import io.screenstream.verifier.ProofResult
import io.screenstream.verifier.TokenResult
import io.screenstream.verifier.Verifier
import io.screenstream.verifier.internal.base64Url
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

private val started = AtomicBoolean(false)
private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Starts the temporary PlayStore field test. Call on foreground entry with the trusted
 * [issuer] and its Play Integrity [cloudProjectNumber]. The first call with a nonblank
 * issuer uses the process's only attempt, even if configuration fails.
 *
 * The test survives Activity recreation. After successful prefetch it signs a local challenge
 * and discards the proof without requesting admission.
 *
 * [onFailure] receives at most one exception with a sanitized failure classification.
 * It runs on the calling thread for setup failures and on a worker otherwise.
 * Return promptly and avoid capturing an Activity.
 */
public fun attachVerifierPrefetch(
    application: Application,
    issuer: String,
    cloudProjectNumber: String,
    onFailure: (Exception) -> Unit,
) {
    if (issuer.isBlank() || !started.compareAndSet(false, true)) return

    // The issuance worker and the waiting caller can observe the same failure.
    val failureReported = AtomicBoolean(false)
    fun reportFirstFailure(classification: String) {
        if (!failureReported.compareAndSet(false, true)) return
        try {
            onFailure(VerifierPilotFailure(classification))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A reporting failure must not interrupt the app.
        }
    }

    try {
        scope.launch {
            try {
                runFieldTest(application, issuer, cloudProjectNumber, ::reportFirstFailure)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                reportFirstFailure("UNEXPECTED_FAILURE")
            } catch (_: Exception) {
                reportFirstFailure("UNEXPECTED_FAILURE")
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        reportFirstFailure("SETUP")
    }
}

private class VerifierPilotFailure(classification: String) : Exception(classification)

private suspend fun runFieldTest(
    application: Application,
    issuer: String,
    cloudProjectNumber: String,
    reportFailure: (String) -> Unit,
) {
    val verifier = try {
        Verifier(application, issuer, cloudProjectNumber.toLong()) { failure ->
            val codeSuffix = failure.code?.let { " code=$it" }.orEmpty()
            reportFailure("${failure.stage.name} ${failure.reason.name}$codeSuffix")
        }
    } catch (_: IllegalArgumentException) {
        reportFailure("INVALID_CONFIGURATION")
        return
    }

    when (val result = verifier.prefetchToken()) {
        is TokenResult.VerificationToken -> when (signLocalProof(result)) {
            is ProofResult.Signed -> Unit
            ProofResult.StaleToken -> reportFailure("LOCAL_PROOF STALE_TOKEN")
            ProofResult.SigningUnavailable -> reportFailure("LOCAL_PROOF SIGNING_UNAVAILABLE")
        }

        TokenResult.Denied -> reportFailure("PREFETCH DENIED")
        TokenResult.SigningUnavailable -> reportFailure("PREFETCH SIGNING_UNAVAILABLE")
        is TokenResult.Unavailable -> reportFailure("PREFETCH UNAVAILABLE")
    }
}

private suspend fun signLocalProof(token: TokenResult.VerificationToken): ProofResult {
    val fields = buildJsonObject {
        put("chal", base64Url.encode(ByteArray(32).also(SecureRandom()::nextBytes)))
        put("svc", "local.verifier.invalid")
        put("op", "self-check")
        put("context", "local-proof-v1")
    }
    return token.prove(fields)
}
