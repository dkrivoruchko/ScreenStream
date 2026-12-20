package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionBootstrapTransferTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun controlCanPrepareBeforePostReturnsButReadinessWaitsForAcceptance() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val sink = RecordingRgbaSession()
        SessionHarness(
            workerThreadCount = 2,
            sinkSession = sink,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            platform = platform,
        ).use { harness ->
            val firstPost = SessionHarness.HeldFirstControlPost()
            harness.scriptFirstControlPost(firstPost::post)
            val initialStats = harness.session.stats.value
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.start(parameters)
            }

            try {
                val worker = checkNotNull(harness.enterNextWorker())
                try {
                    // The test driver enters Control while the Bootstrap worker is still inside post().
                    firstPost.awaitSubmittedTask().run()
                    harness.drainAcceptedWork()
                    check(sink.preparedLayouts.isNotEmpty()) { "Input never prepared during the held post" }
                    assertFalse(start.isCompleted)
                    assertTrue(sink.inputChanges.none { it is CaptureInputChange.Active })
                    assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                } finally {
                    firstPost.release()
                    worker.awaitSuccessfulCompletion()
                }
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }

                assertEquals(ScreenCaptureStart.Ready, withTimeout(1.seconds) { start.await() })
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(parameters, active.outputInfo.parameters)
                assertEquals(initialStats, harness.session.stats.value)

                requestStopAndDrainSession(harness)

                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val terminalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                assertEquals(initialStats, terminalStats)
                assertEquals(terminal, harness.session.awaitStopped())
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
                assertEquals(0, sink.borrowAttempts)
                assertTrue(sink.borrowed.isEmpty())
                assertEquals(1, sink.closeRequestCount)
                val callback = slot<MediaProjection.Callback>()
                verify(exactly = 1) {
                    platform.projectionPlatform.registerCallback(refEq(platform.projection), capture(callback), any())
                }
                verify(exactly = 1) {
                    platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
                    platform.projectionPlatform.release(refEq(platform.virtualDisplay))
                }
            } finally {
                try {
                    requestStopAndDrainSession(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun acceptedFirstControlTaskAfterStopCanOnlyRetireResources() = runTest {
        val platform = UnopenedCapturePlatform()
        SessionHarness(platform = platform).use { harness ->
            val initialStats = harness.session.stats.value
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.start()
            }

            try {
                val bootstrapWorker = harness.enterNextWorker() ?: error("Accepted bootstrap worker was not retained")
                bootstrapWorker.awaitSuccessfulCompletion()
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                assertEquals(initialStats, harness.session.stats.value)
                platform.verifyNoCaptureOpened()
                assertEquals(0, platform.projectionStopCount())

                harness.session.requestStop()

                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val terminalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(initialStats, terminalStats)
                assertEquals(ScreenCaptureStart.Stopped, start.await())
                platform.verifyNoCaptureOpened()

                check(harness.enterNextControlTask()) { "Accepted first Control work was not retained" }
                val retirement = harness.enterNextWorker() ?: error("Accepted projection retirement was not retained")
                retirement.awaitSuccessfulCompletion()

                assertEquals(terminal, harness.session.state.value)
                assertEquals(terminalStats, harness.session.stats.value)
                assertEquals(0, harness.metricsSubscriptionCount())
                platform.verifyNoCaptureOpened()
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, platform.projectionStopReturnCount())
                assertEquals(terminal, harness.session.awaitStopped())
            } finally {
                try {
                    requestStopAndDrainSession(harness)
                } finally {
                    start.cancelAndJoin()
                }
            }
        }
    }
}
