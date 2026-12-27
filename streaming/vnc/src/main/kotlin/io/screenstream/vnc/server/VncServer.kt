package io.screenstream.vnc.server

import android.os.SystemClock
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.PendingWrite
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.shared.logging.Logger
import io.screenstream.vnc.access.LoginLimiter
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.SecretValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.PriorityQueue
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Transport for one mode entry. Construction starts the selector thread, which serializes configuration
 * and socket events until shutdown. [onWarning] and [onCleanupFailure] run on the selector.
 * They must return promptly and must not throw.
 * The caller owns and closes [encoder].
 */
internal class VncServer(
    internal val encoder: VncEncoder,
    private val onCleanupFailure: (String, Throwable) -> Unit = { _, _ -> },
    private val log: Logger? = null,
    private val onWarning: (Warning) -> Unit,
) {
    enum class Warning { StalledWrite, UnsupportedPixelFormat }
    data class ViewerInfo(val id: Long, val ip: String)

    /**
     * Counts socket bytes accepted after ServerInit, including partial writes and TLS overhead.
     * Retired viewers contribute to the total even after their rows disappear.
     */
    data class Traffic(val bytesSent: Long, val viewers: List<ViewerTraffic>)

    data class ViewerTraffic(
        val id: Long,
        val ip: String,
        val disconnectedAtElapsedMillis: Long?,
        val bytesSent: Long,
        val remotePort: Int,
        val profile: AccessProfile,
        /** Encoding of the last fully sent pixel update, including standby. DesktopSize leaves it unchanged. */
        val lastPixelEncoding: PixelEncoding? = null,
        val disconnectWarning: Warning? = null,
    )

    class ViewerCounter(val info: ViewerInfo, private val remotePort: Int, private val profile: AccessProfile) {
        // The selector is the only writer. Sampling never touches the connection or its buffers.
        @Volatile
        var bytesSent = 0L

        @Volatile
        var lastPixelEncoding: PixelEncoding? = null

        fun sample(disconnectedAtElapsedMillis: Long? = null, disconnectWarning: Warning? = null): ViewerTraffic {
            // The selector counts bytes before publishing the encoding. Read in reverse so the count includes that update.
            val encoding = lastPixelEncoding
            return ViewerTraffic(
                id = info.id,
                ip = info.ip,
                disconnectedAtElapsedMillis = disconnectedAtElapsedMillis,
                bytesSent = bytesSent,
                remotePort = remotePort,
                profile = profile,
                lastPixelEncoding = encoding,
                disconnectWarning = disconnectWarning,
            )
        }
    }

    private class TrafficSources(
        val active: List<ViewerCounter>,
        val disconnected: List<ViewerTraffic>,
        val retiredBytes: Long,
    )

    /** Controller-owned identity for one scoped IP until any selected interface withdraws. */
    class Endpoint(val id: Long, val ip: InetAddress)

    data class Configuration(
        val permitted: Set<Endpoint>,
        val port: Int,
        val streamName: String,
        val fallbackSize: FramebufferSize,
        val profile: AccessProfile,
        val password: SecretValue?,
        val limitFailedLogins: Boolean,
        val blockMinutes: Int,
        val identity: VncTlsIdentity?,
        // Snapshot availability for configuration equality. Admission checks the live identity.
        val keyAvailable: Boolean,
    )

    enum class FailureReason {
        AddressUnavailable, PermissionDenied, IoFailure, Unknown;

        companion object {
            fun from(cause: Exception): FailureReason = when (cause) {
                is SecurityException -> PermissionDenied
                is BindException -> AddressUnavailable
                is IOException -> IoFailure
                else -> Unknown
            }
        }
    }

    data class ListenerFailure(val id: Long, val reason: FailureReason)

    data class Snapshot(
        val appliedRevision: Long = 0L,
        val listening: Set<Endpoint> = emptySet(),
        val viewers: List<ViewerInfo> = emptyList(),
        val fatalCause: Throwable? = null,
        val failures: Map<Endpoint, ListenerFailure> = emptyMap(),
    )

    // Unrelated configuration updates and successful accepts must not replenish the bind budget.
    private class Listener(val address: Endpoint) {
        var channel: ServerSocketChannel? = null
        var attempts = 0
        var retryAtMillis = Long.MAX_VALUE
        var failure: ListenerFailure? = null
        var acceptFailed = false
    }

    private class StopDeadline(val expiresAtMillis: Long, val pending: List<PendingWrite>)

    private val state = MutableStateFlow(Snapshot())
    val snapshot: StateFlow<Snapshot> = state.asStateFlow()
    private val stopped = CompletableDeferred<Unit>()
    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    private val runnableConnections = ConcurrentLinkedQueue<RfbConnection>()
    private val listeners = mutableMapOf<Endpoint, Listener>()
    private var reportedListenerFailure: FailureReason? = null
    private val connections = mutableSetOf<RfbConnection>()
    private val disconnected = ArrayDeque<ViewerTraffic>(DISCONNECTED_LIMIT)
    private var retiredBytes = 0L

    @Volatile
    private var trafficSources = TrafficSources(emptyList(), emptyList(), 0L)

    private val dueConnections = ArrayList<RfbConnection>()
    private val stopDeadlines = PriorityQueue<StopDeadline>(compareBy { it.expiresAtMillis })
    private val limiter = LoginLimiter()

    // Keystore operations must not occupy the workers needed by established TLS sessions.
    private val setupWorkers = ThreadPoolExecutor(
        2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(HANDSHAKE_LIMIT), workerThreadFactory("VNC setup"),
    )

    // Each connection queues at most one task and removes it on retirement if still queued.
    private val recordWorkers = ThreadPoolExecutor(
        2, 2, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), workerThreadFactory("VNC record"),
    )
    private var nextRevision = 0L
    private var appliedRevision = 0L
    private var nextId = 0L
    private var pendingHandshakes = 0
    private var nextFailureId = 0L
    private var bindRetryAtMillis = Long.MAX_VALUE
    private var snapshotDirty = false
    private var cleanupFailure: Throwable? = null
    private lateinit var configuration: Configuration
    internal val streamName: String get() = configuration.streamName
    internal val fallbackSize: FramebufferSize get() = configuration.fallbackSize

    @Volatile
    internal var stopping = false
        private set

    @Volatile
    private var selector: Selector? = null

    private val selectorThread = thread(start = false, name = "VNC selector", block = ::run)

    init {
        selectorThread.start()
    }

    /**
     * Sample on the caller. The selector publishes membership and retired totals together, so a
     * disconnect during sampling cannot lose or double-count the final socket writes.
     */
    fun traffic(): Traffic {
        val sources = trafficSources
        val now = SystemClock.elapsedRealtime()
        var bytesSent = sources.retiredBytes
        val viewers = buildList {
            for (counter in sources.active) {
                val viewer = counter.sample()
                bytesSent += viewer.bytesSent
                add(viewer)
            }
            for (viewer in sources.disconnected) {
                if (now - checkNotNull(viewer.disconnectedAtElapsedMillis) >= DISCONNECTED_HOLD.inWholeMilliseconds) break
                add(viewer)
            }
        }
        return Traffic(bytesSent, viewers)
    }

    /**
     * Returns the requested revision. The selector applies configurations in order because
     * removing and re-adding an address revokes its sessions. [snapshot] can skip intermediate revisions.
     */
    @Synchronized
    fun configure(next: Configuration): Long {
        val requestedRevision = ++nextRevision
        post { applyConfiguration(requestedRevision, next) }
        return requestedRevision
    }

    /**
     * Retries only the current [failure] at [revision] and ignores stale requests.
     * [onAccepted] runs on the selector after the bind attempt, even if binding fails.
     */
    fun retryListener(address: Endpoint, revision: Long, failure: ListenerFailure, onAccepted: () -> Unit) {
        post {
            // Another tap may have consumed this failure before the command reached the selector.
            val listener = listeners[address] ?: return@post
            if (stopping || appliedRevision != revision || listener.failure != failure) return@post
            listener.attempts = 0
            bind(listener)
            onAccepted()
        }
    }

    private fun applyConfiguration(requestedRevision: Long, next: Configuration) {
        val portChanged = appliedRevision != 0L && configuration.port != next.port
        val revokeSessions = appliedRevision != 0L && accessChanged(next)
        appliedRevision = requestedRevision
        configuration = next
        limiter.configure(next.limitFailedLogins, next.blockMinutes)
        connections.filter {
            revokeSessions || portChanged || it.address !in next.permitted || it.admissionClosed
        }.forEach { disconnect(it) }
        if (revokeSessions) disconnected.clear()
        reconcileListeners(portChanged)
        snapshotDirty = true
    }

    // Reloading the same certificate preserves admitted viewers.
    // Retiring the old handle blocks its pending handshakes.
    private fun accessChanged(next: Configuration): Boolean =
        configuration.profile != next.profile || configuration.password != next.password ||
                (next.profile == AccessProfile.X509Plain && configuration.identity?.certificate != next.identity?.certificate)

    private fun reconcileListeners(portChanged: Boolean) {
        val retired = listeners.keys.filter { portChanged || it !in configuration.permitted }
        for (address in retired) closeListener(checkNotNull(listeners.remove(address)))
        // A cancelled key can keep its endpoint bound until the selector deregisters it.
        if (retired.isNotEmpty()) checkNotNull(selector).selectNow()
        for (address in configuration.permitted) {
            if (address in listeners) continue
            val listener = Listener(address)
            listeners[address] = listener
            bind(listener)
        }
    }

    /** [stoppedAtElapsedMillis] is sampled at the first accepted Stop, before Engine shutdown. */
    fun trackStop(pending: List<PendingWrite>, stoppedAtElapsedMillis: Long) {
        if (pending.isEmpty()) return
        val deadline = StopDeadline(stoppedAtElapsedMillis + STOP_WRITE_TIMEOUT.inWholeMilliseconds, pending)
        post { stopDeadlines.add(deadline) }
    }

    /** Close admission without waiting for selector, encoder or Keystore work. */
    fun requestStop() {
        stopping = true
        selector?.wakeup()
    }

    /**
     * Waits for transport cleanup, including worker termination.
     * Rethrows the first release failure. Cancelling this wait leaves cleanup running.
     */
    suspend fun stop() {
        requestStop()
        stopped.await()
    }

    private fun post(command: () -> Unit) {
        if (stopping) return
        commands.add(command)
        selector?.wakeup()
    }

    internal fun enqueue(connection: RfbConnection) {
        if (stopping) return
        runnableConnections.add(connection)
        if (Thread.currentThread() !== selectorThread) selector?.wakeup()
    }

    // A Stop can be posted or become due between partial writes in a single selector turn.
    internal fun shouldYield(): Boolean = stopping || commands.isNotEmpty() ||
            (stopDeadlines.isNotEmpty() && SystemClock.elapsedRealtime() >= stopDeadlines.element().expiresAtMillis)

    internal fun execute(task: Runnable, handshake: Boolean) {
        (if (handshake) setupWorkers else recordWorkers).execute(task)
    }

    internal fun cancel(task: Runnable, handshake: Boolean): Boolean =
        (if (handshake) setupWorkers else recordWorkers).remove(task)

    internal fun onViewerAdmitted() {
        pendingHandshakes--
        snapshotDirty = true
    }

    internal fun disconnect(connection: RfbConnection, warning: Warning? = null) {
        if (!connections.remove(connection)) return
        val counter = connection.counter
        if (counter == null) {
            pendingHandshakes--
        } else {
            snapshotDirty = true
            retiredBytes += counter.bytesSent
        }
        attemptRelease("connection") { connection.retire() }
        if (counter != null && !stopping) {
            if (disconnected.size == DISCONNECTED_LIMIT) disconnected.removeLast()
            val reason = if (connection.unsupportedFormat) Warning.UnsupportedPixelFormat else warning
            disconnected.addFirst(counter.sample(SystemClock.elapsedRealtime(), reason))
            if (reason != null) onWarning(reason)
        }
    }

    /** A failed release affects the final cleanup receipt, never other viewers' admission. */
    private inline fun attemptRelease(step: String, release: () -> Unit) {
        try {
            release()
        } catch (failure: Throwable) {
            if (cleanupFailure == null) {
                cleanupFailure = failure
                onCleanupFailure(step, failure)
            }
        }
    }

    private fun run() {
        var failure: Throwable? = null
        try {
            val opened = Selector.open()
            selector = opened
            try {
                loop(opened)
            } finally {
                stopping = true
                selector = null
                connections.toList().forEach { disconnect(it) }
                listeners.values.forEach(::closeListener)
                listeners.clear()
                attemptRelease("selector") { opened.close() }
            }
        } catch (cause: Throwable) {
            failure = cause
        } finally {
            stopping = true
            disconnected.clear()
            trafficSources = TrafficSources(emptyList(), emptyList(), retiredBytes)
            state.value = Snapshot(fatalCause = failure)
            commands.clear()
            runnableConnections.clear()
            stopDeadlines.clear()
            attemptRelease("setupWorkers") { setupWorkers.shutdownNow() }
            attemptRelease("recordWorkers") { recordWorkers.shutdownNow() }
            attemptRelease("setupWorkers") { check(setupWorkers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) }
            attemptRelease("recordWorkers") { check(recordWorkers.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) }
            val cause = cleanupFailure
            if (cause == null) stopped.complete(Unit) else stopped.completeExceptionally(cause)
        }
    }

    private fun loop(selector: Selector) {
        while (!stopping) {
            // Both select and selectNow can consume a wakeup. Always check both queues afterwards.
            while (!stopping) (commands.poll() ?: break).invoke()
            if (stopping) return
            checkTimers()
            dispatchSelectedKeys(selector)
            processReadyConnections()
            if (snapshotDirty) publishSnapshot()
            var deadline = minOf(stopDeadlines.peek()?.expiresAtMillis ?: Long.MAX_VALUE, bindRetryAtMillis)
            for (connection in connections) deadline = minOf(deadline, connection.deadlineMillis)
            val timeout = deadline - SystemClock.elapsedRealtime()
            when {
                stopping -> return
                commands.isNotEmpty() || runnableConnections.isNotEmpty() || timeout <= 0 -> selector.selectNow()
                deadline == Long.MAX_VALUE -> selector.select()
                else -> selector.select(timeout)
            }
        }
    }

    private fun publishSnapshot() {
        // Only listener mutations can change these deadlines. Avoid scanning failures on every socket event.
        bindRetryAtMillis = listeners.values.minOfOrNull { it.retryAtMillis } ?: Long.MAX_VALUE
        val listening = mutableSetOf<Endpoint>()
        val failures = mutableMapOf<Endpoint, ListenerFailure>()
        for ((address, listener) in listeners) {
            if (listener.channel != null) listening.add(address)
            listener.failure?.let { failures[address] = it }
        }
        val active = connections.mapNotNull { it.counter }
        trafficSources = TrafficSources(active, disconnected.toList(), retiredBytes)
        state.value = Snapshot(
            appliedRevision = appliedRevision,
            listening = listening,
            failures = failures,
            viewers = active.map { it.info },
        )
        snapshotDirty = false
    }

    private fun dispatchSelectedKeys(selector: Selector) {
        val selected = selector.selectedKeys().iterator()
        while (selected.hasNext() && !stopping) {
            val key = selected.next()
            selected.remove()
            if (!key.isValid) continue
            when (val attachment = key.attachment()) {
                is Listener -> accept(attachment, key.channel() as ServerSocketChannel)
                is RfbConnection -> attachment.onSelected()
            }
        }
    }

    private fun processReadyConnections() {
        // Sample once so connections that reschedule themselves cannot extend this batch.
        val turns = minOf(runnableConnections.size, CONNECTION_BATCH)
        repeat(turns) {
            if (shouldYield()) return
            val connection = runnableConnections.poll() ?: return
            isolate(connection) { connection.processTurn() }
        }
    }

    private fun checkTimers() {
        val now = SystemClock.elapsedRealtime()
        while (stopDeadlines.isNotEmpty() && stopDeadlines.element().expiresAtMillis <= now) {
            for (write in stopDeadlines.remove().pending) {
                // Only a still unfinished write closes its viewer, which then signals the connection.
                write.expire()
            }
        }
        if (now >= bindRetryAtMillis) {
            for (listener in listeners.values) {
                if (listener.retryAtMillis <= now) bind(listener)
            }
        }
        for (connection in connections) {
            if (connection.deadlineMillis <= now || connection.admissionClosed) dueConnections.add(connection)
        }
        for (connection in dueConnections) isolate(connection) { connection.checkDeadline(now) }
        dueConnections.clear()
    }

    private inline fun isolate(connection: RfbConnection, operation: () -> Unit) {
        try {
            operation()
        } catch (_: Exception) {
            disconnect(connection)
        } catch (_: OutOfMemoryError) {
            disconnect(connection)
        }
    }

    private fun bind(listener: Listener) {
        listener.attempts++
        listener.retryAtMillis = Long.MAX_VALUE
        listener.failure = null
        listener.acceptFailed = false
        try {
            val channel = ServerSocketChannel.open()
            listener.channel = channel
            channel.configureBlocking(false)
            channel.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            channel.bind(InetSocketAddress(listener.address.ip, configuration.port))
            channel.register(checkNotNull(selector), SelectionKey.OP_ACCEPT, listener)
            reportedListenerFailure = null
            snapshotDirty = true
        } catch (cause: Exception) {
            failListener(listener, "bind", cause)
        }
    }

    private fun failListener(listener: Listener, stage: String, cause: Exception) {
        closeListener(listener)
        connections.filter { it.address === listener.address }.forEach { disconnect(it) }
        if (listener.attempts < MAX_BIND_ATTEMPTS) {
            listener.retryAtMillis = SystemClock.elapsedRealtime() + BIND_RETRY_DELAY.inWholeMilliseconds
        } else {
            val reason = FailureReason.from(cause)
            listener.failure = ListenerFailure(++nextFailureId, reason)
            if (!stopping && (reason == FailureReason.Unknown || listeners.values.all { it.failure != null })) {
                reportListenerFailure(stage, reason, cause)
            }
        }
        snapshotDirty = true
    }

    private fun reportListenerFailure(stage: String, reason: FailureReason, cause: Exception) {
        if (log == null || reportedListenerFailure == FailureReason.Unknown || cause is java.util.concurrent.CancellationException) return
        val message = "VNC listener failed: stage=$stage, reason=$reason, type=${cause.javaClass.name}"
        if (reason == FailureReason.Unknown) {
            val sanitized = Exception("VNC listener failed").apply { stackTrace = cause.stackTrace }
            log.e("Listener.failure", message, sanitized)
        } else if (reportedListenerFailure == null) {
            log.w("Listener.failure", message)
        }
        reportedListenerFailure = reason
    }

    private fun closeListener(listener: Listener) {
        val channel = listener.channel ?: return
        listener.channel = null
        attemptRelease("listener") { channel.close() }
    }

    private fun accept(listener: Listener, channel: ServerSocketChannel) {
        if (listener.channel !== channel) return
        var remaining = ACCEPT_BATCH
        while (remaining > 0) {
            if (stopping || commands.isNotEmpty()) return
            val socket = try {
                channel.accept() ?: return
            } catch (cause: Exception) {
                // A backlog reset may be transient. Tolerate one I/O error until an accept succeeds or the listener is rebound.
                if (cause is IOException && channel.isOpen && !listener.acceptFailed) {
                    listener.acceptFailed = true
                    continue
                }
                failListener(listener, "accept", cause)
                return
            }
            listener.acceptFailed = false
            remaining--
            val acceptedAtMillis = SystemClock.elapsedRealtime()
            try {
                if (pendingHandshakes < HANDSHAKE_LIMIT && startHandshake(listener.address, socket, acceptedAtMillis)) continue
            } catch (_: Exception) {
                // Failure to initialize one accepted socket does not retire the listener.
            } catch (_: OutOfMemoryError) {
                // Refuse this setup without admitting a partially initialized connection.
            }
            attemptRelease("socket") { socket.close() }
        }
    }

    private fun startHandshake(address: Endpoint, socket: SocketChannel, acceptedAtMillis: Long): Boolean {
        val password = configuration.password ?: return false
        if (!configuration.profile.isValidPassword(password.value)) return false
        val tlsIdentity = if (configuration.profile == AccessProfile.X509Plain) {
            configuration.identity?.takeIf { it.available } ?: return false
        } else null

        // Accepted channels default to blocking even though the listener is nonblocking.
        socket.configureBlocking(false)
        socket.setOption(StandardSocketOptions.TCP_NODELAY, true)
        try {
            socket.setOption(StandardSocketOptions.SO_KEEPALIVE, true)
        } catch (_: Exception) {
            // Optional TCP probes must not prevent an otherwise valid handshake.
        }
        val peer = socket.remoteAddress as InetSocketAddress
        val key = socket.register(checkNotNull(selector), 0)
        val handshake = RfbHandshake(peer.address, limiter, configuration.profile, password)
        val connection = RfbConnection(
            server = this,
            address = address,
            id = ++nextId,
            peer = peer.address,
            channel = socket,
            key = key,
            identity = tlsIdentity,
            handshake = handshake,
            acceptedAtMillis = acceptedAtMillis,
            remotePort = peer.port,
        )
        key.attach(connection)
        connections.add(connection)
        pendingHandshakes++
        isolate(connection) { connection.schedule() }
        return true
    }

    private companion object {
        fun workerThreadFactory(prefix: String): ThreadFactory {
            val factory = Executors.defaultThreadFactory()
            val sequence = AtomicInteger()
            return ThreadFactory { task ->
                factory.newThread(task).apply { name = "$prefix-${sequence.incrementAndGet()}" }
            }
        }

        const val HANDSHAKE_LIMIT = 8
        const val DISCONNECTED_LIMIT = 128
        val DISCONNECTED_HOLD = 5.seconds
        const val ACCEPT_BATCH = 8
        const val MAX_BIND_ATTEMPTS = 3
        const val CONNECTION_BATCH = 32
        val BIND_RETRY_DELAY = 250.milliseconds
        val STOP_WRITE_TIMEOUT = 3.seconds
    }
}
