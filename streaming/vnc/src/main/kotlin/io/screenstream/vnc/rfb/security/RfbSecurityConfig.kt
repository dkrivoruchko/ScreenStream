package io.screenstream.vnc.rfb.security

import android.os.SystemClock
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

internal enum class RfbSecurityMode(val requiresPassword: Boolean, val usesTls: Boolean) {
    None(requiresPassword = false, usesTls = false),
    VncAuth(requiresPassword = true, usesTls = false),
    X509None(requiresPassword = false, usesTls = true),
    X509Vnc(requiresPassword = true, usesTls = true),
}

internal class RfbSecurityConfig(
    val mode: RfbSecurityMode,
    password: String? = null,
    val tlsIdentity: RfbTlsIdentity? = null,
    wrongPasswordBlockMinutes: Int? = null,
) {
    private val vncChallengeKey: SecretKeySpec?

    init {
        require((tlsIdentity != null) == mode.usesTls) { "The selected VNC security mode requires a matching TLS configuration" }
        require((password != null) == mode.requiresPassword) { "The selected VNC security mode requires a matching password configuration" }
        vncChallengeKey = password?.let {
            require(VncPassword.isValid(it)) {
                "A VNC password must contain 1 to 8 printable ASCII characters"
            }
            // VNC uses reversed bit order within each DES key byte.
            val bytes = ByteArray(8)
            for (index in it.indices) bytes[index] = (Integer.reverse(it[index].code) ushr 24).toByte()
            SecretKeySpec(bytes, "DES").also { bytes.fill(0) }
        }
    }

    private val passwordAttempts = wrongPasswordBlockMinutes?.takeIf { mode.requiresPassword }?.let {
        VncPasswordAttempts(TimeUnit.MINUTES.toMillis(it.toLong()))
    }

    fun verifyVncChallengeResponse(peer: InetAddress, challenge: ByteArray, response: ByteArray): Boolean {
        val matches = { matchesVncChallengeResponse(challenge, response) }
        return passwordAttempts?.verify(peer, matches) ?: matches()
    }

    private fun matchesVncChallengeResponse(challenge: ByteArray, response: ByteArray): Boolean {
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, checkNotNull(vncChallengeKey))
        return MessageDigest.isEqual(cipher.doFinal(challenge), response)
    }
}

/** One attempt table for all bindings using the same listener security configuration. */
private class VncPasswordAttempts(private val blockMillis: Long) {
    init {
        require(blockMillis > 0) { "Block duration must be positive" }
    }

    private val byPeer = HashMap<InetAddress, Attempts>()

    @Synchronized
    fun verify(peer: InetAddress, matches: () -> Boolean): Boolean {
        val nowMillis = SystemClock.elapsedRealtime()
        byPeer.values.removeAll { nowMillis >= it.expiresAtMillis }
        val previous = byPeer[peer]
        if (previous?.wrongCount == MAX_WRONG_PASSWORDS) return false
        if (previous == null && byPeer.size >= MAX_PEERS) return false

        if (matches()) {
            byPeer.remove(peer)
            return true
        }

        val wrongCount = (previous?.wrongCount ?: 0) + 1
        val lifetimeMillis = if (wrongCount == MAX_WRONG_PASSWORDS) blockMillis else ATTEMPT_IDLE_MILLIS
        val expiresAtMillis = minOf(nowMillis, Long.MAX_VALUE - lifetimeMillis) + lifetimeMillis
        byPeer[peer] = Attempts(wrongCount, expiresAtMillis)
        return false
    }

    private class Attempts(val wrongCount: Int, val expiresAtMillis: Long)

    private companion object {
        const val MAX_WRONG_PASSWORDS = 5
        const val MAX_PEERS = 1_024
        const val ATTEMPT_IDLE_MILLIS = 15 * 60_000L
    }
}
