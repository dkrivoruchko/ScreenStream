package io.screenstream.mjpeg.http

import io.screenstream.mjpeg.http.HttpDelivery.ClientInfo
import io.screenstream.mjpeg.http.HttpDelivery.MediaFormat
import io.screenstream.mjpeg.http.media.JpegResponse
import kotlinx.coroutines.Job
import kotlin.uuid.Uuid

/**
 * Tracks one HTTP delivery's requests, endpoint history and completed JPEG totals.
 *
 * The delivery calls every method under its control monitor and indicates which listeners are current.
 * It registers request completion handlers outside the monitor.
 * The delivery cancels returned jobs after releasing the monitor.
 */
internal class HttpRequests {
    private val mediaRequests = LinkedHashMap<JpegResponse, MediaRequest>()
    private val webSocketRequests = LinkedHashMap<Job, HttpListener>()
    private val endpoints = LinkedHashMap<Endpoint.Key, Endpoint>()
    private var lastEndpointId = 0L
    private var retiredJpegCount = 0L
    private var retiredJpegBytes = 0L

    /** Register after access validation and initial reader pinning, before installing completion. */
    fun registerMedia(
        writer: JpegResponse,
        listener: HttpListener,
        serverId: Uuid,
        remoteIp: String,
        remotePort: Int,
        job: Job,
        nowMillis: Long,
    ) {
        check(writer !in mediaRequests) { "Media writer already registered" }
        val key = Endpoint.Key(serverId, remoteIp, remotePort)
        if (endpoints[key]?.hasExpired(nowMillis) == true) endpoints.remove(key)
        val endpoint = endpoints.getOrPut(key) { Endpoint(++lastEndpointId, key, writer.format) }
        endpoint.lastAdmittedFormat = writer.format
        endpoint.activeUntilMillis = null
        mediaRequests[writer] = MediaRequest(listener, job, endpoint)
    }

    fun registerWebSocket(listener: HttpListener, job: Job) {
        check(job !in webSocketRequests) { "WebSocket request already registered" }
        webSocketRequests[job] = listener
    }

    fun removeWebSocket(job: Job) {
        webSocketRequests.remove(job)
    }

    /** Completion transfers final progress exactly once; old listeners cannot start Active grace. */
    fun retireMedia(writer: JpegResponse, nowMillis: Long, isListenerCurrent: Boolean) {
        val request = mediaRequests.remove(writer) ?: return
        writer.close()
        val progress = writer.progress
        retiredJpegCount += progress.completedJpegs
        retiredJpegBytes += progress.completedJpegBytes
        val endpoint = request.endpoint
        if (endpoints[endpoint.key] !== endpoint) return
        endpoint.retiredJpegBytes += progress.completedJpegBytes
        // A server UUID can survive a rebind, but only one physical listener is current for it.
        val startsGrace = isListenerCurrent && mediaRequests.values.none {
            it.endpoint === endpoint && it.listener === request.listener
        }
        if (startsGrace) {
            endpoint.activeUntilMillis = nowMillis + ACTIVE_GRACE_MILLIS
        }
    }

    /** Close next-frame admission; already acquired payload leases still belong to their writers. */
    fun closeMediaReaders() {
        mediaRequests.keys.forEach(JpegResponse::close)
    }

    /** Credential rotation detaches endpoint history but leaves physical requests for final totals. */
    fun clearEndpointsAndGetWebSocketJobs(): List<Job> {
        endpoints.clear()
        return webSocketRequests.keys.toList()
    }

    /** Cutoff skips Active grace; late completion cannot extend the retention deadline. */
    fun cutoff(listener: HttpListener, serverId: Uuid, nowMillis: Long): List<Job> {
        endpoints.values.filter { it.key.serverId == serverId }.forEach { endpoint ->
            endpoint.activeUntilMillis = minOf(endpoint.activeUntilMillis ?: nowMillis, nowMillis)
        }
        val jobs = mediaRequests.filterValues { it.listener === listener }.map { (writer, request) ->
            writer.close()
            request.job
        }
        return jobs + webSocketRequests.filterValues { it === listener }.keys
    }

    /** Discard endpoint history; pending physical completions still contribute global totals. */
    fun closeAll(): List<Job> {
        closeMediaReaders()
        endpoints.clear()
        return mediaRequests.values.map { it.job } + webSocketRequests.keys
    }

    /**
     * Capture [currentListeners] under the same control monitor. This method does not retain the set.
     * Every tracked writer contributes to global totals. Only the same endpoint instance receives its bytes.
     * Active writers must belong to current listeners, and slow observations must also match the capture generation.
     */
    fun sample(nowMillis: Long, captureGeneration: Any?, currentListeners: Set<HttpListener>): Sample {
        var completedJpegs = retiredJpegCount
        var completedJpegBytes = retiredJpegBytes
        endpoints.values.removeAll { it.hasExpired(nowMillis) }
        val writerBytesByEndpoint = HashMap<Endpoint, Long>()
        val slowEndpoints = HashSet<Endpoint>()
        val liveEndpoints = HashSet<Endpoint>()
        for ((writer, request) in mediaRequests) {
            val progress = writer.progress
            completedJpegs += progress.completedJpegs
            completedJpegBytes += progress.completedJpegBytes
            val endpoint = request.endpoint
            if (endpoints[endpoint.key] !== endpoint) continue
            writerBytesByEndpoint[endpoint] = (writerBytesByEndpoint[endpoint] ?: 0L) + progress.completedJpegBytes
            if (request.listener in currentListeners) {
                liveEndpoints.add(endpoint)
                if (captureGeneration != null && progress.isSlow && progress.observedCaptureGeneration === captureGeneration) {
                    slowEndpoints.add(endpoint)
                }
            }
        }
        val clients = endpoints.values.map { endpoint ->
            ClientInfo(
                id = endpoint.id,
                ip = endpoint.key.remoteIp,
                remotePort = endpoint.key.remotePort,
                serverId = endpoint.key.serverId,
                format = endpoint.lastAdmittedFormat,
                isSlow = endpoint in slowEndpoints,
                completedJpegBytes = endpoint.retiredJpegBytes + (writerBytesByEndpoint[endpoint] ?: 0L),
                state = if (endpoint in liveEndpoints || endpoint.isInGrace(nowMillis)) ClientInfo.State.Active else ClientInfo.State.Disconnected,
            )
        }
        return Sample(clients, completedJpegs, completedJpegBytes)
    }

    data class Sample(val clients: List<ClientInfo>, val completedJpegs: Long, val completedJpegBytes: Long)

    private class MediaRequest(val listener: HttpListener, val job: Job, val endpoint: Endpoint)

    /** Endpoint history retains metadata and counters only. */
    private class Endpoint(val id: Long, val key: Key, var lastAdmittedFormat: MediaFormat) {
        var retiredJpegBytes = 0L
        var activeUntilMillis: Long? = null

        fun hasExpired(nowMillis: Long): Boolean =
            activeUntilMillis?.let { nowMillis >= it + DISCONNECTED_HOLD_MILLIS } == true

        fun isInGrace(nowMillis: Long): Boolean = activeUntilMillis?.let { nowMillis < it } == true

        data class Key(val serverId: Uuid, val remoteIp: String, val remotePort: Int)
    }

    private companion object {
        const val DISCONNECTED_HOLD_MILLIS = 5_000L
        const val ACTIVE_GRACE_MILLIS = 2_000L
    }
}
