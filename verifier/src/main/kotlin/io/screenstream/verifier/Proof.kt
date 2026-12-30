package io.screenstream.verifier

public sealed interface ProofResult {
    /**
     * Send once to the authenticated service over HTTPS without early data. Use [jwt]
     * as `credential`, the original [publicKeyJson] object bytes as `key` and [proof] as
     * the compact proof. Keep the entire package, including its envelope, within 24 KiB.
     * Keep these values out of logs, URLs and persistent storage. Never use the client
     * public key or its thumbprint for tracking or analytics.
     *
     * Report verifier rejections on the instance you sent. Report nothing for a grant,
     * a local challenge or field check failure, a refusal under the service's own rules
     * or an unavailable decision.
     */
    public class Signed internal constructor(
        private val token: TokenResult.VerificationToken,
        public val proof: String,
    ) : ProofResult {
        public val jwt: String get() = token.jwt
        public val publicKeyJson: String get() = token.publicKey.json

        /**
         * Discards only the token reported expired or revoked. On the next service request,
         * call [Verifier.acquireToken] before requesting a fresh challenge.
         */
        public fun reportTokenExpiredOrRevoked() {
            token.client.recordTokenRejection(token, verifierDenied = false)
        }

        /**
         * Discards this token after the verifier denies admission. If this is the latest
         * token for the current key, prefetch cannot start a new request until issuance
         * succeeds. Never retry a denial automatically.
         */
        public fun reportVerifierDenial() {
            token.client.recordTokenRejection(token, verifierDenied = true)
        }
    }

    /**
     * The token expired, was rejected or belongs to a retired client key pair.
     * Acquire a token on the next service request.
     */
    public data object StaleToken : ProofResult

    /** The client could not sign the proof. Defer the request. Never send it unsigned. */
    public data object SigningUnavailable : ProofResult
}
