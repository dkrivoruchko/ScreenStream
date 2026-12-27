package io.screenstream.vnc.server

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import java.nio.ByteBuffer
import java.security.KeyStoreException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSession
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class TlsTransportTest {
    @Test
    fun incompleteClientHelloWaitsForMoreBytesAfterTheTlsUpgrade() {
        val context = SSLContext.getInstance("TLS").apply { init(null, null, null) }
        val client = context.createSSLEngine().apply { useClientMode = true }
        val server = context.createSSLEngine().apply { useClientMode = false }
        val hello = ByteBuffer.allocate(client.session.packetBufferSize)
        client.beginHandshake()
        client.wrap(ByteBuffer.allocate(0), hello)
        hello.flip()

        // VeNCrypt and the first three bytes of the five-byte TLS header arrived together.
        val prefix = ByteArray(3).also { hello.get(it) }
        val transport = TlsTransport(server, ByteBuffer.allocate(32).put(prefix))
        try {
            assertTrue(transport.canUnwrap)
            transport.unwrap()
            assertFalse(transport.canUnwrap)
            assertContentEquals(prefix, transport.networkInput.writtenBytes())

            val next = hello.get()
            transport.networkInput.put(next)
            assertTrue(transport.canUnwrap)
            transport.unwrap()
            assertFalse(transport.canUnwrap)
            assertContentEquals(prefix + next, transport.networkInput.writtenBytes())
        } finally {
            transport.release()
            client.closeOutbound()
        }
    }

    @Test
    fun overflowKeepsThePreviousMessageAndDrainsBufferedPlaintextWithoutNewInput() {
        val engine = engine()
        val transport = TlsTransport(engine, ByteBuffer.allocate(2).put(7).put(8))
        every { engine.unwrap(any<ByteBuffer>(), any<ByteBuffer>()) } answers {
            assertEquals(7, firstArg<ByteBuffer>().get().toInt())
            secondArg<ByteBuffer>().put(41)
            SSLEngineResult(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 1, 1)
        } andThenAnswer {
            assertEquals(8, firstArg<ByteBuffer>().get().toInt())
            assertTrue(secondArg<ByteBuffer>().remaining() >= 16)
            SSLEngineResult(Status.BUFFER_OVERFLOW, HandshakeStatus.NOT_HANDSHAKING, 1, 0)
        } andThenAnswer {
            assertFalse(firstArg<ByteBuffer>().hasRemaining())
            secondArg<ByteBuffer>().put(42)
            SSLEngineResult(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 1)
        }

        transport.unwrap()
        transport.unwrap()
        assertEquals(0, transport.networkInput.position())
        assertTrue(transport.canUnwrap)
        transport.unwrap()
        assertContentEquals(byteArrayOf(41, 42), transport.plaintext.writtenBytes())
        assertFalse(transport.canUnwrap)
    }

    @Test
    fun fullPlaintextBufferCanDrainAnotherRecordWithoutReadingTheSocket() {
        val engine = engine()
        val transport = TlsTransport(engine, ByteBuffer.allocate(1).put(7))
        val record = ByteArray(transport.plaintext.remaining()) { it.toByte() }
        every { engine.unwrap(any<ByteBuffer>(), any<ByteBuffer>()) } answers {
            firstArg<ByteBuffer>().get()
            secondArg<ByteBuffer>().put(record)
            SSLEngineResult(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 1, record.size)
        } andThenAnswer {
            assertFalse(firstArg<ByteBuffer>().hasRemaining())
            secondArg<ByteBuffer>().put(42)
            SSLEngineResult(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 1)
        }

        transport.unwrap()
        assertTrue(transport.canUnwrap)
        transport.unwrap()
        assertContentEquals(record + 42.toByte(), transport.plaintext.writtenBytes())
        assertFalse(transport.canUnwrap)
    }

    @Test
    fun handshakeTaskCanRequestAControlRecordWithoutConsumingInput() {
        val engine = engine()
        var status = HandshakeStatus.NEED_UNWRAP
        every { engine.handshakeStatus } answers { status }
        every { engine.unwrap(any<ByteBuffer>(), any<ByteBuffer>()) } returns
                SSLEngineResult(Status.OK, HandshakeStatus.NEED_TASK, 0, 0)
        every { engine.delegatedTask } returns Runnable { status = HandshakeStatus.NEED_WRAP }
        every { engine.wrap(any<ByteBuffer>(), any<ByteBuffer>()) } answers {
            assertFalse(firstArg<ByteBuffer>().hasRemaining())
            secondArg<ByteBuffer>().put(9)
            status = HandshakeStatus.NOT_HANDSHAKING
            SSLEngineResult(Status.OK, HandshakeStatus.FINISHED, 0, 1)
        }
        val transport = TlsTransport(engine, ByteBuffer.allocate(1).put(7))

        transport.unwrap()
        assertTrue(transport.needsControl)
        transport.advanceControl()
        assertTrue(transport.needsControl)
        assertFalse(transport.ready)
        transport.advanceControl()
        assertTrue(transport.ready)
        assertEquals(9, transport.ciphertextOutput.get().toInt())
        assertContentEquals(byteArrayOf(7), transport.networkInput.writtenBytes())
    }

    @Test
    fun wrapLimitsEachRecordAndProtectsCiphertextUntilItIsWritten() {
        val engine = engine()
        every { engine.wrap(any<ByteBuffer>(), any<ByteBuffer>()) } answers {
            val source = firstArg<ByteBuffer>()
            val count = source.remaining()
            source.position(source.limit())
            secondArg<ByteBuffer>().put(9)
            SSLEngineResult(Status.OK, HandshakeStatus.NOT_HANDSHAKING, count, 1)
        }
        val transport = TlsTransport(engine, ByteBuffer.allocate(0))
        val source = ByteBuffer.allocate(20_000).apply {
            position(7)
            limit(19_999)
        }
        transport.wrap(source)
        assertEquals(7 + 16 * 1024, source.position())
        assertEquals(19_999, source.limit())
        assertFailsWith<IllegalStateException> { transport.wrap(source) }
        assertEquals(1, transport.ciphertextOutput.remaining())
        assertEquals(9, transport.ciphertextOutput.get().toInt())

        transport.wrap(source)
        assertEquals(19_999, source.position())
        assertEquals(9, transport.ciphertextOutput.get().toInt())
    }

    @Test
    fun failedWrapRestoresTheSourceLimitAndDiscardsPartialCiphertext() {
        val engine = engine()
        val error = SSLException(KeyStoreException("Signing failed"))
        every { engine.wrap(any<ByteBuffer>(), any<ByteBuffer>()) } answers {
            secondArg<ByteBuffer>().put(9)
            throw error
        }
        val transport = TlsTransport(engine, ByteBuffer.allocate(0))
        val source = ByteBuffer.allocate(20_000).apply {
            position(7)
            limit(19_999)
        }

        transport.wrap(source)
        assertSame(error, transport.failure)
        assertTrue(transport.closing)
        assertFalse(transport.ciphertextOutput.hasRemaining())
        assertEquals(19_999, source.limit())
    }

    @Test
    fun fatalAlertIsDrainedBeforeTheTransportFinishes() {
        val engine = engine()
        val error = SSLException(KeyStoreException("Key unavailable"))
        every { engine.unwrap(any<ByteBuffer>(), any<ByteBuffer>()) } throws error
        every { engine.closeOutbound() } just runs
        var sent = false
        every { engine.isOutboundDone } answers { sent }
        every { engine.wrap(any<ByteBuffer>(), any<ByteBuffer>()) } answers {
            assertFalse(firstArg<ByteBuffer>().hasRemaining())
            secondArg<ByteBuffer>().put(21)
            sent = true
            SSLEngineResult(Status.CLOSED, HandshakeStatus.NOT_HANDSHAKING, 0, 1)
        }
        val transport = TlsTransport(engine, ByteBuffer.allocate(1).put(7))

        transport.unwrap()
        assertTrue(transport.closing)
        assertTrue(transport.needsControl)
        assertFalse(transport.finished)
        transport.advanceControl()
        assertEquals(21, transport.ciphertextOutput.get().toInt())
        assertTrue(transport.finished)
        assertSame(error, transport.failure)
    }

    @Test
    fun wrapWithoutProgressOrAHandshakeTransitionFailsInsteadOfSpinning() {
        val engine = engine()
        every { engine.wrap(any<ByteBuffer>(), any<ByteBuffer>()) } returns
                SSLEngineResult(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 0)
        val transport = TlsTransport(engine, ByteBuffer.allocate(0))
        val source = ByteBuffer.allocate(20_000)
        assertFailsWith<IllegalStateException> { transport.wrap(source) }
        assertEquals(0, source.position())
        assertEquals(20_000, source.limit())
        verify(exactly = 1) { engine.wrap(any<ByteBuffer>(), any<ByteBuffer>()) }
    }

    private fun ByteBuffer.writtenBytes(): ByteArray = array().copyOf(position())

    private fun engine(): SSLEngine {
        val session = mockk<SSLSession>()
        every { session.packetBufferSize } returns 32
        every { session.applicationBufferSize } returns 16
        val engine = mockk<SSLEngine>()
        every { engine.beginHandshake() } just runs
        every { engine.session } returns session
        every { engine.handshakeStatus } returns HandshakeStatus.NOT_HANDSHAKING
        return engine
    }
}
