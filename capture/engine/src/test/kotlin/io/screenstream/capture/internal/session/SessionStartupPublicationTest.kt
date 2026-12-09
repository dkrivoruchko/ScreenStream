package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionStartupPublicationTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun duplicateReadyBeforePrepareReturnFailsStartupWithoutBorrowing() = runTest {
        val platform = CapturePlatformFixture()
        val bothReportsReturned = AtomicBoolean()
        val sink = RecordingRgbaSession(prepareInput = { input, lend ->
            platform.deliverSourceFrame(rgbaSeed = 41)
            input.ready(lend)
            input.ready(lend)
            bothReportsReturned.set(true)
        })
        publicationHarness(platform, sink).use { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.start() } }
            try {
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                val terminal = assertIs<ScreenCaptureState.Failed>(session.state.value)
                assertSame(failure.problem, terminal.problem)
                assertNull(terminal.lastOutputInfo)
                assertTrue(bothReportsReturned.get())
                harness.drainAcceptedWork()
                assertEquals(terminal, session.assertPublishedShutdown())
                assertRetiredWithoutBorrowing(platform, sink)
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    @Test
    fun firstActiveCollectorDispatchFailureFailsStartAndRetiresProjection() = runTest {
        assertFirstActiveDispatchFailure(requestStopBeforeThrow = false)
    }

    @Test
    fun stopDuringFirstActiveWinsOverCollectorDispatchFailure() = runTest {
        assertFirstActiveDispatchFailure(requestStopBeforeThrow = true)
    }

    private suspend fun TestScope.assertFirstActiveDispatchFailure(requestStopBeforeThrow: Boolean) {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val sink = RecordingRgbaSession()
        val fault = IllegalStateException("first Active dispatch fault")
        lateinit var assigned: ScreenCaptureState.Active
        publicationHarness(platform, sink).use { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.start(parameters) } }
            try {
                assertSame(ScreenCaptureState.Starting, session.state.value)
                assertFalse(startup.isCompleted)

                // Attach after Starting so the collector is already waiting when Control assigns the first Active.
                withStateCollectorDispatchFailure(
                    session.state,
                    matchesPublication = { it is ScreenCaptureState.Active },
                    beforeThrow = {
                        assigned = assertIs<ScreenCaptureState.Active>(session.state.value)
                        platform.deliverSourceFrame(rgbaSeed = 47)
                        if (requestStopBeforeThrow) session.requestStop()
                    },
                    failure = fault,
                ) {
                    // Check the selected outcome before teardown can offer Requested.
                    harness.driveUntil {
                        val state = session.state.value
                        state is ScreenCaptureState.Failed || state is ScreenCaptureState.Stopped
                    }
                    val terminal = session.state.value
                    val outcome = withTimeout(1.seconds) { startup.await() }
                    assertEquals(parameters, assigned.requestedParameters)
                    if (requestStopBeforeThrow) {
                        assertEquals(ScreenCaptureStart.Stopped, outcome.getOrThrow())
                        val stopped = assertIs<ScreenCaptureState.Stopped>(terminal)
                        assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
                        assertEquals(parameters, stopped.requestedParameters)
                        assertEquals(assigned.outputInfo, stopped.lastOutputInfo)
                    } else {
                        val failure = assertIs<ScreenCaptureException>(outcome.exceptionOrNull())
                        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
                        assertTrue(generateSequence(failure.cause, Throwable::cause).any { it === fault })
                        val failed = assertIs<ScreenCaptureState.Failed>(terminal)
                        assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                        assertEquals(parameters, failed.requestedParameters)
                        assertEquals(assigned.outputInfo, failed.lastOutputInfo)
                    }
                    assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)

                    val stop = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
                    assertFalse(stop.isCompleted)
                    harness.drainAcceptedWork()
                    assertEquals(terminal, withTimeout(1.seconds) { stop.await() })
                    assertRetiredWithoutBorrowing(platform, sink)
                }
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun assertRetiredWithoutBorrowing(platform: CapturePlatformFixture, sink: RecordingRgbaSession) {
        assertEquals(0, sink.borrowAttempts)
        assertTrue(sink.borrowed.isEmpty())
        assertTrue(sink.submissions.isEmpty())
        assertTrue(sink.inputChanges.none { it is CaptureInputChange.Active })
        assertEquals(1, sink.closeRequestCount)
        assertEquals(1, platform.projectionStopCount())
        assertEquals(1, platform.projectionStopReturnCount())
    }

    private fun publicationHarness(
        platform: CapturePlatformFixture,
        sink: RecordingRgbaSession,
    ): SessionHarness = SessionHarness(
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = Build.VERSION_CODES.N,
        platform = platform,
        sinkSession = sink,
    )
}
