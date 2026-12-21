package io.screenstream.vnc.access

import android.os.Build
import android.security.KeyStoreException
import android.security.keystore.BackendBusyException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.UserNotAuthenticatedException
import androidx.annotation.WorkerThread
import java.math.BigInteger
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.SignatureException
import java.security.UnrecoverableKeyException
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.days

/**
 * Each loaded identity owns its TLS session cache, even when reloading the same certificate.
 * [retire] permanently blocks new handshakes without closing established sessions.
 */
internal class VncTlsIdentity private constructor(
    private val keyManager: ServerKeyManager,
    private val onUnavailable: (VncTlsIdentity, Unavailable) -> Unit,
) {
    sealed interface LoadResult
    class Loaded(
        val identity: VncTlsIdentity,
        val renewed: Boolean = false,
        val renewalFailure: Unavailable? = null,
    ) : LoadResult

    sealed class Loss {
        data object Missing : Loss()
        data object Invalidated : Loss()
        data object Corrupted : Loss()
        internal data class InvalidSelfSignature(val fingerprint: String) : Loss()
    }

    enum class Retry { Backoff, Connectivity, Unlock, Stop }
    class Unavailable(
        val loss: Loss? = null,
        val retry: Retry = Retry.Backoff,
        val minimumDelayMillis: Long = 0L,
        val cause: Exception? = null,
        val generating: Boolean = false,
        val transientBackoff: Boolean = false,
    ) : LoadResult

    private val sslContext = SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager), null, null) }
    val certificate: CertificateDetails = CertificateDetails.from(keyManager.leaf)

    // A pending handshake must never regain admission, even if the same key recovers immediately.
    private val retired = AtomicBoolean()
    val available: Boolean get() = !retired.get()

    fun retire() {
        retired.set(true)
    }

    /** A resumed TLS session may not have signed anything. Prove the fresh handle before admission. */
    @WorkerThread
    fun verifyCurrentKey(): Boolean = checkKey(proveSigning = true)

    @Synchronized
    private fun checkKey(proveSigning: Boolean): Boolean {
        if (!available) return false
        val failure = try {
            val entry = readEntry()
            when {
                entry == null -> Unavailable(loss = Loss.Missing)
                entry.certificate != keyManager.leaf -> Unavailable()
                else -> {
                    if (proveSigning) keyManager.verifySigningKey(entry.privateKey)
                    return available
                }
            }
        } catch (error: Exception) {
            // Only a full load may classify a provider exception as permanent key loss.
            if (error is CancellationException) Unavailable() else classifyKeyFailure(error, allowLoss = false)
        }
        reportUnavailable(failure)
        return false
    }

    /** Peer alerts and malformed records must not retire the identity for other connections. */
    fun onTlsFailure(error: Exception) {
        if (!available || error is CancellationException) return
        val local = causeChain(error).any { cause ->
            cause is KeyPermanentlyInvalidatedException || cause is UserNotAuthenticatedException ||
                    cause is java.security.KeyStoreException || cause is UnrecoverableKeyException ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cause is BackendBusyException) ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && cause is KeyStoreException)
        }
        if (local) reportUnavailable(classifyKeyFailure(error, allowLoss = false))
    }

    private fun reportUnavailable(failure: Unavailable) {
        if (retired.compareAndSet(false, true)) onUnavailable(this, failure)
    }

    /**
     * Offer supported TLS 1.3 and 1.2 versions in one negotiation. Never retry a failed handshake at a lower version.
     *
     * @throws IllegalStateException if the key is unavailable or the provider
     * supports neither version. A failed key check also retires this identity.
     */
    @WorkerThread
    fun newEngine(): SSLEngine {
        check(checkKey(proveSigning = false))
        return sslContext.createSSLEngine().apply {
            useClientMode = false
            val supported = supportedProtocols
            val allowed = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }
            check(allowed.isNotEmpty())
            enabledProtocols = allowed.toTypedArray()
        }
    }

    private fun matchesReplacement(previous: CertificateDetails?, generated: KeyPair?, serialOnThrow: BigInteger?): Boolean {
        if (previous != null && (certificate.fingerprint == previous.fingerprint || certificate.publicKeyPin == previous.publicKeyPin)) {
            return false
        }
        // Only a throw from generateKeyPair leaves us with just the requested random serial.
        if (generated == null) return serialOnThrow != null && keyManager.leaf.serialNumber == serialOnThrow
        val encoded = generated.public.encoded ?: return false
        return keyManager.leaf.publicKey.encoded.contentEquals(encoded)
    }

    private class ServerKeyManager private constructor(entry: KeyStore.PrivateKeyEntry) : X509ExtendedKeyManager() {
        val leaf = entry.certificate as X509Certificate
        private val privateKey = entry.privateKey

        init {
            check(leaf.subjectX500Principal == SUBJECT && leaf.issuerX500Principal == SUBJECT)
            val publicKey = leaf.publicKey as ECPublicKey
            check(publicKey.params.curve.field.fieldSize == 256)
        }

        private fun hasValidSelfSignature(): Boolean {
            // Legacy Keystore can persist an empty DER sequence when self-signing fails.
            val signature = leaf.signature
            if (signature.contentEquals(byteArrayOf(0x30, 0x00))) return false
            try {
                leaf.verify(leaf.publicKey)
                return true
            } catch (failure: GeneralSecurityException) {
                // Android providers report a mismatched signature with either exception.
                // Only a separate negative verification confirms it.
                if (failure !is SignatureException && failure !is CertificateException) throw failure
                if (failure.cause != null) throw failure
                val matches = Signature.getInstance(leaf.sigAlgName).run {
                    initVerify(leaf.publicKey)
                    update(leaf.tbsCertificate)
                    verify(signature)
                }
                if (matches) throw failure
                return false
            }
        }

        fun verifySigningKey(signingKey: PrivateKey) {
            // Conscrypt signs an already computed digest using the non-exportable EC handle.
            val message = leaf.encoded
            val proof = Signature.getInstance("NONEwithECDSA").run {
                initSign(signingKey)
                update(MessageDigest.getInstance("SHA-256").digest(message))
                sign()
            }
            val verified = Signature.getInstance("SHA256withECDSA").run {
                initVerify(leaf.publicKey)
                update(message)
                verify(proof)
            }
            check(verified)
        }

        private fun serverAlias(keyType: String?, issuers: Array<out Principal>?): String? =
            if (keyType == KeyProperties.KEY_ALGORITHM_EC && (issuers.isNullOrEmpty() || issuers.any { it == SUBJECT })) {
                ALIAS
            } else {
                null
            }

        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
            serverAlias(keyType, issuers)

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
            serverAlias(keyType, issuers)

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            serverAlias(keyType, issuers)?.let { arrayOf(it) }

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? = if (alias == ALIAS) arrayOf(leaf) else null

        override fun getPrivateKey(alias: String?): PrivateKey? = if (alias == ALIAS) privateKey else null

        override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        companion object {
            /** Only a confirmed invalid self-signature returns null. Provider errors propagate. */
            fun createVerified(entry: KeyStore.PrivateKeyEntry): ServerKeyManager? {
                val manager = ServerKeyManager(entry)
                if (!manager.hasValidSelfSignature()) return null
                manager.verifySigningKey(entry.privateKey)
                return manager
            }
        }
    }

    companion object {
        private const val KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "io.screenstream.vnc.server"
        private val SUBJECT = X500Principal("CN=ScreenStream VNC")

        /**
         * Serialize loads across mode instances. Automatic replacement requires the same confirmed loss
         * under this lock. Explicit [regenerate] requests bypass loss confirmation.
         * A failed renewal can return Loaded with the original certificate.
         * Only renewed confirms explicit replacement.
         */
        @Synchronized
        @WorkerThread
        fun load(
            regenerate: Boolean,
            confirmedLoss: Loss?,
            previous: CertificateDetails? = null,
            isAdmitted: () -> Boolean,
            onUnavailable: (VncTlsIdentity, Unavailable) -> Unit,
        ): LoadResult {
            if (!isAdmitted()) return Unavailable()
            if (!regenerate) {
                val result = loadExisting(onUnavailable)
                if (confirmedLoss == null || result !is Unavailable || result.loss != confirmedLoss) return result
            }
            var attemptedSerial: BigInteger? = null
            var generationReturned = false
            var generated: KeyPair? = null
            val failure = try {
                val serial = newSerialNumber()
                val generator = prepareGenerator(serial)
                if (!isAdmitted()) return Unavailable()
                attemptedSerial = serial
                generated = generator.generateKeyPair()
                generationReturned = true
                val entry = checkNotNull(readEntry())
                val manager = checkNotNull(ServerKeyManager.createVerified(entry))
                val identity = VncTlsIdentity(manager, onUnavailable)
                check(identity.matchesReplacement(if (regenerate) previous else null, generated, serialOnThrow = null))
                return Loaded(identity, renewed = regenerate)
            } catch (error: Exception) {
                classifyKeyFailure(error, allowLoss = false, generating = true)
            }
            if (!regenerate || !isAdmitted()) return failure

            // A failed renewal may already have replaced the key. Read back the entry before
            // reporting the result. Never repeat the write.
            return when (val observed = loadExisting(onUnavailable)) {
                is Unavailable -> combineFailures(failure, observed)
                is Loaded -> {
                    val identity = observed.identity
                    if (identity.certificate == previous || (attemptedSerial == null && previous == null)) {
                        return Loaded(identity, renewalFailure = failure)
                    }
                    if (attemptedSerial == null) return failure
                    val serialOnThrow = if (generationReturned) null else attemptedSerial
                    try {
                        if (!identity.matchesReplacement(previous, generated, serialOnThrow)) return failure
                        Loaded(identity, renewed = true)
                    } catch (error: Exception) {
                        combineFailures(failure, classifyKeyFailure(error, allowLoss = false))
                    }
                }
            }
        }

        private fun combineFailures(write: Unavailable, read: Unavailable): Unavailable {
            // A transient write failure must not mask an independent failure when reading back the key.
            val primary = when {
                write.retry == Retry.Stop -> write
                read.retry == Retry.Stop -> read
                write.transientBackoff && !read.transientBackoff && read.cause != null -> read
                else -> write
            }
            return Unavailable(
                loss = read.loss,
                retry = when {
                    write.retry == Retry.Stop || read.retry == Retry.Stop -> Retry.Stop
                    read.retry != Retry.Backoff -> read.retry
                    else -> write.retry
                },
                minimumDelayMillis = maxOf(write.minimumDelayMillis, read.minimumDelayMillis),
                cause = primary.cause,
                generating = true,
                transientBackoff = primary.transientBackoff,
            )
        }

        private fun loadExisting(onUnavailable: (VncTlsIdentity, Unavailable) -> Unit): LoadResult {
            return try {
                val entry = readEntry() ?: return Unavailable(loss = Loss.Missing)
                val manager = ServerKeyManager.createVerified(entry)
                if (manager == null) {
                    // Both observations and the locked recheck must refer to the exact same certificate.
                    val fingerprint = MessageDigest.getInstance("SHA-256").digest(entry.certificate.encoded).toHexString()
                    return Unavailable(loss = Loss.InvalidSelfSignature(fingerprint))
                }
                Loaded(VncTlsIdentity(manager, onUnavailable))
            } catch (error: Exception) {
                classifyKeyFailure(error, allowLoss = true)
            }
        }

        private fun readEntry(): KeyStore.PrivateKeyEntry? {
            val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            // getEntry can turn metadata errors into null. Direct key lookup exposes more service failures.
            val key = store.getKey(ALIAS, null)
            val leaf = store.getCertificate(ALIAS)
            if (key == null && leaf == null && !store.containsAlias(ALIAS)) return null
            check(key is PrivateKey && key.algorithm == KeyProperties.KEY_ALGORITHM_EC && key.encoded == null)
            check(leaf is X509Certificate)
            return KeyStore.PrivateKeyEntry(key, arrayOf(leaf))
        }

        private fun causeChain(error: Exception): Sequence<Throwable> = generateSequence<Throwable>(error) { it.cause }.take(16)

        private fun classifyKeyFailure(error: Exception, allowLoss: Boolean, generating: Boolean = false): Unavailable {
            if (error is CancellationException) throw error
            var loss: Loss? = null
            var retry: Retry? = null
            var minimumDelayMillis = 0L
            for (cause in causeChain(error)) {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cause is BackendBusyException -> {
                        minimumDelayMillis = maxOf(minimumDelayMillis, cause.backOffHintMillis)
                        if (retry == null) retry = Retry.Backoff
                    }

                    cause is UserNotAuthenticatedException -> retry = Retry.Unlock
                    cause is KeyPermanentlyInvalidatedException -> loss = Loss.Invalidated
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && cause is KeyStoreException -> when {
                        cause.requiresUserAuthentication() -> retry = Retry.Unlock
                        cause.isTransientFailure -> retry = when (cause.retryPolicy) {
                            KeyStoreException.RETRY_WITH_EXPONENTIAL_BACKOFF -> Retry.Backoff
                            KeyStoreException.RETRY_WHEN_CONNECTIVITY_AVAILABLE -> Retry.Connectivity
                            // Includes RETRY_AFTER_NEXT_REBOOT on Android 14 and newer.
                            else -> Retry.Stop
                        }
                        // A disconnected service may report a permanent system error. Only retry reads.
                        !generating && cause.numericErrorCode == KeyStoreException.ERROR_INTERNAL_SYSTEM_ERROR -> retry = Retry.Backoff
                        cause.isSystemError -> retry = Retry.Stop
                        cause.numericErrorCode == KeyStoreException.ERROR_KEY_DOES_NOT_EXIST -> loss = Loss.Missing
                        cause.numericErrorCode == KeyStoreException.ERROR_KEY_CORRUPTED -> loss = Loss.Corrupted
                        else -> retry = Retry.Stop
                    }
                }
            }
            // A retry signal in the inspected causes makes apparent key loss inconclusive.
            return Unavailable(
                loss = loss.takeIf { allowLoss && retry == null },
                retry = retry ?: Retry.Backoff,
                minimumDelayMillis = minimumDelayMillis,
                cause = error,
                generating = generating,
                transientBackoff = retry == Retry.Backoff,
            )
        }

        private fun newSerialNumber(): BigInteger {
            val random = SecureRandom()
            var serialNumber: BigInteger
            do {
                serialNumber = BigInteger(1, ByteArray(16).also(random::nextBytes))
            } while (serialNumber.signum() == 0)
            return serialNumber
        }

        private fun prepareGenerator(serialNumber: BigInteger): KeyPairGenerator {
            val notBeforeMillis = System.currentTimeMillis() - 1.days.inWholeMilliseconds
            val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // TLS supplies its own digest. SHA-256 also permits the Keystore to self-sign.
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setCertificateSubject(SUBJECT)
                .setCertificateSerialNumber(serialNumber)
                .setCertificateNotBefore(Date(notBeforeMillis))
                .setCertificateNotAfter(Date(notBeforeMillis + 365.days.inWholeMilliseconds))
                .build()
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE)
            generator.initialize(spec)
            return generator
        }
    }
}
