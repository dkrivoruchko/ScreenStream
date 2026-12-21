package io.screenstream.vnc.server

import android.os.Build
import android.os.SystemClock
import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.WriteResult
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.server.RfbHandshake.Step
import io.screenstream.vnc.server.VncServer.ViewerCounter
import io.screenstream.vnc.server.VncServer.ViewerInfo
import io.screenstream.vnc.server.VncServer.Warning
import io.screenstream.vnc.settings.AccessProfile
import java.io.EOFException
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

/** One connection is also its own generation token. Only the selector touches the channel or claimed update. */
internal class RfbConnection(
    private val server: VncServer,
    val address: VncServer.Endpoint,
    private val id: Long,
    private val peer: InetAddress,
    private val channel: SocketChannel,
    private var key: SelectionKey,
    private val identity: VncTlsIdentity?,
    handshake: RfbHandshake,
    acceptedAtMillis: Long,
    private val remotePort: Int = 0,
) {
    private val queued = AtomicBoolean()
    private val closeReason = AtomicReference<CloseReason?>()
    private val workerGate = Any()

    @Volatile
    private var retired = false

    @Volatile
    private var pendingWorkerResult: (() -> Unit)? = null
    private var workerTask: Runnable? = null
    private var handshake: RfbHandshake? = handshake
    private var handshakeDeadline = acceptedAtMillis + HANDSHAKE_TIMEOUT.inWholeMilliseconds
    private var writeDeadline = acceptedAtMillis + WRITE_STALL_TIMEOUT.inWholeMilliseconds
    private var closeDeadline = Long.MAX_VALUE
    private var cleartextInput: ByteBuffer? = ByteBuffer.allocate(8192)
    private var tls: TlsTransport? = null
    private var socketOutput: ByteBuffer? = null
    private var heapWriteBlocked = false
    private var readOnlyWakeup = false
    private var reader: RfbClientMessageReader? = null
    private var viewer: Viewer? = null
    private var claimedUpdate: PollResult.Prepared? = null
    private var updateBuffers = emptyList<ByteBuffer>()
    private var updateBufferIndex = 0
    private val gatherBuffers = arrayOfNulls<ByteBuffer>(4)

    var counter: ViewerCounter? = null
        private set

    val unsupportedFormat: Boolean get() = closeReason.get() == CloseReason.UnsupportedPixelFormat
    val deadlineMillis: Long get() = minOf(handshakeDeadline, writeDeadline, closeDeadline)
    val admissionClosed: Boolean get() = handshake != null && identity?.available == false

    fun schedule(reason: CloseReason? = null) {
        if (retired) return
        if (reason != null) closeReason.compareAndSet(null, reason)
        if (queued.compareAndSet(false, true)) server.enqueue(this)
    }

    fun onSelected() {
        // Writable readiness takes precedence even when several selections share a queued turn.
        if (heapWriteBlocked) {
            if (key.isWritable) readOnlyWakeup = false
            else if (!queued.get()) readOnlyWakeup = key.isReadable
        }
        schedule()
    }

    /** A positive socket write alone earns a new stall deadline, even on the final probe. */
    fun checkDeadline(now: Long) {
        if (now >= handshakeDeadline || now >= closeDeadline || admissionClosed || closeReason.get() != null) {
            server.disconnect(this)
        } else if (now >= writeDeadline) {
            // A control record may have completed while the selector slept.
            applyWorkerResult()
            if (server.shouldYield()) return schedule()
            val pending = socketOutput
            if (pending == null || write(pending, WRITE_BUDGET) == 0) {
                server.disconnect(this, Warning.StalledWrite)
            } else {
                schedule()
            }
        }
    }

    fun processTurn() {
        // Clear first so a wakeup racing a poll that returns Wait queues another turn.
        queued.set(false)
        if (retired) return
        if (!isActive()) return server.disconnect(this)
        applyWorkerResult()
        val destination = socketReadBuffer()
        val bytesRead = if (destination == null) 0 else channel.read(destination)
        if (bytesRead < 0) throw EOFException()
        val retryOnInput = heapWriteBlocked && readOnlyWakeup && bytesRead > 0
        readOnlyWakeup = false
        driveProtocol(retryOnInput)
        if (!retired) updateInterests()
    }

    private fun socketReadBuffer(): ByteBuffer? {
        if (workerTask != null || tls?.closing == true) return null
        val input = tls?.networkInput ?: checkNotNull(cleartextInput)
        return input.takeIf { it.hasRemaining() }
    }

    private fun updateInterests() {
        var interests = 0
        if (socketOutput != null) interests = SelectionKey.OP_WRITE
        if (socketReadBuffer() != null) interests = interests or SelectionKey.OP_READ
        when {
            // Android poll still wakes on a reset with zero interests, without selecting the key.
            interests == 0 -> key.cancel()
            key.isValid -> key.interestOps(interests)
            else -> {
                val selector = key.selector()
                // Cancellation takes effect on the next selection. Keep the worker wakeup until then.
                if (channel.keyFor(selector) != null) return schedule()
                key = channel.register(selector, interests, this)
            }
        }
    }

    private fun isActive(): Boolean = !server.stopping && !admissionClosed && closeReason.get() == null &&
            SystemClock.elapsedRealtime() < minOf(handshakeDeadline, closeDeadline)

    private fun driveProtocol(retryOnInput: Boolean) {
        var remainingWriteBytes = WRITE_BUDGET
        var parsedThisTurn = false
        var parsingDeferred = false
        repeat(STEP_BUDGET) { step ->
            if (!isActive()) return server.disconnect(this)
            val transport = if (workerTask == null) tls else null
            if (transport?.closing == true && closeDeadline == Long.MAX_VALUE) {
                closeDeadline = SystemClock.elapsedRealtime() + CLOSE_TIMEOUT.inWholeMilliseconds
            }
            if (workerTask == null && !parsedThisTurn && reader != null && transport?.closing != true) {
                parsedThisTurn = true
                parsingDeferred = readMessages(checkNotNull(reader), transport?.plaintext ?: checkNotNull(cleartextInput))
                if (parsingDeferred) schedule()
                if (!isActive()) return server.disconnect(this)
            }
            val pending = socketOutput
            if (pending != null) {
                if (server.shouldYield()) return schedule()
                // Android copies heap buffers before a write can report zero. Limit only the first retry.
                val offer = if (retryOnInput && step == 0) HEAP_RETRY_BYTES else remainingWriteBytes
                val written = write(pending, offer)
                remainingWriteBytes -= written
                if (remainingWriteBytes == 0) return schedule()
                if (written > 0) return@repeat
            }
            if (workerTask != null) return
            if (socketOutput != null) {
                // A slow reader may still send requests. Never queue another record behind this one.
                if (!parsingDeferred && reader != null && transport?.ready == true && transport.canUnwrap) unwrap(transport)
                return
            }
            if (transport != null) {
                when {
                    transport.finished -> return server.disconnect(this)
                    transport.needsControl -> {
                        startWriteTimerIfIdle()
                        return submit(transport::advanceControl) { queueCiphertext(transport) }
                    }

                    !transport.ready -> {
                        if (claimedUpdate == null && handshake?.reply?.hasRemaining() != true) writeDeadline = Long.MAX_VALUE
                        if (!parsingDeferred && transport.canUnwrap) unwrap(transport)
                        return
                    }
                }
            }

            val setup = handshake
            if (setup != null) {
                if (setup.reply.hasRemaining()) {
                    send(setup.reply)
                } else {
                    writeDeadline = Long.MAX_VALUE
                    if (!advanceHandshake(setup, transport)) return
                }
                return@repeat
            }

            if (claimedUpdate == null) {
                if (!pollUpdate(transport, parsingDeferred)) return
                if (claimedUpdate == null) return@repeat
            }
            send(updateBuffers[updateBufferIndex])
            if (!parsingDeferred && transport?.ready == true && transport.canUnwrap) unwrap(transport)
        }
        schedule()
    }

    /** Continue this turn on a ready update or a cancelled claim. Wait and closure yield to the selector. */
    private fun pollUpdate(transport: TlsTransport?, parsingDeferred: Boolean): Boolean {
        writeDeadline = Long.MAX_VALUE
        when (val result = checkNotNull(viewer).poll()) {
            PollResult.Wait -> {
                if (!parsingDeferred && transport?.canUnwrap == true) unwrap(transport)
                return false
            }

            is PollResult.Closed -> {
                server.disconnect(this)
                return false
            }

            is PollResult.Prepared -> {
                // Record ownership before beginWrite so retirement can finish the claim even if beginWrite throws.
                claimedUpdate = result
                when (val started = result.beginWrite()) {
                    WriteResult.Cancelled -> finishUpdate(DeliveryOutcome.Cancelled)
                    is WriteResult.Ready -> updateBuffers = started.buffers
                }
                return true
            }
        }
    }

    /** Each successful read counts, including payload fragments. Return true when buffered bytes remain after the budget runs out. */
    private fun readMessages(reader: RfbClientMessageReader, source: ByteBuffer): Boolean {
        if (source.position() == 0) return false
        source.flip()
        var readSteps = 0
        while (readSteps < READ_STEP_BUDGET && closeReason.get() == null && reader.read(source)) readSteps++
        source.compact()
        return readSteps == READ_STEP_BUDGET && source.position() > 0
    }

    private fun advanceHandshake(setup: RfbHandshake, transport: TlsTransport?): Boolean {
        when (setup.step) {
            Step.CreateChallenge -> {
                setup.checkAdmission()
                submit(setup::createChallenge, setup::sendChallenge)
            }

            Step.StartTls -> {
                // The plaintext acceptance byte is fully written. Transfer all coalesced bytes
                // without parsing a single TLS octet as RFB.
                val tlsIdentity = checkNotNull(identity)
                setup.checkAdmission()
                val unreadNetworkInput = checkNotNull(cleartextInput)
                submit({ tls = TlsTransport(tlsIdentity.newEngine(), unreadNetworkInput) }) {
                    cleartextInput = null
                    setup.awaitPlainLengths()
                }
            }

            Step.VerifyKey -> submit(checkNotNull(identity)::verifyCurrentKey) {
                check(it)
                setup.keyVerified()
            }

            Step.OpenViewer -> {
                val opened = server.encoder.openViewer(server.fallbackSize, ::schedule)
                viewer = opened
                setup.serverInit(opened, server.streamName)
                return true
            }

            Step.CompleteServerInit -> {
                check(isActive())
                reader = RfbClientMessageReader(checkNotNull(viewer))
                handshake = null
                handshakeDeadline = Long.MAX_VALUE
                counter = ViewerCounter(
                    info = ViewerInfo(id, checkNotNull(peer.hostAddress)),
                    remotePort = remotePort,
                    profile = if (transport == null) AccessProfile.VncAuth else AccessProfile.X509Plain,
                )
                server.onViewerAdmitted()
                return true
            }

            Step.Reject -> {
                if (transport == null) server.disconnect(this)
                else submit(transport::closeGracefully) { queueCiphertext(transport) }
            }

            else -> {
                if (readHandshakeInput(setup, transport)) return true
                if (transport?.canUnwrap == true) unwrap(transport)
            }
        }
        return false
    }

    private fun readHandshakeInput(setup: RfbHandshake, transport: TlsTransport?): Boolean {
        val source = transport?.plaintext ?: checkNotNull(cleartextInput)
        val inputEnd = source.position()
        source.flip()
        return try {
            setup.read(source)
        } finally {
            source.compact()
            // Compaction can leave login bytes behind the unread suffix.
            if (transport != null) {
                for (index in source.position() until inputEnd) source.put(index, 0)
            }
        }
    }

    private fun send(source: ByteBuffer) {
        startWriteTimerIfIdle()
        val transport = tls
        if (transport == null) {
            socketOutput = source
        } else {
            transport.wrap(source)
            queueCiphertext(transport)
        }
    }

    private fun startWriteTimerIfIdle() {
        if (writeDeadline == Long.MAX_VALUE) writeDeadline = SystemClock.elapsedRealtime() + WRITE_STALL_TIMEOUT.inWholeMilliseconds
    }

    private fun queueCiphertext(transport: TlsTransport) {
        if (transport.ciphertextOutput.hasRemaining()) socketOutput = transport.ciphertextOutput
    }

    private fun write(source: ByteBuffer, budget: Int): Int {
        val plainUpdate = claimedUpdate != null && tls == null
        val written = if (plainUpdate && updateBufferIndex < updateBuffers.lastIndex && source.remaining() < budget) {
            writeGathered(budget)
        } else {
            writeSingle(source, budget)
        }
        heapWriteBlocked = written == 0 && plainUpdate && Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM && !source.isDirect
        if (written > 0) {
            writeDeadline = SystemClock.elapsedRealtime() + WRITE_STALL_TIMEOUT.inWholeMilliseconds
            // Count accepted socket bytes once, including partial gathers and TLS record overhead.
            counter?.let { it.bytesSent += written }
        }
        if (source.hasRemaining()) return written

        // A TLS wrap can exhaust the update before its ciphertext reaches the socket.
        socketOutput = null
        if (claimedUpdate == null) return written
        while (updateBufferIndex < updateBuffers.size && !updateBuffers[updateBufferIndex].hasRemaining()) updateBufferIndex++
        if (updateBufferIndex == updateBuffers.size) {
            finishUpdate(DeliveryOutcome.Sent)
            writeDeadline = Long.MAX_VALUE
        } else if (plainUpdate) {
            socketOutput = updateBuffers[updateBufferIndex]
        }
        return written
    }

    private fun writeSingle(source: ByteBuffer, budget: Int): Int {
        val previousLimit = source.limit()
        if (source.remaining() > budget) source.limit(source.position() + budget)
        return try {
            channel.write(source)
        } finally {
            source.limit(previousLimit)
        }
    }

    private fun writeGathered(budget: Int): Int {
        var count = 0
        var offered = 0
        while (count < gatherBuffers.size && updateBufferIndex + count < updateBuffers.size && offered < budget) {
            val buffer = updateBuffers[updateBufferIndex + count]
            gatherBuffers[count++] = buffer
            offered += buffer.remaining()
        }
        val last = checkNotNull(gatherBuffers[count - 1])
        val previousLimit = last.limit()
        if (offered > budget) last.limit(previousLimit - (offered - budget))
        return try {
            channel.write(gatherBuffers, 0, count).toInt()
        } finally {
            // Restore the real end before checking exhaustion and drop all references before lease release.
            last.limit(previousLimit)
            gatherBuffers.fill(null, 0, count)
        }
    }

    private fun unwrap(transport: TlsTransport) = submit(transport::unwrap) {}

    private fun applyWorkerResult() {
        val apply = pendingWorkerResult ?: return
        pendingWorkerResult = null
        workerTask = null
        apply()
    }

    private fun <T> submit(operation: () -> T, apply: (T) -> Unit) {
        val task = Runnable {
            if (retired) {
                tls?.release()
                return@Runnable
            }
            val result = runCatching(operation)
            // The transport can record a TLS failure and return normally
            // while a fatal alert awaits delivery.
            val failure = result.exceptionOrNull() ?: tls?.failure
            if (failure is Exception) identity?.onTlsFailure(failure)
            // Publication permanently relinquishes this worker's engine ownership. A turn may
            // already have started a successor by the time this worker signals readiness.
            val resultPublished = synchronized(workerGate) {
                if (retired) false else {
                    pendingWorkerResult = { apply(result.getOrThrow()) }
                    true
                }
            }
            if (resultPublished) schedule() else tls?.release()
        }
        server.execute(task, handshake != null)
        workerTask = task
    }

    fun retire() {
        val task = workerTask
        val resultPublished = synchronized(workerGate) {
            retired = true
            pendingWorkerResult != null
        }
        // A running worker that has not published must release its own engine.
        val releaseTlsOnSelector = task == null || resultPublished || server.cancel(task, handshake != null)
        try {
            try {
                channel.use { key.cancel() }
            } finally {
                releaseViewer()
            }
        } finally {
            if (releaseTlsOnSelector) tls?.release()
        }
    }

    private fun releaseViewer() {
        try {
            viewer?.close()
        } finally {
            socketOutput = null
            finishUpdate(DeliveryOutcome.Failed)
        }
    }

    private fun finishUpdate(outcome: DeliveryOutcome) {
        val claimed = claimedUpdate ?: return
        claimedUpdate = null
        updateBuffers = emptyList()
        updateBufferIndex = 0
        if (outcome == DeliveryOutcome.Sent) {
            claimed.pixelEncoding?.let { counter?.lastPixelEncoding = it }
        }
        claimed.finish(outcome)
    }

    private companion object {
        val HANDSHAKE_TIMEOUT = 60.seconds
        val WRITE_STALL_TIMEOUT = 10.seconds
        val CLOSE_TIMEOUT = 1.seconds
        const val WRITE_BUDGET = 256 * 1024
        const val HEAP_RETRY_BYTES = 4 * 1024
        const val READ_STEP_BUDGET = 64
        const val STEP_BUDGET = 64
    }
}
