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
import io.screenstream.capture.encoder.CaptureEncoder
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.Rgba8888Layout
import io.screenstream.capture.internal.runtime.AndroidCaptureRuntime
import io.screenstream.capture.internal.runtime.ElapsedRealtimeClock
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
internal class ScreenCaptureEngineLifecycleTest {
    // Verification: API-02
    // Verification: OBS-01
    @Test
    fun creatingSessionExposesInitialFlowsWithoutStartingCapture() = runTest {
        ControlledNonInlineDispatcher().use { dispatcher ->
            mockkObject(AndroidCaptureRuntime)
            every { AndroidCaptureRuntime.workerDispatcher } returns dispatcher
            val context = mockk<Context>()
            val projection = mockk<MediaProjection>(relaxed = true)
            try {
                val metricsSource = mockk<CaptureMetricsSource>()
                every { metricsSource.subscribe(any()) } returns AutoCloseable {}
                val encoderSession = mockk<EncoderSession>(relaxed = true)
                val encoder = mockk<CaptureEncoder>()
                every { encoder.createSession(any()) } returns encoderSession
                val session = ScreenCaptureEngine.createSession(context, projection, encoder, metricsSource)
                val state = session.state
                val stats = session.stats
                val diagnostics = session.diagnosticEvents

                assertSame(state, session.state)
                assertSame(stats, session.stats)
                assertSame(diagnostics, session.diagnosticEvents)
                var diagnosticsSubscribed = false
                val diagnosticCollector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    diagnostics.onSubscription { diagnosticsSubscribed = true }.collect { }
                }

                fun drainWorker() {
                    repeat(16) {
                        val task = dispatcher.enterNext() ?: return
                        task.awaitSuccessfulCompletion()
                    }
                    error("Factory worker did not quiesce within the bounded drain")
                }

                try {
                    check(diagnosticsSubscribed) { "Diagnostics collection did not enter" }
                    assertEquals(ScreenCaptureState.NotStarted, state.first())
                    assertZeroStats(stats.first())
                    drainWorker()
                    assertEquals(ScreenCaptureState.NotStarted, state.value)
                    assertZeroStats(stats.value)
                    verify { context wasNot Called }
                    verify { projection wasNot Called }
                    verify(exactly = 0) { metricsSource.subscribe(any()) }
                    verify(exactly = 0) { encoderSession.prepare(any(), any()) }
                } finally {
                    diagnosticCollector.cancel()
                    session.requestStop()
                    drainWorker()
                }
                withTimeout(1.seconds) { session.stop() }
            } finally {
                unmockkObject(AndroidCaptureRuntime)
            }
        }
    }

    // Verification: SES-01
    // Verification: SES-02
    // Verification: OBS-01
    // Verification: API-04
    // Verification: API-01
    @Test
    fun successfulFactoryTransfersIdleProjectionAndRequestedStopFreezesDefaults() = runTest {
        ControlledNonInlineDispatcher().use { dispatcher ->
            mockkObject(AndroidCaptureRuntime)
            every { AndroidCaptureRuntime.workerDispatcher } returns dispatcher
            val projection = mockk<MediaProjection>(relaxed = true)
            try {
                val session = rawIdleSession(projection, closeEncoderSession = {})
                val otherProjection = mockk<MediaProjection>(relaxed = true)
                val otherSession = rawIdleSession(otherProjection, closeEncoderSession = {})
                assertNotEquals(session, otherSession)
                val initialStats = session.stats.value
                assertSame(ScreenCaptureState.NotStarted, session.state.value)

                session.requestStop()
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(ScreenCaptureParameters.DEFAULT, terminal.requestedParameters)
                assertNull(terminal.lastOutputInfo)
                assertZeroStats(session.stats.value)
                assertEquals(initialStats, session.stats.value)
                verify { projection wasNot Called }
                assertFailsWith<IllegalStateException> { session.start() }
                assertFailsWith<IllegalStateException> {
                    session.updateParameters(ScreenCaptureParameters.DEFAULT)
                }

                fun drainWorker() {
                    repeat(16) {
                        val task = dispatcher.enterNext() ?: return
                        task.awaitSuccessfulCompletion()
                    }
                    error("Factory worker did not quiesce within the bounded drain")
                }

                session.requestStop()
                drainWorker()
                withTimeout(1.seconds) { session.stop() }
                assertSame(terminal, session.state.value)
                assertEquals(initialStats, session.stats.value)
                verify(exactly = 1) { projection.stop() }
                assertEquals(ScreenCaptureState.NotStarted, otherSession.state.value)
                assertZeroStats(otherSession.stats.value)
                verify { otherProjection wasNot Called }

                otherSession.requestStop()
                val otherStopped = assertIs<ScreenCaptureState.Stopped>(otherSession.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, otherStopped.reason)
                assertEquals(ScreenCaptureParameters.DEFAULT, otherStopped.requestedParameters)
                drainWorker()
                withTimeout(1.seconds) { otherSession.stop() }
                assertEquals(terminal, session.state.value)
                verify(exactly = 1) { projection.stop() }
                verify(exactly = 1) { otherProjection.stop() }
            } finally {
                unmockkObject(AndroidCaptureRuntime)
            }
        }
    }

    // Verification: SES-01
    @Test
    fun defaultSourceFactoryFailureLeavesProjectionWithCaller() = runTest {
        val context: Context = mockk(relaxed = false)
        every { context.applicationContext } returns context
        every { context.getSystemService(DisplayManager::class.java) } returns null
        val projection: MediaProjection = mockk(relaxed = true)

        val encoder = object : CaptureEncoder {
            override fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession =
                throw AssertionError("Default Metrics selection failure must precede encoder attachment")
        }
        assertFailsWith<IllegalArgumentException> {
            ScreenCaptureEngine.createSession(context, projection, encoder)
        }

        verify { projection wasNot Called }
    }

    // Verification: SES-01
    @Test
    fun failedSessionConstructionRequestsIdleEncoderCloseAndLeavesProjectionWithCaller() {
        val projection: MediaProjection = mockk(relaxed = true)
        val closeCalls = AtomicInteger()
        val closeFailure = IllegalStateException("idle encoder close failed")
        val encoderSession: EncoderSession = mockk()
        lateinit var admission: () -> Boolean
        every { encoderSession.requestClose() } answers {
            assertFalse(admission())
            closeCalls.incrementAndGet()
            throw closeFailure
        }
        val encoder = object : CaptureEncoder {

            override fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession {
                assertTrue(isAdmissionOpen())
                admission = isAdmissionOpen
                return encoderSession
            }
        }
        val failure = IllegalStateException("Session creation clock failed")
        mockkObject(AndroidCaptureRuntime)
        every { AndroidCaptureRuntime.elapsedRealtimeClock } returns ElapsedRealtimeClock { throw failure }
        try {
            val actual = assertFailsWith<IllegalStateException> {
                ScreenCaptureEngine.createSession(
                    context = mockk(),
                    mediaProjection = projection,
                    encoder = encoder,
                    captureMetricsSource = { error("Unexpected subscription") },
                )
            }
            assertSame(failure, actual)
            assertSame(closeFailure, actual.suppressed.single())
            assertFalse(admission())
            assertEquals(1, closeCalls.get())
            verify { projection wasNot Called }
        } finally {
            unmockkObject(AndroidCaptureRuntime)
        }
    }

    // Verification: SES-01
    @Test
    fun throwingEncoderFactoryFencesItsRetainedAdmissionAndLeavesProjectionWithCaller() {
        val projection = mockk<MediaProjection>(relaxed = true)
        val expected = IllegalStateException("encoder creation failed after attachment")
        lateinit var admission: () -> Boolean
        val encoder = object : CaptureEncoder {
            override fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession {
                admission = isAdmissionOpen
                assertTrue(admission())
                throw expected
            }
        }

        val failure = assertFailsWith<IllegalStateException> {
            ScreenCaptureEngine.createSession(
                context = mockk(),
                mediaProjection = projection,
                encoder = encoder,
                captureMetricsSource = { error("Unexpected subscription") },
            )
        }
        assertSame(expected, failure)
        assertFalse(admission())
        verify { projection wasNot Called }
    }

    // Verification: SES-02
    // Verification: SES-08
    @Test
    fun idleStopCompletesWhileEncoderCloseIsEnteredAndSurvivesItsFailure() = runTest {
        val closeEntered = CountDownLatch(1)
        val closeMayReturn = CountDownLatch(1)
        val closeExited = CountDownLatch(1)
        val closeCalls = AtomicInteger()
        val projectionWorker = AtomicReference<Thread?>()
        val projectionCalled = CountDownLatch(1)
        val projection = mockk<MediaProjection>(relaxed = true)
        every { projection.stop() } answers {
            projectionWorker.set(Thread.currentThread())
            projectionCalled.countDown()
        }
        ControlledNonInlineDispatcher(workerThreadCount = 2).use { dispatcher ->
            mockkObject(AndroidCaptureRuntime)
            every { AndroidCaptureRuntime.workerDispatcher } returns dispatcher
            try {
                lateinit var admission: () -> Boolean
                val session = rawIdleSession(
                    projection,
                    onAttach = { admission = it },
                    onCutoff = { assertFalse(admission()) },
                ) {
                    closeCalls.incrementAndGet()
                    closeEntered.countDown()
                    try {
                        check(closeMayReturn.await(5, TimeUnit.SECONDS)) { "Encoder close was not released" }
                        throw IllegalStateException("encoder close failed")
                    } finally {
                        closeExited.countDown()
                    }
                }
                assertTrue(admission())
                session.requestStop()
                val entered = buildList {
                    while (true) add(dispatcher.enterNext() ?: break)
                }
                assertTrue(closeEntered.await(5, TimeUnit.SECONDS))
                assertTrue(projectionCalled.await(5, TimeUnit.SECONDS))
                val projectionTask = entered.single { it.enteredThread === projectionWorker.get() }
                projectionTask.awaitSuccessfulCompletion()
                withTimeout(1.seconds) { session.stop() }
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                val finalStats = session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(1L, closeExited.count)
                verify(exactly = 1) { projection.stop() }

                closeMayReturn.countDown()
                entered.forEach { it.awaitSuccessfulCompletion() }
                assertEquals(0L, closeExited.count)
                withTimeout(1.seconds) { session.stop() }
                assertEquals(1, closeCalls.get())
                assertSame(terminal, session.state.value)
                assertEquals(finalStats, session.stats.value)
            } finally {
                closeMayReturn.countDown()
                unmockkObject(AndroidCaptureRuntime)
            }
        }
    }

    private fun rawIdleSession(
        projection: MediaProjection,
        context: Context = mockk(),
        onAttach: (() -> Boolean) -> Unit = {},
        onCutoff: () -> Unit = {},
        closeEncoderSession: () -> Unit,
    ): ScreenCaptureSession = ScreenCaptureEngine.createSession(
        context = context,
        mediaProjection = projection,
        captureMetricsSource = { error("unexpected subscription") },
        encoder = object : CaptureEncoder {
            override fun createSession(isAdmissionOpen: () -> Boolean): EncoderSession {
                onAttach(isAdmissionOpen)
                return object : EncoderSession {
                    override fun prepare(layout: Rgba8888Layout, events: EncoderInputEvents) =
                        error("unexpected preparation")

                    override fun tryBorrow(): EncoderInputResult =
                        error("unexpected borrow")

                    override fun requestCutoff() = onCutoff()

                    override fun requestClose() = closeEncoderSession()
                }
            }
        },
    )

    private fun assertZeroStats(stats: ScreenCaptureStats) {
        assertEquals(0L, stats.capturedFrameCount)
        assertEquals(0L, stats.staleInputDropCount)
        assertEquals(0L, stats.failedInputDropCount)
        assertEquals(0L, stats.inputDropReasonCount)
        assertNull(stats.averageReadbackDuration)
    }
}
