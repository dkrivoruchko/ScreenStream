package io.screenstream.vnc.server

import io.screenstream.capture.vnc.Viewer
import io.screenstream.vnc.access.LoginLimiter
import io.screenstream.vnc.access.PlainCredentials
import io.screenstream.vnc.access.VncChallenge
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.SecretValue
import java.net.InetAddress
import java.nio.ByteBuffer

/** [step] identifies the next action. The selector drains [reply] and any resulting ciphertext before dispatching it. */
internal class RfbHandshake(
    private val peer: InetAddress,
    private val limiter: LoginLimiter,
    private val profile: AccessProfile,
    private val password: SecretValue,
) {
    enum class Step {
        Version, SecurityType, CreateChallenge, ChallengeResponse, VeNCryptVersion, VeNCryptSubtype,
        StartTls, PlainLengths, PlainLogin, ClientInit, VerifyKey, OpenViewer, CompleteServerInit, Reject
    }

    var step: Step = Step.Version
        private set
    var reply: ByteBuffer = ByteBuffer.wrap(RFB_38_BANNER.toByteArray(Charsets.US_ASCII))
        private set

    private val securityType = if (profile == AccessProfile.VncAuth) 2 else 19
    private var usesRfb38 = false
    private var challenge: VncChallenge? = null
    private var usernameLength = 0
    private var passwordLength = 0

    /** False leaves an incomplete message in the buffer. */
    fun read(input: ByteBuffer): Boolean {
        when (step) {
            Step.Version -> {
                if (input.remaining() < RFB_38_BANNER.length) return false
                val version = String(ByteArray(RFB_38_BANNER.length).also { input.get(it) }, Charsets.US_ASCII)
                negotiateVersion(version)
            }

            Step.SecurityType -> {
                if (!input.hasRemaining()) return false
                require(input.get().toInt() == securityType)
                checkAdmission()
                if (profile == AccessProfile.VncAuth) step = Step.CreateChallenge
                else send(Step.VeNCryptVersion, byteArrayOf(0, 2))
            }

            Step.ChallengeResponse -> {
                if (input.remaining() < 16) return false
                val response = ByteArray(16).also { input.get(it) }
                securityResult(limiter.verify(peer) { checkNotNull(challenge).matches(response) })
                challenge = null
            }

            Step.VeNCryptVersion -> {
                if (input.remaining() < 2) return false
                if (input.short.toInt() != 2) send(Step.Reject, byteArrayOf(1))
                else send(Step.VeNCryptSubtype, ByteBuffer.allocate(6).put(0).put(1).putInt(X509_PLAIN_SUBTYPE).array())
            }

            Step.VeNCryptSubtype -> {
                if (input.remaining() < 4) return false
                if (input.int == X509_PLAIN_SUBTYPE) send(Step.StartTls, byteArrayOf(1))
                else send(Step.Reject, byteArrayOf(0))
            }

            Step.PlainLengths -> {
                if (input.remaining() < 8) return false
                usernameLength = input.int
                passwordLength = input.int
                if (usernameLength !in 0..MAX_LOGIN_FIELD_BYTES || passwordLength !in 0..MAX_LOGIN_FIELD_BYTES) {
                    securityResult(limiter.verify(peer) { false })
                } else {
                    step = Step.PlainLogin
                }
            }

            Step.PlainLogin -> {
                if (input.remaining() < usernameLength + passwordLength) return false
                val username = ByteArray(usernameLength).also { input.get(it) }
                val suppliedPassword = ByteArray(passwordLength).also { input.get(it) }
                try {
                    securityResult(limiter.verify(peer) { PlainCredentials(password).matches(username, suppliedPassword) })
                } finally {
                    suppliedPassword.fill(0)
                }
            }

            Step.ClientInit -> {
                if (!input.hasRemaining()) return false
                input.get() // Viewers always share the stream, so ignore the shared flag.
                step = if (profile == AccessProfile.X509Plain) Step.VerifyKey else Step.OpenViewer
            }

            else -> error("Handshake is not waiting for input")
        }
        return true
    }

    private fun negotiateVersion(version: String) {
        // RFC 6143 treats unknown versions as 3.3. Only VncAuth supports that exchange here.
        // Reject 3.7 because its security exchange is unimplemented.
        require(VERSION_PATTERN.matches(version))
        usesRfb38 = version == RFB_38_BANNER
        when {
            version == "RFB 003.007\n" -> reject("RFB 3.7 is unsupported", oneByteCode = true)
            !usesRfb38 && profile != AccessProfile.VncAuth -> reject("RFB 3.8 required", oneByteCode = false)
            !limiter.allows(peer) -> reject("Login unavailable", oneByteCode = usesRfb38)
            usesRfb38 -> send(Step.SecurityType, byteArrayOf(1, securityType.toByte()))
            else -> send(Step.CreateChallenge, ByteBuffer.allocate(4).putInt(securityType).array())
        }
    }

    /** Create the challenge on a worker so provider setup and randomness stay off the selector. */
    fun createChallenge(): VncChallenge = VncChallenge(password)

    fun sendChallenge(value: VncChallenge) {
        checkAdmission()
        challenge = value
        send(Step.ChallengeResponse, value.bytes)
    }

    fun checkAdmission() = check(limiter.allows(peer))

    fun awaitPlainLengths() {
        step = Step.PlainLengths
    }

    fun keyVerified() {
        step = Step.OpenViewer
    }

    fun serverInit(viewer: Viewer, streamName: String) {
        val encodedName = streamName.toByteArray(Charsets.UTF_8)
        val message = ByteBuffer.allocate(24 + encodedName.size)
        message.putShort(viewer.initialSize.width.toShort())
        message.putShort(viewer.initialSize.height.toShort())
        with(viewer.initialFormat) {
            message.put(bitsPerPixel.toByte())
            message.put(depth.toByte())
            message.put(if (bigEndian) 1 else 0)
            message.put(if (trueColor) 1 else 0)
            message.putShort(redMax.toShort())
            message.putShort(greenMax.toShort())
            message.putShort(blueMax.toShort())
            message.put(redShift.toByte())
            message.put(greenShift.toByte())
            message.put(blueShift.toByte())
        }
        message.position(20)
        message.putInt(encodedName.size)
        message.put(encodedName)
        send(Step.CompleteServerInit, message.array())
    }

    private fun securityResult(accepted: Boolean) {
        when {
            accepted -> send(Step.ClientInit, ByteArray(4))
            usesRfb38 -> send(Step.Reject, failure(1, "Authentication failed"))
            else -> send(Step.Reject, ByteBuffer.allocate(4).putInt(1).array())
        }
    }

    private fun reject(reason: String, oneByteCode: Boolean) {
        send(Step.Reject, failure(0, reason, oneByteCode))
    }

    private fun failure(code: Int, reason: String, oneByteCode: Boolean = false): ByteArray {
        val bytes = reason.toByteArray(Charsets.US_ASCII)
        val message = ByteBuffer.allocate((if (oneByteCode) 1 else 4) + 4 + bytes.size)
        if (oneByteCode) message.put(code.toByte()) else message.putInt(code)
        return message.putInt(bytes.size).put(bytes).array()
    }

    private fun send(next: Step, bytes: ByteArray) {
        reply = ByteBuffer.wrap(bytes)
        step = next
    }

    private companion object {
        const val RFB_38_BANNER = "RFB 003.008\n"
        val VERSION_PATTERN = Regex("RFB [0-9]{3}\\.[0-9]{3}\n")
        const val X509_PLAIN_SUBTYPE = 262
        const val MAX_LOGIN_FIELD_BYTES = 1024
    }
}
