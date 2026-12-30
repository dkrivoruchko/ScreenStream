package io.screenstream.verifier

import android.content.Context
import io.screenstream.verifier.internal.ClientPublicKey
import io.screenstream.verifier.internal.VerifierClient
import io.screenstream.verifier.internal.VerifierPlatform
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Obtains verification tokens and signs proofs for one issuer. Share one instance per process.
 * The app must declare the `INTERNET` permission. On API 24–30, finish installing any
 * updated TLS provider before the first token request.
 *
 * Use the exact trusted HTTPS origin for [issuer], for example `https://auth.example.com`,
 * and the issuer's positive Play Integrity [cloudProjectNumber]. Never derive either value
 * from a token or challenge.
 *
 * The origin must start with `https://` followed by a lowercase ASCII DNS hostname of at most
 * 253 characters. Use at least two labels of 1–63 letters, digits or interior hyphens each.
 * The final label cannot consist of digits alone or match `0x[0-9a-f]*`. For internationalized
 * names, use Punycode labels (`xn--`). Both OkHttp and the verifier service must parse the host
 * unchanged. Omit IP addresses, credentials, ports, paths (even `/`), queries, fragments,
 * escapes and whitespace.
 *
 * Concurrent callers share issuance and the retry budget described in [RecoveryHint].
 * Cancelling a caller stops its wait and leaves shared issuance running.
 *
 * The issuance worker calls [onFailure] once per failed issuance after any retries, even if
 * all callers have stopped waiting. Return promptly, avoid capturing an Activity and do not
 * call back into this client. Callback exceptions are ignored. Check results separately for
 * blocked prefetch, tokens that expire before delivery and proof failures.
 *
 * @throws IllegalArgumentException for an invalid origin or a nonpositive project number.
 */
public class Verifier internal constructor(
    context: Context,
    issuer: String,
    cloudProjectNumber: Long,
    platform: VerifierPlatform,
    onFailure: (VerifierFailure) -> Unit = {},
) {
    public constructor(
        context: Context,
        issuer: String,
        cloudProjectNumber: Long,
        onFailure: (VerifierFailure) -> Unit = {},
    ) : this(context, issuer, cloudProjectNumber, VerifierPlatform(), onFailure)

    init {
        require(cloudProjectNumber > 0)
        require(issuer.startsWith("https://"))
        val host = issuer.removePrefix("https://")
        val hostLabelPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        require(host.length <= 253)
        require('.' in host)
        require(host.split('.').all(hostLabelPattern::matches))
        // The verifier service's URL parser treats numeric final labels as IPv4 candidates.
        require(!Regex("[0-9]+|0x[0-9a-f]*").matches(host.substringAfterLast('.')))
        require(issuer.toHttpUrlOrNull()?.host == host)
    }

    private val client = VerifierClient(context.applicationContext, issuer, cloudProjectNumber, platform, onFailure)

    /**
     * Warms the token cache. Call silently on foreground entry.
     *
     * Prefetch reuses any valid token or joins active issuance before starting a new request.
     * An issuance denial or a [reported admission denial][ProofResult.Signed.reportVerifierDenial]
     * for the latest token on the current key blocks new prefetch requests until issuance
     * succeeds. While blocked, prefetch returns [TokenResult.Denied] if it cannot reuse or join.
     */
    public suspend fun prefetchToken(): TokenResult = client.acquireToken(prefetch = true)

    /**
     * Obtains a token for an explicit service request. Call before requesting a challenge,
     * even after successful prefetch. A new explicit request may follow a denial. Never retry
     * a denial automatically.
     *
     * Bound the wait with the service request's timeout. On timeout, defer the request
     * without obtaining a challenge. Shared issuance continues and the next caller
     * can join it or reuse the cached token.
     *
     * The client renews a cached token with less than a minute left. A newly issued token
     * with a shorter lifetime remains usable for this request until it expires.
     */
    public suspend fun acquireToken(): TokenResult = client.acquireToken(prefetch = false)

    /**
     * Replaces the client key pair in Android Keystore without contacting Play or the issuer.
     * Call explicitly if you suspect compromise. If signing repeatedly fails across separate
     * requests, you can also offer replacement as a user action. No verifier response requests it.
     *
     * Returns true after generating a new pair and verifying a trial signature. Call [acquireToken]
     * when you next need a token. Discard old tokens and proofs. Replacing the pair affects all
     * clients in this process and cannot revoke tokens or access already granted by a service.
     *
     * A false result means replacement could not be confirmed and signing is blocked.
     * Cancellation propagates without rollback. The pair may already have changed, or
     * replacement may have failed and blocked signing. If blocked, retry replacement explicitly.
     * The block ends on process death. If deletion failed, the old pair may be usable after restart.
     */
    public suspend fun replaceClientKeyPair(): Boolean = client.replaceClientKeyPair()
}

/**
 * Diagnostics from the final attempt of a failed issuance. Use [TokenResult] for recovery.
 *
 * When available, [code] is a Play Integrity error code, HTTP status or Android Keystore
 * error code (API 33+). Reports omit exceptions and message bodies.
 */
public class VerifierFailure internal constructor(
    public val stage: Stage,
    public val reason: Reason,
    public val code: Int? = null,
) {
    public enum class Stage { Key, PlayPrepare, PlayRequest, Sign, Post, Cache, Issuance }

    public enum class Reason {
        Keystore, Play, Timeout, Stale, Transport, Tls, Protocol, Http, MalformedReply, Denied, Unexpected,
    }
}

public sealed interface TokenResult {
    /**
     * An in-memory token bound to this client and its key pair. The original [jwt]
     * remains readable after invalidation. Only the service can grant access. Never log or
     * persist the token or evidence copied from it. Keep both out of URLs.
     */
    public class VerificationToken internal constructor(
        internal val client: VerifierClient,
        internal val publicKey: ClientPublicKey,
        public val jwt: String,
        internal val expiresAtElapsedMillis: Long,
        internal val generation: Long,
    ) : TokenResult {
        // Guarded by VerifierClient.stateLock even after cache eviction.
        internal var isRejected = false

        /**
         * Signs one admission proof locally. Before calling, authenticate the service and
         * compare its entire request with the action captured before requesting a challenge.
         * On any mismatch, stop. Build [serviceFields] locally from that action and the fresh
         * 32-byte challenge. Bind the service, operation and context using the service's schema.
         * This client cannot check their meaning or the challenge. Never pass a server object
         * through, log these fields or persist them.
         *
         * The client writes `v`, `aud`, then [serviceFields] in iteration order, then `ath`.
         * Supply a nonempty object without those reserved top-level names. At any depth,
         * use ordered objects without digit-only names, arrays, well-formed Unicode strings,
         * booleans, null and canonical decimal integers from −9007199254740991 to 9007199254740991.
         * Encode 64-bit IDs as decimal strings. Do not mutate the fields during encoding.
         *
         * Call once per challenge. Cancellation propagates. After any failure or cancellation
         * request a new challenge. Send [ProofResult.Signed] promptly to the authenticated
         * service, which enforces single use and a 30-second lifetime from challenge creation.
         *
         * @throws IllegalArgumentException if the fields violate these encoding rules or the
         * complete proof would exceed 8 KiB with the current client key.
         */
        public suspend fun prove(serviceFields: JsonObject): ProofResult = client.prove(this, serviceFields)
    }

    /** Issuance or admission was denied. Wait for a new explicit request. */
    public data object Denied : TokenResult

    /**
     * Defer this request without starting a retry loop. Use [recoveryHint] for localized
     * guidance on explicit requests. Keep prefetch silent.
     *
     * [playErrorCode] is for diagnostics only. It is null unless the final attempt failed
     * with a `StandardIntegrityException`.
     *
     * ### Google Play remediation dialogs
     *
     * This client shows no dialogs and exposes neither the original remediable exception
     * required for a client error nor the Play token response required for a verdict issue.
     * A numeric code alone cannot launch a dialog.
     *
     * If you add [Play remediation dialogs](https://developer.android.com/google/play/integrity/remediation),
     * show at most one per response in a foreground Activity after a user action. A dialog result
     * never grants access. To verify a fix, prepare the provider again and request fresh evidence.
     */
    public class Unavailable internal constructor(
        public val recoveryHint: RecoveryHint,
        public val playErrorCode: Int?,
    ) : TokenResult

    /**
     * The client could not prepare its key pair or sign the request. Replacing the key pair
     * during issuance can also return this result. Wait for a new explicit request.
     * For persistent failures, see [Verifier.replaceClientKeyPair].
     */
    public data object SigningUnavailable : TokenResult
}

/**
 * User guidance for [TokenResult.Unavailable]. Only this client schedules automatic retries.
 *
 * Each issuance can retry up to three times after 5, 10 and 20 seconds, including provider
 * recovery. Every POST uses a fresh request ID, Play token and signature. After the last
 * failure, wait for a new request. Never retry Keystore failures or proofs automatically.
 *
 * ### Play Integrity Standard errors
 *
 * | Code and cause | Guidance | Eligible for retry |
 * | --- | --- | --- |
 * | -1 API unavailable, -9 Store binding failed, -14 Store outdated | UpdatePlayStore | No |
 * | -2 official Store missing or disabled | InstallPlayStore | No |
 * | -3 network unavailable | CheckNetwork | Yes |
 * | -6 Play services missing, disabled or outdated | InstallPlayServices | No |
 * | -15 Play services outdated | UpdatePlayServices | No |
 * | -8 throttled, -12 Google server error, -18 transient client error, -100 internal error | TryLater | Yes |
 * | -19 invalid provider | TryLater | Once per issuance, with a new provider |
 * | -5 app missing, -7 UID mismatch, -16 invalid project, -17 hash too long | None | No |
 * | Unknown code or unexpected 0 (normally success) | None | No |
 *
 * Suggest enabling or installing missing components. For -6, also suggest updating.
 * Show a generic failure message for [RecoveryHint.None].
 *
 * ### Failures without a Play code
 *
 * | Cause | Guidance | Eligible for retry |
 * | --- | --- | --- |
 * | SDK task cancellation, Play `RemoteException`, preparation (60 s) or token request (30 s) timeout | TryLater | Yes |
 * | At least 100 s between the Play token request and the POST | TryLater | Yes |
 * | HTTP 429 or 5xx | TryLater | Yes |
 * | Transient POST I/O, `SSLProtocolException` or timeout (20 s) before a response or while reading HTTP 200 | TryLater | Yes |
 * | Token expired or invalidated before delivery, credential received for a retired key | TryLater | No |
 * | Failure reading HTTP 403, certificate or hostname verification failure, HTTP `ProtocolException`, other HTTP error, malformed reply or unexpected exception | None | No |
 *
 * A Play task may continue after timeout. The timer can fire late after deep sleep.
 * The client ignores late results, including failures.
 *
 * A valid HTTP 403 `denied` returns [TokenResult.Denied]. Signing failures use
 * [TokenResult.SigningUnavailable] or [ProofResult.SigningUnavailable].
 *
 * See [Google's error guide](https://developer.android.com/google/play/integrity/error-codes)
 * and [Standard error codes](https://developer.android.com/google/play/integrity/reference/com/google/android/play/core/integrity/model/StandardIntegrityErrorCode).
 */
public enum class RecoveryHint {
    CheckNetwork, InstallPlayStore, UpdatePlayStore,
    InstallPlayServices, UpdatePlayServices, TryLater, None,
}
