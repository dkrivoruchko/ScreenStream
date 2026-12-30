package io.screenstream.verifier.internal

import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.security.KeyStoreException
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import io.screenstream.verifier.VerifierFailure.Stage
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.NoSuchAlgorithmException
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.days

internal class SigningFailure(val stage: Stage, val code: Int?) : Exception()

/**
 * Serializes access to the client key pair. Call off the main thread.
 * Callers can sign only issuance requests and proofs.
 */
internal class ClientSigner(
    private val packageManager: PackageManager,
    private val onKeyRetired: (ClientPublicKey) -> Unit,
    private val keySlot: KeySlot,
) {
    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "io.screenstream.verifier.client"
        val androidKeySlot = KeySlot()
    }

    // All clients in the process share one Keystore entry. Each test store has its own slot.
    class KeySlot(
        val openStore: () -> Store = ::AndroidStore,
        val generate: ((String) -> KeyPair)? = null,
        val mlDsaAlgorithm: (PackageManager) -> String? = {
            if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) &&
                it.hasSystemFeature(PackageManager.FEATURE_HARDWARE_KEYSTORE, 500)
            ) KeyProperties.KEY_ALGORITHM_ML_DSA_65 else null
        },
    ) {
        val mutex = Mutex()

        @Volatile
        var state: State? = null
    }

    interface Store {
        fun read(): KeyPair?
        fun delete()
    }

    sealed interface State {
        data object ReplacementFailed : State

        // Keystore saves the alias before the trial. Only this process can identify an unused
        // ML-DSA key after a failed trial and safely replace it on confirmed incompatibility.
        class Candidate(val spki: ByteArray) : State
        class Active(val publicKey: ClientPublicKey, val recheckAtElapsedMillis: Long) : State
    }

    val currentKey: ClientPublicKey? get() = (keySlot.state as? State.Active)?.publicKey

    fun isCurrent(key: ClientPublicKey): Boolean = currentKey === key

    suspend fun ensureKey(): ClientPublicKey = withLockedPair(Stage.Key) { it.publicKey }

    suspend fun replaceClientKeyPair(): Boolean = keySlot.mutex.withLock {
        val context = currentCoroutineContext()
        context.ensureActive()
        // Retire first, even if opening the store or deleting the old entry fails.
        clearState()
        val replaced = try {
            keySlot.openStore().delete()
            ensureSigningPair(generatePreferredKeyPair())
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        } finally {
            // Only a verified pair can lift the block. Never reload a surviving old entry.
            if (keySlot.state !is State.Active) keySlot.state = State.ReplacementFailed
        }
        context.ensureActive()
        replaced
    }

    suspend fun buildSignedIssuanceBody(request: IssuanceRequest, playToken: String): ByteArray {
        // Validate Play evidence first so malformed input cannot be mistaken for a Keystore failure.
        val input = request.signingInput(playToken)
        return signWith(request.publicKey, input) { request.encodeBody(playToken, it) }
    }

    suspend fun signProof(unsignedProof: UnsignedProof): String =
        signWith(unsignedProof.publicKey, unsignedProof.signingInput, unsignedProof::toCompactJws)

    private suspend fun <T> signWith(key: ClientPublicKey, input: String, assemble: (String) -> T): T = withLockedPair(Stage.Sign) { pair ->
        check(pair.publicKey === key)
        assemble(pair.sign(input))
    }

    private suspend fun <T> withLockedPair(stage: Stage, action: (SigningPair) -> T): T = keySlot.mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (keySlot.state == State.ReplacementFailed) throw SigningFailure(stage, null)
        try {
            useStoredPair(action)
        } catch (error: Exception) {
            // Keep provider exceptions and key material out of diagnostics.
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                error.causes().filterIsInstance<KeyStoreException>().firstOrNull()?.numericErrorCode
            } else null
            throw SigningFailure(stage, code)
        }
    }

    private fun <T> useStoredPair(action: (SigningPair) -> T): T {
        var store = keySlot.openStore()
        return try {
            var pair = store.read()
            if (pair == null) {
                // Older Keystore implementations can report absence after losing the service connection.
                store = keySlot.openStore()
                pair = store.read()
            }
            if (pair == null) {
                clearState()
                pair = generatePreferredKeyPair()
            }
            action(ensureSigningPair(pair))
        } catch (error: Exception) {
            if (isPermanentLoss(error)) {
                clearState()
                store.delete()
            }
            throw error
        }
    }

    private fun ensureSigningPair(keyPair: KeyPair): SigningPair {
        val previous = keySlot.state
        if ((previous is State.Candidate) && !previous.spki.contentEquals(keyPair.public.encoded)) clearState()

        val active = (previous as? State.Active)?.takeIf { it.publicKey.matchesEncodingOf(keyPair.public) }
        val publicKey = active?.publicKey ?: ClientPublicKey.from(keyPair.public)
        if ((previous is State.Active) && (active == null)) clearState()
        val signingPair = SigningPair(keyPair, publicKey)
        if ((active != null) && (SystemClock.elapsedRealtime() < active.recheckAtElapsedMillis)) return signingPair

        val verified = verifyOrFallback(signingPair)
        keySlot.state = State.Active(verified.publicKey, SystemClock.elapsedRealtime() + 365.days.inWholeMilliseconds)
        return verified
    }

    private fun verifyOrFallback(pair: SigningPair): SigningPair {
        try {
            pair.checkTrialSignature()
            return pair
        } catch (error: Exception) {
            if ((keySlot.state !is State.Candidate) || !isUnsupported(error)) throw error
        }

        val replacement = generateP256KeyPair()
        clearState()
        val fallback = SigningPair(replacement, ClientPublicKey.from(replacement.public))
        fallback.checkTrialSignature()
        return fallback
    }

    private fun clearState() {
        val previous = keySlot.state as? State.Active
        keySlot.state = null
        previous?.let { onKeyRetired(it.publicKey) }
    }

    private class AndroidStore : Store {
        private val store = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

        override fun read(): KeyPair? {
            // A missing certificate can indicate a partial read. Never overwrite the alias on that basis.
            val privateKey = store.getKey(KEY_ALIAS, null)
            val certificate = store.getCertificate(KEY_ALIAS)
            if ((privateKey == null) && (certificate == null) && !store.containsAlias(KEY_ALIAS)) return null
            check((privateKey is PrivateKey) && (privateKey.encoded == null) && (certificate != null))
            return KeyPair(certificate.publicKey, privateKey)
        }

        override fun delete() = store.deleteEntry(KEY_ALIAS)
    }

    private fun generatePreferredKeyPair(): KeyPair {
        val algorithm = keySlot.mlDsaAlgorithm(packageManager)
        if (algorithm != null) {
            try {
                val keyPair = generate(algorithm)
                keySlot.state = keyPair.public.encoded?.let { State.Candidate(it) }
                return keyPair
            } catch (error: Exception) {
                if (!isUnsupported(error)) throw error
            }
        }
        return generateP256KeyPair()
    }

    private fun generateP256KeyPair(): KeyPair = generate(KeyProperties.KEY_ALGORITHM_EC) {
        setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        setDigests(KeyProperties.DIGEST_SHA256)
    }

    private fun generate(algorithm: String, configure: KeyGenParameterSpec.Builder.() -> Unit = {}): KeyPair {
        keySlot.generate?.let { return it(algorithm) }
        val generator = KeyPairGenerator.getInstance(algorithm, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN).apply(configure).build()
        generator.initialize(spec)
        return generator.generateKeyPair()
    }

    private class SigningPair(private val keyPair: KeyPair, val publicKey: ClientPublicKey) {
        fun sign(input: String): String = publicKey.encodeJoseSignature(signWithJca(input.encodeToByteArray()))

        fun checkTrialSignature() {
            val probe = "ssv1.key-check".encodeToByteArray()
            val trialSignature = signWithJca(probe)
            val signature = Signature.getInstance(publicKey.jcaSignatureAlgorithm)
            signature.initVerify(keyPair.public)
            signature.update(probe)
            check(signature.verify(trialSignature))
        }

        private fun signWithJca(input: ByteArray): ByteArray {
            val signature = Signature.getInstance(publicKey.jcaSignatureAlgorithm)
            signature.initSign(keyPair.private)
            signature.update(input)
            return signature.sign()
        }
    }

    private fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }.take(16)

    private fun isPermanentLoss(error: Exception): Boolean {
        val causes = error.causes()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val failures = causes.filterIsInstance<KeyStoreException>().toList()
            if (failures.any { it.isTransientFailure || it.requiresUserAuthentication() || it.isSystemError }) return false
            if (failures.any {
                    (it.numericErrorCode == KeyStoreException.ERROR_KEY_CORRUPTED) ||
                            (it.numericErrorCode == KeyStoreException.ERROR_KEY_DOES_NOT_EXIST)
                }) return true
        }
        return causes.any { it is KeyPermanentlyInvalidatedException }
    }

    private fun isUnsupported(error: Exception): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val failure = error.causes().filterIsInstance<KeyStoreException>().firstOrNull()
        return if (failure != null) {
            !failure.isTransientFailure && (failure.numericErrorCode == KeyStoreException.ERROR_UNIMPLEMENTED)
        } else {
            error is NoSuchAlgorithmException
        }
    }
}
