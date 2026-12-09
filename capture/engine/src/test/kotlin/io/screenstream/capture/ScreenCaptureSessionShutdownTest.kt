package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.session.FULL_SIZE_PARAMETERS
import io.screenstream.capture.internal.session.assertFailedShutdownResult
import io.screenstream.capture.internal.session.assertPublishedShutdown
import io.screenstream.capture.internal.session.assertShutdownFailure
import io.screenstream.capture.internal.session.assertSubmittedRgba
import io.screenstream.capture.internal.session.driveControlOnlyUntilTerminal
import io.screenstream.capture.internal.session.shutdownHarness
import io.screenstream.capture.internal.session.startReadySession
import io.screenstream.capture.internal.session.useForShutdownTest
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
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
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class ScreenCaptureSessionShutdownTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun cancellingWaitersLeavesCaptureActiveUntilTheSinkReportsFailure() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            suspend fun checkCancelledCaller() {
                var observed: Throwable? = null
                launch(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    observed = runCatching { session.awaitStopped() }.exceptionOrNull()
                }.join()
                assertIs<CancellationException>(observed)
            }
            checkCancelledCaller()
            val passiveWaiter = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
            assertEquals(ScreenCaptureState.NotStarted, session.state.value)
            assertFalse(passiveWaiter.isCompleted)
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
            cancelled.cancel()
            assertFailsWith<CancellationException> { cancelled.await() }

            val changed = FULL_SIZE_PARAMETERS.copy(frameRate = FrameRate.MaxFps(20))
            assertTrue(session.tryUpdate(changed))
            harness.drainAcceptedWork()
            platform.deliverSourceFrame(63)
            harness.driveUntil { sink.submissions.isNotEmpty() }
            val submitted = sink.submissions.single()
            assertEquals(changed, submitted.revision.outputInfo.parameters)
            assertSubmittedRgba(submitted, assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo, 63)
            testScheduler.runCurrent()
            assertFalse(passiveWaiter.isCompleted)
            submitted.revision.reportSessionFailure(ScreenCaptureProblem.ResourceExhausted)
            driveControlOnlyUntilTerminal(harness)
            val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
            assertEquals(ScreenCaptureProblem.ResourceExhausted, failed.problem)
            assertEquals(changed, failed.requestedParameters)
            assertEquals(submitted.revision.outputInfo, failed.lastOutputInfo)
            assertEquals(1L, session.stats.value.capturedFrameCount)
            val projectionWaiter = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
            testScheduler.runCurrent()
            assertFalse(projectionWaiter.isCompleted)
            projectionWaiter.cancel()
            assertFailsWith<CancellationException> { projectionWaiter.await() }
            assertFalse(passiveWaiter.isCompleted)
            assertEquals(0, platform.projectionStopCount())
            harness.drainAcceptedWork()
            assertEquals(failed, withTimeout(1.seconds) { passiveWaiter.await() })
            checkCancelledCaller()
            assertEquals(failed, session.assertPublishedShutdown())
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
        }
    }

    @Test
    fun projectionStopFailurePreservesFailedCaptureAndSharesTheCauseAcrossWaiters() = runTest {
        val platform = CapturePlatformFixture()
        val stopFailure = IllegalStateException("local stop failed")
        platform.onProjectionStop = { throw stopFailure }
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val revision = assertIs<CaptureInputChange.Active>(sink.inputChanges.single()).revision
            val first = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.awaitStopped() } }
            val second = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.awaitStopped() } }
            revision.reportSessionFailure(ScreenCaptureProblem.UnsupportedColorSpace)
            driveControlOnlyUntilTerminal(harness)
            val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
            assertEquals(ScreenCaptureProblem.UnsupportedColorSpace, failed.problem)
            assertEquals(revision.outputInfo, failed.lastOutputInfo)
            val stats = session.stats.value
            testScheduler.runCurrent()
            assertFalse(first.isCompleted)
            assertFalse(second.isCompleted)
            harness.drainAcceptedWork()
            val firstFailure = assertFailedShutdownResult(withTimeout(1.seconds) { first.await() }, failed)
            val secondFailure = assertFailedShutdownResult(withTimeout(1.seconds) { second.await() }, failed)
            assertNotSame(firstFailure, secondFailure)
            assertSame(firstFailure.cause, secondFailure.cause)
            session.assertShutdownFailure(failed, stopFailure, secondFailure)
            assertEquals(failed, session.state.value)
            assertEquals(stats, session.stats.value)
            assertEquals(1, platform.projectionStopCount())
            assertEquals(0, platform.projectionStopReturnCount())
        }
    }

    @Test
    fun localProjectionStopBeforeControlPublicationDoesNotReleaseTheWaiter() = runTest {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { harness.session.awaitStopped() }
            platform.deliverProjectionStopped()
            check(harness.enterNextCaptureTask())
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
            testScheduler.runCurrent()
            assertFalse(waiting.isCompleted)
            assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            driveControlOnlyUntilTerminal(harness)
            val outcome = assertIs<ScreenCaptureState.Stopped>(withTimeout(1.seconds) { waiting.await() })
            assertEquals(ScreenCaptureStopReason.ProjectionStopped, outcome.reason)
            assertEquals(outcome, harness.session.state.value)
        }
    }

    @Test
    fun throwingProjectionStopLeavesTerminalValuesFrozenAndFailsRepeatedWaiters() = runTest {
        val platform = CapturePlatformFixture()
        val cause = IllegalStateException("injected projection stop failure")
        platform.onProjectionStop = { throw cause }

        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.session.requestStop()
            driveControlOnlyUntilTerminal(harness)
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            val stats = harness.session.stats.value
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { harness.session.awaitStopped() } }

            assertFalse(stopped.isCompleted)
            check(harness.enterNextCaptureTask())
            val failure = assertFailedShutdownResult(withTimeout(1.seconds) { stopped.await() }, terminal)
            assertSame(cause, failure.cause?.cause)
            harness.session.assertShutdownFailure(terminal, cause, failure)
            assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
            assertEquals(terminal, harness.session.state.value)
            assertEquals(stats, harness.session.stats.value)
            assertEquals(1, platform.projectionStopCount())
            assertEquals(0, platform.projectionStopReturnCount())
        }
    }
}
