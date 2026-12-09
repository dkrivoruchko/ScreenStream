package io.screenstream.capture.internal.session

import android.os.Build
import io.mockk.every
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionProvisionalCaptureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun invalidResizeReportsLeaveTheProvisionalCropPendingUntilAValidResize() = runTest {
        val provisionalMetrics = CaptureMetrics(widthPx = 2, heightPx = 2, densityDpi = 320)
        val parameters = ScreenCaptureParameters(
            crop = CropInsetsPx(left = 2, top = 0, right = 0, bottom = 0),
            outputSize = OutputSize.TargetSize(64, 32, OutputSize.ContentMode.Stretch),
        )
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()

        withConfiguredSession(platform, sink, provisionalMetrics) {
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, session.start(parameters))
                session.state.value
            }
            assertEquals(ScreenCaptureState.Starting, session.state.value)

            driveUntil(platform::initialVirtualDisplayReturned)
            platform.deliverCapturedContentResize(0, 4)
            platform.deliverCapturedContentResize(6, -1)
            platform.deliverSourceFrame(rgbaSeed = 17)
            drainAcceptedWork()

            assertEquals(ScreenCaptureState.Starting, session.state.value)
            assertFalse(start.isCompleted)
            platform.verifyInitialProjectionBoundaries(widthPx = 2, heightPx = 2, densityDpi = 320)
            sink.assertNoInputWork()

            platform.deliverCapturedContentResize(widthPx = 6, heightPx = 4)
            driveUntil { session.state.value is ScreenCaptureState.Active }

            val firstActive = assertIs<ScreenCaptureState.Active>(start.await())
            val outputInfo = firstActive.outputInfo
            assertSame(parameters, firstActive.requestedParameters)
            assertSame(parameters, outputInfo.parameters)
            assertEquals(CaptureGeometry.create(6, 4, 320), outputInfo.captureGeometry)
            assertEquals(ImageRect.create(2, 0, 6, 4), outputInfo.appliedSourceRect)
            assertEquals(ImageSize.create(64, 32), outputInfo.finalImageSize)
            assertNull(firstActive.isCapturedContentVisible)
            platform.verifyAuthoritativeResizeBoundaries(widthPx = 6, heightPx = 4, densityDpi = 320)
            val layout = sink.preparedLayouts.single()
            assertEquals(64, layout.widthPx)
            assertEquals(32, layout.heightPx)
            assertEquals(64 * 32 * 4, layout.byteCount)
            platform.deliverSourceFrame(rgbaSeed = 43)
            drainAcceptedWork()
            val frame = sink.submissions.single()
            assertEquals(outputInfo, frame.revision.outputInfo)
            assertSame(sink.announcedRevision(), frame.revision)
            assertSyntheticRgba(frame.copyPixels(), widthPx = 64, heightPx = 32, seed = 43)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun authoritativeResizeExposesInvalidCropAfterProvisionalOpen() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val parameters = ScreenCaptureParameters(
            crop = CropInsetsPx(left = 2, top = 0, right = 0, bottom = 0),
            outputSize = OutputSize.ScaleFactor(1.0),
        )
        withConfiguredSession(platform, sink, CaptureMetrics(widthPx = 2, heightPx = 2, densityDpi = 320)) {
            val states = CopyOnWriteArrayList<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { states += it }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertFailsWith<ScreenCaptureException> { session.start(parameters) }
            }
            driveUntil(platform::initialVirtualDisplayReturned)
            drainAcceptedWork()
            assertEquals(ScreenCaptureState.Starting, session.state.value)
            assertFalse(start.isCompleted)
            platform.verifyInitialProjectionBoundaries(2, 2, 320)

            platform.deliverCapturedContentResize(widthPx = 2, heightPx = 2)
            assertStartFailure(platform, sink, parameters, states, start, ScreenCaptureProblem.InvalidRequest)
            collector.cancel()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun provisionalOutputAllocationFailureStopsProjectionAndPreservesTheCause() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val openFailure = IllegalStateException("Initial output setup failed")
        every { platform.glesPlatform.texImage2D(any(), any()) } throws openFailure
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(64, 32, OutputSize.ContentMode.Stretch))
        withConfiguredSession(platform, sink, CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)) {
            val states = CopyOnWriteArrayList<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { states += it }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertFailsWith<ScreenCaptureException> { session.start(parameters) }
            }

            val failure = assertStartFailure(platform, sink, parameters, states, start, ScreenCaptureProblem.InternalFailure)
            assertSame(openFailure, failure.cause)
            collector.cancel()
        }
    }

    private suspend fun SessionHarness.assertStartFailure(
        platform: CapturePlatformFixture,
        sink: RecordingRgbaSession,
        parameters: ScreenCaptureParameters,
        states: List<ScreenCaptureState>,
        start: Deferred<ScreenCaptureException>,
        problem: ScreenCaptureProblem,
    ): ScreenCaptureException {
        driveUntil { session.state.value is ScreenCaptureState.Failed }
        val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
        assertEquals(problem, failed.problem)
        assertSame(parameters, failed.requestedParameters)
        assertNull(failed.lastOutputInfo)
        assertTrue(states.contains(ScreenCaptureState.Starting), states.toString())
        assertTrue(states.none { it is ScreenCaptureState.Running }, states.toString())
        val failure = start.await()
        assertEquals(problem, failure.problem)
        drainAcceptedWork()
        sink.assertNoInputWork()
        assertEquals(failed, withTimeout(1.seconds) { session.awaitStopped() })
        assertEquals(1, platform.projectionStopCount())
        assertEquals(1, platform.projectionStopReturnCount())
        return failure
    }

    private fun RecordingRgbaSession.assertNoInputWork() {
        assertTrue(preparations.isEmpty(), "Sink prepared before definitive output")
        assertEquals(0, borrowAttempts)
        assertTrue(submissions.isEmpty())
    }
}
