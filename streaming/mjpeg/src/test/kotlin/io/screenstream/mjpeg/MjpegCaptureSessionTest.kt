@file:OptIn(ExperimentalCoroutinesApi::class)

package io.screenstream.mjpeg

import android.content.Context
import android.content.ContextWrapper
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.PowerManager
import io.screenstream.capture.ColorMode
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.Mirror
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegStats
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.module.StreamingModule
import io.screenstream.mjpeg.MjpegCaptureSession.State.Status
import io.screenstream.mjpeg.MjpegCaptureSession.State.SuspensionProblem
import io.screenstream.mjpeg.MjpegCaptureSession.StopReason
import io.screenstream.mjpeg.MjpegEngineState.Phase
import io.screenstream.mjpeg.http.HttpDelivery
import io.screenstream.mjpeg.http.media.JpegStore
import io.screenstream.mjpeg.settings.AccessSettings
import io.screenstream.mjpeg.settings.ImageSettings
import io.screenstream.mjpeg.settings.StreamBehaviorSettings.PostStopImage
import io.screenstream.mjpeg.settings.WebPageSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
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

private class MjpegCaptureSessionInputs(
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

private fun MjpegCaptureSession.assertState(
    status: Status,
    streaming: Boolean = false,
    suspension: SuspensionProblem? = null,
) {
    val snapshot = state.value
    assertEquals(status, snapshot.status, "capture=${snapshot.captureFailure}, cleanup=${snapshot.cleanupFailure}")
    assertEquals(streaming, snapshot.isStreaming)
    assertEquals(suspension, snapshot.suspensionProblem)
}

private fun MjpegCaptureSession.State.Failure?.assertFailure(stage: String, original: Throwable) {
    val failure = assertNotNull(this)
    assertEquals(stage, failure.stage)
    assertTrue(generateSequence(failure.cause) { it.cause }.any { it === original }, "Lost cause: $failure")
}

private suspend fun TestScope.withCapture(
    engine: ControlledMjpegEngineSession = ControlledMjpegEngineSession(),
    inputs: MjpegCaptureSessionInputs = MjpegCaptureSessionInputs(),
    adapter: MjpegEngineSession = engine,
    settings: ImageSettings = ImageSettings(),
    http: HttpDelivery = ControlledHttpDelivery(),
    cleanupExpected: Boolean = true,
    block: suspend (MjpegCaptureSession) -> Unit,
) {
    val session = inputs.createSession(backgroundScope, { _, _, _ -> adapter }, settings, http)
    val failures = MjpegTestFailures()
    session.start()
    failures.attempt {
        runCurrent()
        block(session)
    }
    failures.attempt { engine.releaseAllGates() }
    failures.attempt { session.requestStop(StopReason.Shutdown) }
    failures.attempt {
        val cleaned = session.awaitCleanup()
        assertEquals(cleanupExpected, cleaned, "Unexpected cleanup outcome: ${session.state.value.cleanupFailure}")
    }
    failures.rethrow()
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class])
internal class MjpegCaptureStartupTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun waitingDoesNotStartCaptureAndDeclineEndsTheAttempt() = runTest {
        val inputs = MjpegCaptureSessionInputs(beforeConsent = { false })
        val session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) { session.awaitCleanup() }
        assertFalse(waiter.isCompleted)
        assertTrue(inputs.events.isEmpty())
        session.start()
        assertTrue(waiter.await())
        session.assertState(Status.Stopped)
        assertEquals(StopReason.User, session.state.value.stopReason)
        assertFailsWith<IllegalStateException> { session.start() }
        assertEquals(listOf("consent", "finish", "leave"), inputs.events)
    }

    @Test
    fun rejectionDuringPromotionDoesNotAcquireProjection() = runTest {
        val inputs = MjpegCaptureSessionInputs(enter = { false })
        val session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory)
        session.start()
        assertTrue(session.awaitCleanup())
        session.assertState(Status.Stopped)
        assertEquals(StopReason.User, session.state.value.stopReason)
        assertEquals(listOf("consent", "enter", "finish", "leave"), inputs.events)
    }

    @Test
    fun stopBeforeEntryRevokesPublicationWithoutAcquiringResources() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val http = ControlledHttpDelivery()
        val session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory, http = http)
        session.start()
        session.requestStop(StopReason.User)
        assertNull(session.state.value.captureGeneration)
        assertEquals(ControlledHttpDelivery.Capture(inputs.id, Status.Stopping), http.capture.value)
        assertTrue(session.awaitCleanup())
        assertTrue(inputs.events.isEmpty())
        assertEquals(StopReason.User, session.state.value.stopReason)
        assertEquals(ControlledHttpDelivery.Capture(inputs.id, Status.Stopped), http.capture.value)
        session.assertState(Status.Stopped)
    }

    @Test
    fun ownerCancelledBeforeEntrySettlesAsSystemStopWithoutAcquiringResources() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val owner = Job(coroutineContext[Job])
        val session = inputs.createSession(CoroutineScope(coroutineContext + owner), DefaultMjpegEngineFactory)
        session.start()
        owner.cancelAndJoin()
        assertTrue(session.awaitCleanup())
        assertTrue(inputs.events.isEmpty())
        assertEquals(StopReason.System, session.state.value.stopReason)
        assertNull(session.state.value.captureGeneration)
        session.assertState(Status.Stopped)
    }

    @Test
    fun stopCancelsConsentBeforeOrAfterPromotionEvenWhenOneWaiterLeaves() = runTest {
        for (promoted in listOf(false, true)) {
            val inputs = MjpegCaptureSessionInputs(
                beforeConsent = { if (!promoted) awaitCancellation(); true },
                beforeGrant = { awaitCancellation() },
            )
            val http = ControlledHttpDelivery()
            val session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory, http = http)
            session.start()
            try {
                runCurrent()
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { session.awaitCleanup() }
                waiter.cancelAndJoin()
                session.assertState(Status.WaitingForPermission)
                assertEquals(ControlledHttpDelivery.Capture(inputs.id, Status.WaitingForPermission), http.capture.value)
                val pending = if (promoted) listOf("consent", "enter") else listOf("consent")
                assertEquals(pending, inputs.events)
                session.requestStop(StopReason.User)
                session.requestStop(StopReason.Shutdown)
                assertTrue(session.awaitCleanup())
                assertEquals(StopReason.User, session.state.value.stopReason)
                assertEquals(pending + listOf("finish", "leave"), inputs.events)
                session.assertState(Status.Stopped)
                assertEquals(ControlledHttpDelivery.Capture(inputs.id, Status.Stopped), http.capture.value)
            } finally {
                session.requestStop(StopReason.Shutdown)
                session.awaitCleanup()
            }
        }
    }

    @Test
    fun grantReturnedAfterStopRollsBackForegroundWithoutCreatingProjection() = runTest {
        lateinit var session: MjpegCaptureSession
        val inputs = MjpegCaptureSessionInputs(beforeGrant = { session.requestStop(StopReason.User) })
        session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory)
        session.start()
        assertTrue(session.awaitCleanup())
        assertEquals(listOf("consent", "enter", "finish", "leave"), inputs.events)
        assertEquals(StopReason.User, session.state.value.stopReason)
        session.assertState(Status.Stopped)
    }

    @Test
    fun readyReturnedAfterStopCannotConfirmStartupOrOfferConsent() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val engine = ControlledMjpegEngineSession(holdStart = true)
        lateinit var session: MjpegCaptureSession
        val adapter = object : MjpegEngineSession by engine {
            override suspend fun start(parameters: ScreenCaptureParameters): ScreenCaptureStart {
                val ready = engine.start(parameters)
                session.requestStop(StopReason.User)
                return ready
            }
        }
        withCapture(engine, inputs, adapter) { capture ->
            session = capture
            session.assertState(Status.Active)
            engine.allowStartToReturn.complete(Unit)
            assertTrue(session.awaitCleanup())
            assertFalse(session.state.value.startSucceeded)
            assertEquals(StopReason.User, session.state.value.stopReason)
            assertEquals(ScreenCaptureStopReason.Requested, session.state.value.engineState?.stopReason)
            assertTrue(inputs.offeredGrants.isEmpty())
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun thrownCaptureExceptionBeforeReadinessRetainsTheStartupProblem() = runTest {
        val cause = assertIs<ScreenCaptureException>(projectionStopFailure().cause)
        val engine = ControlledMjpegEngineSession().also { it.startFailure = cause }
        withCapture(engine) { session ->
            assertTrue(session.awaitCleanup())
            val failure = assertNotNull(session.state.value.captureFailure)
            failure.assertFailure("Engine.start", cause)
            assertEquals(cause.problem, failure.startupProblem)
            session.assertState(Status.Failed)
        }
    }

    @Test
    fun consentFailureSurvivesSuccessfulRollback() = runTest {
        val cause = IllegalStateException("Consent failed")
        val inputs = MjpegCaptureSessionInputs(beforeConsent = { throw cause })
        val session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory)
        session.start()
        assertTrue(session.awaitCleanup())
        session.state.value.captureFailure.assertFailure("Startup.consent", cause)
        assertEquals(listOf("consent", "finish", "leave"), inputs.events)
    }

    @Test
    fun failedCreationCleanupBlocksDemotionWithOrWithoutPromotionFailure() = runTest {
        val promotion = IllegalStateException("Promotion failed")
        val cleanup = IllegalStateException("Finish failed")
        for (promote in listOf(false, true)) {
            val inputs = MjpegCaptureSessionInputs(
                beforeConsent = { promote },
                enter = { throw promotion },
                finish = { throw cleanup },
            )
            val session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory)
            session.start()
            assertFalse(session.awaitCleanup())
            session.assertState(Status.Failed)
            if (promote) session.state.value.captureFailure.assertFailure("Startup.foreground", promotion)
            else assertNull(session.state.value.captureFailure)
            session.state.value.cleanupFailure.assertFailure("Cleanup.projectionCreation", cleanup)
            assertEquals(if (promote) listOf("consent", "enter", "finish") else listOf("consent", "finish"), inputs.events)
        }
    }

    @Test
    fun unavailableForegroundDiagnosticsDoNotReplaceProjectionFailure() = runTest {
        val cause = SecurityException(
            "Media projections require a foreground service of type ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION",
        )
        var attempted = false
        val inputs = MjpegCaptureSessionInputs(
            projectionCreation = { throw cause },
            foregroundType = { attempted = true; error("Service unavailable") },
        )
        val session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory)
        session.start()
        assertTrue(session.awaitCleanup())
        assertTrue(attempted)
        session.state.value.captureFailure.assertFailure("Startup.projection", cause)
        assertEquals(listOf("consent", "enter", "projection", "finish", "leave"), inputs.events)
    }

    @Test
    fun projectionReturnedAfterStopIsReleasedWithoutCreatingAnEngine() = runTest {
        for (stopFails in listOf(false, true)) {
            val projection = Shadow.newInstanceOf(MediaProjection::class.java)
            lateinit var session: MjpegCaptureSession
            val inputs = MjpegCaptureSessionInputs(projection = projection, projectionCreation = {
                session.requestStop(StopReason.User)
                projection
            })
            val failure = IllegalStateException("Projection stop failed")
            val shadow = Shadow.extract<InertMjpegProjectionShadow>(projection)
            shadow.onStop = {
                inputs.events += "stop"
                if (stopFails) throw failure
            }
            session = inputs.createSession(backgroundScope, DefaultMjpegEngineFactory)
            session.start()
            assertEquals(!stopFails, session.awaitCleanup())
            val expected = listOf("consent", "enter", "projection", "stop", "finish")
            assertEquals(if (stopFails) expected else expected + "leave", inputs.events)
            assertEquals(1, shadow.stopCalls.get())
            assertEquals(StopReason.User, session.state.value.stopReason)
            assertNull(session.state.value.captureFailure)
            if (stopFails) session.state.value.cleanupFailure.assertFailure("Cleanup.media", failure)
        }
    }

    @Test
    fun stopDuringSuccessfulConstructionWaitsForTheEngineWithoutStartingIt() = runTest {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        val inputs = MjpegCaptureSessionInputs()
        lateinit var session: MjpegCaptureSession
        session = inputs.createSession(backgroundScope, { _, _, _ ->
            session.requestStop(StopReason.User)
            engine
        })
        val failures = MjpegTestFailures()
        session.start()
        failures.attempt {
            runCurrent()
            assertTrue(engine.stopEntered.isCompleted)
            assertFalse(engine.startEntered.isCompleted)
            assertFalse(engine.consumerUnregisterEntered.isCompleted)
            assertNull(session.state.value.cleanupSucceeded)
            assertEquals(listOf("consent", "enter", "projection", "factory", "finish"), inputs.events)
        }
        engine.releaseAllGates()
        failures.attempt { session.requestStop(StopReason.Shutdown) }
        failures.attempt { assertTrue(session.awaitCleanup()) }
        failures.rethrow()
        assertEquals(0, Shadow.extract<InertMjpegProjectionShadow>(inputs.projection).stopCalls.get())
        assertEquals(listOf("finish", "leave"), inputs.events.takeLast(2))
        session.assertState(Status.Stopped)
    }

    @Test
    fun failedFactoryWaitsForDirectProjectionStop() = checkProjectionRollback(transferred = false, stopFails = false)

    @Test
    fun failedHandoffWaitsForTheUnstartedEngineToStop() = checkProjectionRollback(transferred = true, stopFails = false)

    @Test
    fun directStopFailurePreservesTheFactoryFailure() = checkProjectionRollback(transferred = false, stopFails = true)

    @Test
    fun engineStopFailurePreservesTheHandoffFailure() = checkProjectionRollback(transferred = true, stopFails = true)

    private fun checkProjectionRollback(transferred: Boolean, stopFails: Boolean) = runBlocking {
        val handoffFailure = IllegalStateException("Handoff failed")
        val stopFailure = IllegalStateException("Projection stop failed")
        val application = RuntimeEnvironment.getApplication()
        val context: Context = if (transferred) application else object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = if (name == DISPLAY_SERVICE) null else super.getSystemService(name)
        }
        var firstFinish = true
        val inputs = MjpegCaptureSessionInputs(context = context, finish = {
            if (transferred && firstFinish) {
                firstFinish = false
                throw handoffFailure
            }
        })
        val stopEntered = CompletableDeferred<Unit>()
        val releaseStop = CountDownLatch(1)
        val shadow = Shadow.extract<InertMjpegProjectionShadow>(inputs.projection)
        shadow.onStop = {
            inputs.events += "stop"
            stopEntered.complete(Unit)
            check(releaseStop.await(15, TimeUnit.SECONDS))
            if (stopFails) throw stopFailure
        }
        val session = inputs.createSession(CoroutineScope(coroutineContext + Dispatchers.Default), DefaultMjpegEngineFactory)
        val failures = MjpegTestFailures()
        session.start()
        failures.attempt {
            withTimeout(5.seconds) { stopEntered.await() }
            val beforeStop = listOf("consent", "enter", "projection", "factory") + if (transferred) listOf("finish") else emptyList()
            assertEquals(beforeStop + "stop", inputs.events)
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { session.awaitCleanup() }
            assertFalse(waiter.isCompleted)
            waiter.cancelAndJoin()
            session.requestStop(StopReason.User)
            assertNull(session.state.value.cleanupSucceeded)
            releaseStop.countDown()
            assertEquals(!stopFails, withTimeout(5.seconds) { session.awaitCleanup() })
            assertEquals(1, shadow.stopCalls.get())
            val afterStop = if (stopFails) listOf("finish") else listOf("finish", "leave")
            assertEquals(beforeStop + "stop" + afterStop, inputs.events)
            val state = session.state.value
            assertEquals(StopReason.Error, state.stopReason)
            if (transferred) state.captureFailure.assertFailure("Startup.projectionHandoff", handoffFailure)
            else {
                assertEquals("Engine.creation", state.captureFailure?.stage)
                assertIs<IllegalArgumentException>(state.captureFailure?.cause)
            }
            if (stopFails) state.cleanupFailure.assertFailure("Cleanup.media", stopFailure)
            session.assertState(Status.Failed)
        }
        releaseStop.countDown()
        failures.attempt { session.requestStop(StopReason.Shutdown) }
        failures.attempt { assertEquals(!stopFails, withTimeout(5.seconds) { session.awaitCleanup() }) }
        failures.rethrow()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class])
internal class MjpegCaptureCleanupTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun foregroundAndConsentWaitForBothMediaAndSubscriptionInEitherOrder() = runTest {
        for (mediaFirst in listOf(true, false)) {
            val engine = ControlledMjpegEngineSession(holdStop = true, holdConsumer = true)
            val inputs = MjpegCaptureSessionInputs()
            withCapture(engine, inputs) { session ->
                session.assertState(Status.Active, streaming = true)
                session.requestStop(StopReason.User)
                runCurrent()
                assertTrue(engine.stopEntered.isCompleted && engine.consumerUnregisterEntered.isCompleted)
                if (mediaFirst) engine.allowStopToReturn.complete(Unit) else engine.allowConsumerUnregisterToReturn.complete(Unit)
                runCurrent()
                assertEquals(mediaFirst, engine.mediaStopped)
                assertEquals(!mediaFirst, engine.consumerUnregistered.isCompleted)
                session.assertState(Status.Stopping)
                assertNull(session.state.value.cleanupSucceeded)
                assertFalse("leave" in inputs.events)
                assertTrue(inputs.offeredGrants.isEmpty())
                engine.releaseAllGates()
                assertTrue(session.awaitCleanup())
                session.assertState(Status.Stopped)
                assertEquals(listOf("finish", "leave", "offer"), inputs.events.takeLast(3))
                assertSame(inputs.grant, inputs.offeredGrants.single())
            }
        }
    }

    @Test
    fun cancellingTheOwnerAndOneWaiterDoesNotCancelCleanup() = runTest {
        val owner = Job(coroutineContext[Job])
        val engine = ControlledMjpegEngineSession(holdConsumer = true)
        val inputs = MjpegCaptureSessionInputs()
        val session = inputs.createSession(CoroutineScope(coroutineContext + owner), { _, _, _ -> engine })
        session.start()
        try {
            runCurrent()
            session.requestStop(StopReason.User)
            runCurrent()
            assertTrue(engine.mediaStopped && engine.consumerUnregisterEntered.isCompleted)
            fun waiter() = async(start = CoroutineStart.UNDISPATCHED) { session.awaitCleanup() }
            val first = waiter()
            val second = waiter()
            waiter().cancelAndJoin()
            owner.cancel()
            session.requestStop(StopReason.System)
            runCurrent()
            assertFalse(first.isCompleted || second.isCompleted)
            assertTrue(inputs.offeredGrants.isEmpty())
            engine.allowConsumerUnregisterToReturn.complete(Unit)
            assertTrue(first.await())
            assertTrue(second.await())
            assertEquals(StopReason.User, session.state.value.stopReason)
            assertSame(inputs.grant, inputs.offeredGrants.single())
        } finally {
            engine.releaseAllGates()
            session.requestStop(StopReason.Shutdown)
            owner.cancelAndJoin()
        }
    }

    @Test
    fun passiveShutdownWaitObservesRevocationWithoutAStateNotification() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val engine = ControlledMjpegEngineSession(holdStart = true, holdStop = true, holdConsumer = true)
        val adapter = object : MjpegEngineSession by engine {
            override suspend fun awaitStopped() = engine.allowStopToReturn.await()
        }
        withCapture(engine, inputs, adapter) { session ->
            session.assertState(Status.Active)
            engine.publish(projectionStopped, announce = false)
            engine.allowStopToReturn.complete(Unit)
            runCurrent()
            session.assertState(Status.Stopping)
            assertEquals(StopReason.System, session.state.value.stopReason)
            assertEquals(projectionStopped, session.state.value.engineState)
            assertNull(session.state.value.captureGeneration)
            assertFalse(session.state.value.startSucceeded)
            assertTrue(engine.stopEntered.isCompleted)
            assertNull(session.state.value.cleanupSucceeded)
            engine.allowConsumerUnregisterToReturn.complete(Unit)
            assertTrue(session.awaitCleanup())
            assertTrue(inputs.offeredGrants.isEmpty())
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun failedShutdownWaitEndsPendingStartupWithoutATerminalNotification() = runTest {
        val cause = IllegalStateException("Platform stop failed")
        val failure = projectionStopFailure(cause)
        val engine = ControlledMjpegEngineSession(holdStart = true)
        val adapter = object : MjpegEngineSession by engine {
            override suspend fun awaitStopped() {
                engine.startEntered.await()
                throw failure
            }
        }
        val pending = MjpegCaptureSessionInputs()
        withCapture(engine, pending, adapter, cleanupExpected = false) { session ->
            assertFalse(session.awaitCleanup())
            assertTrue(engine.stopEntered.isCompleted)
            assertFalse(session.state.value.startSucceeded)
            session.state.value.cleanupFailure.assertFailure("Cleanup.media", cause)
            assertFalse("leave" in pending.events)
            assertTrue(pending.offeredGrants.isEmpty())
        }
    }

    @Test
    fun failedShutdownOutcomeRetainsCaptureFailureWithoutTerminalPublication() = runTest {
        val cause = projectionStopFailure(failStartup = true)
        assertIs<ScreenCaptureState.Failed>(cause.outcome)
        val engine = ControlledMjpegEngineSession().also { it.stopFailure = cause }
        withCapture(engine, cleanupExpected = false) { session ->
            session.requestStop(StopReason.User)
            assertFalse(session.awaitCleanup())
            val state = session.state.value
            assertEquals("Engine.state", state.captureFailure?.stage)
            state.cleanupFailure.assertFailure("Cleanup.media", cause)
            assertEquals(StopReason.User, state.stopReason)
        }
    }

    @Test
    fun failedMediaStopPreservesCaptureFailureAndWaitsForTheConsumer() = runTest {
        val cause = IllegalStateException("Media stop failed")
        val engine = ControlledMjpegEngineSession(holdConsumer = true).also { it.stopFailure = cause }
        val inputs = MjpegCaptureSessionInputs()
        withCapture(engine, inputs, cleanupExpected = false) { session ->
            engine.publish(MjpegEngineState(Phase.Failed, ScreenCaptureProblem.InternalFailure))
            runCurrent()
            val state = session.state.value
            assertEquals("Engine.state", state.captureFailure?.stage)
            state.cleanupFailure.assertFailure("Cleanup.media", cause)
            assertNull(state.cleanupSucceeded)
            assertTrue(engine.consumerUnregisterEntered.isCompleted)
            assertEquals(2, inputs.events.count { it == "finish" })
            session.requestStop(StopReason.User)
            engine.allowConsumerUnregisterToReturn.complete(Unit)
            assertFalse(session.awaitCleanup())
            session.assertState(Status.Failed)
            assertEquals(StopReason.Error, session.state.value.stopReason)
            assertEquals(state.captureFailure, session.state.value.captureFailure)
            assertEquals(state.cleanupFailure, session.state.value.cleanupFailure)
            assertFalse("leave" in inputs.events)
            assertTrue(inputs.offeredGrants.isEmpty())
        }
    }

    @Test
    fun failureFinishingCreationOrLeavingForegroundBlocksTheConsentOffer() = runTest {
        for (failFinish in listOf(true, false)) {
            val cause = IllegalStateException("Cleanup failed")
            var finishingCapture = false
            val inputs = MjpegCaptureSessionInputs(
                finish = { if (finishingCapture && failFinish) throw cause },
                leave = { if (!failFinish) throw cause },
            )
            val engine = ControlledMjpegEngineSession(holdConsumer = true)
            withCapture(engine, inputs, cleanupExpected = false) { session ->
                finishingCapture = true
                session.requestStop(StopReason.User)
                runCurrent()
                assertTrue(engine.mediaStopped)
                assertNull(session.state.value.cleanupSucceeded)
                assertFalse("leave" in inputs.events)
                engine.allowConsumerUnregisterToReturn.complete(Unit)
                assertFalse(session.awaitCleanup())
                val stage = if (failFinish) "Cleanup.projectionCreation" else "Cleanup.foreground"
                session.state.value.cleanupFailure.assertFailure(stage, cause)
                assertNull(session.state.value.captureFailure)
                assertTrue(engine.consumerUnregistered.isCompleted)
                assertEquals(if (failFinish) listOf("finish", "finish") else listOf("finish", "leave"), inputs.events.takeLast(2))
                assertTrue(inputs.offeredGrants.isEmpty())
            }
        }
    }

    @Test
    fun failedConsentOfferFollowsSuccessfulForegroundRelease() = runTest {
        val cause = IllegalStateException("Consent save failed")
        val inputs = MjpegCaptureSessionInputs(offer = { throw cause })
        val engine = ControlledMjpegEngineSession(holdConsumer = true)
        withCapture(engine, inputs, cleanupExpected = false) { session ->
            session.requestStop(StopReason.User)
            runCurrent()
            assertTrue(engine.mediaStopped)
            assertTrue(inputs.offeredGrants.isEmpty())
            engine.allowConsumerUnregisterToReturn.complete(Unit)
            assertFalse(session.awaitCleanup())
            assertEquals(listOf("finish", "leave", "offer"), inputs.events.takeLast(3))
            assertSame(inputs.grant, inputs.offeredGrants.single())
            session.state.value.cleanupFailure.assertFailure("Cleanup.consentReuse", cause)
            assertNull(session.state.value.captureFailure)
        }
    }

    @Test
    fun onlyAnInitialUserStopCanOfferConsentAfterRequestedShutdown() = runTest {
        for (first in StopReason.entries) {
            val inputs = MjpegCaptureSessionInputs()
            withCapture(inputs = inputs) { session ->
                session.requestStop(first)
                session.requestStop(if (first == StopReason.User) StopReason.System else StopReason.User)
                assertTrue(session.awaitCleanup())
                val state = session.state.value
                assertEquals(first, state.stopReason)
                assertEquals(ScreenCaptureStopReason.Requested, state.engineState?.stopReason)
                val expected = if (first == StopReason.User) listOf(inputs.grant) else emptyList()
                assertEquals(expected, inputs.offeredGrants, "First stop: $first")
            }
        }
    }

    @Test
    fun projectionRevocationPreventsReuseEvenIfUserStopWinsTheRace() = runTest {
        val inputs = MjpegCaptureSessionInputs()
        val engine = ControlledMjpegEngineSession()
        withCapture(engine, inputs) { session ->
            engine.publish(projectionStopped)
            session.requestStop(StopReason.User)
            assertTrue(session.awaitCleanup())
            assertEquals(StopReason.User, session.state.value.stopReason)
            assertEquals(projectionStopped, session.state.value.engineState)
            assertTrue(inputs.offeredGrants.isEmpty())
        }
    }
}

// Obtain the SDK's public failure values from a real engine with a failing projection.
private suspend fun projectionStopFailure(
    cause: Throwable = IllegalStateException("Platform stop failed"),
    failStartup: Boolean = false,
): ScreenCaptureShutdownException = withContext(Dispatchers.Default) {
    val projection = Shadow.newInstanceOf(MediaProjection::class.java)
    val shadow = Shadow.extract<InertMjpegProjectionShadow>(projection)
    shadow.onStop = { throw cause }
    if (failStartup) shadow.onRegister = { error("Registration failed") }
    val real = DefaultMjpegEngineFactory.create(RuntimeEnvironment.getApplication(), projection, JpegBackendMode.Auto)
    val failures = MjpegTestFailures()
    if (failStartup) failures.attempt {
        assertFailsWith<ScreenCaptureException> { withTimeout(5.seconds) { real.start(ScreenCaptureParameters()) } }
    }
    failures.attempt { real.requestStop() }
    lateinit var failure: ScreenCaptureShutdownException
    failures.attempt { failure = assertFailsWith<ScreenCaptureShutdownException> { withTimeout(5.seconds) { real.awaitStopped() } } }
    failures.rethrow()
    failure
}

private val projectionStopped = MjpegEngineState(Phase.Stopped, stopReason = ScreenCaptureStopReason.ProjectionStopped)

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class])
internal class MjpegCaptureStateTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun initialParametersUseOnlyTheSelectedSizeAndEnabledCrop() = runTest {
        val variants = listOf(
            ImageSettings(
                sourceRegion = SourceRegion.LeftHalf,
                cropEnabled = false,
                cropInsets = CropInsetsPx(2, 3, 5, 7),
                outputSelection = ImageSettings.OutputSelection.Scale,
                scalePercent = 37.5,
                targetSize = OutputSize.TargetSize(901, 607, OutputSize.ContentMode.Stretch),
                rotation = Rotation.Degrees90,
                mirror = Mirror.Horizontal,
                colorMode = ColorMode.Grayscale,
                frameRate = FrameRate.MaxFps(17),
                jpegQuality = 63,
                jpegBackendMode = JpegBackendMode.FrameworkOnly,
            ) to ScreenCaptureParameters(
                sourceRegion = SourceRegion.LeftHalf,
                crop = CropInsetsPx.ZERO,
                outputSize = OutputSize.ScaleFactor(0.375),
                rotation = Rotation.Degrees90,
                mirror = Mirror.Horizontal,
                colorMode = ColorMode.Grayscale,
                frameRate = FrameRate.MaxFps(17),
            ),
            ImageSettings(
                sourceRegion = SourceRegion.RightHalf,
                cropEnabled = true,
                cropInsets = CropInsetsPx(11, 13, 17, 19),
                outputSelection = ImageSettings.OutputSelection.TargetSize,
                scalePercent = 82.0,
                targetSize = OutputSize.TargetSize(733, 419, OutputSize.ContentMode.AspectFit),
                rotation = Rotation.Degrees270,
                mirror = Mirror.Vertical,
                colorMode = ColorMode.Color,
                frameRate = FrameRate.SamplingInterval(2.seconds),
                jpegQuality = 91,
                jpegBackendMode = JpegBackendMode.Auto,
            ) to ScreenCaptureParameters(
                sourceRegion = SourceRegion.RightHalf,
                crop = CropInsetsPx(11, 13, 17, 19),
                outputSize = OutputSize.TargetSize(733, 419, OutputSize.ContentMode.AspectFit),
                rotation = Rotation.Degrees270,
                mirror = Mirror.Vertical,
                colorMode = ColorMode.Color,
                frameRate = FrameRate.SamplingInterval(2.seconds),
            ),
        )

        for ((settings, expected) in variants) {
            val engine = ControlledMjpegEngineSession()
            val inputs = MjpegCaptureSessionInputs()
            withCapture(engine, inputs, settings = settings) {
                assertEquals(expected, engine.initialParameters)
                assertEquals(settings.jpegQuality, engine.qualityAtStart)
                assertEquals(settings.jpegBackendMode, inputs.backend)
            }
        }
    }

    @Test
    fun editsWhileWaitingForConsentAndPromotionDoNotReplaceTheBackend() = runTest {
        val consent = CompletableDeferred<Boolean>()
        lateinit var session: MjpegCaptureSession
        val inputs = MjpegCaptureSessionInputs(
            beforeConsent = { consent.await() },
            enter = {
                session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 73))
                true
            },
        )
        val engine = ControlledMjpegEngineSession()
        val initial = ImageSettings(jpegBackendMode = JpegBackendMode.FrameworkOnly)
        withCapture(engine, inputs, settings = initial) { capture ->
            session = capture
            session.assertState(Status.WaitingForPermission)
            session.updateImageSettings(ImageSettings(jpegQuality = 39))
            assertFalse(engine.startEntered.isCompleted)
            consent.complete(true)
            runCurrent()
            session.assertState(Status.Active, streaming = true)
            assertEquals(ScreenCaptureParameters(rotation = Rotation.Degrees90), engine.initialParameters)
            assertEquals(73, engine.qualityAtStart)
            assertEquals(JpegBackendMode.FrameworkOnly, inputs.backend)
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 87))
            runCurrent()
            assertTrue(engine.parameterUpdates.isEmpty())
            assertEquals(listOf(73, 87), engine.qualityUpdates)
        }
    }

    @Test
    fun readinessCanFollowSuspensionWithoutAnyJpeg() = runTest {
        val engine = ControlledMjpegEngineSession(holdStart = true, activateOnStart = false)
        withCapture(engine) { session ->
            session.assertState(Status.Starting)
            engine.publish(MjpegEngineState(Phase.Starting))
            runCurrent()
            session.assertState(Status.Starting)
            engine.publish(MjpegEngineState(Phase.Active))
            runCurrent()
            session.assertState(Status.Active)
            engine.publish(MjpegEngineState(Phase.Reconfiguring))
            runCurrent()
            session.assertState(Status.Reconfiguring)
            engine.publish(MjpegEngineState(Phase.Suspended, ScreenCaptureProblem.CaptureUnavailable))
            runCurrent()
            session.assertState(Status.Suspended, suspension = SuspensionProblem.CaptureUnavailable)
            engine.publish(MjpegEngineState(Phase.Active))
            runCurrent()
            session.assertState(Status.Active)
            engine.allowStartToReturn.complete(Unit)
            runCurrent()
            session.assertState(Status.Active, streaming = true)
        }
    }

    @Test
    fun confirmedCaptureKeepsStreamingAcrossEveryRecoverableProblem() = runTest {
        val problems = listOf(
            ScreenCaptureProblem.InvalidRequest to SuspensionProblem.InvalidRequest,
            ScreenCaptureProblem.CaptureUnavailable to SuspensionProblem.CaptureUnavailable,
            ScreenCaptureProblem.ResourceExhausted to SuspensionProblem.ResourceExhausted,
        )
        val engine = ControlledMjpegEngineSession()
        withCapture(engine) { session ->
            for ((problem, expected) in problems) {
                engine.publish(MjpegEngineState(Phase.Reconfiguring))
                runCurrent()
                session.assertState(Status.Reconfiguring, streaming = true)
                engine.publish(MjpegEngineState(Phase.Suspended, problem))
                runCurrent()
                session.assertState(Status.Suspended, streaming = true, suspension = expected)
                engine.publish(MjpegEngineState(Phase.Active))
                runCurrent()
                session.assertState(Status.Active, streaming = true)
            }
        }
    }

    @Test
    fun qualityCanChangeDuringStartupWhileGeometryWaitsForActive() = runTest {
        val engine = ControlledMjpegEngineSession(holdStart = true, activateOnStart = false)
        withCapture(engine) { session ->
            engine.publish(MjpegEngineState(Phase.Starting))
            runCurrent()
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 43))
            runCurrent()
            assertEquals(listOf(80, 43), engine.qualityUpdates)
            assertTrue(engine.parameterUpdates.isEmpty())
            engine.publish(MjpegEngineState(Phase.Active))
            runCurrent()
            assertEquals(ScreenCaptureParameters(rotation = Rotation.Degrees90), engine.parameterUpdates.single())
            session.assertState(Status.Active)
            engine.allowStartToReturn.complete(Unit)
            runCurrent()
            engine.publish(MjpegEngineState(Phase.Reconfiguring))
            runCurrent()
            session.updateImageSettings(ImageSettings(scalePercent = 62.5, jpegQuality = 59))
            runCurrent()
            assertEquals(ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.625)), engine.parameterUpdates.last())

            engine.publish(MjpegEngineState(Phase.Suspended, ScreenCaptureProblem.InvalidRequest))
            runCurrent()
            val target = OutputSize.TargetSize(641, 359, OutputSize.ContentMode.Stretch)
            val suspended = ImageSettings(
                outputSelection = ImageSettings.OutputSelection.TargetSize, targetSize = target,
                frameRate = FrameRate.SamplingInterval(3.seconds), jpegQuality = 97,
            )
            session.updateImageSettings(suspended)
            runCurrent()
            val expected = ScreenCaptureParameters(outputSize = target, frameRate = FrameRate.SamplingInterval(3.seconds))
            assertEquals(expected, engine.parameterUpdates.last())
            session.updateImageSettings(suspended)
            runCurrent()
            session.updateImageSettings(suspended.copy(jpegBackendMode = JpegBackendMode.FrameworkOnly))
            runCurrent()
            assertEquals(3, engine.parameterUpdates.size)
            assertEquals(listOf(80, 43, 59, 97), engine.qualityUpdates)
            session.assertState(Status.Suspended, streaming = true, suspension = SuspensionProblem.InvalidRequest)
        }
    }

    @Test
    fun updateRejectionBeforeTerminalNotificationIsNotACaptureFailure() = runTest {
        val engine = ControlledMjpegEngineSession()
        val rejected = mutableListOf<ScreenCaptureParameters>()
        val qualities = mutableListOf<Int>()
        val adapter = object : MjpegEngineSession by engine {
            override fun tryUpdate(parameters: ScreenCaptureParameters): Boolean {
                rejected += parameters
                return false
            }

            override fun tryUpdateQuality(quality: Int): Boolean {
                if (!engine.startEntered.isCompleted) return engine.tryUpdateQuality(quality)
                qualities += quality
                return false
            }
        }
        withCapture(engine, adapter = adapter) { session ->
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 31))
            runCurrent()
            assertEquals(ScreenCaptureParameters(rotation = Rotation.Degrees90), rejected.single())
            assertEquals(listOf(31), qualities)
            assertEquals(listOf(80), engine.qualityUpdates)
            session.assertState(Status.Active, streaming = true)
            engine.publish(projectionStopped)
            assertTrue(session.awaitCleanup())
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun stopDuringQualityUpdatePreventsThePendingGeometryUpdate() = runTest {
        val engine = ControlledMjpegEngineSession()
        lateinit var session: MjpegCaptureSession
        val adapter = object : MjpegEngineSession by engine {
            override fun tryUpdateQuality(quality: Int): Boolean {
                val accepted = engine.tryUpdateQuality(quality)
                if (quality == 37) session.requestStop(StopReason.User)
                return accepted
            }
        }
        withCapture(engine, adapter = adapter) { capture ->
            session = capture
            session.assertState(Status.Active, streaming = true)
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 37))
            runCurrent()
            assertEquals(listOf(80, 37), engine.qualityUpdates)
            assertTrue(session.awaitCleanup())
            assertTrue(engine.parameterUpdates.isEmpty())
            assertEquals(StopReason.User, session.state.value.stopReason)
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun stopRejectsEditsAndOnlyConfirmedStartupCanOfferConsent() = runTest {
        for (ready in listOf(false, true)) {
            val inputs = MjpegCaptureSessionInputs()
            val engine = ControlledMjpegEngineSession(holdStart = !ready, holdStop = true)
            withCapture(engine, inputs) { session ->
                session.assertState(Status.Active, streaming = ready)
                session.requestStop(StopReason.User)
                session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90, jpegQuality = 19))
                runCurrent()
                session.assertState(Status.Stopping)
                assertNull(session.state.value.captureGeneration)
                assertNull(session.state.value.cleanupSucceeded)
                engine.allowStopToReturn.complete(Unit)
                assertTrue(session.awaitCleanup())
                session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees180, jpegQuality = 7))
                runCurrent()
                assertTrue(engine.parameterUpdates.isEmpty())
                assertEquals(listOf(80), engine.qualityUpdates)
                assertEquals(if (ready) listOf(inputs.grant) else emptyList(), inputs.offeredGrants)
            }
        }
    }

    @Test
    fun closedEncoderRejectingInitialQualityDoesNotStartCapture() = runTest {
        val engine = ControlledMjpegEngineSession()
        val events = mutableListOf<String>()
        val adapter = object : MjpegEngineSession by engine {
            override suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit) {
                events += "closed"
            }

            override fun tryUpdateQuality(quality: Int): Boolean {
                events += "rejected"
                return false
            }
        }
        val inputs = MjpegCaptureSessionInputs()
        withCapture(engine, inputs, adapter) { session ->
            assertTrue(session.awaitCleanup())
            assertEquals(listOf("closed", "rejected"), events)
            assertFalse(engine.startEntered.isCompleted)
            assertTrue(engine.mediaStopped)
            assertTrue(inputs.offeredGrants.isEmpty())
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun startupFailureOutlivesSuccessfulCleanup() = runTest {
        val failure = IllegalStateException("Start failed")
        val engine = ControlledMjpegEngineSession(holdStop = true).also { it.startFailure = failure }
        withCapture(engine) { session ->
            session.assertState(Status.Failed)
            assertNull(session.state.value.cleanupSucceeded)
            engine.allowStopToReturn.complete(Unit)
            assertTrue(session.awaitCleanup())
            session.assertState(Status.Failed)
            session.state.value.captureFailure.assertFailure("Engine.start", failure)
        }
    }

    @Test
    fun systemRevocationEndsPendingAndConfirmedStartupWithoutFailure() = runTest {
        for (ready in listOf(false, true)) {
            val engine = ControlledMjpegEngineSession(holdStart = !ready, holdStop = true)
            withCapture(engine) { session ->
                session.assertState(Status.Active, streaming = ready)
                engine.publish(projectionStopped)
                runCurrent()
                session.assertState(Status.Stopping)
                assertEquals(StopReason.System, session.state.value.stopReason)
                assertNull(session.state.value.captureGeneration)
                assertTrue(engine.stopEntered.isCompleted)
                engine.allowStopToReturn.complete(Unit)
                assertTrue(session.awaitCleanup())
                session.assertState(Status.Stopped)
            }
        }
    }

    @Test
    fun engineFailureIsAStartupProblemOnlyBeforeReadiness() = runTest {
        for (ready in listOf(false, true)) {
            val engine = ControlledMjpegEngineSession(holdStart = !ready, holdStop = true)
            withCapture(engine) { session ->
                session.assertState(Status.Active, streaming = ready)
                engine.publish(MjpegEngineState(Phase.Failed, ScreenCaptureProblem.InternalFailure))
                runCurrent()
                session.assertState(Status.Failed)
                assertNull(session.state.value.cleanupSucceeded)
                engine.allowStopToReturn.complete(Unit)
                assertTrue(session.awaitCleanup())
                session.assertState(Status.Failed)
                val failure = assertNotNull(session.state.value.captureFailure)
                assertEquals("Engine.state", failure.stage)
                assertEquals(if (ready) null else ScreenCaptureProblem.InternalFailure, failure.startupProblem)
            }
        }
    }

    @Test
    fun cancellationFindsAnUnannouncedFailureWithoutReplacingTheFirstStop() = runTest {
        val engine = ControlledMjpegEngineSession(holdStart = true, holdStop = true)
        withCapture(engine) { session ->
            engine.publish(MjpegEngineState(Phase.Failed, ScreenCaptureProblem.InternalFailure), announce = false)
            session.requestStop(StopReason.User)
            runCurrent()
            assertEquals("Engine.state", session.state.value.captureFailure?.stage)
            assertEquals(StopReason.User, session.state.value.stopReason)
            engine.allowStopToReturn.complete(Unit)
            assertTrue(session.awaitCleanup())
            session.assertState(Status.Failed)
        }
    }

    @Test
    fun stoppedStartupNeedsNoStateNotification() = runTest {
        val engine = ControlledMjpegEngineSession()
        val adapter = object : MjpegEngineSession by engine {
            override val stateNotifications: Flow<Unit> = flow { awaitCancellation() }
            override suspend fun start(parameters: ScreenCaptureParameters): ScreenCaptureStart {
                engine.publish(projectionStopped, announce = false)
                return ScreenCaptureStart.Stopped
            }
        }
        val inputs = MjpegCaptureSessionInputs()
        withCapture(engine, inputs, adapter) { session ->
            assertTrue(engine.stopEntered.isCompleted)
            assertTrue(session.awaitCleanup())
            assertFalse(session.state.value.startSucceeded)
            assertTrue(inputs.offeredGrants.isEmpty())
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun subscriptionFailureStopsTheEngineBeforeStartup() = runTest {
        val engine = ControlledMjpegEngineSession()
        val failure = IllegalStateException("Subscription failed")
        val adapter = object : MjpegEngineSession by engine {
            override suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit): Unit = throw failure
        }
        withCapture(engine, adapter = adapter) { session ->
            assertTrue(session.awaitCleanup())
            assertFalse(engine.startEntered.isCompleted)
            assertTrue(engine.mediaStopped)
            session.state.value.captureFailure.assertFailure("Engine.registration", failure)
        }
    }

    @Test
    fun stateObservationFailureEndsCapture() = runTest {
        val engine = ControlledMjpegEngineSession()
        val failure = IllegalStateException("State observation failed")
        val adapter = object : MjpegEngineSession by engine {
            override val stateNotifications: Flow<Unit> = flow { throw failure }
        }
        withCapture(engine, adapter = adapter) { session ->
            assertTrue(session.awaitCleanup())
            assertEquals(StopReason.Error, session.state.value.stopReason)
            session.state.value.captureFailure.assertFailure("Engine.stateObservation", failure)
        }
    }

    @Test
    fun thrownUpdateFailureSurvivesSuccessfulCleanup() = runTest {
        val engine = ControlledMjpegEngineSession()
        val failure = IllegalArgumentException("Update failed")
        val adapter = object : MjpegEngineSession by engine {
            override fun tryUpdate(parameters: ScreenCaptureParameters): Boolean = throw failure
        }
        withCapture(engine, adapter = adapter) { session ->
            session.assertState(Status.Active, streaming = true)
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90))
            assertTrue(session.awaitCleanup())
            val retained = assertNotNull(session.state.value.captureFailure)
            assertTrue(generateSequence(retained.cause) { it.cause }.any { it === failure })
            assertNull(retained.startupProblem)
            assertEquals(StopReason.Error, session.state.value.stopReason)
        }
    }

    @Test
    fun blockedParameterUpdateDoesNotDelayTerminalStateHandling() = runBlocking {
        val baseEngine = ControlledMjpegEngineSession()
        val updateEntered = CompletableDeferred<Unit>()
        val releaseUpdate = CountDownLatch(1)
        val ownerJob = SupervisorJob()
        val engine = object : MjpegEngineSession by baseEngine {
            override fun tryUpdate(parameters: ScreenCaptureParameters): Boolean {
                updateEntered.complete(Unit)
                check(releaseUpdate.await(20, TimeUnit.SECONDS))
                return false
            }
        }
        val session = MjpegCaptureSessionInputs().createSession(CoroutineScope(ownerJob + Dispatchers.Default), { _, _, _ -> engine })
        val failures = MjpegTestFailures()
        failures.attempt {
            session.start()
            withTimeout(5.seconds) { session.state.first { it.isStreaming } }
            session.updateImageSettings(ImageSettings(rotation = Rotation.Degrees90))
            withTimeout(5.seconds) { updateEntered.await() }
            baseEngine.publish(projectionStopped)
            withTimeout(5.seconds) { session.state.first { it.isStopRequested } }
            assertEquals(StopReason.System, session.state.value.stopReason)
            assertFalse(session.state.value.isStreaming)
            assertNull(session.state.value.captureGeneration)
            assertNull(session.state.value.captureFailure)
            releaseUpdate.countDown()
            assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
        }
        releaseUpdate.countDown()
        failures.attempt { baseEngine.releaseAllGates() }
        failures.attempt { session.requestStop(StopReason.Shutdown) }
        failures.attempt { withTimeout(5.seconds) { ownerJob.cancelAndJoin() } }
        failures.rethrow()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class])
internal class MjpegCaptureFramesTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun reconfigurationKeepsTheLiveFrameUntilSuspensionRevokesItsGeneration() = runTest {
        val engine = ControlledMjpegEngineSession()
        val delivery = JpegStoreDelivery()
        try {
            withCapture(engine, http = delivery) { session ->
                val initial = assertNotNull(session.state.value.captureGeneration)
                engine.deliver(jpeg(1))
                engine.publish(MjpegEngineState(Phase.Reconfiguring))
                runCurrent()
                assertSame(initial, delivery.store.snapshot().captureGeneration)
                assertContentEquals(jpeg(1), delivery.readSelectedJpeg())

                engine.publish(MjpegEngineState(Phase.Suspended, ScreenCaptureProblem.CaptureUnavailable))
                runCurrent()
                assertNull(delivery.store.snapshot().captureGeneration)
                engine.deliver(jpeg(2))
                assertContentEquals(byteArrayOf(99), delivery.readSelectedJpeg())
                engine.publish(MjpegEngineState(Phase.Reconfiguring))
                runCurrent()
                assertNull(delivery.store.snapshot().captureGeneration)
                engine.deliver(jpeg(3))
                assertContentEquals(byteArrayOf(99), delivery.readSelectedJpeg())

                engine.publish(MjpegEngineState(Phase.Active))
                runCurrent()
                val recovered = assertNotNull(session.state.value.captureGeneration)
                assertNotSame(initial, recovered)
                assertEquals(JpegStore.ImageKind.Logo, delivery.store.snapshot().imageKind)
                engine.deliver(jpeg(4))
                assertContentEquals(jpeg(4), delivery.readSelectedJpeg())
                assertSame(recovered, delivery.store.snapshot().captureGeneration)
                session.requestStop(StopReason.User)
                assertNull(delivery.store.snapshot().captureGeneration)
                assertEquals(Status.Stopping, delivery.store.snapshot().captureStatus)
            }
        } finally {
            delivery.store.dispose()
        }
    }

    @Test
    fun delayedNotificationDoesNotUndoFrameRecovery() = runTest {
        val engine = ControlledMjpegEngineSession()
        val delivery = JpegStoreDelivery()
        val suspended = MjpegEngineState(Phase.Suspended, ScreenCaptureProblem.ResourceExhausted)
        var observed = 0
        val adapter = object : MjpegEngineSession by engine {
            override val stateNotifications = flow {
                engine.stateNotifications.collect {
                    emit(Unit)
                    observed++
                }
            }
        }
        try {
            withCapture(engine, adapter = adapter, http = delivery) { session ->
                engine.publish(suspended)
                runCurrent()
                assertNull(session.state.value.captureGeneration)
                val before = observed
                engine.notifyStateChanged()
                engine.publish(MjpegEngineState(Phase.Active), announce = false)
                engine.deliver(jpeg(8))
                val recovered = assertNotNull(session.state.value.captureGeneration)
                assertContentEquals(jpeg(8), delivery.readSelectedJpeg())
                assertEquals(before, observed)
                runCurrent()
                assertTrue(observed > before)
                session.assertState(Status.Active, streaming = true)
                assertSame(recovered, delivery.store.snapshot().captureGeneration)
                assertContentEquals(jpeg(8), delivery.readSelectedJpeg())
                engine.deliver(jpeg(9))
                assertContentEquals(jpeg(9), delivery.readSelectedJpeg())

                engine.publish(suspended, announce = false)
                engine.deliver(BorrowedJpegInput(jpeg(10)) { error("A suspended frame must not be copied") })
                session.assertState(Status.Suspended, streaming = true, suspension = SuspensionProblem.ResourceExhausted)
                assertContentEquals(byteArrayOf(99), delivery.readSelectedJpeg())
            }
        } finally {
            delivery.store.dispose()
        }
    }

    @Test
    fun stopReturnsDuringCopyAndCleanupWaitsForTheDiscardedCallback() = checkStopDuringCopy(copyFailure = null)

    @Test
    fun lateCopyFailureKeepsUserStopButPreventsConsentReuse() = checkStopDuringCopy(IllegalStateException("Late copy failure"))

    private fun checkStopDuringCopy(copyFailure: Throwable?) = runBlocking {
        val engine = ControlledMjpegEngineSession(holdConsumer = true)
        val inputs = MjpegCaptureSessionInputs()
        val delivery = JpegStoreDelivery()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val owner = SupervisorJob()
        val session = inputs.createSession(CoroutineScope(owner + Dispatchers.Default), { _, _, _ -> engine }, http = delivery)
        val payload = jpeg(42)
        val frame = BorrowedJpegInput(payload) { destination ->
            entered.complete(Unit)
            check(release.await(15, TimeUnit.SECONDS))
            if (copyFailure != null) throw copyFailure
            payload.copyInto(destination)
            payload.size
        }
        val failures = MjpegTestFailures()
        failures.attempt {
            session.start()
            withTimeout(5.seconds) { session.state.first { it.isStreaming && it.status == Status.Active } }
            engine.deliver(jpeg(1))
            assertContentEquals(jpeg(1), delivery.readSelectedJpeg())
            val callback = async(Dispatchers.IO) {
                try {
                    engine.deliver(frame)
                } finally {
                    engine.allowConsumerUnregisterToReturn.complete(Unit)
                }
            }
            withTimeout(5.seconds) { entered.await() }
            val stop = async(Dispatchers.IO) { session.requestStop(StopReason.User) }
            withTimeout(5.seconds) {
                stop.await()
                engine.awaitStopped()
                engine.consumerUnregisterEntered.await()
            }
            assertFalse(callback.isCompleted)
            session.assertState(Status.Stopping)
            assertNull(delivery.store.snapshot().captureGeneration)
            assertNull(session.state.value.cleanupSucceeded)
            assertFalse("leave" in inputs.events)
            release.countDown()
            withTimeout(5.seconds) {
                callback.await()
                assertTrue(session.awaitCleanup())
            }
            delivery.assertRetained(jpeg(1))
            assertTrue(engine.consumerUnregistered.isCompleted)
            assertTrue("leave" in inputs.events)
            val state = session.state.value
            assertEquals(StopReason.User, state.stopReason)
            assertEquals(MjpegEngineState(Phase.Stopped, stopReason = ScreenCaptureStopReason.Requested), state.engineState)
            if (copyFailure == null) {
                session.assertState(Status.Stopped)
                assertSame(inputs.grant, inputs.offeredGrants.single())
            } else {
                session.assertState(Status.Failed)
                state.captureFailure.assertFailure("Output.frame", copyFailure)
                assertTrue(inputs.offeredGrants.isEmpty())
            }
        }
        release.countDown()
        failures.attempt { engine.releaseAllGates() }
        failures.attempt { session.requestStop(StopReason.Shutdown) }
        failures.attempt { withContext(NonCancellable) { withTimeout(5.seconds) { owner.cancelAndJoin() } } }
        failures.attempt { delivery.store.dispose() }
        failures.rethrow()
    }

    @Test
    fun ignoredOfferDoesNotCopyAndLaterCopiesSurviveBorrowedBufferReuse() = runTest {
        var accepting = false
        val copies = mutableListOf<ByteArray>()
        val sizes = mutableListOf<Int>()
        val http = ControlledHttpDelivery(onJpeg = { size, copy ->
            sizes += size
            if (accepting) copies += ByteArray(8) { 0x55 }.also(copy)
        })
        val engine = ControlledMjpegEngineSession()
        withCapture(engine, http = http) { session ->
            engine.deliver(BorrowedJpegInput(jpeg(1)) { error("Ignored offer requested bytes") })
            accepting = true
            val storage = jpeg(2)
            engine.deliver(storage)
            jpeg(3).copyInto(storage)
            engine.deliver(storage)
            storage.fill(0)
            assertEquals(listOf(6, 6, 6), sizes)
            assertContentEquals(jpeg(2) + byteArrayOf(0x55, 0x55), copies[0])
            assertContentEquals(jpeg(3) + byteArrayOf(0x55, 0x55), copies[1])
            session.assertState(Status.Active, streaming = true)
        }
    }

    @Test
    fun httpFailureBeforeOrAfterCopyEndsCaptureButPreservesOwnedBytes() = runTest {
        for (afterCopy in listOf(false, true)) {
            val cause = IllegalStateException("HTTP offer failed")
            var owned: ByteArray? = null
            val http = ControlledHttpDelivery(onJpeg = { size, copy ->
                if (afterCopy) owned = ByteArray(size).also(copy)
                throw cause
            })
            val engine = ControlledMjpegEngineSession(holdConsumer = afterCopy)
            withCapture(engine, http = http) { session ->
                val source = jpeg(17)
                engine.deliver(source)
                source.fill(0)
                session.state.value.captureFailure.assertFailure("Output.frame", cause)
                assertNull(session.state.value.captureGeneration)
                assertEquals(StopReason.Error, session.state.value.stopReason)
                runCurrent()
                if (afterCopy) {
                    assertTrue(engine.mediaStopped && engine.consumerUnregisterEntered.isCompleted)
                    assertNull(session.state.value.cleanupSucceeded)
                    engine.allowConsumerUnregisterToReturn.complete(Unit)
                }
                assertTrue(session.awaitCleanup())
                session.state.value.captureFailure.assertFailure("Output.frame", cause)
                if (afterCopy) assertContentEquals(jpeg(17), owned) else assertNull(owned)
            }
        }
    }

    @Test
    fun byteCountFailureNeverEntersHttp() = runTest {
        val cause = IllegalStateException("Count unavailable")
        var offered = false
        val engine = ControlledMjpegEngineSession()
        withCapture(engine, http = ControlledHttpDelivery(onJpeg = { _, _ -> offered = true })) { session ->
            engine.deliver(BorrowedJpegInput(jpeg(1), count = { throw cause }))
            assertTrue(session.awaitCleanup())
            assertFalse(offered)
            session.state.value.captureFailure.assertFailure("Output.frame", cause)
        }
    }

    @Test
    fun throwingShortAndExcessiveCopiesCannotPublish() = runTest {
        for (reportedSize in listOf(null, 5, 7)) {
            val cause = IllegalStateException("Copy failed")
            val delivery = JpegStoreDelivery()
            val engine = ControlledMjpegEngineSession()
            try {
                withCapture(engine, http = delivery) { session ->
                    engine.deliver(jpeg(7))
                    assertContentEquals(jpeg(7), delivery.readSelectedJpeg())
                    var copied = false
                    engine.deliver(BorrowedJpegInput(jpeg(1)) { destination ->
                        check(destination.size >= 6)
                        copied = true
                        reportedSize ?: throw cause
                    })
                    assertTrue(copied)
                    assertTrue(session.awaitCleanup())
                    val failure = assertNotNull(session.state.value.captureFailure)
                    if (reportedSize == null) failure.assertFailure("Output.frame", cause)
                    assertEquals("Output.frame", failure.stage)
                    assertEquals(StopReason.Error, session.state.value.stopReason)
                    delivery.assertRetained(jpeg(7))
                }
            } finally {
                delivery.store.dispose()
            }
        }
    }

    @Test
    fun aSelectedCallbackEnteringAfterStopCannotReopenPublication() = runTest {
        val engine = ControlledMjpegEngineSession(holdStop = true, holdConsumer = true)
        lateinit var selected: (MjpegBorrowedJpeg) -> Unit
        val adapter = object : MjpegEngineSession by engine {
            override suspend fun consumeFrames(consumer: (MjpegBorrowedJpeg) -> Unit) {
                selected = consumer
                engine.consumeFrames(consumer)
            }
        }
        withCapture(engine, adapter = adapter) { session ->
            session.assertState(Status.Active, streaming = true)
            engine.publish(MjpegEngineState(Phase.Reconfiguring))
            runCurrent()
            session.assertState(Status.Reconfiguring, streaming = true)
            session.requestStop(StopReason.User)
            runCurrent()
            assertTrue(engine.consumerUnregisterEntered.isCompleted)
            engine.publish(MjpegEngineState(Phase.Active), announce = false)
            var accessed = false
            val frame = BorrowedJpegInput(jpeg(1), count = { accessed = true; 6 })
            frame.duringCallback { selected(frame) }
            assertFalse(accessed)
            assertEquals(Phase.Active, session.state.value.engineState?.phase)
            session.assertState(Status.Stopping)
            assertNull(session.state.value.captureGeneration)
            assertEquals(StopReason.User, session.state.value.stopReason)
            engine.releaseAllGates()
            assertTrue(session.awaitCleanup())
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun callbackObservingAnUnannouncedTerminalStateEndsCaptureWithoutReadingTheFrame() = runTest {
        val failed = MjpegEngineState(Phase.Failed, ScreenCaptureProblem.InternalFailure)
        for (terminal in listOf(projectionStopped, failed)) {
            val engine = ControlledMjpegEngineSession(holdStop = true)
            withCapture(engine) { session ->
                session.assertState(Status.Active, streaming = true)
                engine.publish(terminal, announce = false)
                var accessed = false
                engine.deliver(BorrowedJpegInput(jpeg(1), count = { accessed = true; 6 }))
                assertFalse(accessed)
                assertNull(session.state.value.captureGeneration)
                assertEquals(if (terminal == failed) StopReason.Error else StopReason.System, session.state.value.stopReason)
                runCurrent()
                assertTrue(engine.stopEntered.isCompleted)
                engine.allowStopToReturn.complete(Unit)
                assertTrue(session.awaitCleanup())
                session.assertState(if (terminal == failed) Status.Failed else Status.Stopped)
                if (terminal == failed) assertEquals("Engine.state", session.state.value.captureFailure?.stage)
            }
        }
    }

    @Test
    fun startingKeepsTheRegisteredGenerationForAnEarlyOffer() = runTest {
        val engine = ControlledMjpegEngineSession(holdStart = true, activateOnStart = false)
        val delivery = JpegStoreDelivery()
        try {
            withCapture(engine, http = delivery) { session ->
                val generation = delivery.registeredGeneration
                engine.publish(MjpegEngineState(Phase.Starting))
                engine.deliver(jpeg(10))
                session.assertState(Status.Starting)
                assertSame(generation, session.state.value.captureGeneration)
                assertSame(generation, delivery.store.snapshot().captureGeneration)
                assertContentEquals(jpeg(10), delivery.readSelectedJpeg())
                engine.publish(MjpegEngineState(Phase.Active))
                runCurrent()
                session.assertState(Status.Active)
                assertSame(generation, session.state.value.captureGeneration)
                assertContentEquals(jpeg(10), delivery.readSelectedJpeg())
            }
        } finally {
            delivery.store.dispose()
        }
    }

    @Test
    fun firstActiveJpegCanPrecedeReadiness() = runTest {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        var owned: ByteArray? = null
        val http = ControlledHttpDelivery(onJpeg = { size, copy -> owned = ByteArray(size).also(copy) })
        withCapture(engine, http = http) { session ->
            engine.deliver(jpeg(11))
            assertContentEquals(jpeg(11), owned)
            session.assertState(Status.Active)
            engine.allowStartToReturn.complete(Unit)
            runCurrent()
            session.assertState(Status.Active, streaming = true)
        }
    }

    private class JpegStoreDelivery : HttpDelivery by ControlledHttpDelivery() {
        val store = JpegStore().also { it.installLogo(byteArrayOf(99)); it.updateFallbackPolicy(PostStopImage.Placeholder) }
        lateinit var registeredGeneration: Any
            private set

        override fun registerCapture(id: StreamingModule.CaptureAttemptId, initialCaptureGeneration: Any): Boolean {
            registeredGeneration = initialCaptureGeneration
            return store.registerCapture(id, initialCaptureGeneration)
        }

        override fun updateCaptureStatus(id: StreamingModule.CaptureAttemptId, state: Status, captureGeneration: Any?) =
            store.updateCaptureStatus(id, state, captureGeneration)

        override fun offerJpeg(expectedCaptureGeneration: Any, byteCount: Int, copyTo: (ByteArray) -> Unit) {
            store.offerJpeg(expectedCaptureGeneration, byteCount, copyTo)
        }

        fun assertRetained(expected: ByteArray) {
            // A placeholder would hide a late publication after the generation was revoked.
            store.updateFallbackPolicy(PostStopImage.LastAvailableFrame)
            assertEquals(JpegStore.ImageKind.Retained, store.snapshot().imageKind)
            assertContentEquals(expected, readSelectedJpeg())
        }

        fun readSelectedJpeg(): ByteArray {
            val reader = checkNotNull(store.openReader())
            try {
                val frame = checkNotNull(reader.acquireFrame())
                try {
                    return frame.bytes.copyOf(frame.byteCount)
                } finally {
                    reader.releaseFrame(frame)
                }
            } finally {
                reader.close()
            }
        }
    }

    private fun jpeg(payload: Byte): ByteArray = byteArrayOf(-1, -40, payload, 0x22, -1, -39)
}

// Neither SDK exposes a way to construct nonzero statistics. Limit synthetic data to these two constructors.
private fun captureStats(captured: Long, stale: Long = 0, failed: Long = 0): ScreenCaptureStats =
    ScreenCaptureStats::class.java.getDeclaredConstructor(
        Long::class.java, Duration::class.java, Long::class.java, Long::class.java,
    ).apply { isAccessible = true }.newInstance(captured, Duration.ZERO, stale, failed)

private fun jpegStats(published: Long, encoded: Long, stale: Long = 0, failed: Long = 0): JpegStats =
    JpegStats::class.java.getDeclaredConstructor(
        Long::class.java, Long::class.java, Long::class.java, Long::class.java, Long::class.java, Long::class.java,
        Double::class.javaObjectType, Duration::class.java, Int::class.javaObjectType,
    ).apply { isAccessible = true }.newInstance(encoded, failed, stale, 1L, 0L, published, 99.0, 2.milliseconds, 1024)

internal fun jpegStatsWithPublications(count: Long): JpegStats = jpegStats(published = count, encoded = count * 2)

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class])
internal class MjpegCaptureStatisticsTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun captureOnlyUpdatesKeepTheJpegPublicationRateAndItsBaseline() = runTest {
        val engine = ControlledMjpegEngineSession()
        withCapture(engine) { session ->
            fun statistics() = assertNotNull(session.sessionStatistics)
            assertNull(statistics().currentFps)
            engine.jpegStats = jpegStatsWithPublications(10)
            advanceSample(1000)
            assertEquals(10.0, statistics().currentFps)

            advanceSample(500)
            engine.captureStats.value = captureStats(captured = 21)
            runCurrent()
            assertEquals(21L, statistics().captureStats.capturedFrameCount)
            assertEquals(10.0, statistics().currentFps)

            engine.jpegStats = jpegStatsWithPublications(14)
            advanceSample(500)
            assertEquals(4.0, statistics().currentFps)
        }
    }

    private fun TestScope.advanceSample(millis: Long) {
        ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(millis))
        advanceTimeBy(millis.milliseconds)
        runCurrent()
    }

    @Test
    fun publicationRateIncludesDeepSleepBetweenJpegSamples() = runTest {
        val engine = ControlledMjpegEngineSession()
        withCapture(engine) { session ->
            engine.jpegStats = jpegStatsWithPublications(6)
            ShadowSystemClock.simulateDeepSleep(java.time.Duration.ofSeconds(2))
            advanceSample(1000)
            assertEquals(2.0, session.sessionStatistics?.currentFps)
            advanceSample(1000)
            assertEquals(0.0, session.sessionStatistics?.currentFps)
        }
    }

    @Test
    fun finalNotificationSeesLatestCaptureAndJpegCountersWithoutALiveRate() = runTest {
        val engine = ControlledMjpegEngineSession(holdStop = true)
        val inputs = MjpegCaptureSessionInputs()
        var observed: MjpegCaptureSession.SessionStatistics? = null
        lateinit var session: MjpegCaptureSession
        session = inputs.createSession(backgroundScope, { _, _, _ -> engine }, onStatisticsChanged = {
            observed = session.sessionStatistics
        })
        session.start()
        try {
            runCurrent()
            engine.jpegStats = jpegStatsWithPublications(2)
            advanceSample(1000)
            assertEquals(2.0, observed?.currentFps)
            session.requestStop(StopReason.User)
            runCurrent()
            assertTrue(engine.stopEntered.isCompleted)
            engine.captureStats.value = captureStats(captured = 11)
            engine.jpegStats = jpegStatsWithPublications(5)
            runCurrent()
            assertEquals(2L, observed?.jpegStats?.publishedFrameCount)
            assertEquals(0L, observed?.captureStats?.capturedFrameCount)
            engine.allowStopToReturn.complete(Unit)
            assertTrue(session.awaitCleanup())
            val final = assertNotNull(observed)
            assertEquals(11L, final.captureStats.capturedFrameCount)
            assertEquals(5L, final.jpegStats.publishedFrameCount)
            assertNull(final.currentFps)
        } finally {
            engine.releaseAllGates()
            session.requestStop(StopReason.Shutdown)
            session.awaitCleanup()
        }
    }

    @Test
    fun failedStatisticsObservationDoesNotPreventStreamingOrFinalSampling() = runTest {
        val engine = ControlledMjpegEngineSession()
        var subscribed = false
        val adapter = object : MjpegEngineSession by engine {
            override val captureStats: StateFlow<ScreenCaptureStats> = engine.captureStats.onSubscription {
                subscribed = true
                error("Sampling unavailable")
            }
        }
        withCapture(engine, adapter = adapter) { session ->
            assertTrue(subscribed)
            session.assertState(Status.Active, streaming = true)
            assertNull(session.sessionStatistics)
            session.requestStop(StopReason.User)
            assertTrue(session.awaitCleanup())
            session.assertState(Status.Stopped)
            assertNull(assertNotNull(session.sessionStatistics).currentFps)
        }
    }

    @Test
    fun failedPeriodicReadClearsFpsUntilFinalSampling() = checkStatisticsFailure(periodic = true, final = false)

    @Test
    fun failedFinalReadClearsFpsAndStillSettlesCapture() = checkStatisticsFailure(periodic = false, final = true)

    @Test
    fun failedPeriodicAndFinalReadsKeepTheLastCountersAndStillSettleCapture() =
        checkStatisticsFailure(periodic = true, final = true)

    private fun checkStatisticsFailure(periodic: Boolean, final: Boolean) = runTest {
        val engine = ControlledMjpegEngineSession()
        val inputs = MjpegCaptureSessionInputs()
        var failNextSample = false
        var periodicFailures = 0
        var finalReads = 0
        val adapter = object : MjpegEngineSession by engine {
            override fun snapshotJpegStats(): JpegStats {
                if (engine.mediaStopped) {
                    finalReads++
                    if (final) error("Final snapshot unavailable")
                } else if (failNextSample) {
                    failNextSample = false
                    periodicFailures++
                    error("Transient snapshot failure")
                }
                return engine.jpegStats
            }
        }
        lateinit var session: MjpegCaptureSession
        var observed: MjpegCaptureSession.SessionStatistics? = null
        session = inputs.createSession(backgroundScope, { _, _, _ -> adapter }, onStatisticsChanged = {
            observed = session.sessionStatistics
        })
        session.start()
        try {
            runCurrent()
            engine.captureStats.value = captureStats(captured = 11)
            engine.jpegStats = jpegStatsWithPublications(6)
            advanceSample(1000)
            val live = assertNotNull(observed)
            assertEquals(6.0, live.currentFps)
            if (periodic) {
                failNextSample = true
                advanceSample(1000)
                assertEquals(1, periodicFailures)
                assertNull(assertNotNull(observed).currentFps)
                assertSame(live.captureStats, observed?.captureStats)
                assertSame(live.jpegStats, observed?.jpegStats)
                // A healthy subsequent interval cannot restart the failed observer.
                engine.jpegStats = jpegStatsWithPublications(9)
                advanceSample(1000)
                assertSame(live.jpegStats, session.sessionStatistics?.jpegStats)
                session.assertState(Status.Active, streaming = true)
            }
            engine.captureStats.value = captureStats(captured = 17)
            engine.jpegStats = jpegStatsWithPublications(12)
            session.requestStop(StopReason.User)
            assertTrue(session.awaitCleanup())
            assertEquals(1, finalReads)
            val stopped = assertNotNull(observed)
            assertSame(stopped, session.sessionStatistics)
            assertNull(stopped.currentFps)
            assertEquals(if (final) 11L else 17L, stopped.captureStats.capturedFrameCount)
            assertEquals(if (final) 6L else 12L, stopped.jpegStats.publishedFrameCount)
            session.assertState(Status.Stopped)
            assertEquals(Phase.Stopped, session.state.value.engineState?.phase)
            assertTrue(engine.consumerUnregistered.isCompleted)
            assertEquals(listOf("finish", "leave", "offer"), inputs.events.takeLast(3))
            assertSame(inputs.grant, inputs.offeredGrants.single())
        } finally {
            session.requestStop(StopReason.Shutdown)
            session.awaitCleanup()
        }
    }

    @Test
    fun failedFinalCaptureReadWithoutEarlierStatisticsLeavesThemAbsent() = runTest {
        val engine = ControlledMjpegEngineSession()
        var failedFinalRead = false
        val adapter = object : MjpegEngineSession by engine {
            override val captureStats: StateFlow<ScreenCaptureStats>
                get() {
                    if (engine.mediaStopped) {
                        failedFinalRead = true
                        error("Final capture statistics unavailable")
                    }
                    return engine.captureStats.onSubscription { error("Observation unavailable") }
                }
        }
        withCapture(engine, adapter = adapter) { session ->
            assertNull(session.sessionStatistics)
            session.requestStop(StopReason.User)
            assertTrue(session.awaitCleanup())
            assertTrue(failedFinalRead)
            assertNull(session.sessionStatistics)
            session.assertState(Status.Stopped)
        }
    }

    @Test
    fun eachDropReasonAndTheirTotalSaturateIndependently() {
        val max = Long.MAX_VALUE
        fun checkSums(capture: ScreenCaptureStats, jpeg: JpegStats, stale: Long, failed: Long, total: Long) {
            val stats = MjpegCaptureSession.SessionStatistics(capture, jpeg, currentFps = null)
            assertEquals(stale, stats.staleProductionReasons)
            assertEquals(failed, stats.failedProductionReasons)
            assertEquals(total, stats.totalProductionReasons)
        }
        checkSums(
            captureStats(captured = 20, stale = 2, failed = 7), jpegStats(published = 4, encoded = 10, stale = 3, failed = 11),
            stale = 5, failed = 18, total = 23,
        )
        checkSums(
            captureStats(captured = max, stale = max - 1), jpegStats(published = 1, encoded = 3, stale = 2),
            stale = max, failed = 0, total = max,
        )
        checkSums(
            captureStats(captured = 2, failed = max - 1), jpegStats(published = 1, encoded = 1, failed = 2),
            stale = 0, failed = max, total = max,
        )
        checkSums(
            captureStats(captured = max, stale = max - 3, failed = 1), jpegStats(published = 1, encoded = 3, stale = 1, failed = 2),
            stale = max - 2, failed = 3, total = max,
        )
    }
}

internal class MjpegCurrentFpsTest {
    @Test
    fun validIdleSampleIsZeroButMissingOrInvalidSamplesHaveNoRate() {
        assertEquals(0.0, calculateMjpegCurrentFps(9, 9, 500))
        assertNull(calculateMjpegCurrentFps(null, 42, 1500))
        assertNull(calculateMjpegCurrentFps(17, 16, 1000))
        assertNull(calculateMjpegCurrentFps(2, 8, 0))
        assertNull(calculateMjpegCurrentFps(2, 8, -500))
    }

    @Test
    fun fractionalRatesUseTheActualInterval() {
        assertEquals(3.5, calculateMjpegCurrentFps(10, 17, 2000))
        assertEquals(12.5, calculateMjpegCurrentFps(100, 105, 400))
    }

    @Test
    fun largeCountsNeitherOverflowDuringScalingNorLoseOneFrameToRounding() {
        val max = Long.MAX_VALUE
        assertEquals(max.toDouble(), calculateMjpegCurrentFps(0, max, 1000))
        assertEquals(1000.0, calculateMjpegCurrentFps(max - 1, max, 1))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [InertMjpegProjectionShadow::class, FallibleWakeLockShadow::class])
internal class MjpegCaptureWakeLockTest {
    @get:Rule
    val koin = MjpegKoinTestRule()

    @Test
    fun wakeLockTracksConfirmedCaptureAndTheLatestPreference() = withWakeLock(checkBeforeReady = true) { session, engine, probe, _ ->
        session.updateKeepScreenAwake(true)
        val lock = probe.acquired()
        for (phase in listOf(Phase.Reconfiguring, Phase.Suspended)) {
            val problem = if (phase == Phase.Suspended) ScreenCaptureProblem.CaptureUnavailable else null
            engine.publish(MjpegEngineState(phase, problem))
            withTimeout(5.seconds) { session.state.first { it.engineState?.phase == phase } }
            assertTrue(lock.isHeld)
        }
        session.updateKeepScreenAwake(false)
        probe.released()
        assertFalse(lock.isHeld)
        session.updateKeepScreenAwake(true)
        assertTrue(probe.acquired().isHeld)
        session.requestStop(StopReason.User)
        session.updateKeepScreenAwake(true)
        assertCleanStop(session)
        assertFalse(lock.isHeld)
        assertEquals(2, probe.streamingAtAcquire.size)
    }

    @Test
    fun blockedAcquisitionAppliesOnlyTheLatestPreference() = withWakeLock { session, _, probe, _ ->
        probe.holdAcquire = true
        session.updateKeepScreenAwake(true)
        withTimeout(5.seconds) { probe.blocked.await() }
        // Keeping the first request would leave the lock held. Replaying all four would acquire it twice.
        repeat(2) {
            session.updateKeepScreenAwake(true)
            session.updateKeepScreenAwake(false)
        }
        probe.resume.countDown()
        val lock = probe.acquired()
        probe.released()
        assertNull(withTimeoutOrNull(250.milliseconds) { probe.acquisitions.receive() }, "Replayed a superseded enable")
        assertFalse(lock.isHeld)
        session.assertState(Status.Active, streaming = true)
        session.requestStop(StopReason.User)
        assertCleanStop(session)
        assertEquals(1, probe.streamingAtAcquire.size)
        assertEquals(1, probe.releaseCalls.get())
    }

    @Test
    fun cancelledAcquisitionReleasesLateLockBeforeLeavingForeground() = withWakeLock { session, engine, probe, inputs ->
        probe.holdAcquire = true
        session.updateKeepScreenAwake(true)
        withTimeout(5.seconds) { probe.blocked.await() }
        session.requestStop(StopReason.User)
        session.updateKeepScreenAwake(true)
        assertWorkerPending(engine, inputs, session)
        probe.resume.countDown()
        assertCleanStop(session)
        assertEquals(1, probe.streamingAtAcquire.size)
        assertEquals(1, probe.releaseCalls.get())
        assertFalse(probe.acquired().isHeld)
    }

    @Test
    fun acquireFailureDoesNotEndCapture() = withWakeLock { session, _, probe, _ ->
        probe.failAcquire = true
        session.updateKeepScreenAwake(true)
        withTimeout(5.seconds) { probe.acquireFailed.await() }
        session.assertState(Status.Active, streaming = true)
        session.requestStop(StopReason.User)
        assertCleanStop(session)
    }

    @Test
    fun normalReleaseNeedsOneCall() = checkRelease(ReleaseFault.None, calls = 1, held = false)

    @Test
    fun failedHeldCheckIsRetriedBeforeRelease() = checkRelease(ReleaseFault.FirstCheck, calls = 1, held = false)

    @Test
    fun failureBeforeReleaseRetriesOnceAndWaitsForTheRetry() = checkRelease(ReleaseFault.Before, calls = 2, held = false)

    @Test
    fun failureAfterReleaseDoesNotReleaseAgain() = checkRelease(ReleaseFault.After, calls = 1, held = false)

    @Test
    fun persistentReleaseFailureStopsAfterTwoAttempts() = checkRelease(ReleaseFault.Always, calls = 2, held = true)

    private fun checkRelease(fault: ReleaseFault, calls: Int, held: Boolean) = withWakeLock { session, engine, probe, inputs ->
        session.updateKeepScreenAwake(true)
        val lock = probe.acquired()
        assertTrue(lock.isHeld)
        probe.fault = fault
        session.requestStop(StopReason.User)
        if (fault == ReleaseFault.Before) {
            withTimeout(5.seconds) { probe.blocked.await() }
            assertWorkerPending(engine, inputs, session)
            probe.resume.countDown()
        }
        assertCleanStop(session)
        if (fault == ReleaseFault.FirstCheck) assertTrue(probe.checkFailed.isCompleted)
        assertEquals(calls, probe.releaseCalls.get())
        // The shadow models local ownership only, including the case where both releases failed.
        assertEquals(held, lock.isHeld)
    }

    private suspend fun assertWorkerPending(
        engine: ControlledMjpegEngineSession,
        inputs: MjpegCaptureSessionInputs,
        session: MjpegCaptureSession,
    ) {
        withTimeout(5.seconds) { engine.awaitStopped() }
        assertFalse("leave" in inputs.events)
        assertNull(session.state.value.cleanupSucceeded)
    }

    private suspend fun assertCleanStop(session: MjpegCaptureSession) {
        assertTrue(withTimeout(5.seconds) { session.awaitCleanup() })
        session.assertState(Status.Stopped)
    }

    private fun withWakeLock(
        checkBeforeReady: Boolean = false,
        check: suspend (MjpegCaptureSession, ControlledMjpegEngineSession, WakeLockProbe, MjpegCaptureSessionInputs) -> Unit,
    ) = runBlocking {
        val engine = ControlledMjpegEngineSession(holdStart = true)
        lateinit var probe: WakeLockProbe
        var releasesAtForegroundExit: Int? = null
        val inputs = MjpegCaptureSessionInputs(leave = { releasesAtForegroundExit = probe.finishedReleases.get() })
        val owner = SupervisorJob()
        val session = inputs.createSession(CoroutineScope(owner + Dispatchers.Default), { _, _, _ -> engine })
        probe = WakeLockProbe { session.state.value.isStreaming }
        ShadowPowerManager.clearWakeLocks()
        FallibleWakeLockShadow.probe = probe
        session.start()
        try {
            withTimeout(5.seconds) { session.state.first { it.status == Status.Active } }
            if (checkBeforeReady) {
                session.updateKeepScreenAwake(true)
                assertNull(withTimeoutOrNull(250.milliseconds) { probe.acquisitions.receive() }, "Acquired before Ready")
            }
            engine.allowStartToReturn.complete(Unit)
            withTimeout(5.seconds) { session.state.first { it.isStreaming } }
            check(session, engine, probe, inputs)
            assertEquals(setOf(true), probe.streamingAtAcquire.toSet(), "Every acquire must begin during confirmed capture")
            assertEquals(probe.finishedReleases.get(), releasesAtForegroundExit, "Demotion must wait for the wake-lock worker")
        } finally {
            probe.resume.countDown()
            engine.releaseAllGates()
            session.requestStop(StopReason.Shutdown)
            try {
                withTimeout(5.seconds) { owner.cancelAndJoin() }
            } finally {
                FallibleWakeLockShadow.probe = null
                ShadowPowerManager.getLatestWakeLock()?.let { if (it.isHeld) it.release() }
                ShadowPowerManager.clearWakeLocks()
            }
        }
    }
}

internal enum class ReleaseFault { None, FirstCheck, Before, After, Always }

internal class WakeLockProbe(val isStreaming: () -> Boolean) {
    val streamingAtAcquire = CopyOnWriteArrayList<Boolean>()
    val releaseCalls = AtomicInteger()
    val finishedReleases = AtomicInteger()
    val blocked = CompletableDeferred<Unit>()
    val resume = CountDownLatch(1)
    val acquireFailed = CompletableDeferred<Unit>()
    val checkFailed = CompletableDeferred<Unit>()
    val acquisitions = Channel<Unit>(Channel.UNLIMITED)
    val releases = Channel<Unit>(Channel.UNLIMITED)

    @Volatile
    var fault = ReleaseFault.None

    @Volatile
    var failAcquire = false

    @Volatile
    var holdAcquire = false

    fun pause() {
        blocked.complete(Unit)
        check(resume.await(15, TimeUnit.SECONDS))
    }

    suspend fun acquired(): PowerManager.WakeLock {
        withTimeout(5.seconds) { acquisitions.receive() }
        return checkNotNull(ShadowPowerManager.getLatestWakeLock())
    }

    suspend fun released() = withTimeout(5.seconds) { releases.receive() }
}

@Implements(PowerManager.WakeLock::class)
internal class FallibleWakeLockShadow : ShadowPowerManager.ShadowWakeLock() {
    companion object {
        @Volatile
        var probe: WakeLockProbe? = null
    }

    @Implementation
    protected override fun acquire() {
        val current = probe ?: return super.acquire()
        current.streamingAtAcquire += current.isStreaming()
        if (current.failAcquire) {
            current.acquireFailed.complete(Unit)
            error("Acquire failed")
        }
        if (current.holdAcquire) current.pause()
        super.acquire()
        current.acquisitions.trySend(Unit)
    }

    @Implementation
    protected override fun isHeld(): Boolean {
        val current = probe
        if (current?.fault == ReleaseFault.FirstCheck && current.checkFailed.complete(Unit)) error("Held check failed")
        return super.isHeld()
    }

    @Implementation
    protected override fun release(flags: Int) {
        val current = probe ?: return super.release(flags)
        val call = current.releaseCalls.incrementAndGet()
        try {
            when (current.fault) {
                ReleaseFault.Always -> error("Persistent release failure")
                ReleaseFault.Before -> if (call == 1) error("Release failed") else current.pause()
                else -> Unit
            }
            super.release(flags)
            if (current.fault == ReleaseFault.After) error("Release reported a failure after releasing")
            current.releases.trySend(Unit)
        } finally {
            current.finishedReleases.incrementAndGet()
        }
    }
}
