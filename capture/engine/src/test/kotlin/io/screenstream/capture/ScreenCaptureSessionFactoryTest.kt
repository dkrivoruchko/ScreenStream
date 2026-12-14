package io.screenstream.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.internal.runtime.ManualDelayedEntryScheduler
import io.screenstream.capture.internal.session.HeldCall
import io.screenstream.capture.internal.session.ManualHandlerTaskPoster
import io.screenstream.capture.internal.session.ManualHandlerThreadPlatform
import io.screenstream.capture.internal.session.SessionHarness
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.sink.RgbaSink
import io.screenstream.capture.sink.SinkReadProbe
import io.screenstream.capture.sink.SinkReadProbe.Sample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

internal class ScreenCaptureSessionFactoryTest {
    @Test
    fun collectingReadOnlyFlowsLeavesTheSessionIdle() = runTest {
        withFactoryRuntime {
            val source = mockk<CaptureMetricsSource>()
            val projection = mockk<MediaProjection>(relaxed = true)
            val sink = IdleSink()
            val session = ScreenCaptureSession.create(source, projection, sink)
            val state = session.state
            val stats = session.stats
            val diagnostics = session.diagnosticEvents
            val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { diagnostics.collect {} }
            try {
                assertSame(state, session.state)
                assertSame(stats, session.stats)
                assertSame(diagnostics, session.diagnosticEvents)
                assertFalse(state is MutableStateFlow<*>)
                assertFalse(stats is MutableStateFlow<*>)
                assertFalse(diagnostics is MutableSharedFlow<*>)
                assertEquals(ScreenCaptureState.NotStarted, state.first())
                assertZeroStats(stats.first())
                drain()
                assertEquals(ScreenCaptureState.NotStarted, state.value)
                assertZeroStats(stats.value)
                assertTrue(diagnostics.replayCache.isEmpty())
                assertTrue(sink.isOpen())
                assertTrue(sink.attached.preparedLayouts.isEmpty())
                verify(exactly = 0) { source.subscribe(any()) }
                verify { projection wasNot Called }
            } finally {
                session.requestStop()
                drain()
                collector.cancelAndJoin()
            }
            val stopped = assertIs<ScreenCaptureState.Stopped>(session.awaitStopped())
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(stopped, state.first())
            assertEquals(1, sink.attached.closeRequestCount)
            verify(exactly = 1) { projection.stop() }
            assertZeroStats(stats.first())
            assertSame(state, session.state)
            assertSame(stats, session.stats)
            assertSame(diagnostics, session.diagnosticEvents)
        }
    }

    @Test
    fun factoryOverloadsRetireIdleProjectionsIndependently() = runTest {
        withFactoryRuntime {
            val projection = mockk<MediaProjection>(relaxed = true)
            val explicitProjection = mockk<MediaProjection>(relaxed = true)
            val sink = IdleSink()
            val explicitSink = IdleSink()
            val defaultSession = ScreenCaptureSession.create(contextWithDisplayService(), projection, sink)
            try {
                val explicitSession = ScreenCaptureSession.create(unusedMetricsSource, explicitProjection, explicitSink)
                try {
                    assertTrue(sink.isOpen())
                    assertTrue(explicitSink.isOpen())
                    defaultSession.requestStop()
                    assertFalse(sink.isOpen())
                    verify { projection wasNot Called }
                    val stopped = assertIdleStop(defaultSession)
                    defaultSession.requestStop()
                    drain()
                    assertEquals(stopped, defaultSession.awaitStopped())
                    assertEquals(stopped, defaultSession.state.value)
                    assertZeroStats(defaultSession.stats.value)
                    assertTrue(explicitSink.isOpen())
                    assertEquals(ScreenCaptureState.NotStarted, explicitSession.state.value)
                    assertZeroStats(explicitSession.stats.value)
                    verify { explicitProjection wasNot Called }
                    explicitSession.requestStop()
                    val explicitStop = assertIdleStop(explicitSession)
                    drain()
                    assertEquals(explicitStop, explicitSession.awaitStopped())
                    assertEquals(stopped, defaultSession.state.value)
                    for (owner in listOf(sink, explicitSink)) {
                        assertFalse(owner.isOpen())
                        assertEquals(1, owner.attached.cutoffRequestCount)
                        assertEquals(1, owner.attached.closeRequestCount)
                    }
                    verify(exactly = 1) { projection.stop() }
                    verify(exactly = 1) { explicitProjection.stop() }
                } finally {
                    explicitSession.requestStop()
                }
            } finally {
                defaultSession.requestStop()
                drain()
            }
        }
    }

    @Test
    fun missingApplicationOrDisplayServiceFailsBeforeSinkAttachment() {
        for (missingApplication in listOf(true, false)) {
            val context = mockk<Context>()
            val application = mockk<Context>()
            every { context.applicationContext } returns if (missingApplication) null else application
            every { application.getSystemService(DisplayManager::class.java) } returns null
            val projection = mockk<MediaProjection>(relaxed = true)
            val sink = RgbaSink { throw AssertionError("Default metrics selection must precede attachment") }
            assertFailsWith<IllegalArgumentException> { ScreenCaptureSession.create(context, projection, sink) }
            verify { projection wasNot Called }
        }
    }

    @Test
    fun constructionFailureClosesAdmissionBeforeSinkCloseAndPreservesFailurePriority() = runTest {
        withFactoryRuntime {
            val ordinary = IllegalArgumentException("close failed")
            val fatal = AssertionError("close interrupted")
            val sharedFailure = IllegalStateException("same failure")
            for (closeFailure in listOf(null, sharedFailure, ordinary, fatal)) {
                val construction = if (closeFailure === sharedFailure) sharedFailure else IllegalStateException("construction clock failed")
                every { AndroidCaptureRuntime.elapsedRealtimeClock } returns ElapsedRealtimeClock { throw construction }
                val projection = mockk<MediaProjection>(relaxed = true)
                lateinit var reads: SinkReadProbe
                val sink = IdleSink {
                    reads.record("close")
                    closeFailure?.let { throw it }
                }
                val thrown = assertFailsWith<Throwable> {
                    ScreenCaptureSession.create(unusedMetricsSource, projection) { admission ->
                        reads = SinkReadProbe(admission)
                        reads.record("attach")
                        sink.attach(admission)
                    }
                }
                reads.assertSamples(Sample("attach", true), Sample("close", false))
                val primary = if (closeFailure === fatal) fatal else construction
                val suppressed = when (closeFailure) {
                    ordinary -> listOf<Throwable>(ordinary)
                    fatal -> listOf<Throwable>(construction)
                    else -> emptyList()
                }
                assertSame(primary, thrown)
                assertEquals(suppressed, thrown.suppressed.toList())
                assertFalse(sink.isOpen())
                assertEquals(0, sink.attached.cutoffRequestCount)
                assertEquals(1, sink.attached.closeRequestCount)
                verify { projection wasNot Called }
            }
        }
    }

    @Test
    fun failedAttachmentClosesRetainedAdmissionAndPropagatesTheExactThrowable() {
        for (useDefault in listOf(false, true)) {
            for (expected in listOf(IllegalStateException("attach failed"), AssertionError("attach interrupted"))) {
                val projection = mockk<MediaProjection>(relaxed = true)
                lateinit var open: () -> Boolean
                val sink = RgbaSink { admission ->
                    open = admission
                    assertTrue(admission())
                    throw expected
                }
                val thrown = assertFailsWith<Throwable> {
                    if (useDefault) ScreenCaptureSession.create(contextWithDisplayService(), projection, sink)
                    else ScreenCaptureSession.create(unusedMetricsSource, projection, sink)
                }
                assertSame(expected, thrown)
                assertFalse(open())
                verify { projection wasNot Called }
            }
        }
    }

    @Test
    fun shutdownCanCompleteDuringSinkCloseAndSurvivesItsFailure() = runTest {
        withFactoryRuntime {
            val close = HeldCall("Sink close")
            val exited = AtomicBoolean()
            val projection = mockk<MediaProjection>(relaxed = true)
            val sink = IdleSink {
                try {
                    close.hold()
                    throw IllegalStateException("sink close failed")
                } finally {
                    exited.set(true)
                }
            }
            val session = ScreenCaptureSession.create(unusedMetricsSource, projection, sink)
            session.requestStop()
            val work = mutableListOf<ControlledNonInlineDispatcher.TaskHandle>()
            try {
                work += generateSequence { worker.enterNext() }.take(16).toList()
                close.awaitEntered()
                val terminal = withContext(Dispatchers.Default) { withTimeout(5.seconds) { session.awaitStopped() } }
                assertEquals(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(terminal).reason)
                assertFalse(exited.get())
                verify(exactly = 1) { projection.stop() }
            } finally {
                close.release()
                work.forEach { it.awaitSuccessfulCompletion() }
                drain()
            }
            assertTrue(exited.get())
            assertEquals(1, sink.attached.closeRequestCount)
            assertEquals(session.state.value, session.awaitStopped())
            assertZeroStats(session.stats.value)
            verify(exactly = 1) { projection.stop() }
        }
    }

    private suspend fun assertIdleStop(session: ScreenCaptureSession): ScreenCaptureState.Stopped {
        val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
        assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
        assertEquals(ScreenCaptureParameters(), stopped.requestedParameters)
        assertNull(stopped.lastOutputInfo)
        assertZeroStats(session.stats.value)
        val rejection = assertFailsWith<IllegalStateException> { session.start() }
        assertFalse(rejection is CancellationException)
        assertFalse(session.tryUpdate(ScreenCaptureParameters()))
        assertFalse(session.tryRetrySuspended(ScreenCaptureParameters()))
        return stopped
    }

    private fun contextWithDisplayService(): Context {
        val context = mockk<Context>()
        val application = mockk<Context>()
        every { context.applicationContext } returns application
        val service = mockk<DisplayManager>()
        every { application.getSystemService(DisplayManager::class.java) } returns service
        return context
    }

    private val unusedMetricsSource = CaptureMetricsSource { throw AssertionError("Unexpected subscription") }

    private fun assertZeroStats(stats: ScreenCaptureStats) {
        assertEquals(0L, stats.capturedFrameCount)
        assertEquals(0L, stats.staleInputDropCount)
        assertEquals(0L, stats.failedInputDropCount)
        assertEquals(0L, stats.inputDropReasonCount)
        assertNull(stats.averageReadbackDuration)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionFactorySubscriptionTest {
    @Test
    fun startSubscribesToTheSuppliedSourceAndClosesItsHandleOnFailure() = runTest {
        withFactoryRuntime(manualLanes = true) {
            val projection = mockk<MediaProjection>(relaxed = true)
            val sink = IdleSink()
            val subscriptions = AtomicInteger()
            val closes = AtomicInteger()
            val handle = AutoCloseable { closes.incrementAndGet() }
            val source = CaptureMetricsSource { observer ->
                subscriptions.incrementAndGet()
                observer.onMetricsChanged(null)
                observer.onComplete()
                handle
            }
            val session = ScreenCaptureSession.create(source, projection, sink)
            try {
                assertEquals(0, subscriptions.get())
                val start = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.start() } }
                drain()
                val failure = assertIs<ScreenCaptureException>(start.await().exceptionOrNull())
                assertEquals(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
                val failed = assertIs<ScreenCaptureState.Failed>(session.awaitStopped())
                assertEquals(failure.problem, failed.problem)
                assertNull(failed.lastOutputInfo)
                assertEquals(1, subscriptions.get())
                assertEquals(1, closes.get())
                assertTrue(sink.attached.preparedLayouts.isEmpty())
                assertEquals(1, sink.attached.closeRequestCount)
                verify(exactly = 1) { projection.stop() }
            } finally {
                session.requestStop()
                drain()
            }
        }
    }
}

private class IdleSink(onClose: () -> Unit = {}) : RgbaSink {
    lateinit var isOpen: () -> Boolean
    val attached = RecordingRgbaSession(
        onCutoff = { assertFalse(isOpen()) },
        onClose = {
            assertFalse(isOpen())
            onClose()
        },
    )

    override fun attach(isAdmissionOpen: () -> Boolean): RgbaSession {
        check(!::isOpen.isInitialized)
        assertTrue(isAdmissionOpen())
        isOpen = isAdmissionOpen
        return attached
    }
}

// Exercise the real public factory while independently driving worker and Android lane entry.
private class FactoryRuntime(val worker: ControlledNonInlineDispatcher, private val poster: ManualHandlerTaskPoster?) {
    fun drain() {
        repeat(32) {
            val task = worker.enterNext()
            task?.awaitSuccessfulCompletion()
            if (poster?.enterNextControl() != true && poster?.enterNextCapture() != true && task == null) return
        }
        error("Factory work did not quiesce")
    }
}

private suspend fun withFactoryRuntime(manualLanes: Boolean = false, test: suspend FactoryRuntime.() -> Unit) {
    ControlledNonInlineDispatcher(workerThreadCount = 2).use { worker ->
        mockkObject(AndroidCaptureRuntime)
        try {
            every { AndroidCaptureRuntime.workerDispatcher } returns worker
            every { AndroidCaptureRuntime.elapsedRealtimeClock } returns ElapsedRealtimeClock { 0L }
            if (!manualLanes) {
                FactoryRuntime(worker, null).test()
                return
            }

            ManualDelayedEntryScheduler().use { timer ->
                val poster = ManualHandlerTaskPoster(SessionHarness.DelayedControlOutcome.FailFast)
                val threads = ManualHandlerThreadPlatform(
                    SessionHarness.BootstrapFault.None,
                    checkSessionConstructed = {},
                    registerHandler = poster::registerHandler,
                )
                every { AndroidCaptureRuntime.delayedEntryScheduler } returns timer
                every { AndroidCaptureRuntime.handlerThreadPlatform } returns threads
                every { AndroidCaptureRuntime.handlerTaskPoster } returns poster
                FactoryRuntime(worker, poster).test()
            }
        } finally {
            unmockkObject(AndroidCaptureRuntime)
        }
    }
}
