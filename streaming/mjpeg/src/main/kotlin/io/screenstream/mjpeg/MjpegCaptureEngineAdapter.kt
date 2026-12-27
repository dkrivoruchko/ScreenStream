package io.screenstream.mjpeg

import android.content.Context
import android.media.projection.MediaProjection
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegEncoder
import io.screenstream.capture.jpeg.JpegFrame
import io.screenstream.capture.jpeg.JpegStats
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow

/** Successful creation transfers projection ownership; a thrown construction step leaves it with the caller. */
internal fun interface MjpegEngineFactory {
    fun create(context: Context, mediaProjection: MediaProjection, backendMode: JpegBackendMode): MjpegEngineSession
}

/** Only the Engine state facts used by the capture session. */
internal data class MjpegEngineState(
    val phase: Phase,
    val problem: ScreenCaptureProblem? = null,
    val stopReason: ScreenCaptureStopReason? = null,
) {
    enum class Phase {
        NotStarted,
        Starting,
        Active,
        Reconfiguring,
        Suspended,
        Stopped,
        Failed,
    }
}

/** One capture run backed by [ScreenCaptureSession] and its [JpegEncoder]. Their contracts apply to the forwarded calls. */
internal interface MjpegEngineSession {
    /** Latest state, read directly. [stateNotifications] carries no state. */
    val currentState: MjpegEngineState

    /** Signals on collection and on observed state changes. Intermediate states may be skipped. */
    val stateNotifications: Flow<Unit>

    val captureStats: StateFlow<ScreenCaptureStats>
    val diagnosticEvents: Flow<ScreenCaptureDiagnosticEvent>
        get() = emptyFlow()

    suspend fun start(parameters: ScreenCaptureParameters): ScreenCaptureStart

    /** False before the running phase or after admission closes. True does not confirm that the settings were applied. */
    fun tryUpdate(parameters: ScreenCaptureParameters): Boolean

    /** Also accepted before [start]. False means the run no longer accepts work. */
    fun tryUpdateQuality(quality: Int): Boolean
    fun snapshotJpegStats(): JpegStats
    suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit)
    fun requestStop()

    /**
     * Does not request a stop. Normal return confirms logical shutdown even if capture failed.
     * Shutdown failure throws [io.screenstream.capture.ScreenCaptureShutdownException].
     */
    suspend fun awaitStopped()
}

/** Access is borrowed for the receiving callback body on its thread; never retain this frame. */
internal interface MjpegBorrowedJpeg {
    val byteCount: Int
    fun copyTo(destination: ByteArray): Int
}

internal object DefaultMjpegEngineFactory : MjpegEngineFactory {
    override fun create(context: Context, mediaProjection: MediaProjection, backendMode: JpegBackendMode): MjpegEngineSession {
        // Allocate the forwarding session and its Flow before the Engine adopts the projection.
        val jpegEncoder = JpegEncoder(backendMode = backendMode)
        val session = EngineJpegSessionAdapter(jpegEncoder)
        session.captureSession = ScreenCaptureSession.create(context, mediaProjection, sink = jpegEncoder)
        return session
    }
}

private class EngineJpegSessionAdapter(private val jpegEncoder: JpegEncoder) : MjpegEngineSession {
    lateinit var captureSession: ScreenCaptureSession

    override val currentState: MjpegEngineState
        get() = captureSession.state.value.toMjpegEngineState()

    override val stateNotifications: Flow<Unit> = flow {
        captureSession.state.collect { emit(Unit) }
    }

    override val captureStats: StateFlow<ScreenCaptureStats>
        get() = captureSession.stats

    override val diagnosticEvents: Flow<ScreenCaptureDiagnosticEvent>
        get() = captureSession.diagnosticEvents

    override suspend fun start(parameters: ScreenCaptureParameters): ScreenCaptureStart = captureSession.start(parameters)

    override fun tryUpdate(parameters: ScreenCaptureParameters): Boolean = captureSession.tryUpdate(parameters)

    override fun tryUpdateQuality(quality: Int): Boolean = jpegEncoder.tryUpdateQuality(quality)

    override fun snapshotJpegStats(): JpegStats = jpegEncoder.snapshotStats()

    override suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit) {
        jpegEncoder.consumeFrames { frame -> consumer(BorrowedJpegAdapter(frame)) }
    }

    override fun requestStop(): Unit = captureSession.requestStop()

    override suspend fun awaitStopped() {
        captureSession.awaitStopped()
    }
}

private class BorrowedJpegAdapter(private val frame: JpegFrame) : MjpegBorrowedJpeg {
    override val byteCount: Int
        get() = frame.byteCount

    override fun copyTo(destination: ByteArray): Int = frame.copyTo(destination)
}

private fun ScreenCaptureState.toMjpegEngineState(): MjpegEngineState = when (this) {
    ScreenCaptureState.NotStarted -> MjpegEngineState(MjpegEngineState.Phase.NotStarted)
    ScreenCaptureState.Starting -> MjpegEngineState(MjpegEngineState.Phase.Starting)
    is ScreenCaptureState.Active -> MjpegEngineState(MjpegEngineState.Phase.Active)
    is ScreenCaptureState.Reconfiguring -> MjpegEngineState(MjpegEngineState.Phase.Reconfiguring)
    is ScreenCaptureState.Suspended -> MjpegEngineState(MjpegEngineState.Phase.Suspended, problem = problem)
    is ScreenCaptureState.Stopped -> MjpegEngineState(MjpegEngineState.Phase.Stopped, stopReason = reason)
    is ScreenCaptureState.Failed -> MjpegEngineState(MjpegEngineState.Phase.Failed, problem = problem)
}
