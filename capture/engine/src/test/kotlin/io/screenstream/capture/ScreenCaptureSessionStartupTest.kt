package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.session.HeldCall
import io.screenstream.capture.internal.session.SessionHarness
import io.screenstream.capture.internal.session.assertPublishedShutdown
import io.screenstream.capture.internal.session.requestStopAndDrainSession
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionStartupTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun startCanSucceedAfterAnAdmissionClockFailure() = runTest {
        val platform = CapturePlatformFixture()
        startupHarness(platform).use { harness ->
            try {
                val clockFailure = IllegalStateException("Temporary clock failure")
                harness.clock.enqueueFailure(clockFailure)
                val failure = assertFailsWith<ScreenCaptureException> { harness.session.start() }
                assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertSame(clockFailure, failure.cause)
                assertEquals(ScreenCaptureState.NotStarted, harness.session.state.value)
                val parameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)
                val start = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(parameters) }
                harness.drainAcceptedWork()
                assertEquals(ScreenCaptureStart.Ready, start.await())
                assertEquals(parameters, assertIs<ScreenCaptureState.Active>(harness.session.state.value).requestedParameters)
                assertEquals(0, platform.projectionStopCount())
            } finally {
                requestStopAndDrainSession(harness)
            }
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
        }
    }

    @Test
    fun callerOvertakenDuringSamplingCannotReplaceOrCancelTheAdmittedRun() = runTest {
        for (cancelLoser in listOf(false, true)) {
            val platform = CapturePlatformFixture()
            startupHarness(platform).use { harness ->
                val admissionSample = HeldCall("Admission clock sample")
                harness.clock.enqueueValue(0L, admissionSample::hold)
                val result = CompletableDeferred<Result<ScreenCaptureStart>>()
                val loser = launch(Dispatchers.Default) {
                    result.complete(runCatching { harness.session.start(ScreenCaptureParameters(rotation = Rotation.Degrees180)) })
                }
                try {
                    admissionSample.awaitEntered()
                    val parameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)
                    val winner = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(parameters) }
                    if (cancelLoser) loser.cancel()
                    admissionSample.release()
                    loser.join()
                    val rejection = result.await().exceptionOrNull()
                    if (cancelLoser) {
                        assertIs<CancellationException>(rejection)
                    } else {
                        assertIs<IllegalStateException>(rejection)
                        assertFalse(rejection is CancellationException)
                    }
                    assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                    harness.drainAcceptedWork()
                    assertEquals(ScreenCaptureStart.Ready, winner.await())
                    assertEquals(parameters, assertIs<ScreenCaptureState.Active>(harness.session.state.value).requestedParameters)
                    assertEquals(0, platform.projectionStopCount())
                } finally {
                    admissionSample.release()
                    loser.cancelAndJoin()
                    requestStopAndDrainSession(harness)
                }
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
            }
        }
    }

    @Test
    fun alreadyCancelledSecondCallerCannotStopTheWinner() = runTest {
        val platform = CapturePlatformFixture()
        val winnerParameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)
        startupHarness(platform).use { harness ->
            val winner = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(winnerParameters) }
            val loserJob = Job(coroutineContext[Job]).apply { cancel() }
            try {
                var loserCancellation: CancellationException? = null
                val loser = CoroutineScope(coroutineContext + loserJob).launch(start = CoroutineStart.UNDISPATCHED) {
                    loserCancellation = try {
                        harness.session.start(ScreenCaptureParameters(rotation = Rotation.Degrees180))
                        error("cancelled loser returned normally")
                    } catch (cancelled: CancellationException) {
                        cancelled
                    }
                }
                loser.join()
                assertNotNull(loserCancellation, "Expected the losing caller to observe cancellation")
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertEquals(0, platform.projectionStopCount())

                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                assertEquals(ScreenCaptureStart.Ready, withTimeout(1.seconds) { winner.await() })
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(winnerParameters, active.outputInfo.parameters)
            } finally {
                requestStopAndDrainSession(harness)
                winner.cancel()
            }
        }
    }

    @Test
    fun projectionStopBeforeReadinessReturnsStoppedWithoutCancellingTheCaller() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        startupHarness(platform).use { harness ->
            var callerWasActive = false
            val startup = async(start = CoroutineStart.UNDISPATCHED) {
                val result = harness.session.start(parameters)
                callerWasActive = currentCoroutineContext().isActive
                result
            }
            try {
                harness.driveUntil(platform::initialVirtualDisplayReturned)
                testScheduler.runCurrent()
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(startup.isCompleted)
                platform.deliverProjectionStopped()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertSame(ScreenCaptureStopReason.ProjectionStopped, terminal.reason)
                assertEquals(parameters, terminal.requestedParameters)
                assertNull(terminal.lastOutputInfo)
                assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { startup.await() })
                assertTrue(callerWasActive)

                harness.drainAcceptedWork()
                assertEquals(terminal, withTimeout(1.seconds) { harness.session.awaitStopped() })
                assertEquals(terminal, harness.session.state.value)
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(ExperimentalCoroutinesApi::class)
    fun stopDuringFirstActiveReturnsStoppedWithoutOpeningProduction() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        startupHarness(platform, sink).use { harness ->
            val session = harness.session
            var assignedActive: ScreenCaptureState.Active? = null
            var callerWasActive = false
            val startup = async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                val result = harness.session.start(parameters)
                callerWasActive = currentCoroutineContext().isActive
                result
            }
            val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                session.state.collect { state ->
                    if ((state is ScreenCaptureState.Active) && (assignedActive == null)) {
                        assertFalse(startup.isCompleted)
                        assignedActive = state
                        platform.deliverSourceFrame(rgbaSeed = 43)
                        session.requestStop()
                    }
                }
            }
            try {
                harness.driveUntil { session.state.value is ScreenCaptureState.Stopped }
                val active = checkNotNull(assignedActive)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(parameters, terminal.requestedParameters)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { startup.await() })
                assertTrue(callerWasActive)
                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
                assertFalse(stop.isCompleted)
                harness.drainAcceptedWork()
                assertEquals(terminal, withTimeout(1.seconds) { stop.await() })
                assertEquals(0, sink.borrowAttempts)
                assertTrue(sink.borrowed.isEmpty())
                assertTrue(sink.submissions.isEmpty())
                assertTrue(sink.inputChanges.none { it is CaptureInputChange.Active })
                assertEquals(terminal, session.state.value)
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
            } finally {
                observer.cancelAndJoin()
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun readyRemainsSettledWhenStopPublishesBeforeCallerResumes() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        startupHarness(platform).use { harness ->
            val session = harness.session
            val startup = async(start = CoroutineStart.UNDISPATCHED) {
                val result = session.start(parameters)
                result to session.state.value
            }
            try {
                harness.driveUntil { session.state.value is ScreenCaptureState.Active }
                val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                // Control returned from the usable Active publication. The caller's StandardTestDispatcher
                // continuation stays queued while this test drives terminal publication.
                assertFalse(startup.isCompleted)
                requestStopAndDrainSession(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                assertFalse(startup.isCompleted)

                val (outcome, observed) = withTimeout(1.seconds) { startup.await() }
                assertEquals(ScreenCaptureStart.Ready, outcome)
                assertEquals(terminal, observed)
                assertEquals(terminal, withTimeout(1.seconds) { session.awaitStopped() })
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    @Test
    fun rejectedUpdatesAndRetriesDuringStartupAndAfterStopPreserveTheRequest() = runTest {
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val update = initial.copy(outputSize = OutputSize.ScaleFactor(0.75))
        val platform = CapturePlatformFixture()
        SessionHarness(
            platform = platform,
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
        ).use { harness ->
            val session = harness.session
            val start = async(start = CoroutineStart.UNDISPATCHED) { session.start(initial) }
            try {
                assertEquals(ScreenCaptureState.Starting, session.state.value)
                assertFalse(session.tryUpdate(update))
                assertFalse(session.tryRetrySuspended(initial))

                harness.drainAcceptedWork()
                assertEquals(ScreenCaptureStart.Ready, withTimeout(1.seconds) { start.await() })
                val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                assertEquals(initial, active.requestedParameters)
                assertEquals(initial, active.outputInfo.parameters)

                session.requestStop()
                assertFalse(session.tryUpdate(update))
                assertFalse(session.tryRetrySuspended(initial))
                harness.drainAcceptedWork()
                val stopped = assertIs<ScreenCaptureState.Stopped>(session.assertPublishedShutdown())
                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(initial, stopped.requestedParameters)
                assertEquals(active.outputInfo, stopped.lastOutputInfo)
                assertEquals(1, platform.projectionStopReturnCount())
            } finally {
                requestStopAndDrainSession(harness)
                start.cancel()
            }
        }
    }

    private fun startupHarness(
        platform: CapturePlatformFixture,
        sink: RecordingRgbaSession? = null,
    ): SessionHarness = SessionHarness(
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = Build.VERSION_CODES.N,
        platform = platform,
        sinkSession = sink,
    )
}
