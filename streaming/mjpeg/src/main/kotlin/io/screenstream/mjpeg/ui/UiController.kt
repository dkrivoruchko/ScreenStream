package io.screenstream.mjpeg.ui

import androidx.compose.runtime.Immutable
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.mjpeg.MjpegCaptureSession.SessionStatistics
import io.screenstream.mjpeg.MjpegCaptureSession.State.SuspensionProblem
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.MjpegSettings
import io.screenstream.mjpeg.settings.SecretValue
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Bound to one module instance; [state] is valid while that instance is admitted. Collecting it
 * does not start or own streaming resources.
 */
internal interface UiController {
    val state: StateFlow<State>

    /** Request admission from the owning module; return confirms neither acceptance nor completion. */
    fun send(uiCommand: Command)

    sealed interface Command {
        data object Start : Command

        /**
         * Brackets one save of the PIN, its policy or PIN protection, including a failed, cancelled or unchanged save.
         *
         * Send true before the save and exactly one false when it ends.
         * Start stays blocked until all such saves end and the controller applies a fresh settings snapshot.
         */
        data class AccessSaveChanged(val saving: Boolean) : Command

        /** A stale Stop cannot end a replacement capture. */
        data class Stop(val attempt: StreamingModule.CaptureAttemptId) : Command

        /** Retry only the current Failed planned incarnation; stale UUIDs do nothing. */
        data class RetryServer(val serverId: Uuid) : Command
    }

    /**
     * The last published [editPolicy] allows setup edits only if the controller was idle when it published
     * this snapshot. The UI can retain an earlier snapshot during shutdown.
     */
    data class State(
        val instanceId: StreamingModule.InstanceId,
        val action: Action,
        val addressServers: List<AddressServer> = emptyList(),
        val isDiscovering: Boolean = false,
        /** Seconds, rounded up, until capture stops for lack of an available listener. Null when no countdown runs. */
        val remainingSeconds: Int? = null,
        val suspensionProblem: SuspensionProblem? = null,
        val editPolicy: MjpegSettings.EditPolicy = MjpegSettings.EditPolicy.LiveOnly,
        val appliedPin: SecretValue? = null,
        val hidePinOnCapture: Boolean = false,
        val statistics: Statistics = Statistics(),
    )

    /**
     * A null rate means no measurement. [currentFps] is available only while capture is Active.
     * Byte rates count completed JPEG payloads between HTTP samples. [clientBytesPerSecond] is keyed by
     * [HttpDelivery.ClientInfo.id] and omits clients without a usable previous sample.
     * Byte rates and [history] span capture attempts. [sessionStatistics] belongs to the latest attempt
     * and remains after it ends.
     */
    data class Statistics(
        val currentFps: Double? = null,
        val outgoingBytesPerSecond: Double? = null,
        val clients: List<HttpDelivery.ClientInfo> = emptyList(),
        val clientBytesPerSecond: Map<Long, Double> = emptyMap(),
        val sessionStatistics: SessionStatistics? = null,
        val history: List<HistoryPoint> = emptyList(),
    ) {
        companion object {
            val HISTORY_DURATION: Duration = 60.seconds
            val HISTORY_INTERVAL: Duration = 1.seconds
        }
    }

    data class HistoryPoint(
        val atElapsedRealtimeMillis: Long,
        val fps: Double?,
        val outgoingBytesPerSecond: Double?,
    )

    /**
     * [ip] and [port] identify one row. [serverId] identifies its planned HTTP incarnation,
     * including Pending/Failed, and is absent without a permitted plan.
     * Opening uses the public endpoint. Copy, share and QR use [accessUrl] when available, otherwise the public endpoint,
     * even before Listening. These actions use the supplied row without rechecking discovery or server status.
     * Retry sends the supplied [serverId]; the owning module controls retry admission.
     */
    @Immutable
    data class AddressServer(
        val ip: IpKey,
        val serverId: Uuid?,
        val interfaceType: InterfaceType,
        val family: AddressFamily,
        val category: AddressCategory,
        val address: String,
        val port: Int,
        val status: ServerStatus,
        val accessUrl: SecretValue?,
        val isPortable: Boolean = false,
    ) {
        val publicUrl: String
            get() {
                val host = if (isPortable) address.substringBefore('%') else address
                val authority = if (family == AddressFamily.Ipv6) "[$host]" else host
                return "http://$authority:$port/"
            }
    }

    /** Listener state on this device. It does not prove that viewers can reach the address. */
    @Immutable
    sealed interface ServerStatus {
        data object Pending : ServerStatus

        data object Listening : ServerStatus

        /** Missing LAN grant. The row has no [AddressServer.serverId], so Retry is unavailable. */
        data object PermissionRequired : ServerStatus

        data class Failed(val reason: HttpDelivery.ServerFailure) : ServerStatus
    }

    /** Screen controls are advisory; module state can change before a command is handled. */
    @Immutable
    sealed interface Action {
        data class Start(val enabled: Boolean) : Action

        /**
         * No capture action before settings arrive or during consent, ordinary startup or cleanup.
         * The screen shows disabled Start during initial discovery with no addresses. Suspension allows Stop before Ready.
         */
        data object Busy : Action

        data class Stop(val attempt: StreamingModule.CaptureAttemptId) : Action
    }
}
