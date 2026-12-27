package io.screenstream.vnc

import android.content.Context
import android.media.projection.MediaProjection
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.vnc.CaptureRun
import io.screenstream.capture.vnc.PendingWrite
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccess.ConsentResult
import io.screenstream.core.capture.ScreenCaptureAccess.Grant
import io.screenstream.core.module.StreamingModule
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.settings.StreamBehaviorSettings
import io.screenstream.vnc.settings.VncSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal fun withCaptureAttempt(
    context: Context = RuntimeEnvironment.getApplication(),
    behavior: StreamBehaviorSettings = StreamBehaviorSettings(),
    test: suspend VncCaptureAttemptFixture.() -> Unit,
) = runBlocking {
    val logo = VncLogo(1, 1, intArrayOf(0), 0xFF000000.toInt())
    VncEncoder(1, logo).use { encoder ->
        val fixture = VncCaptureAttemptFixture(encoder, context, behavior)
        try {
            withTimeout(15.seconds) { fixture.test() }
        } finally {
            fixture.attempt.requestStop()
            fixture.resumeCreation.countDown()
            fixture.resumeHandoff.countDown()
            fixture.startResult.cancel()
            fixture.shutdown.cancel()
            withTimeout(10.seconds) { fixture.attempt.awaitCleanup() }
        }
        assertEquals(0, fixture.diagnostics.subscriptionCount.value)
    }
}

// Projection ownership tests use the real factory. Session tests mock the Engine to control
// its publications and settle startup and shutdown independently.
internal fun withCaptureSession(test: suspend VncCaptureAttemptFixture.() -> Unit) {
    mockkObject(ScreenCaptureSession.Companion)
    try {
        withCaptureAttempt {
            every { ScreenCaptureSession.create(any<Context>(), projection, any()) } returns engine
            every { engine.state } returns state
            every { engine.stats } returns stats
            every { engine.diagnosticEvents } returns diagnostics
            coEvery { engine.start(any()) } coAnswers {
                startParameters.complete(firstArg())
                startResult.await()
            }
            every { engine.requestStop() } answers { stopRequested.complete(Unit) }
            coEvery { engine.awaitStopped() } coAnswers { shutdown.await() }
            test()
        }
    } finally {
        unmockkObject(ScreenCaptureSession.Companion)
    }
}

internal class VncCaptureAttemptFixture(
    val encoder: VncEncoder,
    val context: Context,
    behavior: StreamBehaviorSettings,
) : ScreenCaptureAccess {
    val id = StreamingModule.CaptureAttemptId(StreamingModule.InstanceId(StreamingModule.Id("vnc")))
    val settings = VncSettings.Data(name = "Capture test", behavior = behavior)
    val service = mockk<VncStreamingModuleService>()
    val server = mockk<VncServer>()
    val projection = mockk<MediaProjection>()
    val run = RecordingRun(encoder.newRun())
    val events = CopyOnWriteArrayList<String>()
    private val changed = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    var admitted = true

    val attempt = VncCaptureAttempt(
        id, service, this, run, server, settings, SilentVncLogger,
        isAdmitted = { admitted },
        saveConsentIfAdmitted = ::saveConsentForReuse,
        onChanged = { changed.trySend(Unit) },
    )

    private val grant = object : Grant {}
    val foreground = CompletableDeferred<() -> Boolean>()
    val consent = CompletableDeferred<ConsentResult>()
    lateinit var owner: Job
    val creationEntered = CompletableDeferred<Unit>()
    val resumeCreation = CountDownLatch(1)
    val handoff = CompletableDeferred<Unit>()
    val resumeHandoff = CountDownLatch(1)
    var holdCreation = false
    var holdHandoff = false
    var creationFailure: Exception? = null
    var failProjectionStop = false

    val engine by lazy { mockk<ScreenCaptureSession>() }
    val state = MutableStateFlow<ScreenCaptureState>(ScreenCaptureState.Starting)
    val diagnostics = MutableSharedFlow<ScreenCaptureDiagnosticEvent>()
    val stats by lazy { MutableStateFlow(mockk<ScreenCaptureStats> { every { capturedFrameCount } returns 0L }) }
    val startParameters = CompletableDeferred<ScreenCaptureParameters>()
    val startResult = CompletableDeferred<ScreenCaptureStart>()
    val stopRequested = CompletableDeferred<Unit>()
    val shutdown = CompletableDeferred<ScreenCaptureState.Terminal>()
    val shown = CompletableDeferred<Unit>()
    val hidden = CompletableDeferred<Unit>()

    init {
        every { service.applicationContext } returns context
        every { service.enterCaptureForeground(id, false) } returns true
        coEvery { service.updateCaptureNotification(id, any()) } coAnswers {
            val show = secondArg<Boolean>()
            events.add(if (show) "show" else "hide")
            if (show) shown.complete(Unit) else hidden.complete(Unit)
        }
        coEvery { service.leaveCaptureForeground(id) } coAnswers { events.add("leave") }
        every { server.trackStop(any(), any()) } returns Unit
        every { projection.stop() } answers {
            events.add("stop projection")
            check(!failProjectionStop)
        }
    }

    override suspend fun requestConsent(
        attempt: StreamingModule.CaptureAttemptId,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ConsentResult {
        check(attempt == id)
        owner = attemptJob
        check(foreground.complete(prepareForeground))
        return consent.await()
    }

    suspend fun awaitConsent(): () -> Boolean {
        attempt.start()
        return foreground.await()
    }

    suspend fun grantConsent() {
        assertTrue(awaitConsent().invoke())
        verify(exactly = 1) { service.enterCaptureForeground(id, false) }
        consent.complete(ConsentResult.Granted(grant))
    }

    override fun createProjection(grant: Grant, retryAfterRecentForegroundPreparation: Boolean): MediaProjection {
        check(grant === this.grant)
        check(creationEntered.complete(Unit))
        if (holdCreation) check(resumeCreation.await(10, TimeUnit.SECONDS))
        creationFailure?.let { throw it }
        return projection
    }

    override fun finishProjectionCreation(attempt: StreamingModule.CaptureAttemptId) {
        check(attempt == id)
        events.add("finish")
        if (holdHandoff && handoff.complete(Unit)) check(resumeHandoff.await(10, TimeUnit.SECONDS))
    }

    override fun saveConsentForReuse(grant: Grant) {
        check(grant === this.grant)
        events.add("save")
    }

    suspend fun startStreaming() {
        grantConsent()
        startParameters.await()
        state.value = mockk<ScreenCaptureState.Active>()
        startResult.complete(ScreenCaptureStart.Ready)
        shown.await()
        stats.subscriptionCount.first { it > 0 }
        assertTrue(attempt.streaming)
    }

    suspend fun awaitChange(condition: () -> Boolean) {
        while (!condition()) changed.receive()
    }

    fun finishShutdown(stopReason: ScreenCaptureStopReason = ScreenCaptureStopReason.Requested) {
        shutdown.complete(mockk<ScreenCaptureState.Stopped> { every { reason } returns stopReason })
    }

    suspend fun assertCleanup(
        failure: VncCaptureAttempt.Failure? = null,
        succeeded: Boolean = true,
        leaveAttempted: Boolean = succeeded,
    ) {
        assertEquals(succeeded, attempt.awaitCleanup())
        assertEquals(!succeeded, attempt.cleanupFailed)
        assertEquals(failure, attempt.failure)
        assertTrue(attempt.stopping)
        assertFalse(attempt.streaming)
        assertEquals(1, run.stopCount)
        verify(exactly = 1) { server.trackStop(any(), any()) }
        coVerify(exactly = if (leaveAttempted) 1 else 0) { service.leaveCaptureForeground(id) }
        coVerify(exactly = if (attempt.startupConfirmed) 2 else 0) { service.updateCaptureNotification(id, any()) }
        verify(exactly = 0) { projection.registerCallback(any(), any()) }
    }

    class RecordingRun(private val delegate: CaptureRun) : CaptureRun by delegate {
        private var admission: (() -> Boolean)? = null
        var openOnAttach: Boolean? = null
        var openOnStop: Boolean? = null
        var failAttach = false
        var pending: PendingWrite? = null
        var stopCount = 0
        val cutoff = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()

        override fun attach(isAdmissionOpen: () -> Boolean): RgbaSession {
            admission = isAdmissionOpen
            openOnAttach = isAdmissionOpen()
            if (failAttach) error("Attachment failed")
            val session = delegate.attach(isAdmissionOpen)
            return object : RgbaSession by session {
                override fun requestCutoff() {
                    session.requestCutoff()
                    cutoff.complete(Unit)
                }

                override fun requestClose() {
                    session.requestClose()
                    closed.complete(Unit)
                }
            }
        }

        override fun stop(): List<PendingWrite> {
            openOnStop = admission?.invoke()
            stopCount++
            val writes = delegate.stop()
            val committed = pending ?: return writes
            if (stopCount != 1) return writes
            // A slow stop must not extend a committed write's delivery deadline.
            ShadowSystemClock.advanceBy(250, TimeUnit.MILLISECONDS)
            return writes + committed
        }
    }
}
