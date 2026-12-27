package io.screenstream.mjpeg

import android.content.Context
import android.media.projection.MediaProjection
import android.os.Handler
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.MjpegCaptureSession.State.SuspensionProblem
import io.screenstream.mjpeg.MjpegEngineState.Phase
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import io.screenstream.mjpeg.settings.WebPageSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@Implements(MediaProjection::class)
internal class InertMjpegProjectionShadow {
    val stopCalls = AtomicInteger()
    var onStop: () -> Unit = {}
    var onRegister: () -> Unit = {}

    @Implementation
    protected fun registerCallback(callback: MediaProjection.Callback, handler: Handler?) {
        onRegister()
    }

    @Implementation
    protected fun stop() {
        stopCalls.incrementAndGet()
        onStop()
    }
}

// Keep only the immutable zero snapshots in this Robolectric sandbox.
private val emptyEngineStats by lazy {
    val engine = DefaultMjpegEngineFactory.create(
        RuntimeEnvironment.getApplication(), Shadow.newInstanceOf(MediaProjection::class.java), JpegBackendMode.Auto,
    )
    try {
        engine.captureStats.value to engine.snapshotJpegStats()
    } finally {
        engine.requestStop()
        runBlocking(Dispatchers.Default) { withTimeout(5.seconds) { engine.awaitStopped() } }
    }
}

internal class ControlledMjpegEngineSession(
    holdStart: Boolean = false,
    holdStop: Boolean = false,
    holdConsumer: Boolean = false,
    private val activateOnStart: Boolean = true,
) : MjpegEngineSession {
    // A delayed signal carries no state. Only a fresh read can tell the observer what happened.
    private val notifications = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 16).apply { tryEmit(Unit) }
    override val stateNotifications: Flow<Unit> = notifications

    @Volatile
    override var currentState = MjpegEngineState(Phase.NotStarted)
        private set
    override val captureStats = MutableStateFlow(emptyEngineStats.first)

    @Volatile
    var jpegStats = emptyEngineStats.second
    override fun snapshotJpegStats() = jpegStats

    val startEntered = CompletableDeferred<Unit>()
    val allowStartToReturn = CompletableDeferred<Unit>().apply { if (!holdStart) complete(Unit) }
    val stopEntered = CompletableDeferred<Unit>()
    val allowStopToReturn = CompletableDeferred<Unit>().apply { if (!holdStop) complete(Unit) }
    private val stopResult = CompletableDeferred<Result<Unit>>()
    val mediaStopped: Boolean get() = stopResult.isCompleted
    val consumerUnregisterEntered = CompletableDeferred<Unit>()
    val allowConsumerUnregisterToReturn = CompletableDeferred<Unit>().apply { if (!holdConsumer) complete(Unit) }
    val consumerUnregistered = CompletableDeferred<Unit>()
    var startFailure: Throwable? = null
    var stopFailure: Throwable? = null
    var initialParameters: ScreenCaptureParameters? = null
        private set
    var qualityAtStart: Int? = null
        private set
    private val parameters = MutableStateFlow<List<ScreenCaptureParameters>>(emptyList())
    private val qualities = MutableStateFlow<List<Int>>(emptyList())
    val parameterUpdates: List<ScreenCaptureParameters> get() = parameters.value
    val qualityUpdates: List<Int> get() = qualities.value

    suspend fun awaitQuality(quality: Int) {
        qualities.first { quality in it }
    }

    @Volatile
    private var consumer: ((MjpegBorrowedJpeg) -> Unit)? = null

    override suspend fun start(parameters: ScreenCaptureParameters): ScreenCaptureStart {
        initialParameters = parameters
        qualityAtStart = qualityUpdates.lastOrNull()
        if (activateOnStart && startFailure == null) publish(MjpegEngineState(Phase.Active))
        startEntered.complete(Unit)
        startFailure?.let { throw it }
        allowStartToReturn.await()
        check(currentState.phase != Phase.Failed) { "Cannot report readiness after a terminal failure" }
        return if (currentState.phase == Phase.Stopped) ScreenCaptureStart.Stopped else ScreenCaptureStart.Ready
    }

    override fun tryUpdate(parameters: ScreenCaptureParameters): Boolean {
        this.parameters.value += parameters
        return true
    }

    override fun tryUpdateQuality(quality: Int): Boolean {
        qualities.value += quality
        return true
    }

    override suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit) {
        this.consumer = consumer
        try {
            awaitCancellation()
        } finally {
            this.consumer = null
            consumerUnregisterEntered.complete(Unit)
            withContext(NonCancellable) { allowConsumerUnregisterToReturn.await() }
            consumerUnregistered.complete(Unit)
        }
    }

    override fun requestStop() {
        if (!stopEntered.complete(Unit)) return
        allowStopToReturn.invokeOnCompletion {
            stopResult.complete(runCatching {
                stopFailure?.let { throw it }
                synchronized(this) {
                    if (!isTerminal()) publish(MjpegEngineState(Phase.Stopped, stopReason = ScreenCaptureStopReason.Requested))
                }
            })
        }
    }

    override suspend fun awaitStopped() = stopResult.await().getOrThrow()

    private fun isTerminal() = currentState.phase == Phase.Stopped || currentState.phase == Phase.Failed

    @Synchronized
    fun publish(state: MjpegEngineState, announce: Boolean = true) {
        check(!isTerminal())
        currentState = state
        if (announce) notifyStateChanged()
    }

    fun notifyStateChanged() {
        check(notifications.tryEmit(Unit))
    }

    fun deliver(payload: ByteArray) = deliver(BorrowedJpegInput(payload))

    // For a callback racing cancellation, set holdConsumer and release
    // allowConsumerUnregisterToReturn after the callback exits.
    fun deliver(frame: BorrowedJpegInput) {
        val callback = checkNotNull(consumer)
        frame.duringCallback { callback(frame) }
    }

    fun releaseAllGates() {
        allowStartToReturn.complete(Unit)
        allowStopToReturn.complete(Unit)
        allowConsumerUnregisterToReturn.complete(Unit)
    }
}

internal class BorrowedJpegInput(
    private val payload: ByteArray,
    private val count: () -> Int = { payload.size },
    private val copy: (ByteArray) -> Int = { destination ->
        payload.copyInto(destination)
        payload.size
    },
) : MjpegBorrowedJpeg {
    private var callbackThread: Thread? = null

    override val byteCount: Int
        get() {
            checkCallbackAccess()
            return count()
        }

    override fun copyTo(destination: ByteArray): Int {
        checkCallbackAccess()
        return copy(destination)
    }

    fun duringCallback(body: () -> Unit) {
        check(callbackThread == null)
        callbackThread = Thread.currentThread()
        try {
            body()
        } finally {
            callbackThread = null
        }
    }

    private fun checkCallbackAccess() {
        check(callbackThread === Thread.currentThread()) { "Borrowed input accessed outside its callback/thread" }
    }
}

internal class MjpegCaptureSessionInputs(
    private val context: Context = RuntimeEnvironment.getApplication(),
    val projection: MediaProjection = Shadow.newInstanceOf(MediaProjection::class.java),
    private val beforeConsent: suspend () -> Boolean = { true },
    private val beforeGrant: suspend () -> Unit = {},
    private val enter: () -> Boolean = { true },
    private val projectionCreation: () -> MediaProjection = { projection },
    private val finish: () -> Unit = {},
    private val leave: () -> Unit = {},
    private val offer: () -> Unit = {},
    private val foregroundType: () -> Int? = { null },
) : ScreenCaptureAccess {
    val id = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id("MJPEG")))
    val grant: ScreenCaptureAccess.Grant = object : ScreenCaptureAccess.Grant {}
    var backend: JpegBackendMode? = null
        private set
    val events = CopyOnWriteArrayList<String>()
    val offeredGrants = CopyOnWriteArrayList<ScreenCaptureAccess.Grant>()

    override suspend fun requestConsent(
        attempt: StreamingModule.CaptureAttemptId,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult {
        events += "consent"
        check(id == attempt && attemptJob === currentCoroutineContext()[Job])
        if (!beforeConsent()) return ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.Declined)
        if (!prepareForeground()) return ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        beforeGrant()
        return ScreenCaptureAccess.ConsentResult.Granted(grant)
    }

    override fun createProjection(grant: ScreenCaptureAccess.Grant, retryAfterRecentForegroundPreparation: Boolean): MediaProjection {
        events += "projection"
        check(grant === this.grant && !retryAfterRecentForegroundPreparation)
        return projectionCreation()
    }

    override fun finishProjectionCreation(attempt: StreamingModule.CaptureAttemptId) {
        events += "finish"
        check(id == attempt)
        finish()
    }

    override fun saveConsentForReuse(grant: ScreenCaptureAccess.Grant) = error("Consent must pass through controller admission")

    suspend fun createSession(
        scope: CoroutineScope,
        engineFactory: MjpegEngineFactory,
        settings: ImageSettings = ImageSettings(),
        http: HttpDelivery = ControlledHttpDelivery(),
        onStatisticsChanged: () -> Unit = {},
    ): MjpegCaptureSession {
        val generation = Any()
        check(http.start(AccessSettings(), PostStopImage.Placeholder, WebPageSettings(), byteArrayOf(99)))
        check(http.registerCapture(id, generation))
        return MjpegCaptureSession(
            id = id,
            initialImageSettings = settings,
            initialCaptureGeneration = generation,
            context = context,
            controllerScope = scope,
            captureAccess = this,
            http = http,
            enterForeground = { events += "enter"; enter() },
            leaveForeground = { events += "leave"; leave() },
            saveConsentIfAdmitted = { offeredGrants += it; events += "offer"; offer() },
            onStatisticsChanged = onStatisticsChanged,
            engineFactory = { actualContext, actualProjection, mode ->
                events += "factory"
                backend = mode
                check(context === actualContext && projection === actualProjection)
                engineFactory.create(actualContext, actualProjection, mode)
            },
            analytics = MjpegSessionAnalytics(DiscardingSessionAnalyticsFactory, id),
            readForegroundServiceType = foregroundType,
        )
    }
}

internal fun MjpegCaptureSession.assertState(
    status: Status,
    streaming: Boolean = false,
    suspension: SuspensionProblem? = null,
) {
    val snapshot = state.value
    assertEquals(status, snapshot.status, "capture=${snapshot.captureFailure}, cleanup=${snapshot.cleanupFailure}")
    assertEquals(streaming, snapshot.isStreaming)
    assertEquals(suspension, snapshot.suspensionProblem)
}
