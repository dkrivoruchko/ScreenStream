package io.screenstream.vnc.rfb

import io.screenstream.capture.ImageSize
import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.RfbTrueColorPixelFormat
import io.screenstream.capture.vnc.VncEncodingSession
import io.screenstream.capture.vnc.VncIdleImage
import io.screenstream.vnc.rfb.framebuffer.RfbFramebuffer
import io.screenstream.vnc.rfb.framebuffer.RfbFramebufferChangeSignal
import io.screenstream.vnc.rfb.framebuffer.RfbUpdatePayloadBudget
import io.screenstream.vnc.rfb.framebuffer.RfbUpdateRequestTracker
import io.screenstream.vnc.rfb.protocol.RfbClientMessage
import io.screenstream.vnc.rfb.protocol.RfbProtocolStream
import io.screenstream.vnc.rfb.security.RfbSecurityConfig
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class RfbClientSession(
    private val socket: Socket,
    private val framebuffers: StateFlow<RfbFramebuffer>,
    private val idleImage: VncIdleImage,
    private val framebufferChanges: RfbFramebufferChangeSignal,
    private val payloadBudget: RfbUpdatePayloadBudget,
    private val writeLimiter: RfbSocketWriteLimiter,
    private val socketDeadlineExecutor: ScheduledExecutorService,
    private val tlsCloseRequested: Deferred<Unit>,
    private val streamName: () -> String,
) {
    @Volatile
    private var tlsCloseInProgress = false

    suspend fun run(security: RfbSecurityConfig, onInitialized: () -> Boolean) {
        RfbProtocolStream(socket).use { protocol ->
            withSocketDeadline(HANDSHAKE_TIMEOUT_MS) { protocol.performHandshake(security) }
            val size = withTimeout(FRAME_READY_TIMEOUT_MS) { checkNotNull(framebuffers.first { it.size != null }.size) }
            validateFramebufferSize(size)
            val sent = writeWithDeadline {
                protocol.sendServerInit(size, streamName())
                true
            }
            if (!sent) return
            if (!onInitialized()) return

            VncEncodingSession().use { encodingSession ->
                serveFramebufferUpdates(protocol, encodingSession, RfbUpdateRequestTracker(size))
            }
        }
    }

    private suspend fun serveFramebufferUpdates(
        protocol: RfbProtocolStream,
        encodingSession: VncEncodingSession,
        requestTracker: RfbUpdateRequestTracker,
    ): Unit = coroutineScope {
        val clientMessages = Channel<RfbClientMessage>(CLIENT_MESSAGE_CAPACITY)
        val clientReader = launch {
            try {
                while (true) clientMessages.send(protocol.readClientMessage())
            } finally {
                // SSLSocket.close can wake the reader before sending the alert on the raw socket.
                if (!tlsCloseInProgress) socket.abortTcpConnection()
            }
        }
        try {
            while (!tlsCloseRequested.isCompleted) {
                currentCoroutineContext().ensureActive()
                if (!requestTracker.hasPendingRequests) select<Unit> {
                    tlsCloseRequested.onAwait { }
                    clientMessages.onReceive(requestTracker::applyClientMessage)
                }
                if (tlsCloseRequested.isCompleted) break
                for (index in 0 until CLIENT_MESSAGE_CAPACITY) {
                    val message = clientMessages.tryReceive().getOrNull() ?: break
                    requestTracker.applyClientMessage(message)
                }

                if (!requestTracker.hasPendingRequests) continue
                val framebuffer = framebuffers.value
                if (trySendFramebufferUpdate(protocol, encodingSession, requestTracker, framebuffer)) continue
                val frameChanged = framebufferChanges.nextChange()
                // Subscribe first so an update between the check and select also wakes this writer.
                if (framebuffers.value !== framebuffer) continue
                select<Unit> {
                    tlsCloseRequested.onAwait { }
                    clientMessages.onReceive(requestTracker::applyClientMessage)
                    frameChanged.onAwait { }
                }
            }
            tlsCloseInProgress = true
            // A backlog of ordinary writes must not keep an idle peer from sending its alert.
            protocol.closeTls()
        } finally {
            socket.abortTcpConnection()
            clientReader.cancel()
        }
    }

    private suspend fun trySendFramebufferUpdate(
        protocol: RfbProtocolStream,
        encodingSession: VncEncodingSession,
        requestTracker: RfbUpdateRequestTracker,
        requestedFramebuffer: RfbFramebuffer,
    ): Boolean {
        if (tlsCloseRequested.isCompleted) return false
        val framebufferSize = requestedFramebuffer.size ?: return false
        if (framebufferSize != requestTracker.advertisedSize) {
            return trySendDesktopSizeUpdate(protocol, requestTracker, framebufferSize)
        }

        val request = requestTracker.nextDeliverableRequest(requestedFramebuffer.frame) ?: return false
        val rectangle = request.rectangle
        if (rectangle == null) {
            val sent = writeWithDeadline {
                if (tlsCloseRequested.isCompleted) return@writeWithDeadline false
                protocol.sendEmptyUpdate()
                true
            }
            if (!sent) return false
            requestTracker.recordDelivery(request, requestedFramebuffer.frame)
            return true
        }

        val encoding = if (requestedFramebuffer.frame == null) RfbEncoding.Raw else requestTracker.pixelEncoding
        val pixelFormat = requestTracker.pixelFormatFor(encoding)
        val rawBytes = rectangle.width.toLong() * rectangle.height * (pixelFormat.bitsPerPixel / Byte.SIZE_BITS)
        if (rawBytes > MAX_UPDATE_RAW_BYTES) throw IOException("RFB update exceeds the pixel byte limit")

        return payloadBudget.withReservation(peakPayloadByteLimit(rectangle, rawBytes, encoding)) { retainBytes ->
            val (encodingFramebuffer, payload) = encodeFramebufferUpdate(
                encodingSession,
                requestedFramebuffer,
                framebufferSize,
                rectangle,
                pixelFormat,
                encoding,
            ) ?: return@withReservation false
            retainBytes(payload.size)

            val sent = writeWithDeadline {
                val currentFramebuffer = framebuffers.value
                if (tlsCloseRequested.isCompleted) return@writeWithDeadline false
                if (encoding == RfbEncoding.Zrle) {
                    // Finish the compressed reply in the peer's advertised geometry while this capture is still authorized.
                    if (currentFramebuffer.captureEncoder !== encodingFramebuffer.captureEncoder) {
                        throw IOException("Framebuffer changed before the ZRLE write")
                    }
                } else if (!currentFramebuffer.hasSameEncodingSource(encodingFramebuffer)) {
                    return@writeWithDeadline false
                }
                protocol.sendPixelUpdate(rectangle, encoding, payload)
                true
            }
            if (sent) requestTracker.recordDelivery(request, encodingFramebuffer.frame)
            sent
        }
    }

    private suspend fun trySendDesktopSizeUpdate(
        protocol: RfbProtocolStream,
        requestTracker: RfbUpdateRequestTracker,
        framebufferSize: ImageSize,
    ): Boolean {
        val sent = writeWithDeadline {
            if (tlsCloseRequested.isCompleted || framebuffers.value.size != framebufferSize) return@writeWithDeadline false
            if (!requestTracker.supportsDesktopSize) {
                throw IOException("RFB viewer does not support the new framebuffer dimensions")
            }
            validateFramebufferSize(framebufferSize)
            protocol.sendDesktopSizeUpdate(framebufferSize)
            true
        }
        if (sent) requestTracker.recordAdvertisedResize(framebufferSize)
        return sent
    }

    private suspend fun encodeFramebufferUpdate(
        encodingSession: VncEncodingSession,
        requestedFramebuffer: RfbFramebuffer,
        framebufferSize: ImageSize,
        rectangle: RfbRectangle,
        pixelFormat: RfbTrueColorPixelFormat,
        encoding: RfbEncoding,
    ): EncodedUpdate? = withContext(encodeDispatcher) {
        // Other pixels from the same capture and geometry remain eligible after waiting for memory or CPU.
        val encodingFramebuffer = framebuffers.value
        if (tlsCloseRequested.isCompleted || !encodingFramebuffer.hasSameEncodingSource(requestedFramebuffer)) {
            return@withContext null
        }
        val frame = encodingFramebuffer.frame
        val payload = if (frame == null) {
            idleImage.encodeRaw(framebufferSize.widthPx, framebufferSize.heightPx, rectangle, pixelFormat)
        } else {
            val captureEncoder = checkNotNull(encodingFramebuffer.captureEncoder)
            encodingSession.encode(captureEncoder, frame, rectangle, pixelFormat, encoding) ?: return@withContext null
        }
        EncodedUpdate(encodingFramebuffer, payload)
    }

    private data class EncodedUpdate(val framebuffer: RfbFramebuffer, val payload: ByteArray)

    private fun peakPayloadByteLimit(rectangle: RfbRectangle, rawBytes: Long, encoding: RfbEncoding): Int {
        if (encoding == RfbEncoding.Raw) return rawBytes.toInt()
        // The encoder bounds compressed chunks by the pixel bytes, tile headers, zlib allowance, and length prefix.
        // Chunk storage and the final contiguous array coexist until consolidation finishes.
        val tileColumns = (rectangle.width + ZRLE_TILE_EDGE - 1) / ZRLE_TILE_EDGE
        val tileRows = (rectangle.height + ZRLE_TILE_EDGE - 1) / ZRLE_TILE_EDGE
        val uncompressedBytes = rawBytes + tileColumns.toLong() * tileRows
        val maxPayloadBytes = Int.SIZE_BYTES + uncompressedBytes + uncompressedBytes / 8 + ZRLE_OUTPUT_CHUNK_BYTES
        return (2 * maxPayloadBytes).toInt()
    }

    private suspend fun writeWithDeadline(action: () -> Boolean): Boolean = writeLimiter.withWritePermit {
        withSocketDeadline(WRITE_TIMEOUT_MS, action)
    }

    private fun <T> withSocketDeadline(timeoutMillis: Long, action: () -> T): T {
        val pending = AtomicBoolean(true)
        val deadline = socketDeadlineExecutor.schedule({
            if (pending.compareAndSet(true, false)) socket.abortTcpConnection()
        }, timeoutMillis, TimeUnit.MILLISECONDS)
        try {
            val result = action()
            if (!pending.compareAndSet(true, false)) throw SocketTimeoutException("RFB socket deadline expired")
            return result
        } finally {
            pending.set(false)
            deadline.cancel(false)
        }
    }

    private fun validateFramebufferSize(size: ImageSize) {
        if (size.widthPx !in 1..0xffff || size.heightPx !in 1..0xffff) throw IOException("Unsupported RFB dimensions")
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 20_000L
        const val FRAME_READY_TIMEOUT_MS = 10_000L
        const val WRITE_TIMEOUT_MS = 8_000L
        const val CLIENT_MESSAGE_CAPACITY = 32
        const val MAX_UPDATE_RAW_BYTES = 32 * 1024 * 1024
        const val ZRLE_TILE_EDGE = 64
        const val ZRLE_OUTPUT_CHUNK_BYTES = 8 * 1024

        val encodeDispatcher = Dispatchers.Default.limitedParallelism(2)
    }
}
