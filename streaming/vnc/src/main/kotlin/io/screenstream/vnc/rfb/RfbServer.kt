package io.screenstream.vnc.rfb

import android.system.ErrnoException
import android.system.OsConstants
import io.screenstream.capture.vnc.VncIdleImage
import io.screenstream.vnc.networkaddress.IpAddressKey
import io.screenstream.vnc.rfb.framebuffer.RfbFramebuffer
import io.screenstream.vnc.rfb.framebuffer.RfbFramebufferChangeSignal
import io.screenstream.vnc.rfb.framebuffer.RfbUpdatePayloadBudget
import io.screenstream.vnc.rfb.security.RfbSecurityConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class RfbServer(
    scope: CoroutineScope,
    private val framebuffers: StateFlow<RfbFramebuffer>,
    private val idleImage: VncIdleImage,
    private val port: Int,
    private val security: RfbSecurityConfig,
    private val streamName: () -> String,
) : AutoCloseable {
    init {
        require(port in 1..0xffff) { "Invalid VNC port" }
    }

    private val serverJob = Job(scope.coroutineContext[Job])
    private val serverScope = CoroutineScope(scope.coroutineContext + serverJob + Dispatchers.Default)

    // Each concrete listener blocks in accept independently.
    private val acceptDispatcher = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE)

    // Idle readers can stay blocked indefinitely. Keep peers off the accept and default I/O views.
    private val clientDispatcher = Dispatchers.IO.limitedParallelism(Int.MAX_VALUE)
    private val socketControlExecutor = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "VNC socket control") }.apply {
        removeOnCancelPolicy = true
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
    }
    private val socketControlDispatcher = socketControlExecutor.asCoroutineDispatcher()
    private val framebufferChanges = RfbFramebufferChangeSignal()
    private val payloadBudget = RfbUpdatePayloadBudget()
    private val writeLimiter = RfbSocketWriteLimiter()
    private val gracefulTlsCloseRequested = CompletableDeferred<Unit>()
    private val noTlsCloseRequest = CompletableDeferred<Unit>()
    private val lifecycleLock = Any()
    private var closed = false
    private var plannedBindings = emptyMap<IpAddressKey, Binding>()
    private val clients = HashSet<ClientConnection>()

    private val mutableClientCount = MutableStateFlow(0)
    val clientCount: StateFlow<Int> = mutableClientCount.asStateFlow()

    private val mutableBindings = MutableStateFlow(Bindings())
    val bindings: StateFlow<Bindings> = mutableBindings.asStateFlow()

    init {
        serverJob.invokeOnCompletion { socketControlExecutor.shutdown() }
        serverScope.launch(socketControlDispatcher, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                stopAccepting()
                // Release blocked socket calls before their jobs can finish, even when I/O workers are busy.
                val sockets = synchronized(lifecycleLock) { clients.map { it.socket } }
                sockets.forEach(Socket::abortTcpConnection)
            }
        }
        serverScope.launch { framebuffers.collect { framebufferChanges.signalChange() } }
    }

    /** Retires removed bindings and their peers before returning. New binds complete independently. */
    fun updateBindings(addresses: Collection<InetAddress>) {
        val desiredAddresses = addresses.associateBy(::IpAddressKey)
        require(desiredAddresses.values.none { it.isAnyLocalAddress || it.isMulticastAddress }) {
            "Select unicast VNC bind addresses"
        }
        val (addedBindings, retiredClients) = synchronized(lifecycleLock) {
            if (closed || !serverJob.isActive) return
            val previousBindings = plannedBindings
            val added = mutableListOf<Binding>()
            plannedBindings = desiredAddresses.mapValues { (key, address) ->
                previousBindings[key] ?: Binding(key, InetSocketAddress(address, port)).also(added::add)
            }
            val retired = previousBindings.values.filter { it.key !in plannedBindings }.flatMap(::retireBinding)
            publishBindings()
            added to retired
        }
        retiredClients.forEach(ClientConnection::abort)
        addedBindings.forEach(::launchBinding)
    }

    fun retryBinding(address: InetAddress): Boolean {
        val key = IpAddressKey(address)
        val replacement = synchronized(lifecycleLock) {
            if (closed || !serverJob.isActive) return false
            val previous = plannedBindings[key] ?: return false
            if (previous.state != BindingState.Failed) return false
            val next = Binding(key, previous.endpoint)
            plannedBindings = plannedBindings + (key to next)
            publishBindings()
            next
        }
        launchBinding(replacement)
        return true
    }

    private fun launchBinding(binding: Binding) {
        serverScope.launch(acceptDispatcher) { listenWithRetry(binding) }
    }

    private suspend fun listenWithRetry(binding: Binding) {
        for (attempt in 1..MAX_BIND_ATTEMPTS) {
            if (!synchronized(lifecycleLock) { isCurrentBinding(binding) }) return
            try {
                listenOnce(binding)
                return
            } catch (failure: IOException) {
                if (failure.isPermissionDenied()) break
                val retry = synchronized(lifecycleLock) {
                    if (!isCurrentBinding(binding)) return
                    binding.socket = null
                    binding.state == BindingState.Pending && attempt < MAX_BIND_ATTEMPTS
                }
                if (!retry) break
                delay(BIND_RETRY_DELAY_MS)
            } catch (_: SecurityException) {
                break
            }
        }
        failBinding(binding)
    }

    private fun IOException.isPermissionDenied(): Boolean = when (val cause = cause) {
        is SecurityException -> true
        is ErrnoException -> cause.errno == OsConstants.EACCES || cause.errno == OsConstants.EPERM
        else -> false
    }

    private fun listenOnce(binding: Binding) {
        ServerSocket().use { listenerSocket ->
            synchronized(lifecycleLock) {
                if (!isCurrentBinding(binding)) return
                binding.socket = listenerSocket
            }
            listenerSocket.reuseAddress = true
            listenerSocket.bind(binding.endpoint)
            synchronized(lifecycleLock) {
                if (!isCurrentBinding(binding)) return
                binding.state = BindingState.Listening
                publishBindings()
            }
            while (serverJob.isActive && !listenerSocket.isClosed) {
                startClientSession(binding, listenerSocket.accept())
            }
        }
    }

    private fun failBinding(binding: Binding) {
        val retiredClients = synchronized(lifecycleLock) {
            if (!isCurrentBinding(binding)) return
            binding.state = BindingState.Failed
            retireBinding(binding).also { publishBindings() }
        }
        retiredClients.forEach(ClientConnection::abort)
    }

    // Call under lifecycleLock so a late bind or accept cannot affect a replacement binding.
    private fun isCurrentBinding(binding: Binding): Boolean =
        !closed && serverJob.isActive && plannedBindings[binding.key] === binding

    private fun retireBinding(binding: Binding): List<ClientConnection> {
        binding.socket?.closeQuietly()
        binding.socket = null
        val retiredClients = clients.filter { it.binding === binding }
        mutableClientCount.value -= retiredClients.count { it.initialized }
        retiredClients.forEach { it.initialized = false }
        return retiredClients
    }

    private fun publishBindings() {
        val endpointsByState = plannedBindings.values.groupBy({ it.state }, { it.endpoint })
        mutableBindings.value = Bindings(
            endpoints = endpointsByState[BindingState.Listening].orEmpty(),
            pendingEndpoints = endpointsByState[BindingState.Pending].orEmpty(),
            failedEndpoints = endpointsByState[BindingState.Failed].orEmpty(),
        )
    }

    private fun startClientSession(binding: Binding, socket: Socket) {
        val client = synchronized(lifecycleLock) {
            if (!isCurrentBinding(binding)) return@synchronized null
            val connection = ClientConnection(binding, socket)
            clients.add(connection)
            connection
        }
        if (client == null) {
            socket.abortTcpConnection()
            return
        }

        client.job.invokeOnCompletion {
            socket.abortTcpConnection()
            val canFinishShutdown = synchronized(lifecycleLock) {
                clients.remove(client)
                if (!closed && client.initialized) mutableClientCount.value--
                closed && clients.isEmpty()
            }
            if (canFinishShutdown) serverJob.cancel()
        }
        client.job.start()
    }

    private suspend fun runClientSession(client: ClientConnection) {
        try {
            client.socket.tcpNoDelay = true
            val tlsCloseRequested = if (security.mode.usesTls) gracefulTlsCloseRequested else noTlsCloseRequest
            val session = RfbClientSession(
                socket = client.socket,
                framebuffers = framebuffers,
                idleImage = idleImage,
                framebufferChanges = framebufferChanges,
                payloadBudget = payloadBudget,
                writeLimiter = writeLimiter,
                socketDeadlineExecutor = socketControlExecutor,
                tlsCloseRequested = tlsCloseRequested,
                streamName = streamName,
            )
            session.run(security) {
                synchronized(lifecycleLock) {
                    if (!isCurrentBinding(client.binding) || client.binding.state != BindingState.Listening) return@synchronized false
                    client.initialized = true
                    mutableClientCount.value++
                    true
                }
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // A failure servicing one peer only retires that connection.
        }
    }

    override fun close() {
        stopAccepting()
        serverJob.cancel()
    }

    /** Cuts off peers on revoked addresses even while graceful shutdown is draining them. */
    fun abortClientsOn(addresses: Collection<InetAddress>) {
        if (addresses.isEmpty()) return
        val keys = addresses.mapTo(HashSet(), ::IpAddressKey)
        val affected = synchronized(lifecycleLock) { clients.filter { it.binding.key in keys } }
        affected.forEach(ClientConnection::abort)
    }

    fun closeGracefully() {
        if (!stopAccepting(graceful = true)) return
        serverScope.launch(socketControlDispatcher) {
            val snapshot = synchronized(lifecycleLock) { clients.toList() }
            if (snapshot.isEmpty()) {
                serverJob.cancel()
                return@launch
            }
            snapshot.forEach { client -> if (!client.initialized || !security.mode.usesTls) client.abort() }
        }
    }

    private fun stopAccepting(graceful: Boolean = false): Boolean {
        val listenerSockets = synchronized(lifecycleLock) {
            if (closed) return false
            closed = true
            mutableClientCount.value = 0
            // The writer owns the TLS alert. The shared deadline aborts raw sockets if a writer remains blocked.
            if (graceful && clients.isNotEmpty()) {
                socketControlExecutor.schedule({ serverJob.cancel() }, TLS_CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
            val sockets = plannedBindings.values.mapNotNull { it.socket }
            plannedBindings = emptyMap()
            publishBindings()
            sockets
        }
        listenerSockets.forEach(ServerSocket::closeQuietly)
        if (graceful) gracefulTlsCloseRequested.complete(Unit)
        payloadBudget.stop()
        writeLimiter.stop()
        return true
    }

    suspend fun awaitClosed() {
        serverJob.join()
    }

    class Bindings(
        endpoints: List<InetSocketAddress> = emptyList(),
        pendingEndpoints: List<InetSocketAddress> = emptyList(),
        failedEndpoints: List<InetSocketAddress> = emptyList(),
    ) {
        val endpoints: List<InetSocketAddress> = Collections.unmodifiableList(ArrayList(endpoints))
        val pendingEndpoints: List<InetSocketAddress> = Collections.unmodifiableList(ArrayList(pendingEndpoints))
        val failedEndpoints: List<InetSocketAddress> = Collections.unmodifiableList(ArrayList(failedEndpoints))
        val pending: Boolean get() = pendingEndpoints.isNotEmpty()
        val failed: Boolean get() = failedEndpoints.isNotEmpty()

        // InetSocketAddress equality ignores the IPv6 scope, including during StateFlow conflation.
        private val endpointKeys = listOf(this.endpoints, this.pendingEndpoints, this.failedEndpoints).map { addresses ->
            addresses.map { IpAddressKey(it.address) to it.port }
        }

        override fun equals(other: Any?): Boolean = other is Bindings && endpointKeys == other.endpointKeys

        override fun hashCode(): Int = endpointKeys.hashCode()
    }

    private class Binding(val key: IpAddressKey, val endpoint: InetSocketAddress) {
        var socket: ServerSocket? = null
        var state = BindingState.Pending
    }

    private enum class BindingState { Pending, Listening, Failed }

    private inner class ClientConnection(val binding: Binding, val socket: Socket) {
        var initialized = false
        val job = serverScope.launch(clientDispatcher, start = CoroutineStart.LAZY) { runClientSession(this@ClientConnection) }

        fun abort() {
            socket.abortTcpConnection()
            job.cancel()
        }
    }

    private companion object {
        const val MAX_BIND_ATTEMPTS = 3
        const val BIND_RETRY_DELAY_MS = 250L
        const val TLS_CLOSE_TIMEOUT_MS = 750L
    }
}
