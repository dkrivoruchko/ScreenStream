package io.screenstream.vnc.server

import android.os.Build
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException

/**
 * Drain pending ciphertext before wrapping more data. Workers own the engine exclusively
 * during handshakes, control messages and unwrap (which can itself trigger signing). Only the
 * selector wraps application data, so a worker can never retain an encoder lease.
 */
internal class TlsTransport(private val engine: SSLEngine, unreadNetworkInput: ByteBuffer) {
    var networkInput: ByteBuffer
        private set
    var plaintext: ByteBuffer
        private set
    var ciphertextOutput: ByteBuffer
        private set

    private val emptySource: ByteBuffer
    private var bufferedBytesAtUnderflow = -1
    private var retryUnwrapWithoutRead = false
    private var handshakeStatus: HandshakeStatus
    var failure: SSLException? = null
        private set
    var closing = false
        private set

    init {
        try {
            emptySource = ByteBuffer.allocate(0)
            engine.beginHandshake()
            handshakeStatus = engine.handshakeStatus
            val session = engine.session
            unreadNetworkInput.flip()
            networkInput = ByteBuffer.allocate(maxOf(session.packetBufferSize, unreadNetworkInput.remaining()))
            networkInput.put(unreadNetworkInput)
            plaintext = ByteBuffer.allocate(session.applicationBufferSize)
            ciphertextOutput = ByteBuffer.allocateDirect(session.packetBufferSize)
            ciphertextOutput.limit(0)
        } catch (failure: Throwable) {
            release(output = null)
            throw failure
        }
    }

    val ready: Boolean get() = !closing && handshakeStatus == HandshakeStatus.NOT_HANDSHAKING
    val finished: Boolean get() = closing && engine.isOutboundDone
    val needsControl: Boolean get() = closing || handshakeStatus == HandshakeStatus.NEED_WRAP || handshakeStatus == HandshakeStatus.NEED_TASK

    /** After underflow, wait for more bytes unless the provider may have retained plaintext. */
    val canUnwrap: Boolean
        get() {
            if (retryUnwrapWithoutRead) return true
            val bufferedBytes = networkInput.position()
            return bufferedBytes > 0 && bufferedBytes != bufferedBytesAtUnderflow
        }

    /** An unwrap never modifies [ciphertextOutput]. Partial socket writes can continue meanwhile. */
    fun unwrap() {
        val recordSpace = engine.session.applicationBufferSize
        // Leave room for a fragmented RFB message before the next complete TLS record.
        if (plaintext.remaining() < recordSpace) plaintext = grow(plaintext, plaintext.position() + recordSpace)
        networkInput.flip()
        val result = try {
            engine.unwrap(networkInput, plaintext)
        } catch (error: SSLException) {
            failure = error
            // Conscrypt can queue a fatal alert even when unwrap throws.
            closeOutbound()
            return
        } finally {
            networkInput.compact()
        }
        updateStatus(result)
        bufferedBytesAtUnderflow = -1
        // Conscrypt can consume all ciphertext and retain plaintext on overflow. Older
        // versions also return OK with a full destination in that case.
        retryUnwrapWithoutRead = !plaintext.hasRemaining() || result.status == Status.BUFFER_OVERFLOW
        when (result.status) {
            Status.OK -> Unit

            Status.BUFFER_UNDERFLOW -> {
                bufferedBytesAtUnderflow = networkInput.position()
                if (!networkInput.hasRemaining()) networkInput = grow(networkInput, engine.session.packetBufferSize)
            }

            Status.BUFFER_OVERFLOW -> {
                if (result.bytesProduced() == 0) plaintext = grow(plaintext, engine.session.applicationBufferSize)
            }

            Status.CLOSED -> closeOutbound()
        }
    }

    private fun closeOutbound() {
        closing = true
        engine.closeOutbound()
    }

    /** Called only after the rejection and all earlier ciphertext have reached the socket. */
    fun closeGracefully() {
        // P and Q can report outbound done with close_notify still queued in the provider.
        val probeCloseNotify = Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.Q && !engine.isInboundDone
        closeOutbound()
        if (probeCloseNotify || !engine.isOutboundDone) wrap(emptySource)
    }

    /** Only the final owner may release the provider after abrupt retirement. */
    fun release() = release(ciphertextOutput)

    private fun release(output: ByteBuffer?) {
        // P frees both native buffers in closeOutbound only if inbound has already closed.
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P) {
            runCatching { engine.closeInbound() }
            runCatching { engine.closeOutbound() }
            return
        }
        runCatching {
            engine.closeOutbound()
            // Modern Conscrypt retains native buffers until the final alert is drained.
            // No socket writes remain. Reuse only transport storage, if initialization completed.
            if (output != null) {
                repeat(MAX_ABORT_WRAPS) {
                    if (engine.isOutboundDone) return@runCatching
                    output.clear()
                    if (engine.wrap(emptySource, output).bytesProduced() == 0) return@runCatching
                }
            }
        }
        runCatching { engine.closeInbound() }
    }

    fun advanceControl() {
        if (closing) {
            engine.closeOutbound()
            if (!engine.isOutboundDone) wrap(emptySource)
        } else if (handshakeStatus == HandshakeStatus.NEED_TASK) {
            checkNotNull(engine.delegatedTask).run()
            handshakeStatus = engine.handshakeStatus
        } else {
            wrap(emptySource)
        }
    }

    fun wrap(source: ByteBuffer) {
        check(!ciphertextOutput.hasRemaining())
        ciphertextOutput.clear()
        // API 24 copies the entire remaining source before wrapping. Offer at most one record.
        val previousLimit = source.limit()
        if (source.remaining() > MAX_PLAINTEXT_RECORD_BYTES) source.limit(source.position() + MAX_PLAINTEXT_RECORD_BYTES)
        val result = try {
            engine.wrap(source, ciphertextOutput)
        } catch (error: SSLException) {
            failure = error
            ciphertextOutput.limit(0)
            if (closing) throw error
            closing = true
            return
        } finally {
            source.limit(previousLimit)
        }
        updateStatus(result)
        when (result.status) {
            Status.OK -> Unit
            Status.CLOSED -> closing = true
            Status.BUFFER_OVERFLOW -> ciphertextOutput = grow(ciphertextOutput, engine.session.packetBufferSize)
            Status.BUFFER_UNDERFLOW -> error("Unexpected TLS wrap underflow")
        }
        ciphertextOutput.flip()
    }

    private fun updateStatus(result: SSLEngineResult) {
        val previous = handshakeStatus
        // A record can request an immediate control response even after the initial handshake.
        handshakeStatus = when (result.handshakeStatus) {
            HandshakeStatus.FINISHED -> engine.handshakeStatus
            else -> result.handshakeStatus
        }
        if (result.status == Status.OK && result.bytesConsumed() == 0 && result.bytesProduced() == 0) {
            check(handshakeStatus != previous)
        }
    }

    private fun grow(buffer: ByteBuffer, required: Int): ByteBuffer {
        val capacity = maxOf(required, buffer.capacity() * 2)
        check(capacity in 1..MAX_BUFFER_BYTES)
        buffer.flip()
        val grown = if (buffer.isDirect) ByteBuffer.allocateDirect(capacity) else ByteBuffer.allocate(capacity)
        return grown.put(buffer)
    }

    private companion object {
        const val MAX_ABORT_WRAPS = 4
        const val MAX_PLAINTEXT_RECORD_BYTES = 16 * 1024
        const val MAX_BUFFER_BYTES = 128 * 1024
    }
}
