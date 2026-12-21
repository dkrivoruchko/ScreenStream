package io.screenstream.vnc.access

import android.annotation.SuppressLint
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.AccessSettings
import io.screenstream.vnc.settings.SecretValue
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** One challenge per handshake. Construct on a worker so provider and entropy work stay off the selector. */
internal class VncChallenge(password: SecretValue) {
    val bytes: ByteArray
    private val expectedResponse: ByteArray

    init {
        require(AccessProfile.VncAuth.isValidPassword(password.value))
        bytes = ByteArray(16).also(SecureRandom()::nextBytes)
        // RFB numbers bits within each password byte in reverse order.
        val keyBytes = ByteArray(8) { index -> (Integer.reverse(password.value[index].code) ushr 24).toByte() }
        try {
            // Legacy VncAuth viewers expect two independent, unpadded DES blocks for the 16-byte challenge.
            @SuppressLint("GetInstance")
            val cipher = Cipher.getInstance("DES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "DES"))
            expectedResponse = cipher.doFinal(bytes)
        } finally {
            keyBytes.fill(0)
        }
    }

    fun matches(response: ByteArray): Boolean = MessageDigest.isEqual(expectedResponse, response)
}

/** Compare the exact wire bytes after TLS without decoding malformed input into strings. */
internal class PlainCredentials(password: SecretValue) {
    init {
        require(AccessProfile.X509Plain.isValidPassword(password.value))
    }

    private val expectedPassword = password

    fun matches(username: ByteArray, password: ByteArray): Boolean {
        val expectedPasswordBytes = expectedPassword.value.encodeToByteArray()
        return try {
            val usernameMatches = MessageDigest.isEqual(expectedUsernameBytes, username)
            val passwordMatches = MessageDigest.isEqual(expectedPasswordBytes, password)
            usernameMatches and passwordMatches
        } finally {
            expectedPasswordBytes.fill(0)
        }
    }

    private companion object {
        val expectedUsernameBytes = AccessSettings.USERNAME.encodeToByteArray()
    }
}
