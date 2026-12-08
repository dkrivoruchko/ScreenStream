package io.screenstream.mjpeg

import android.content.Context
import android.media.projection.MediaProjection
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureEngine
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.jpeg.EncodedJpegFrame
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegEncoder
import io.screenstream.capture.jpeg.JpegEncoderStats
import io.screenstream.capture.jpeg.JpegFrameRegistration
import io.screenstream.capture.jpeg.JpegOptions
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow

/** Successful creation transfers projection ownership; a thrown construction step leaves it with the caller. */
internal fun interface MjpegEngineFactory {
    fun create(context: Context, mediaProjection: MediaProjection, backendMode: JpegBackendMode): MjpegEngineSession
}

/** Only the Engine state facts used by the MJPEG capture adapter. */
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

internal interface MjpegEngineSession {
    val currentState: MjpegEngineState
    val states: Flow<MjpegEngineState>
    val captureStats: StateFlow<ScreenCaptureStats>
    val jpegStats: StateFlow<JpegEncoderStats>
    val diagnosticEvents: Flow<ScreenCaptureDiagnosticEvent>
        get() = emptyFlow()

    suspend fun start(parameters: ScreenCaptureParameters)
    fun updateParameters(parameters: ScreenCaptureParameters)
    fun updateJpegOptions(options: JpegOptions)
    fun registerFrameConsumer(consumer: (MjpegBorrowedJpeg) -> Unit): MjpegFrameRegistration
    suspend fun stop()
}

/** Access is borrowed for the receiving callback body on its thread; never retain this frame. */
internal interface MjpegBorrowedJpeg {
    val byteCount: Int
    fun copyTo(destination: ByteArray): Int
}

/** Await exact consumer completion independently of media stop. */
internal fun interface MjpegFrameRegistration {
    suspend fun unregister()
}

internal object DefaultMjpegEngineFactory : MjpegEngineFactory {
    override fun create(context: Context, mediaProjection: MediaProjection, backendMode: JpegBackendMode): MjpegEngineSession {
        // Allocate the forwarding session and its Flow before the Engine adopts the projection.
        val jpegEncoder = JpegEncoder(backendMode = backendMode)
        val session = EngineJpegSessionAdapter(jpegEncoder)
        session.captureSession = ScreenCaptureEngine.createSession(context, mediaProjection, encoder = jpegEncoder)
        return session
    }
}

private class EngineJpegSessionAdapter(private val jpegEncoder: JpegEncoder) : MjpegEngineSession {
    lateinit var captureSession: ScreenCaptureSession

    override val currentState: MjpegEngineState
        get() = captureSession.state.value.toMjpegEngineState()

    override val states: Flow<MjpegEngineState> = flow {
        captureSession.state.collect { emit(it.toMjpegEngineState()) }
    }

    override val captureStats: StateFlow<ScreenCaptureStats>
        get() = captureSession.stats

    override val jpegStats: StateFlow<JpegEncoderStats>
        get() = jpegEncoder.stats

    override val diagnosticEvents: Flow<ScreenCaptureDiagnosticEvent>
        get() = captureSession.diagnosticEvents

    override suspend fun start(parameters: ScreenCaptureParameters): Unit = captureSession.start(parameters)

    override fun updateParameters(parameters: ScreenCaptureParameters): Unit = captureSession.updateParameters(parameters)

    override fun updateJpegOptions(options: JpegOptions): Unit = jpegEncoder.updateOptions(options)

    override fun registerFrameConsumer(consumer: (MjpegBorrowedJpeg) -> Unit): MjpegFrameRegistration {
        // Retain the exact registration without allocating another handle after registration succeeds.
        val registration = JpegRegistrationAdapter()
        registration.jpegRegistration = jpegEncoder.registerFrameConsumer { frame ->
            consumer(BorrowedJpegAdapter(frame))
        }
        return registration
    }

    override suspend fun stop(): Unit = captureSession.stop()
}

private class JpegRegistrationAdapter : MjpegFrameRegistration {
    lateinit var jpegRegistration: JpegFrameRegistration

    override suspend fun unregister(): Unit = jpegRegistration.unregister()
}

private class BorrowedJpegAdapter(private val frame: EncodedJpegFrame) : MjpegBorrowedJpeg {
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
