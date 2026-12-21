package io.screenstream.mjpeg.http

import android.content.Context
import android.os.SystemClock
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.http.HttpDelivery.Info
import io.screenstream.mjpeg.http.HttpDelivery.MediaFormat
import io.screenstream.mjpeg.http.HttpDelivery.ServerFailure
import io.screenstream.mjpeg.http.HttpDelivery.ServerInfo
import io.screenstream.mjpeg.http.HttpDelivery.ServerState
import io.screenstream.mjpeg.http.media.JpegResponse
import io.screenstream.mjpeg.http.media.JpegStore
import io.screenstream.mjpeg.http.web.WebRoutes
import io.screenstream.mjpeg.http.web.WebRoutes.WebSocketAdmission
import io.screenstream.mjpeg.http.web.WebState
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.reportMjpegFailure
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import io.screenstream.mjpeg.settings.WebPageSettings
import io.screenstream.mjpeg.sharesCauseWith
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.annotation.Factory
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import java.io.IOException
import java.net.BindException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Protects the server plan and request admission with one monitor. Listener startup and shutdown
 * run outside it. JPEG writers do not acquire this monitor per frame.
 */
@Suppress("unused")
@Factory(binds = [HttpDelivery::class])
internal class KtorHttpDelivery(
    context: Context,
    private val listenerFactory: (Job, String, Int, Application.(HttpListener) -> Unit) -> HttpListener = ::CioHttpListener,
) : HttpDelivery, WebRoutes.RequestHandler, KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    private val controlMonitor = Any()
    private val runtimeJob = SupervisorJob()
    private val runtimeScope = CoroutineScope(
        runtimeJob + Dispatchers.IO + CoroutineExceptionHandler { _, cause ->
            fail("Http.work", "HTTP worker failed", cause)
        },
    )

    override val info: StateFlow<Info>
        field = MutableStateFlow(Info())
    override val webState: StateFlow<WebState?>
        field = MutableStateFlow(null)

    private val access = HttpAccess()
    private val jpegStore = JpegStore()
    private val webRoutes = WebRoutes(context, this)
    private val plannedServers = LinkedHashMap<SocketKey, PlannedServer>()
    private val socketOwners = HashMap<SocketKey, SocketOwner>()
    private val requests = HttpRequests()
    private var started = false
    private var closing = false
    private var fatalCause: Throwable? = null
    private var cleanupCause: Throwable? = null
    private var pageSettings = WebPageSettings()

    private val sampler = runtimeScope.launch(start = CoroutineStart.LAZY) {
        while (true) {
            delay(STATISTICS_INTERVAL)
            synchronized(controlMonitor) {
                if (closing) return@launch
                sampleAndPublishStatisticsLocked()
            }
        }
    }

    private val cleanup = CoroutineScope(Dispatchers.IO).async(start = CoroutineStart.LAZY) {
        try {
            // CIO calls belong to engine children; WebSocket handlers join their detached default sessions.
            // CIO may finish closing accepted client sockets asynchronously after these jobs complete.
            runtimeJob.join()
            synchronized(controlMonitor) {
                socketOwners.clear()
                sampleAndPublishStatisticsLocked()
            }
        } catch (cause: Throwable) {
            if (synchronized(controlMonitor) { cleanupCause == null && !cause.sharesCauseWith(fatalCause) }) {
                log.reportMjpegFailure("Http.cleanup", "HTTP cleanup failed", cause)
            }
            throw cause
        }
        synchronized(controlMonitor) { cleanupCause }?.let { throw it }
    }

    override val appliedToken: SecretValue?
        get() = synchronized(controlMonitor) { access.token }

    override suspend fun start(
        accessSettings: AccessSettings,
        postStopImage: PostStopImage,
        webSettings: WebPageSettings,
        logoBytes: ByteArray,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val owners = synchronized(controlMonitor) {
            if (started || closing) return false
            jpegStore.installLogo(logoBytes)
            updateConfigurationLocked(accessSettings, postStopImage, webSettings)
            started = true
            publishWebStateLocked()
            addSocketOwnersLocked()
        }
        launchSocketOwners(owners)
        sampler.start()
        return synchronized(controlMonitor) { !closing }
    }

    override suspend fun configureServers(addresses: List<AddressGroup>, port: Int) {
        currentCoroutineContext().ensureActive()
        val listeners = mutableListOf<HttpListener>()
        val jobsToCancel = mutableListOf<Job>()
        val owners = synchronized(controlMonitor) {
            if (closing) return
            require(port in 1..65535)
            require(addresses.mapTo(HashSet()) { it.ip }.size == addresses.size) { "Duplicate scoped sockets" }
            val retiringServers = plannedServers.toMutableMap()
            plannedServers.clear()
            for (address in addresses) {
                val key = SocketKey(address.ip, port)
                val previous = retiringServers[key]
                if (previous != null && address.retainsInterfacesOf(previous.address)) {
                    retiringServers.remove(key)
                    previous.address = address
                    plannedServers[key] = previous
                } else {
                    plannedServers[key] = PlannedServer(address, key)
                }
            }
            for (server in retiringServers.values) {
                val listener = server.listener ?: continue
                listeners.add(listener)
                jobsToCancel.addAll(requests.cutoff(listener, server.id, SystemClock.elapsedRealtime()))
            }
            socketOwners.values.forEach { it.changes.trySend(Unit) }
            val newOwners = addSocketOwnersLocked()
            publishControlInfoLocked()
            newOwners
        }
        // Accepted owners start independently of caller cancellation, before fallible cutoff actions.
        launchSocketOwners(owners)
        try {
            listeners.forEach(HttpListener::requestStop)
            jobsToCancel.forEach(Job::cancel)
        } catch (cause: Throwable) {
            recordCleanupFailure("Http.cleanup", "HTTP cutoff failed", cause)
            requestStop()
            throw cause
        }
    }

    override fun retryServer(id: Uuid) {
        val ownerChanges = synchronized(controlMonitor) {
            if (!started || closing) return
            val server = plannedServers.values.firstOrNull { it.id == id && it.state is ServerState.Failed } ?: return
            server.bindAttempts = 0
            server.state = ServerState.Pending
            publishControlInfoLocked()
            checkNotNull(socketOwners[server.key]).changes
        }
        ownerChanges.trySend(Unit)
    }

    override fun updateConfiguration(accessSettings: AccessSettings, postStopImage: PostStopImage, webSettings: WebPageSettings): Boolean {
        val webSocketJobsToCancel = synchronized(controlMonitor) {
            if (!started || closing) return false
            updateConfigurationLocked(accessSettings, postStopImage, webSettings)
        }
        webSocketJobsToCancel.forEach(Job::cancel)
        return true
    }

    override fun registerCapture(id: CaptureAttemptId, initialCaptureGeneration: Any): Boolean = synchronized(controlMonitor) {
        if (!started || closing || !jpegStore.registerCapture(id, initialCaptureGeneration)) return false
        publishWebStateLocked()
        true
    }

    override fun updateCaptureStatus(id: CaptureAttemptId, status: Status, captureGeneration: Any?) {
        try {
            synchronized(controlMonitor) {
                jpegStore.updateCaptureStatus(id, status, captureGeneration)
                publishWebStateLocked()
            }
        } catch (cause: Throwable) {
            fail("Http.captureState", "HTTP capture state update failed", cause)
        }
    }

    override fun offerJpeg(expectedCaptureGeneration: Any, byteCount: Int, copyTo: (ByteArray) -> Unit) {
        val imageKindChanged = jpegStore.offerJpeg(expectedCaptureGeneration, byteCount, copyTo)
        if (!imageKindChanged) return
        synchronized(controlMonitor) { publishWebStateLocked() }
    }

    private fun fail(tag: String, message: String, cause: Throwable) {
        try {
            val first = synchronized(controlMonitor) {
                val report = fatalCause == null
                fatalCause = fatalCause ?: cause
                publishControlInfoLocked()
                report
            }
            if (first) log.reportMjpegFailure(tag, message, cause)
        } finally {
            requestStop()
        }
    }

    override fun requestStop() = requestStop(null)

    private fun requestStop(failure: Throwable?) {
        var report = false
        val work = synchronized(controlMonitor) {
            if (failure != null && fatalCause == null) {
                report = true
                fatalCause = failure
                if (closing) publishControlInfoLocked()
            }
            if (closing) return@synchronized null
            closing = true
            val jobs = requests.closeAll()
            jpegStore.dispose()
            val listeners = plannedServers.values.mapNotNull { it.listener }
            plannedServers.clear()
            publishWebStateLocked()
            publishControlInfoLocked()
            listeners to jobs
        }
        if (report) log.reportMjpegFailure("Http.listener", "HTTP listener worker failed", failure)
        val (listeners, jobs) = work ?: return
        fun requestCancellation(action: () -> Unit) {
            try {
                action()
            } catch (cause: Throwable) {
                recordCleanupFailure("Http.cleanup", "HTTP cancellation failed", cause)
            }
        }
        try {
            listeners.forEach { listener -> requestCancellation { listener.requestStop() } }
            jobs.forEach { job -> requestCancellation { job.cancel() } }
            requestCancellation { runtimeJob.cancel() }
        } finally {
            cleanup.start()
        }
    }

    override suspend fun stop() {
        requestStop()
        cleanup.await()
    }

    private fun recordCleanupFailure(tag: String, message: String, cause: Throwable) {
        val first = synchronized(controlMonitor) {
            val report = cleanupCause == null && !cause.sharesCauseWith(fatalCause)
            cleanupCause = cleanupCause ?: cause
            fatalCause = fatalCause ?: cause
            publishControlInfoLocked()
            report
        }
        if (first) log.reportMjpegFailure(tag, message, cause)
    }

    override fun isListenerActive(listener: HttpListener): Boolean = synchronized(controlMonitor) { isListenerActiveLocked(listener) }

    override fun exchangeToken(listener: HttpListener, token: String?): SecretValue? = synchronized(controlMonitor) {
        if (isListenerActiveLocked(listener)) access.exchangeToken(token) else null
    }

    override fun verifyPin(listener: HttpListener, pin: String?, peerIp: String): HttpAccess.PinResult? = synchronized(controlMonitor) {
        if (isListenerActiveLocked(listener)) access.verifyPin(pin, peerIp, SystemClock.elapsedRealtime()) else null
    }

    override suspend fun respondMedia(
        call: ApplicationCall,
        listener: HttpListener,
        format: MediaFormat,
        token: String?,
        accessCookie: String?,
    ) {
        val job = checkNotNull(call.coroutineContext[Job])
        val admission = synchronized(controlMonitor) {
            admitMediaResponseLocked(call, listener, job, format, token, accessCookie)
        }
        when (admission) {
            is MediaAdmission.Rejected -> {
                if (admission.status == HttpStatusCode.ServiceUnavailable) {
                    call.response.headers.append(HttpHeaders.RetryAfter, "1")
                }
                call.respond(admission.status)
            }

            is MediaAdmission.Accepted -> {
                val writer = admission.writer
                job.invokeOnCompletion {
                    synchronized(controlMonitor) {
                        requests.retireMedia(writer, SystemClock.elapsedRealtime(), isListenerActiveLocked(listener))
                    }
                }
                writer.respond(call)
            }
        }
    }

    private fun admitMediaResponseLocked(
        call: ApplicationCall,
        listener: HttpListener,
        job: Job,
        format: MediaFormat,
        token: String?,
        accessCookie: String?,
    ): MediaAdmission {
        val nowMillis = SystemClock.elapsedRealtime()
        if (!access.allowsViewing(token, accessCookie)) return MediaAdmission.Rejected(HttpStatusCode.Forbidden)
        val server = currentServerForLocked(listener)
        if (server == null || !job.isActive) {
            return MediaAdmission.Rejected(HttpStatusCode.ServiceUnavailable)
        }
        val reader = jpegStore.openReader() ?: return MediaAdmission.Rejected(HttpStatusCode.ServiceUnavailable)
        val writer = JpegResponse(reader, format)
        requests.registerMedia(
            writer = writer,
            listener = listener,
            serverId = server.id,
            remoteIp = call.request.local.remoteAddress,
            remotePort = call.request.local.remotePort,
            job = job,
            nowMillis = nowMillis,
        )
        return MediaAdmission.Accepted(writer)
    }

    override fun admitWebSocket(listener: HttpListener, accessCookie: String?, peerIp: String, requestJob: Job): WebSocketAdmission {
        val credentialGeneration = synchronized(controlMonitor) {
            if (!isListenerActiveLocked(listener) || !requestJob.isActive) {
                throw CancellationException("WebSocket request no longer active")
            }
            if (!access.allowsViewing(null, accessCookie)) {
                val retryAfterMs = access.pinRetryAfterMillis(peerIp, SystemClock.elapsedRealtime()).takeIf { it > 0 }
                return WebSocketAdmission.Denied(retryAfterMs)
            }
            requests.registerWebSocket(listener, requestJob)
            access.credentialGeneration
        }
        requestJob.invokeOnCompletion {
            synchronized(controlMonitor) {
                requests.removeWebSocket(requestJob)
            }
        }
        return WebSocketAdmission.Accepted(credentialGeneration)
    }

    override fun isWebSocketCurrent(listener: HttpListener, credentialGeneration: Long): Boolean = synchronized(controlMonitor) {
        isListenerActiveLocked(listener) && credentialGeneration == access.credentialGeneration
    }

    /** Requires [controlMonitor]. Publishes fresh image and page state, or null before activation and during shutdown. */
    private fun publishWebStateLocked() {
        if (!started || closing) {
            webState.value = null
            return
        }
        val image = jpegStore.snapshot()
        webState.value = WebState(
            credentialGeneration = access.credentialGeneration,
            accessOpen = !access.pinEnabled,
            notice = WebState.noticeFor(image.captureStatus),
            imageKind = image.imageKind,
            display = pageSettings,
        )
    }

    /** Close old readers before admitting new credentials; a writer's acquired JPEG may finish. */
    private fun updateConfigurationLocked(accessSettings: AccessSettings, postStopImage: PostStopImage, webSettings: WebPageSettings): List<Job> {
        if (access.requiresCredentialRotation(accessSettings)) requests.closeMediaReaders()
        val webSocketJobsToCancel = if (access.updateSettings(accessSettings)) {
            val jobs = requests.clearEndpointsAndGetWebSocketJobs()
            if (started) info.value = info.value.copy(clients = emptyList()) else sampleAndPublishStatisticsLocked()
            jobs
        } else emptyList()
        jpegStore.updateFallbackPolicy(postStopImage)
        pageSettings = webSettings
        publishWebStateLocked()
        return webSocketJobsToCancel
    }

    private fun isServerCurrentLocked(server: PlannedServer): Boolean =
        !closing && plannedServers[server.key] === server

    /** Admission requires the exact current transport, including while binding. */
    private fun currentServerForLocked(listener: HttpListener): PlannedServer? =
        if (closing) null else plannedServers.values.firstOrNull { it.listener === listener }

    private fun isListenerActiveLocked(listener: HttpListener): Boolean =
        currentServerForLocked(listener) != null

    private fun currentListenersLocked(): Set<HttpListener> =
        if (closing) emptySet() else plannedServers.values.mapNotNullTo(HashSet()) { it.listener }

    /** Insert under the control monitor. Launch afterwards so transport work runs outside it. */
    private fun addSocketOwnersLocked(): List<SocketOwner> {
        if (!started || closing || !runtimeJob.isActive) return emptyList()
        return plannedServers.values.mapNotNull { server ->
            if (server.key in socketOwners) return@mapNotNull null
            SocketOwner(server.key).also { socketOwners[it.key] = it }
        }
    }

    private fun launchSocketOwners(owners: List<SocketOwner>) {
        owners.forEach { owner ->
            runtimeScope.launch { runSocketOwner(owner) }
        }
    }

    private suspend fun runSocketOwner(owner: SocketOwner) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val server: PlannedServer
            val retryDelayMillis: Long
            val attemptAddress = synchronized(controlMonitor) {
                if (closing) return
                val current = plannedServers[owner.key]
                if (current == null) {
                    if (socketOwners[owner.key] === owner) socketOwners.remove(owner.key)
                    return
                }
                server = current
                retryDelayMillis = (server.retryAtElapsedRealtimeMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (server.bindAttempts >= MAX_BIND_ATTEMPTS || retryDelayMillis > 0L) null else {
                    server.bindAttempts++
                    server.state = ServerState.Pending
                    publishControlInfoLocked()
                    server.address.representative
                }
            }
            if (attemptAddress == null) {
                if (retryDelayMillis > 0L) {
                    withTimeoutOrNull(retryDelayMillis.milliseconds) { owner.changes.receive() }
                } else {
                    owner.changes.receive()
                }
                continue
            }
            runBindAttempt(server, attemptAddress)
            synchronized(controlMonitor) {
                server.retryAtElapsedRealtimeMillis = if (isServerCurrentLocked(server) && server.bindAttempts < MAX_BIND_ATTEMPTS) {
                    SystemClock.elapsedRealtime() + RETRY_DELAY_MILLIS
                } else 0L
            }
        }
    }

    private suspend fun runBindAttempt(entry: PlannedServer, address: NetworkAddress) {
        var listener: HttpListener? = null
        var failure: ServerFailure? = null
        var cancelled = false
        try {
            failure = try {
                listener = listenerFactory(runtimeJob, checkNotNull(address.ip.hostAddress), entry.key.port) { physicalListener ->
                    webRoutes.installRoutes(this, physicalListener)
                }
                synchronized(controlMonitor) {
                    if (!isServerCurrentLocked(entry)) return
                    entry.listener = listener
                }
                listener.startListening()
                synchronized(controlMonitor) {
                    if (!isServerCurrentLocked(entry) || entry.listener !== listener) return
                    entry.state = ServerState.Listening
                    publishControlInfoLocked()
                }
                listener.awaitTermination()
                ServerFailure.IoFailure
            } catch (cause: Exception) {
                // A canceled physical engine can fail its await while this persistent owner is active.
                currentCoroutineContext().ensureActive()
                cancelled = cause is CancellationException
                when (cause) {
                    is SecurityException -> ServerFailure.PermissionDenied
                    is BindException -> ServerFailure.AddressUnavailable
                    is IOException -> ServerFailure.IoFailure
                    else -> ServerFailure.Unknown
                }
            }
        } catch (cause: Throwable) {
            // The worker exception handler runs only after cleanup, which may itself block or fail.
            if (cause !is CancellationException) requestStop(cause)
            throw cause
        } finally {
            var finalFailure: ServerFailure? = null
            val jobsToCancel = synchronized(controlMonitor) {
                val jobs = if (entry.listener === listener) {
                    entry.listener = null
                    listener?.let { requests.cutoff(it, entry.id, SystemClock.elapsedRealtime()) }.orEmpty()
                } else emptyList()
                if (isServerCurrentLocked(entry)) {
                    failure?.let {
                        entry.state = ServerState.Failed(it, entry.bindAttempts)
                        if (!cancelled && entry.bindAttempts == MAX_BIND_ATTEMPTS) finalFailure = it
                        publishControlInfoLocked()
                    }
                }
                jobs
            }
            finalFailure?.let {
                log.w("Http.listener", "HTTP listener failed: interfaceType=${address.interfaceType.name}, reason=$it")
            }
            withContext(NonCancellable) {
                try {
                    try {
                        jobsToCancel.forEach(Job::cancel)
                    } finally {
                        listener?.stopAndAwaitCleanup()
                    }
                } catch (cause: Throwable) {
                    recordCleanupFailure("Http.listenerCleanup", "Listener cleanup failed", cause)
                    // Do not return to this owner's successor selection after uncertain cleanup.
                    requestStop()
                }
            }
        }
    }

    /** Preserve the last statistics sample when listener state or failure changes. */
    private fun publishControlInfoLocked() {
        info.value = info.value.copy(
            servers = if (closing) emptyList() else plannedServers.values.map { it.toServerInfo() },
            clients = if (closing) emptyList() else info.value.clients,
            fatalCause = fatalCause,
        )
    }

    private fun sampleAndPublishStatisticsLocked() {
        val nowMillis = SystemClock.elapsedRealtime()
        val sample = requests.sample(nowMillis, jpegStore.snapshot().captureGeneration, currentListenersLocked())
        info.value = info.value.copy(
            clients = if (closing) emptyList() else sample.clients,
            completedJpegs = sample.completedJpegs,
            completedJpegBytes = sample.completedJpegBytes,
            sampledAtElapsedRealtimeMillis = nowMillis,
        )
    }

    /** One planned incarnation; metadata edits and physical bind retries preserve its UUID. */
    private class PlannedServer(var address: AddressGroup, val key: SocketKey) {
        val id = Uuid.random()
        var bindAttempts = 0
        var retryAtElapsedRealtimeMillis = 0L
        var state: ServerState = ServerState.Pending
        var listener: HttpListener? = null

        fun toServerInfo(): ServerInfo = ServerInfo(id, key.ip, key.port, state)
    }

    /**
     * One child of `runtimeJob` serializes attempts for a scoped socket. It awaits listener cleanup
     * before reading the latest plan; replacement plans do not create waiter jobs.
     */
    private class SocketOwner(val key: SocketKey) {
        val changes = Channel<Unit>(capacity = Channel.CONFLATED)
    }

    private data class SocketKey(val ip: IpKey, val port: Int)

    private sealed interface MediaAdmission {
        class Accepted(val writer: JpegResponse) : MediaAdmission
        class Rejected(val status: HttpStatusCode) : MediaAdmission
    }

    private companion object {
        val STATISTICS_INTERVAL = 1.seconds
        const val RETRY_DELAY_MILLIS = 250L
        const val MAX_BIND_ATTEMPTS = 3
    }
}
