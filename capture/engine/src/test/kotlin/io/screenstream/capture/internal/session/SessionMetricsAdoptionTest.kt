package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionMetricsAdoptionTest {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun stopDuringSubscriptionClosesTheLateHandleWithoutOpeningCapture() = runTest {
        val platform = UnopenedCapturePlatform()
        val sink = RecordingRgbaSession()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.BlockingMetrics,
            platform = platform,
            sinkSession = sink,
        ).use { harness ->
            val initialStats = harness.session.stats.value
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.start()
            }

            try {
                check(harness.enterNextWorkerSuccessfully()) { "Bootstrap worker did not complete" }
                check(harness.enterNextControlTask()) { "First Control work was not retained" }
                val metricsTask = checkNotNull(harness.enterNextWorker()) { "Metrics attachment was not retained" }
                check(harness.awaitMetricsSubscribeEntered()) { "Metrics subscription did not enter" }
                harness.emitMetrics(CaptureMetrics(8, 6, 320))
                // Give both lanes a chance to open capture while subscribe still owns the handle.
                harness.signalControl()
                harness.driveImmediateWork(includeWorker = false)
                assertEquals(1, harness.metricsSubscriptionCount())
                assertEquals(0, harness.metricsHandleCloseCount())
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                platform.verifyNoCaptureOpened()

                harness.session.requestStop()
                driveControlOnlyUntilTerminal(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertNull(terminal.lastOutputInfo)
                assertEquals(initialStats, harness.session.stats.value)
                assertEquals(0, harness.metricsHandleCloseCount())
                assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { start.await() })
                platform.verifyNoCaptureOpened()

                harness.releaseMetricsSubscribeReturn()
                metricsTask.awaitSuccessfulCompletion()
                requestStopAndDrainSession(harness)
                assertEquals(terminal, harness.session.awaitStopped())

                assertEquals(terminal, harness.session.state.value)
                assertEquals(initialStats, harness.session.stats.value)
                assertEquals(1, harness.metricsHandleCloseCount())
                assertTrue(sink.preparedLayouts.isEmpty())
                assertTrue(sink.borrowed.isEmpty())
                platform.verifyNoCaptureOpened()
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
                assertEquals(1, sink.closeRequestCount)
                assertEquals(0, sink.borrowAttempts)
            } finally {
                try {
                    harness.releaseMetricsSubscribeReturn()
                    requestStopAndDrainSession(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun completionWithoutMetricsFailsStartOnlyAfterHandleAdoption() = runTest {
        val platform = UnopenedCapturePlatform()
        val sink = RecordingRgbaSession()
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.BlockingMetrics,
            platform = platform,
            sinkSession = sink,
        ).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                runCatching { harness.session.start() }
            }

            try {
                check(harness.enterNextWorkerSuccessfully())
                check(harness.enterNextControlTask())
                val metricsTask = checkNotNull(harness.enterNextWorker())
                check(harness.awaitMetricsSubscribeEntered()) { "Metrics subscription did not enter" }

                harness.emitMetrics(null)
                harness.completeMetrics()
                // Control must see the completion while the Metrics worker is still inside subscribe().
                harness.signalControl()
                check(harness.enterNextControlTask())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                assertTrue(sink.preparedLayouts.isEmpty())
                assertTrue(sink.borrowed.isEmpty())
                assertEquals(1, harness.metricsSubscriptionCount())
                assertEquals(0, harness.metricsHandleCloseCount())
                platform.verifyNoCaptureOpened()

                harness.releaseMetricsSubscribeReturn()
                metricsTask.awaitSuccessfulCompletion()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { start.await() }.exceptionOrNull())
                assertEquals(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
                val terminal = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertEquals(ScreenCaptureProblem.CaptureUnavailable, terminal.problem)
                assertNull(terminal.lastOutputInfo)

                harness.drainAcceptedWork()
                platform.verifyNoCaptureOpened()
                assertEquals(1, harness.metricsHandleCloseCount())
                assertEquals(terminal, withTimeout(1.seconds) { harness.session.awaitStopped() })
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
                assertEquals(1, sink.closeRequestCount)
                assertEquals(0, sink.borrowAttempts)
            } finally {
                try {
                    harness.releaseMetricsSubscribeReturn()
                    requestStopAndDrainSession(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }
}
