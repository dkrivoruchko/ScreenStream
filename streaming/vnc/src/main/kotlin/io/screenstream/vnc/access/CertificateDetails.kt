package io.screenstream.vnc.access

import android.util.Base64
import java.security.MessageDigest
import java.security.cert.X509Certificate

/**
 * Value equality keeps established viewers connected when only the Keystore handle changes.
 * The fingerprint covers the certificate and the pin covers its encoded public key.
 */
internal data class CertificateDetails(
    val notBeforeMillis: Long,
    val notAfterMillis: Long,
    val fingerprint: String,
    val publicKeyPin: String,
    val pem: String,
) {
    companion object {
        fun from(certificate: X509Certificate): CertificateDetails {
            val der = certificate.encoded
            val sha256 = MessageDigest.getInstance("SHA-256")
            val fingerprint = sha256.digest(der).toHexString(HexFormat {
                upperCase = true
                bytes.byteSeparator = ":"
            })
            val pin = Base64.encodeToString(sha256.digest(certificate.publicKey.encoded), Base64.NO_WRAP)
            val pemBody = Base64.encodeToString(der, Base64.NO_WRAP).chunked(64).joinToString("\n")
            return CertificateDetails(
                notBeforeMillis = certificate.notBefore.time,
                notAfterMillis = certificate.notAfter.time,
                fingerprint = fingerprint,
                publicKeyPin = "sha256/$pin",
                pem = "-----BEGIN CERTIFICATE-----\n$pemBody\n-----END CERTIFICATE-----\n",
            )
        }
    }
}
