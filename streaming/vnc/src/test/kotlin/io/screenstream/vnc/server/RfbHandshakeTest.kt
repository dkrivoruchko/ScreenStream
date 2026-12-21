package io.screenstream.vnc.server

import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.vnc.access.LoginLimiter
import io.screenstream.vnc.server.RfbHandshake.Step
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.SecretValue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class RfbHandshakeTest {
    private val version38 = "RFB 003.008\n".encodeToByteArray()
    private val authenticationFailed = wire("00000001 00000015") + "Authentication failed".encodeToByteArray()

    @Test
    fun vncAuthAcceptsBothLegacyAndNegotiatedChallenges() {
        for (minor in listOf("003", "006", "008")) {
            val handshake = start(AccessProfile.VncAuth)
            val response = handshake.answerChallenge(minor)
            handshake.receive(response, Step.ClientInit, wire("00000000"))
            handshake.receive(wire("00"), Step.OpenViewer)
        }
    }

    @Test
    fun onlyRfb38ReceivesAReasonForAnIncorrectChallengeResponse() {
        for (minor in listOf("003", "006", "008")) {
            val handshake = start(AccessProfile.VncAuth)
            val response = handshake.answerChallenge(minor)
            response[15] = (response[15].toInt() xor 1).toByte()
            handshake.receive(response, Step.Reject, if (minor == "008") authenticationFailed else wire("00000001"))
        }
    }

    @Test
    fun unsupportedVersionsReceiveAReasonInTheirOwnSecurityFormat() {
        val unsupported = wire("00 00000016") + "RFB 3.7 is unsupported".encodeToByteArray()
        for (profile in AccessProfile.entries) {
            start(profile).receive("RFB 003.007\n".encodeToByteArray(), Step.Reject, unsupported)
        }
        val requires38 = wire("00000000 00000010") + "RFB 3.8 required".encodeToByteArray()
        start(AccessProfile.X509Plain).receive("RFB 003.003\n".encodeToByteArray(), Step.Reject, requires38)
    }

    @Test
    fun malformedVersionOrUnofferedSecurityTypeCannotStartAuthentication() {
        val malformed = start(AccessProfile.VncAuth)
        assertFailsWith<IllegalArgumentException> { malformed.read(ByteBuffer.wrap("RFB 003.00X\n".encodeToByteArray())) }
        assertEquals(Step.Version, malformed.step)
        assertFalse(malformed.reply.hasRemaining())

        for (profile in AccessProfile.entries) {
            val handshake = start(profile)
            val vncAuth = profile == AccessProfile.VncAuth
            handshake.receive(version38, Step.SecurityType, if (vncAuth) wire("01 02") else wire("01 13"))
            val otherType = if (vncAuth) wire("13") else wire("02")
            assertFailsWith<IllegalArgumentException> { handshake.read(ByteBuffer.wrap(otherType)) }
            assertEquals(Step.SecurityType, handshake.step)
            assertFalse(handshake.reply.hasRemaining())
        }
    }

    @Test
    fun veNCryptUsesDifferentRejectionBytesForVersionAndSubtype() {
        veNCrypt().receive(wire("0001"), Step.Reject, wire("01"))
        val handshake = veNCrypt()
        handshake.receive(wire("0002"), Step.VeNCryptSubtype, wire("00 01 00000106"))
        handshake.receive(wire("00000105"), Step.Reject, wire("00"))
    }

    @Test
    fun plainLoginRequiresKeyVerificationBeforeOpeningAViewer() {
        for (shared in listOf(0, 1)) {
            val handshake = plainLogin()
            handshake.receive(wire("0000000c 00000008"), Step.PlainLogin)
            handshake.receive("screenstreamAbcd1234".encodeToByteArray(), Step.ClientInit, wire("00000000"))
            handshake.receive(byteArrayOf(shared.toByte()), Step.VerifyKey)
            handshake.keyVerified()
            assertEquals(Step.OpenViewer, handshake.step)
            assertFalse(handshake.reply.hasRemaining())
        }
    }

    @Test
    fun serverInitUsesTheInitialPixelFormatAndUtf8NameLength() {
        val handshake = start(AccessProfile.VncAuth)
        handshake.receive(handshake.answerChallenge(), Step.ClientInit, wire("00000000"))
        handshake.receive(wire("01"), Step.OpenViewer)
        val logo = VncLogo(1, 1, intArrayOf(0), 0xff000000.toInt())
        VncEncoder(1, logo).use { encoder ->
            encoder.openViewer(FramebufferSize(0x8123, 2)) {}.use { viewer ->
                handshake.serverInit(viewer, "Aé")
            }
        }
        assertEquals(Step.CompleteServerInit, handshake.step)
        assertContentEquals(
            wire("8123 0002 20 18 00 01 00ff 00ff 00ff 00 08 10 000000 00000003 41c3a9"),
            handshake.drainReply(),
        )
    }

    @Test
    fun wrongOrEmptyPlainCredentialsLeaveClientInitUnread() {
        val wrong = plainLogin()
        wrong.receive(wire("0000000c 00000008"), Step.PlainLogin)
        wrong.receive("screenstreamAbcd1235".encodeToByteArray(), Step.Reject, authenticationFailed)

        val empty = plainLogin()
        empty.receive(ByteArray(8), Step.PlainLogin)
        empty.receive(byteArrayOf(), Step.Reject, authenticationFailed)
    }

    @Test
    fun eachPlainFieldIsLimitedBeforeReadingThePayload() {
        for (length in listOf(0, 1024, 1025, -1)) {
            for ((username, password) in listOf(length to 8, 12 to length)) {
                val lengths = ByteBuffer.allocate(8).putInt(username).putInt(password).array()
                val handshake = plainLogin()
                if (length == 0 || length == 1024) {
                    handshake.receive(lengths, Step.PlainLogin)
                    handshake.receive(ByteArray(username + password), Step.Reject, authenticationFailed)
                } else {
                    handshake.receive(lengths, Step.Reject, authenticationFailed)
                }
            }
        }
    }

    @Test
    fun blockedPeerIsRefusedBeforeSecurityNegotiation() {
        val limiter = LoginLimiter()
        repeat(5) { limiter.verify(InetAddress.getLoopbackAddress()) { false } }
        val reason = wire("00000011") + "Login unavailable".encodeToByteArray()
        start(AccessProfile.VncAuth, limiter).receive(version38, Step.Reject, wire("00") + reason)
        start(AccessProfile.VncAuth, limiter).receive("RFB 003.003\n".encodeToByteArray(), Step.Reject, wire("00000000") + reason)
    }

    @Test
    fun blockedPeerCannotContinueAnAlreadyStartedHandshake() {
        val limiter = LoginLimiter()
        val choosing = start(AccessProfile.VncAuth, limiter)
        choosing.receive(version38, Step.SecurityType, wire("01 02"))
        val challenged = start(AccessProfile.VncAuth, limiter)
        val correct = challenged.answerChallenge()

        // Invalid Plain lengths consume the same peer's login attempts across both profiles.
        repeat(5) { plainLogin(limiter).receive(wire("00000401 00000008"), Step.Reject, authenticationFailed) }

        assertFailsWith<IllegalStateException> { choosing.read(ByteBuffer.wrap(wire("02"))) }
        assertFalse(choosing.reply.hasRemaining())
        challenged.receive(correct, Step.Reject, authenticationFailed)
    }

    private fun wire(hex: String): ByteArray = hex.replace(" ", "").hexToByteArray()

    private fun start(profile: AccessProfile, limiter: LoginLimiter = LoginLimiter()): RfbHandshake {
        val handshake = RfbHandshake(InetAddress.getLoopbackAddress(), limiter, profile, SecretValue("Abcd1234"))
        assertEquals(Step.Version, handshake.step)
        assertContentEquals(version38, handshake.drainReply())
        return handshake
    }

    private fun RfbHandshake.answerChallenge(minor: String = "008"): ByteArray {
        if (minor == "008") {
            receive(version38, Step.SecurityType, wire("01 02"))
            receive(wire("02"), Step.CreateChallenge)
        } else {
            receive("RFB 003.$minor\n".encodeToByteArray(), Step.CreateChallenge, wire("00000002"))
        }
        sendChallenge(createChallenge())
        assertEquals(Step.ChallengeResponse, step)
        val challenge = drainReply()
        assertEquals(16, challenge.size)
        // Independent client fixture for Abcd1234 with RFB's bit order within each key byte.
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wire("82 46 c6 26 8c 4c cc 2c"), "DES"))
        return cipher.doFinal(challenge)
    }

    private fun veNCrypt(limiter: LoginLimiter = LoginLimiter()): RfbHandshake {
        val handshake = start(AccessProfile.X509Plain, limiter)
        handshake.receive(version38, Step.SecurityType, wire("01 13"))
        handshake.receive(wire("13"), Step.VeNCryptVersion, wire("0002"))
        return handshake
    }

    private fun plainLogin(limiter: LoginLimiter = LoginLimiter()): RfbHandshake {
        val handshake = veNCrypt(limiter)
        handshake.receive(wire("0002"), Step.VeNCryptSubtype, wire("00 01 00000106"))
        handshake.receive(wire("00000106"), Step.StartTls, wire("01"), suffix = wire("16 0303 0001"))
        // The transport takes the unread suffix and eventually supplies decrypted login data.
        handshake.awaitPlainLengths()
        assertEquals(Step.PlainLengths, handshake.step)
        return handshake
    }

    private fun RfbHandshake.receive(
        message: ByteArray,
        next: Step,
        response: ByteArray = byteArrayOf(),
        suffix: ByteArray = wire("01 ff"),
    ) {
        val start = step
        val input = ByteBuffer.wrap(byteArrayOf(0) + message + suffix)
        input.position(1)
        for (count in message.indices) {
            input.limit(1 + count)
            assertFalse(read(input), "$start accepted $count of ${message.size} bytes")
            assertEquals(1, input.position())
            assertEquals(start, step)
            assertFalse(reply.hasRemaining())
        }
        input.limit(input.capacity())
        assertTrue(read(input))
        assertEquals(next, step)
        assertEquals(1 + message.size, input.position())
        assertContentEquals(suffix, ByteArray(input.remaining()).also { input.get(it) })
        assertContentEquals(response, drainReply())
    }

    private fun RfbHandshake.drainReply(): ByteArray = ByteArray(reply.remaining()).also { reply.get(it) }
}
