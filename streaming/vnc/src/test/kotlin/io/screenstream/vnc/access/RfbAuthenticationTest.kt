package io.screenstream.vnc.access

import io.screenstream.vnc.settings.SecretValue
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class RfbAuthenticationTest {
    private val password = SecretValue("Ab3dEf7H")

    @Test
    fun vncAuthRequiresBothResponseBlocksInOrder() {
        val challenge = VncChallenge(password)
        assertEquals(16, challenge.bytes.size)
        val response = viewerResponse(challenge)
        assertTrue(challenge.matches(response))
        for (index in listOf(0, 15)) {
            val damaged = response.copyOf()
            damaged[index] = (damaged[index].toInt() xor 1).toByte()
            assertFalse(challenge.matches(damaged))
        }
        assertFalse(challenge.matches(response.copyOf(15)))
    }

    @Test
    fun vncAuthRejectsTrailingBytes() {
        val challenge = VncChallenge(password)
        val response = viewerResponse(challenge)
        assertTrue(challenge.matches(response))
        assertFalse(challenge.matches(response + 0.toByte()))
    }

    @Test
    fun responseCannotBeReplayedAgainstANewChallenge() {
        val previous = viewerResponse(VncChallenge(password))
        val next = VncChallenge(password)
        assertFalse(next.matches(previous))
        assertTrue(next.matches(viewerResponse(next)))
    }

    @Test
    fun plainLoginMatchesBothFieldsByteForByte() {
        val username = "screenstream".encodeToByteArray()
        for (value in listOf(password.value, "Ab3dEf7H9jK2mN4p")) {
            val credentials = PlainCredentials(SecretValue(value))
            val bytes = value.encodeToByteArray()
            assertTrue(credentials.matches(username, bytes))
            assertFalse(credentials.matches("Screenstream".encodeToByteArray(), bytes))
            assertFalse(credentials.matches(username, value.lowercase().encodeToByteArray()))
            for (extra in byteArrayOf(0, -1)) {
                assertFalse(credentials.matches(username + extra, bytes))
                assertFalse(credentials.matches(username, bytes + extra))
            }
            assertTrue(credentials.matches(username, bytes))
        }
    }

    private fun viewerResponse(challenge: VncChallenge): ByteArray {
        // Precomputed for Ab3dEf7H independently of the server's RFB bit conversion.
        val key = SecretKeySpec("8246cc26a266ec12".hexToByteArray(), "DES")
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.doFinal(challenge.bytes, 0, 8) + cipher.doFinal(challenge.bytes, 8, 8)
    }
}
