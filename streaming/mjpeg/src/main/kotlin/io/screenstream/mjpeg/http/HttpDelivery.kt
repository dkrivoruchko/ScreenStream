package io.screenstream.mjpeg.http

import io.screenstream.core.module.StreamingModule.CaptureAttemptId
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.network.AddressGroup
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.SecretValue
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import io.screenstream.mjpeg.settings.WebPageSettings
import kotlinx.coroutines.flow.StateFlow
import kotlin.uuid.Uuid

/**
 * One module's HTTP lifetime, independent of capture resource cleanup.
 *
 * Before calling [start] or [updateConfiguration] with protection enabled, supply a non-null PIN.
 * A missing PIN can throw IllegalArgumentException after side effects have begun.
 */
internal interface HttpDelivery {
    val info: StateFlow<Info>

    /** Token for shared links and QR codes. Null before activation or while access is open. */
    val appliedToken: SecretValue?

    /**
     * Activation transfers exclusive ownership of [logoBytes], even if shutdown makes the final check
     * return false. Repeated calls or calls after shutdown return false. Success does not require a bound listener.
     */
    suspend fun start(
        accessSettings: AccessSettings,
        postStopImage: PostStopImage,
        webSettings: WebPageSettings,
        logoBytes: ByteArray,
    ): Boolean

    /**
     * Replace the permitted address plan without waiting for bind or cleanup. A plan change preserves
     * an incarnation and its responses if the same scoped IP and port remain planned and the group
     * retains every previously selected interface. Before activation, plans remain Pending.
     * Accepted work survives caller cancellation.
     * Supply one group per scoped IP and a port in 1..65535.
     * Invalid plans throw IllegalArgumentException and leave the current plan intact.
     * Terminal stop ignores later plans.
     */
    suspend fun configureServers(addresses: List<AddressGroup>, port: Int)

    /**
     * Reset the three-attempt budget for the current Failed incarnation only. Stale IDs do nothing.
     * Retry still waits for listener cleanup and any applicable retry deadline.
     */
    fun retryServer(id: Uuid)

    /**
     * Turning PIN protection on or off, or changing the PIN while it is on, rotates credentials.
     * Rotation clears client rows, cancels state WebSockets and closes old responses' next-frame admission.
     * An acquired JPEG may finish.
     * With [PostStopImage.LastAvailableFrame], newly authorized viewers can see a picture
     * from before rotation, including one from an earlier capture.
     * Other edits preserve credentials.
     * False means not activated or terminally stopped.
     */
    fun updateConfiguration(accessSettings: AccessSettings, postStopImage: PostStopImage, webSettings: WebPageSettings): Boolean

    /**
     * Register an inert capture's fresh initial generation before starting it, retaining the last real image
     * and setting Starting. Generation identity is never reused, including across attempts.
     * False means not activated or terminally stopped.
     */
    fun registerCapture(id: CaptureAttemptId, initialCaptureGeneration: Any): Boolean

    /**
     * Ignore stale attempts. Without a current capture image, apply the configured image fallback.
     * The capture session owns and serializes phase/generation decisions, retaining Failed until a new
     * [registerCapture]. Apply the pair atomically. A null generation revokes publication. Closure independently
     * rejects updates and JPEG offers. Unexpected operation failure terminates HTTP.
     */
    fun updateCaptureStatus(id: CaptureAttemptId, status: Status, captureGeneration: Any?)

    /**
     * Copy borrowed bytes synchronously outside both monitors, fencing admission and publication by
     * the generation captured by the session before entering this call. Its unique identity also rejects old attempts.
     * [byteCount] must be positive.
     * [copyTo] runs at most once, writes [byteCount] bytes at offset zero or throws, and must not retain the buffer.
     * A closed or stale generation ignores the offer. A failed copy returns eligible storage when possible and rethrows.
     */
    fun offerJpeg(expectedCaptureGeneration: Any, byteCount: Int, copyTo: (ByteArray) -> Unit)

    /** Close admission immediately, force cancellation, and start cleanup independent of its waiter. */
    fun requestStop()

    /**
     * Start shutdown if needed and await shared cleanup. Cancelling this waiter leaves cleanup running.
     * A runtime failure alone does not fail this wait. Cleanup failures propagate even if [Info.fatalCause]
     * already reports an earlier failure.
     */
    suspend fun stop()

    enum class ServerFailure {
        AddressUnavailable, PermissionDenied, IoFailure, Unknown
    }

    /** Availability of one planned incarnation; Failed does not assert physical FD teardown. */
    sealed interface ServerState {
        /** Planned before activation, waiting for this socket, or opening its listener. */
        data object Pending : ServerState

        data object Listening : ServerState

        /** Last failure and attempts spent, including the initial attempt. Automatic retries may still be pending. */
        data class Failed(val reason: ServerFailure, val attempts: Int) : ServerState
    }

    /**
     * The controller uses [ip] to look up the current interface metadata.
     * UUID identifies the planned incarnation. Losing any selected interface or changing the port
     * replaces it. Adding an interface or updating metadata preserves it.
     */
    data class ServerInfo(
        val id: Uuid,
        val ip: IpKey,
        val port: Int,
        val state: ServerState,
    )

    /**
     * One row per planned server incarnation and immediate remote IP/port. Responses at that
     * endpoint share completed JPEG payload bytes; WebSockets neither create nor prolong rows.
     * After the final current response, a row stays Active for two seconds, then Disconnected for five.
     * Listener cutoff skips Active grace; history retains no request or image resources.
     */
    data class ClientInfo(
        val id: Long,
        val ip: String,
        val remotePort: Int,
        val serverId: Uuid,
        val format: MediaFormat,
        val isSlow: Boolean,
        val completedJpegBytes: Long,
        val state: State = State.Active,
    ) {
        enum class State { Active, Disconnected }
    }

    enum class MediaFormat { Jpeg, Mjpeg }

    /**
     * Servers and failures publish immediately. Clients and counters are sampled once a second,
     * after cleanup and on initial activation with protection enabled. Later credential rotations
     * clear clients without advancing the sample. Other publications preserve the monotonic
     * [sampledAtElapsedRealtimeMillis]. Counts include completed JPEG payloads and repeats,
     * excluding framing and partial writes; they do not prove network delivery.
     * Shutdown clears servers/clients; rotation clears clients. Both preserve global totals.
     * [fatalCause] reports a terminal HTTP delivery failure.
     */
    data class Info(
        val servers: List<ServerInfo> = emptyList(),
        val clients: List<ClientInfo> = emptyList(),
        val completedJpegs: Long = 0,
        val completedJpegBytes: Long = 0,
        val sampledAtElapsedRealtimeMillis: Long = 0,
        val fatalCause: Throwable? = null,
    ) {
        /** Active sampled rows include current admitted media and the two-second idle grace. */
        val hasConsumer: Boolean get() = clients.any { it.state == ClientInfo.State.Active }
    }
}
