package io.screenstream.vnc.server

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.screenstream.vnc.access.VncTestIdentity
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

@RunWith(AndroidJUnit4::class)
internal class TlsTransportDeviceTest {
    @Test
    fun gracefulCloseDeliversPendingDataBeforeCloseNotify() = VncTestIdentity.withIdentity { identity ->
        val client = pinnedContext(identity).createSSLEngine("localhost", 5900).apply {
            useClientMode = true
            enabledProtocols = arrayOf("TLSv1.2")
            beginHandshake()
        }
        val hello = ByteBuffer.allocate(client.session.packetBufferSize)
        assertEquals(Status.OK, client.wrap(ByteBuffer.allocate(0), hello).status)
        hello.flip()
        val prefix = ByteBuffer.allocate(3)
        repeat(3) { prefix.put(hello.get()) }
        val server = TlsTransport(identity.newEngine(), prefix)
        try {
            server.unwrap()
            assertFalse(server.canUnwrap)
            server.networkInput.put(hello)
            val plaintext = ByteBuffer.allocate(client.session.applicationBufferSize)
            handshake(server, client, plaintext)

            val message = "Authentication failed".encodeToByteArray()
            server.wrap(ByteBuffer.wrap(message))
            assertEquals(Status.OK, client.unwrap(server.ciphertextOutput, plaintext).status)
            assertFalse(server.ciphertextOutput.hasRemaining())
            assertContentEquals(message, plaintext.array().copyOf(plaintext.position()))
            assertFalse(client.isInboundDone)

            // A socket EOF alone cannot distinguish close_notify from an abrupt disconnect.
            server.closeGracefully()
            plaintext.clear()
            assertTrue(server.ciphertextOutput.hasRemaining())
            assertEquals(Status.CLOSED, client.unwrap(server.ciphertextOutput, plaintext).status)
            assertTrue(client.isInboundDone)
            assertTrue(server.finished)
        } finally {
            server.release()
            client.closeOutbound()
        }
    }

    private fun handshake(server: TlsTransport, client: SSLEngine, plaintext: ByteBuffer) {
        val empty = ByteBuffer.allocate(0)
        repeat(64) {
            assertNull(server.failure)
            when {
                client.handshakeStatus == HandshakeStatus.NEED_TASK -> checkNotNull(client.delegatedTask).run()
                server.ciphertextOutput.hasRemaining() ->
                    assertEquals(Status.OK, client.unwrap(server.ciphertextOutput, plaintext).status)

                server.needsControl -> server.advanceControl()
                server.canUnwrap -> server.unwrap()
                client.handshakeStatus == HandshakeStatus.NEED_WRAP ->
                    assertEquals(Status.OK, client.wrap(empty, server.networkInput).status)

                server.ready && client.handshakeStatus == HandshakeStatus.NOT_HANDSHAKING -> return
                else -> fail("Handshake stalled while client was ${client.handshakeStatus}")
            }
        }
        fail("Handshake exceeded 64 steps")
    }
}
