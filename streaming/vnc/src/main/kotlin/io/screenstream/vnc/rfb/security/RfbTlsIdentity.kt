package io.screenstream.vnc.rfb.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.screenstream.vnc.rfb.abortTcpConnection
import io.screenstream.vnc.rfb.closeQuietly
import java.math.BigInteger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

internal class RfbTlsIdentity private constructor(
    certificate: X509Certificate,
    private val socketFactory: SSLSocketFactory,
) {
    private val certificateDer = certificate.encoded

    val certificateFingerprintSha256: String = MessageDigest.getInstance("SHA-256").digest(certificateDer).joinToString(":") {
        val value = it.toInt() and 0xff
        "${HEX_DIGITS[value ushr 4]}${HEX_DIGITS[value and 0x0f]}"
    }

    val publicKeyPinSha256: String = Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded),
        Base64.NO_WRAP,
    )

    val certificatePem: String = buildString {
        appendLine("-----BEGIN CERTIFICATE-----")
        Base64.encodeToString(certificateDer, Base64.NO_WRAP).chunked(64).forEach { appendLine(it) }
        appendLine("-----END CERTIFICATE-----")
    }

    fun wrapClientSocket(socket: Socket): SSLSocket {
        val securedSocket = socketFactory.createSocket(socket, socket.inetAddress.hostAddress, socket.port, true) as SSLSocket
        try {
            securedSocket.useClientMode = false
            val enabledProtocols = securedSocket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }
            check(enabledProtocols.isNotEmpty()) { "TLS 1.2 or later is unavailable" }
            securedSocket.enabledProtocols = enabledProtocols.toTypedArray()
            return securedSocket
        } catch (failure: Exception) {
            socket.abortTcpConnection()
            securedSocket.closeQuietly()
            throw failure
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"

        // Keep this alias stable so viewers can retain trust in the same certificate.
        private const val TLS_KEY_ALIAS = "io.screenstream.vnc.tls.server"
        private const val HEX_DIGITS = "0123456789ABCDEF"

        @Synchronized
        fun loadOrCreate(): RfbTlsIdentity {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(TLS_KEY_ALIAS)) generateKeyPair()

            val key = checkNotNull(keyStore.getKey(TLS_KEY_ALIAS, null) as? PrivateKey) { "VNC TLS key is unavailable" }
            val certificate = checkNotNull(keyStore.getCertificate(TLS_KEY_ALIAS) as? X509Certificate) { "VNC TLS certificate is unavailable" }
            check(certificate.subjectX500Principal == certificate.issuerX500Principal) { "VNC TLS certificate must be self-signed" }
            certificate.checkValidity()
            certificate.verify(certificate.publicKey)

            val context = SSLContext.getInstance("TLS")
            context.init(arrayOf(ServerKeyManager(key, certificate)), null, null)
            return RfbTlsIdentity(certificate, context.socketFactory)
        }

        private fun generateKeyPair() {
            val spec = KeyGenParameterSpec.Builder(TLS_KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setCertificateSubject(X500Principal("CN=ScreenStream VNC"))
                .setCertificateSerialNumber(BigInteger(159, SecureRandom()).setBit(158))
                .setDigests(
                    KeyProperties.DIGEST_NONE,
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512,
                )
                .build()
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            generator.initialize(spec)
            generator.generateKeyPair()
        }
    }

    private class ServerKeyManager(
        private val key: PrivateKey,
        private val certificate: X509Certificate,
    ) : X509ExtendedKeyManager() {
        private fun serverAlias(keyType: String?): String? = TLS_KEY_ALIAS.takeIf { keyType == key.algorithm }

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            serverAlias(keyType)?.let { arrayOf(it) }

        override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
            serverAlias(keyType)

        override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
            serverAlias(keyType)

        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseClientAlias(keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null

        override fun getPrivateKey(alias: String?): PrivateKey? = key.takeIf { alias == TLS_KEY_ALIAS }

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == TLS_KEY_ALIAS) arrayOf(certificate) else null
    }
}
