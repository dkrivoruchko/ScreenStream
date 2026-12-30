package info.dvkr.screenstream.webrtc.internal

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import info.dvkr.screenstream.webrtc.WebRtcEnvironment
import io.screenstream.shared.logging.Logger
import org.json.JSONObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.security.auth.x500.X500Principal

internal object JWTHelper : KoinComponent {

    private val log: Logger by inject { parametersOf(this) }

    private const val KEY_ALIAS = "ScreenStreamWebRTC"
    private const val ANDROID_KEY_STORE = "AndroidKeyStore"
    private const val BEGIN_PUBLIC_KEY = "-----BEGIN PUBLIC KEY-----"
    private const val END_PUBLIC_KEY = "-----END PUBLIC KEY-----"

    private val keyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }

    @Volatile
    private var softwareKeyPair: KeyPair? = null

    init {
        log.d("init", "Key alias: $KEY_ALIAS")
        runCatching { if (keyStore.containsAlias(KEY_ALIAS).not()) createKey() }
            .onFailure { log.e("init", "Failed to create signing key", it) }
    }

    @Throws
    @Synchronized
    internal fun createJWT(environment: WebRtcEnvironment, streamId: String): String {
        softwareKeyPair?.let { return createJWT(environment, streamId, it.public, it.private) }

        val firstAttempt = runCatching {
            createJWT(environment, streamId, getPublicKey(), getPrivateKey())
        }
        if (firstAttempt.isSuccess) return firstAttempt.getOrThrow()

        val firstCause = firstAttempt.exceptionOrNull()!!
        val aliasWasMissing = firstCause is MissingSigningKeyAliasException
        // An absent alias can use the hardware retry after failed initialization.
        if (!aliasWasMissing && !firstCause.isAndroidKeystoreFailure()) throw firstCause

        log.w("createJWT", "AndroidKeyStore failed. Retrying with key reset.", firstCause)

        val secondAttempt = runCatching {
            val aliasExists = keyStore.containsAlias(KEY_ALIAS)
            if (!aliasExists || !aliasWasMissing) {
                if (aliasExists) removeKey()
                createKey()
            }
            createJWT(environment, streamId, getPublicKey(), getPrivateKey())
        }
        if (secondAttempt.isSuccess) return secondAttempt.getOrThrow()

        val secondCause = secondAttempt.exceptionOrNull()!!
        if (secondCause.isAndroidKeystoreFailure().not()) throw secondCause

        // Temporary workaround for broken device KeyMint/Keystore implementations.
        val keyPair = softwareKeyPair ?: KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC).run {
            initialize(ECGenParameterSpec("secp256r1"))
            generateKeyPair()
        }.also { softwareKeyPair = it }
        log.w("createJWT", "Using temporary software signing key after repeated AndroidKeyStore failures.", secondCause)
        return createJWT(environment, streamId, keyPair.public, keyPair.private)
    }

    private fun createJWT(environment: WebRtcEnvironment, streamId: String, publicKey: PublicKey, privateKey: PrivateKey): String {
        val headerString = JSONObject()
            .put("typ", "JWT")
            .put("alg", "ES256")
            .toString()
        val base64Header = headerString.toByteArray().toBase64UrlSafeNoPadding

        val payloadString = JSONObject()
            .put("aud", environment.signalingServerHost)
            .put("iss", environment.packageName)
            .apply { if (streamId.isNotEmpty()) put("streamId", streamId) }
            .put("pubKey", getPublicKeyAsString(publicKey))
            .toString()

        val base64Payload = payloadString.toByteArray().toBase64UrlSafeNoPadding

        val headerAndPayload = "$base64Header.$base64Payload"

        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey, SecureRandom())
            update(headerAndPayload.toByteArray())
            sign()
        }

        return "$headerAndPayload.${derSignatureToConcat(signature).toBase64UrlSafeNoPadding}"
    }

    @Throws
    internal fun createKey() {
        runCatching {
            log.d("createKey", "Key alias: $KEY_ALIAS")

            val parameterSpec = KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setCertificateSubject(X500Principal("CN=$KEY_ALIAS"))
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()

            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEY_STORE).run {
                initialize(parameterSpec)
                generateKeyPair()
            }
        }
            .onFailure {
                log.e("createKey", "Failed to create signing key", it)
            }
            .getOrThrow()
    }

    @Throws
    internal fun removeKey() {
        log.d("remove", "Key alias: $KEY_ALIAS")
        keyStore.deleteEntry(KEY_ALIAS)
    }

    private fun Throwable.isAndroidKeystoreFailure(): Boolean = generateSequence(this) { it.cause }
        .any { it is ProviderException || it.javaClass.name == "android.security.KeyStoreException" }

    private class MissingSigningKeyAliasException : IllegalStateException("Key not found, alias: $KEY_ALIAS")

    private val ByteArray.toBase64UrlSafeNoPadding
        inline get() : String = Base64.encodeToString(this, Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)

    private fun derSignatureToConcat(derSignature: ByteArray, outputLength: Int = 64): ByteArray {
        if (derSignature.size < 8 || derSignature[0].toInt() != 48) throw IllegalArgumentException("Invalid ECDSA signature format")

        val offset: Int = when {
            derSignature[1] > 0 -> 2
            derSignature[1] == 0x81.toByte() -> 3
            else -> throw IllegalArgumentException("Invalid ECDSA signature format")
        }

        val rLength = derSignature[offset + 1]
        var i: Int = rLength.toInt()
        while (i > 0 && derSignature[offset + 2 + rLength - i].toInt() == 0) i--

        val sLength = derSignature[offset + 2 + rLength + 1]
        var j: Int = sLength.toInt()
        while (j > 0 && derSignature[offset + 2 + rLength + 2 + sLength - j].toInt() == 0) j--

        var rawLen = Math.max(i, j)
        rawLen = Math.max(rawLen, outputLength / 2)

        if (derSignature[offset - 1].toInt() and 0xff != derSignature.size - offset || derSignature[offset - 1].toInt() and 0xff != 2 + rLength + 2 + sLength || derSignature[offset].toInt() != 2 || derSignature[offset + 2 + rLength].toInt() != 2) {
            throw IllegalArgumentException("Invalid ECDSA signature format")
        }

        val concatSignature = ByteArray(2 * rawLen)
        System.arraycopy(derSignature, offset + 2 + rLength - i, concatSignature, rawLen - i, i)
        System.arraycopy(derSignature, offset + 2 + rLength + 2 + sLength - j, concatSignature, 2 * rawLen - j, j)

        return concatSignature
    }

    private fun getPublicKey(): PublicKey {
        keyStore.containsAlias(KEY_ALIAS) || throw MissingSigningKeyAliasException()
        return keyStore.getCertificate(KEY_ALIAS).publicKey!!
    }

    private fun getPublicKeyAsString(publicKey: PublicKey = getPublicKey()): String {
        log.d("getPublicKeyAsString", "Alias: $KEY_ALIAS")

        return BEGIN_PUBLIC_KEY + "\n" + Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP) + "\n" + END_PUBLIC_KEY
    }

    private fun getPrivateKey(): PrivateKey {
        log.d("getPrivateKey", KEY_ALIAS)

        keyStore.containsAlias(KEY_ALIAS) || throw MissingSigningKeyAliasException()
        val key = keyStore.getKey(KEY_ALIAS, null)!!
        return key as? PrivateKey ?: throw IllegalStateException("Key is not PrivateKey, alias: $KEY_ALIAS")
    }
}
