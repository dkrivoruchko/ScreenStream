package io.screenstream.capture.internal.session

import android.opengl.GLES20
import android.os.Build
import io.mockk.every
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.sink.RecordingRgbaSession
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
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionCaptureFailureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun glOutOfMemoryOnReusedTargetFailsWithoutBorrowing() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        withFrameSession(platform, sink, initial) { harness ->
            val initialOutput = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
            val next = initial.copy(outputSize = OutputSize.TargetSize(4, 4, OutputSize.ContentMode.Stretch))

            // Fail the checked GLES group that allocates the new output on the existing Full target.
            val outOfMemoryReported = AtomicBoolean()
            val newOutputAllocation = AtomicBoolean()
            every { platform.glesPlatform.texImage2D(4, 4) } answers { newOutputAllocation.set(true) }
            every { platform.glesPlatform.getError() } answers {
                if (newOutputAllocation.getAndSet(false)) {
                    outOfMemoryReported.set(true)
                    GLES20.GL_OUT_OF_MEMORY
                } else {
                    GLES20.GL_NO_ERROR
                }
            }
            assertTrue(harness.session.tryUpdate(next))
            check(harness.enterNextControlTask())
            platform.deliverSourceFrame(rgbaSeed = 57)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertTrue(outOfMemoryReported.get(), "The new output allocation did not receive GL_OUT_OF_MEMORY")
            assertSame(ScreenCaptureProblem.ResourceExhausted, failed.problem)
            assertEquals(next, failed.requestedParameters)
            assertEquals(initialOutput, failed.lastOutputInfo)
            assertTrue(sink.submissions.isEmpty())
            assertEquals(0, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
            assertEquals(ScreenCaptureStats.EMPTY, harness.session.stats.value)
            harness.drainAcceptedWork()
            platform.verifyEglContextAndPbufferRetired()
            assertEquals(failed, harness.session.state.value)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun projectionStopWinsOverRequestedStopBeforeTerminalPublication() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        withFrameSession(platform, RecordingRgbaSession(), parameters) { harness ->
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

            platform.deliverProjectionStopped()
            assertEquals(active, harness.session.state.value)
            harness.session.requestStop()
            driveControlAndCaptureUntil(harness) { harness.session.state.value is ScreenCaptureState.Stopped }

            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            assertEquals(parameters, stopped.requestedParameters)
            assertEquals(active.outputInfo, stopped.lastOutputInfo)
            val frozen = harness.session.stats.value

            harness.drainAcceptedWork()
            harness.session.requestStop()
            platform.deliverCapturedContentVisibilityChanged(isVisible = true)
            harness.drainAcceptedWork()
            assertEquals(stopped, harness.session.state.value)
            assertEquals(frozen, harness.session.stats.value)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun staleReadThatInvalidatesCaptureFailsTheLatestRequestAndDiscardsItsLoan() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val initialParameters = ScreenCaptureParameters(
            outputSize = OutputSize.ScaleFactor(1.0),
            frameRate = FrameRate.Auto,
        )
        val staleRevisionParameters = initialParameters.copy(frameRate = FrameRate.MaxFps(15))
        val latestParameters = initialParameters.copy(frameRate = FrameRate.MaxFps(30))
        withFrameSession(platform, sink, initialParameters) { harness ->
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            harness.drainAcceptedWork()
            val latchFailure = IllegalStateException("Injected stale read owner invalidation")
            platform.failNextSourceUpdate(latchFailure)
            platform.deliverSourceFrame(rgbaSeed = 43)
            harness.driveUntil { sink.borrowed.isNotEmpty() }
            val diagnostic = collectTerminalDiagnostic(harness.session)
            try {
                val staleRead = checkNotNull(harness.claimNextCaptureTask())
                val staleLoan = try {
                    assertTrue(harness.session.tryUpdate(staleRevisionParameters))
                    sink.borrowed.single()
                } finally {
                    staleRead.run()
                }
                assertEquals(active, harness.session.state.value)

                assertTrue(harness.session.tryUpdate(latestParameters))
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertSame(latchFailure, withTimeout(1.seconds) { diagnostic.await() }.cause)
                assertEquals(latestParameters, failed.requestedParameters)
                assertEquals(active.outputInfo, failed.lastOutputInfo)
                assertEquals(ScreenCaptureStats.create(0L, null, 0L, 1L), harness.session.stats.value)

                harness.drainAcceptedWork()
                assertSame(staleLoan, sink.discarded.single())
                assertTrue(sink.submissions.isEmpty())
                harness.session.requestStop()
                assertEquals(failed, harness.session.state.value)
            } finally {
                diagnostic.cancel()
            }
        }
    }
}
