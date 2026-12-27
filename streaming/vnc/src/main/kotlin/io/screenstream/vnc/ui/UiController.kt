package io.screenstream.vnc.ui

import androidx.annotation.StringRes
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.vnc.PixelEncoding
import io.screenstream.capture.vnc.VncEncoderStats
import io.screenstream.core.module.StreamingModule
import io.screenstream.core.networkaddress.AddressCategory
import io.screenstream.core.networkaddress.AddressFamily
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.vnc.access.CertificateDetails
import io.screenstream.vnc.server.VncServer.ListenerFailure
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.VncSettings
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Commands belong to one mode entry. The controller rechecks admission when handling each command. */
internal interface UiController {
    val state: StateFlow<State>

    fun start()
    fun stop(attempt: StreamingModule.CaptureAttemptId)
    fun retryListener(address: Address)

    /**
     * Applies a setup change in standby. An admitted edit survives editor dismissal and waits for
     * server acknowledgment and [state] publication. Mode shutdown cancels the wait.
     * Rejection or failure returns false, even if the write committed before cancellation.
     */
    suspend fun editSetup(transform: VncSettings.Data.() -> VncSettings.Data): Boolean

    /** Saves fields editable during capture. The result can arrive before the change takes effect. */
    suspend fun editLive(transform: VncSettings.Data.() -> VncSettings.Data): Boolean

    /**
     * Replaces the TLS key and certificate in standby. Returns true only after a verified replacement becomes current.
     * False does not prove that the previous key is still stored.
     */
    suspend fun regenerateCertificate(): Boolean

    /**
     * [settings] is null until loaded. Live fields can advance while setup fields keep their
     * previously shown values until the server acknowledges the new setup.
     * [attempt] spans Start admission through cleanup, including consent and suspension.
     */
    data class State(
        val settings: VncSettings.Data? = null,
        val setupEditable: Boolean = false,
        val action: Action = Action.Busy,
        val attempt: StreamingModule.CaptureAttemptId? = null,
        val suspensionProblem: ScreenCaptureProblem? = null,
        val discovering: Boolean = false,
        val addresses: List<Address> = emptyList(),
        val stopSeconds: Int? = null,
        val certificate: CertificateDetails? = null,
        @param:StringRes val certificateWarning: Int? = null,
        val statistics: Statistics = Statistics(),
    )

    sealed interface Action {
        data class Start(val enabled: Boolean) : Action
        data class Stop(val attempt: StreamingModule.CaptureAttemptId) : Action
        data object Busy : Action
    }

    sealed interface ListenerStatus {
        data object Pending : ListenerStatus
        data object Listening : ListenerStatus
        data object PermissionRequired : ListenerStatus
        data object AccessBlocked : ListenerStatus
        data class Failed(val failure: ListenerFailure) : ListenerStatus
    }

    data class Address(
        val host: String,
        val port: Int,
        val interfaceName: String,
        val status: ListenerStatus,
        val addressId: Long = 0L,
        val interfaceType: InterfaceType = InterfaceType.Other,
        val family: AddressFamily = if (':' in host) AddressFamily.Ipv6 else AddressFamily.Ipv4,
        val category: AddressCategory = AddressCategory.NonPrivate,
    ) {
        val url: String = if (':' in host) "vnc://[$host]:$port" else "vnc://$host:$port"
    }

    data class Viewer(
        val id: Long,
        val host: String,
        val remotePort: Int = 0,
        val bytesSent: Long = 0L,
        val disconnected: Boolean = false,
        val profile: AccessProfile,
        val lastPixelEncoding: PixelEncoding? = null,
        @param:StringRes val disconnectReasonRes: Int? = null,
    )

    /**
     * FPS measures Engine captures. A viewer can request just part of a frame or skip it entirely.
     * A viewer needs two traffic samples for [clientBytesPerSecond]. A missing rate differs from a measured zero.
     */
    data class Statistics(
        val currentFps: Double? = null,
        val outgoingBytesPerSecond: Double? = null,
        val clients: List<Viewer> = emptyList(),
        val clientBytesPerSecond: Map<Long, Double> = emptyMap(),
        val captureStatistics: ScreenCaptureStats? = null,
        val history: List<HistoryPoint> = emptyList(),
        val encoderStatistics: VncEncoderStats? = null,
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
}
