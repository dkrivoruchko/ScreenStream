package io.screenstream.mjpeg

import android.media.projection.MediaProjection
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegEncoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

internal fun initialEngineStatistics(): ScreenCaptureStats {
    val engine = DefaultMjpegEngineFactory.create(
        RuntimeEnvironment.getApplication(), Shadow.newInstanceOf(MediaProjection::class.java), JpegBackendMode.Auto,
    )
    val statistics = engine.captureStats.value
    engine.requestStop()
    runBlocking(Dispatchers.Default) { withTimeout(5.seconds) { engine.awaitStopped() } }
    return statistics
}

// A selected callback can keep consumeFrames suspended after its Job is cancelled.
internal suspend fun holdSubscription(onCancel: suspend () -> Unit) {
    try {
        awaitCancellation()
    } finally {
        withContext(NonCancellable) { onCancel() }
    }
}

internal class ControlledMjpegEngineSession(
    holdStart: Boolean = false,
    holdStop: Boolean = false,
    holdConsumer: Boolean = false,
) : MjpegEngineSession {
    private val observations = MutableSharedFlow<MjpegEngineState>(replay = 1, extraBufferCapacity = 16)
    override var currentState = MjpegEngineState(MjpegEngineState.Phase.NotStarted)
        private set
    override val states: Flow<MjpegEngineState> = observations
    override val captureStats = MutableStateFlow(initialEngineStatistics())
    var jpegStats = JpegEncoder().snapshotStats()
    override fun snapshotStats() = jpegStats
    val startEntered = CompletableDeferred<Unit>()
    val allowStartToReturn = CompletableDeferred<Unit>().also { if (!holdStart) it.complete(Unit) }
    val stopEntered = CompletableDeferred<Unit>()
    val allowStopToReturn = CompletableDeferred<Unit>().also { if (!holdStop) it.complete(Unit) }
    val consumerUnregisterEntered = CompletableDeferred<Unit>()
    val allowConsumerUnregisterToReturn = CompletableDeferred<Unit>().also { if (!holdConsumer) it.complete(Unit) }
    var startFailure: Throwable? = null
    var stopFailure: Throwable? = null
    var updateFailure: Throwable? = null
    var initialParameters: ScreenCaptureParameters? = null
    val parameterUpdates = CopyOnWriteArrayList<ScreenCaptureParameters>()
    val qualityUpdates = CopyOnWriteArrayList<Int>()
    private var consumer: ((MjpegBorrowedJpeg) -> Unit)? = null

    init {
        observations.tryEmit(currentState)
    }

    override suspend fun start(parameters: ScreenCaptureParameters): ScreenCaptureStart {
        initialParameters = parameters
        startEntered.complete(Unit)
        startFailure?.let { throw it }
        publish(MjpegEngineState(MjpegEngineState.Phase.Active))
        allowStartToReturn.await()
        return ScreenCaptureStart.Ready
    }

    override fun tryUpdate(parameters: ScreenCaptureParameters): Boolean {
        updateFailure?.let { throw it }
        parameterUpdates += parameters
        return true
    }

    override fun tryUpdateQuality(quality: Int): Boolean {
        qualityUpdates += quality
        return true
    }

    override suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit) {
        this.consumer = consumer
        holdSubscription {
            this.consumer = null
            consumerUnregisterEntered.complete(Unit)
            allowConsumerUnregisterToReturn.await()
        }
    }

    override fun requestStop() {
        stopEntered.complete(Unit)
    }

    override suspend fun awaitStopped() {
        stopEntered.await()
        allowStopToReturn.await()
        stopFailure?.let { throw it }
        if (currentState.phase != MjpegEngineState.Phase.Failed && currentState.phase != MjpegEngineState.Phase.Stopped) {
            publish(MjpegEngineState(MjpegEngineState.Phase.Stopped, stopReason = io.screenstream.capture.ScreenCaptureStopReason.Requested))
        }
    }

    fun publish(state: MjpegEngineState, announce: Boolean = true) {
        currentState = state
        if (announce) check(observations.tryEmit(state))
    }

    fun announce(state: MjpegEngineState) {
        check(observations.tryEmit(state))
    }

    fun deliver(payload: ByteArray) {
        val callback = checkNotNull(consumer)
        val thread = Thread.currentThread()
        var entered = true
        try {
            callback(object : MjpegBorrowedJpeg {
                override val byteCount: Int
                    get() {
                        check(entered && Thread.currentThread() === thread)
                        return payload.size
                    }

                override fun copyTo(destination: ByteArray): Int {
                    check(entered && Thread.currentThread() === thread)
                    require(destination.size >= payload.size)
                    payload.copyInto(destination)
                    return payload.size
                }
            })
        } finally {
            entered = false
        }
    }

    fun releaseAllGates() {
        allowStartToReturn.complete(Unit)
        allowStopToReturn.complete(Unit)
        allowConsumerUnregisterToReturn.complete(Unit)
    }
}

@org.robolectric.annotation.Implements(MediaProjection::class)
internal class InertMjpegProjectionShadow {
    @org.robolectric.annotation.Implementation
    protected fun stop() = Unit
}
