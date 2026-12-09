package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.metrics.ControllableMetricsSource
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class SessionMetricsStartupFailureTest {
    private val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

    @Test
    fun metricsFailureBeforeFirstUsableSampleFailsStartup() = runTest {
        val source = ControllableMetricsSource()
        val platform = UnopenedCapturePlatform()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val start = expectStartupFailure(harness)
            harness.driveUntil(source::isSubscribed)

            val cause = AssertionError("Metrics source reported a failure value")
            source.fail(cause)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
            harness.driveUntil { source.handleCloseCount() == 1 }

            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            val startFailure = start.await()
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertSame(parameters, failed.requestedParameters)
            assertNull(failed.lastOutputInfo)
            assertSame(ScreenCaptureProblem.InternalFailure, startFailure.problem)
            assertSame(cause, startFailure.cause)
            assertEquals(1, source.handleCloseCount())
            assertEquals(1, source.handleCloseReturnCount())
            harness.drainAcceptedWork()
            assertEquals(failed, harness.session.awaitStopped())
        }
        platform.assertStoppedWithoutCapture()
    }

    @Test
    fun completionWithUnavailableMetricsFailsStartBeforeHandleCloseReturns() = runTest {
        val closeEntered = CountDownLatch(1)
        val allowCloseReturn = CountDownLatch(1)
        val source = ControllableMetricsSource {
            closeEntered.countDown()
            assertTrue(allowCloseReturn.await(5L, TimeUnit.SECONDS), "Metrics close was not released")
        }
        val platform = UnopenedCapturePlatform()
        var closeTask: ControlledNonInlineDispatcher.TaskHandle? = null

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            try {
                val start = expectStartupFailure(harness)
                harness.driveUntil(source::isSubscribed)

                source.complete()
                harness.processMetricsNotification()
                closeTask = harness.enterNextWorker()
                assertTrue(closeEntered.await(5L, TimeUnit.SECONDS))
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertTrue(start.isCompleted)
                val startFailure = start.await()
                assertSame(ScreenCaptureProblem.CaptureUnavailable, failed.problem)
                assertSame(parameters, failed.requestedParameters)
                assertNull(failed.lastOutputInfo)
                assertSame(ScreenCaptureProblem.CaptureUnavailable, startFailure.problem)
                assertNull(startFailure.cause)
                assertEquals(1, source.handleCloseCount())
                assertEquals(0, source.handleCloseReturnCount())
            } finally {
                allowCloseReturn.countDown()
                closeTask?.awaitSuccessfulCompletion()
            }
        }
        assertEquals(1, source.handleCloseCount())
        assertEquals(1, source.handleCloseReturnCount())
        platform.assertStoppedWithoutCapture()
    }

    @Test
    fun closeFailureBeforeCompletionIsObservedFailsStartWithItsCause() = runTest {
        val closeFailure = IllegalStateException("close before completion is observed")
        val source = ControllableMetricsSource { throw closeFailure }
        val platform = UnopenedCapturePlatform()
        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val start = expectStartupFailure(harness)
            harness.driveUntil(source::isSubscribed)
            source.complete()
            // Leave Control queued until the attachment has notified it and attempted the close.
            harness.enterNextWorker().awaitSuccessfulCompletion()
            harness.enterNextWorker().awaitSuccessfulCompletion()
            assertEquals(1, source.handleCloseCount())
            assertEquals(0, source.handleCloseReturnCount())
            assertFalse(start.isCompleted)

            harness.drainAcceptedWork()
            val failure = start.await()
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(closeFailure, failure.cause)
            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertSame(parameters, failed.requestedParameters)
            assertNull(failed.lastOutputInfo)
            assertEquals(failed, harness.session.awaitStopped())
            assertEquals(1, source.handleCloseCount())
        }
        platform.assertStoppedWithoutCapture()
    }

    @Test
    fun closeFailureAfterUnavailableCompletionCannotReplaceTheStartupProblem() = runTest {
        val closeFailure = IllegalStateException("close after completion is observed")
        val source = ControllableMetricsSource { throw closeFailure }
        val platform = UnopenedCapturePlatform()
        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val start = expectStartupFailure(harness)
            harness.driveUntil(source::isSubscribed)
            source.complete()
            harness.processMetricsNotification()
            assertEquals(0, source.handleCloseCount())
            harness.drainAcceptedWork()

            val failure = start.await()
            assertSame(ScreenCaptureProblem.CaptureUnavailable, failure.problem)
            assertNull(failure.cause)
            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.CaptureUnavailable, failed.problem)
            assertSame(parameters, failed.requestedParameters)
            assertNull(failed.lastOutputInfo)
            assertEquals(failed, harness.session.awaitStopped())
            assertEquals(1, source.handleCloseCount())
            assertEquals(0, source.handleCloseReturnCount())
        }
        platform.assertStoppedWithoutCapture()
    }

    private fun UnopenedCapturePlatform.assertStoppedWithoutCapture() {
        verifyNoCaptureOpened()
        assertEquals(1, projectionStopCount())
        assertEquals(1, projectionStopReturnCount())
    }

    private fun TestScope.expectStartupFailure(harness: CoordinatorMetricsHarness) =
        async(UnconfinedTestDispatcher(testScheduler)) {
            assertFailsWith<ScreenCaptureException> { harness.session.start(parameters) }
        }
}
