package io.screenstream.verifier.internal

import java.math.BigInteger
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp

internal class ClientPublicKey private constructor(
    val joseAlgorithm: String,
    val jcaSignatureAlgorithm: String,
    val json: String,
    spki: ByteArray,
) {
    companion object {
        // These SPKI prefixes fix the algorithm, lengths and unused bit count.
        // The P-256 prefix also includes the curve identifier and uncompressed point marker.
        private val p256SpkiPrefix = "3059301306072a8648ce3d020106082a8648ce3d03010703420004".hexToByteArray()
        private val mlDsa65SpkiPrefix = "308207b2300b0609608648016503040312038207a100".hexToByteArray()

        fun from(key: PublicKey): ClientPublicKey = when (key) {
            is ECPublicKey -> es256(key)
            else -> mlDsa65(key.encoded)
        }

        private fun es256(key: ECPublicKey): ClientPublicKey {
            val spki = key.encoded
            require((spki.size == (p256SpkiPrefix.size + 64)) && spki.startsWithBytes(p256SpkiPrefix))
            val xBytes = spki.copyOfRange(p256SpkiPrefix.size, p256SpkiPrefix.size + 32)
            val yBytes = spki.copyOfRange(p256SpkiPrefix.size + 32, spki.size)
            val curve = key.params.curve
            val p = (curve.field as ECFieldFp).p
            val x = BigInteger(1, xBytes)
            val y = BigInteger(1, yBytes)
            require((x < p) && (y < p) && (y.pow(2).mod(p) == (x.pow(3) + (curve.a * x) + curve.b).mod(p)))
            val json = """{"crv":"P-256","kty":"EC","x":"${base64Url.encode(xBytes)}","y":"${base64Url.encode(yBytes)}"}"""
            return ClientPublicKey("ES256", "SHA256withECDSA", json, spki)
        }

        private fun mlDsa65(spki: ByteArray): ClientPublicKey {
            require((spki.size == (mlDsa65SpkiPrefix.size + 1952)) && spki.startsWithBytes(mlDsa65SpkiPrefix))
            val pub = base64Url.encode(spki, startIndex = mlDsa65SpkiPrefix.size)
            val json = """{"alg":"ML-DSA-65","kty":"AKP","pub":"$pub"}"""
            return ClientPublicKey("ML-DSA-65", "ML-DSA-65", json, spki)
        }

        private fun ByteArray.startsWithBytes(prefix: ByteArray): Boolean = prefix.indices.all { this[it] == prefix[it] }
    }

    // A fresh Keystore read can reuse the validated JSON and thumbprint only for the exact same SPKI.
    private val encodedKey = spki.copyOf()
    val thumbprint = json.encodeToByteArray().base64UrlDigest("SHA-256")
    private val signatureBytes = if (joseAlgorithm == "ES256") 64 else 3309
    val encodedSignatureLength = (signatureBytes * 4 + 2) / 3

    init {
        require(json.length <= 4096)
    }

    fun matchesEncodingOf(key: PublicKey): Boolean =
        ((key is ECPublicKey) == (joseAlgorithm == "ES256")) && encodedKey.contentEquals(key.encoded)

    fun encodeJoseSignature(signature: ByteArray): String {
        if (joseAlgorithm == "ES256") return base64Url.encode(derToRawEs256(signature))
        check(signature.size == signatureBytes)
        return base64Url.encode(signature)
    }

    /** Converts DER to 64-byte `R || S`. Strip only a required sign byte before padding each integer. */
    private fun derToRawEs256(der: ByteArray): ByteArray {
        require(der.size in 8..72)
        require(der[0].toInt() == 0x30)
        require(der[1].toInt() == (der.size - 2))
        val raw = ByteArray(signatureBytes)
        var cursor = 2
        for (offset in intArrayOf(0, 32)) {
            require(((cursor + 2) <= der.size) && (der[cursor++].toInt() == 2))
            var size = der[cursor++].toInt()
            require(size in 1..33)
            require((cursor + size) <= der.size)
            require(der[cursor] >= 0)
            if (der[cursor].toInt() == 0) {
                require((size > 1) && (der[cursor + 1] < 0))
                cursor++
                size--
            }
            require(size <= 32)
            der.copyInto(raw, (offset + 32) - size, cursor, cursor + size)
            cursor += size
        }
        require(cursor == der.size)
        return raw
    }
}
