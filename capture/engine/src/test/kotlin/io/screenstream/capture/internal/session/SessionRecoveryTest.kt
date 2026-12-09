package io.screenstream.capture.internal.session

import android.graphics.SurfaceTexture
import android.os.Build
import android.view.Surface
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaPreparation
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionRecoveryTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun glCapacityDenialBlocksFramesUntilOutputSizeIsCorrected() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        withFrameSession(platform, sink, initial) { harness ->
            val initialOutput = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
            val denied = initial.copy(outputSize = OutputSize.TargetSize(4_097, 1, OutputSize.ContentMode.Stretch))

            assertTrue(harness.session.tryUpdate(denied))
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
            val suspended = assertSuspended(harness.session.state.value, ScreenCaptureProblem.ResourceExhausted, denied, initialOutput)
            platform.deliverSourceFrame(31)
            harness.drainAcceptedWork()
            assertEquals(suspended, harness.session.state.value)
            assertEquals(0, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            val corrected = initial.copy(outputSize = OutputSize.TargetSize(4, 4, OutputSize.ContentMode.Stretch))
            assertTrue(harness.session.tryUpdate(corrected))
            harness.driveUntil {
                (harness.session.state.value as? ScreenCaptureState.Active)?.outputInfo?.parameters == corrected
            }
            platform.deliverSourceFrame(41)
            harness.driveUntil { sink.submissions.isNotEmpty() }
            val submitted = sink.submissions.single()
            assertEquals(corrected, submitted.revision.outputInfo.parameters)
            assertSyntheticRgba(submitted.copyPixels(), widthPx = 4, heightPx = 4, seed = 41)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun currentApplyFailureEndsCaptureEvenAfterCleanTargetRollback() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, FULL_SIZE_PARAMETERS) { harness ->
            val session = harness.session
            val history = harness.activeState().outputInfo
            val requested = FULL_SIZE_PARAMETERS.copy(outputSize = OutputSize.ScaleFactor(0.5))
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                val failure = harness.failCandidateBufferSize(platform, requested)
                harness.drainAcceptedWork()
                assertCaptureFailure(session, ScreenCaptureProblem.InternalFailure, requested, history)
                assertSame(failure, withTimeout(1.seconds) { diagnostic.await() }.cause)
                assertEquals(0, sink.borrowAttempts)
                assertTrue(sink.submissions.isEmpty())
                session.assertPublishedShutdown()
            } finally {
                diagnostic.cancel()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun obsoleteApplyFailureKeepsTheOriginalTargetReadableForTheSuccessor() = runTest {
        val platform = CapturePlatformFixture()
        val lenders = mutableListOf<RgbaPreparation>()
        val sink = RecordingRgbaSession(borrowInput = { input, lend ->
            lenders += input
            lend()
        })
        withFrameSession(platform, sink, FULL_SIZE_PARAMETERS) { harness ->
            val session = harness.session
            val original = sink.announcedRevision()
            val initialPreparation = sink.preparations.single()
            val requested = FULL_SIZE_PARAMETERS.copy(outputSize = OutputSize.ScaleFactor(0.5))
            val successor = FULL_SIZE_PARAMETERS.copy(frameRate = FrameRate.MaxFps(30))
            val states = mutableListOf<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { states += it }
            }
            try {
                harness.failCandidateBufferSize(platform, requested)
                assertTrue(session.tryUpdate(successor))
                harness.drainAcceptedWork()
                val active = harness.activeState()
                assertSame(successor, active.requestedParameters)
                assertEquals(ImageSize.create(8, 6), active.outputInfo.finalImageSize)
                assertTrue(states.none { it is ScreenCaptureState.Suspended || it is ScreenCaptureState.Failed }, states.toString())
                val activeRequests = states.filterIsInstance<ScreenCaptureState.Active>().map { it.requestedParameters }
                assertEquals(listOf(FULL_SIZE_PARAMETERS, successor), activeRequests)
                assertEquals(CaptureRevision.Status.Obsolete, original.status)
                platform.verifyNoProjectionTopologyChanges()
                assertSame(platform.initialSurface, platform.attachedTarget().first)
                val replacement = sink.preparations.drop(1).single()
                assertNotSame(initialPreparation, replacement)
                assertSame(replacement, lenders.single())
                val frame = sink.submissions.single()
                assertSame(sink.announcedRevision(), frame.revision)
                assertSubmittedRgba(frame, active.outputInfo, seed = 57)
            } finally {
                collector.cancelAndJoin()
            }
        }
    }

    private fun SessionHarness.failCandidateBufferSize(
        platform: CapturePlatformFixture,
        requested: ScreenCaptureParameters,
    ): IllegalStateException {
        val failure = IllegalStateException("Candidate buffer size failed")
        every { platform.targetPlatform.setDefaultBufferSize(any(), 4, 3) } throws failure
        // Keep a frame available on the installed target while Control dispatches Apply instead of a read.
        platform.deliverSourceFrame(57)
        assertTrue(session.tryUpdate(requested))
        check(enterNextControlTask())
        check(enterNextCaptureTask())

        // Capture has rolled back the candidate. Leave its result queued for Control.
        val candidate = slot<SurfaceTexture>()
        verify(exactly = 1) { platform.targetPlatform.setDefaultBufferSize(capture(candidate), 4, 3) }
        assertNotSame(platform.initialSurfaceTexture, candidate.captured)
        verify(exactly = 1) { platform.targetPlatform.releaseSurfaceTexture(refEq(candidate.captured)) }
        assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
        return failure
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun invalidCropWithholdsPendingStatsUntilCaptureRecovers() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val invalidParameters = initialParameters.copy(
            crop = CropInsetsPx(left = 8, top = 0, right = 0, bottom = 0),
        )
        withFrameSession(platform, sink, initialParameters) { harness ->
            val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            val publishedBeforeFrame = harness.session.stats.value
            assertEquals(ScreenCaptureStats.EMPTY, publishedBeforeFrame)
            val readbackNanos = 123L
            platform.runOnceDuringNextReadback { harness.clock.setDefaultNanos(readbackNanos) }
            platform.deliverSourceFrame(rgbaSeed = 31)
            harness.driveUntil { sink.submissions.size == 1 }
            assertSyntheticRgba(sink.submissions.single().copyPixels(), widthPx = 8, heightPx = 6, seed = 31)
            assertEquals(publishedBeforeFrame, harness.session.stats.value)

            assertTrue(harness.session.tryUpdate(invalidParameters))
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
            assertSuspended(
                state = harness.session.state.value,
                expectedProblem = ScreenCaptureProblem.InvalidRequest,
                expectedRequested = invalidParameters,
                expectedLastOutputInfo = initialActive.outputInfo,
            )

            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverCapturedContentVisibilityChanged(isVisible = true)
            harness.driveUntil {
                (harness.session.state.value as? ScreenCaptureState.Suspended)?.isCapturedContentVisible == true
            }
            assertEquals(publishedBeforeFrame, harness.session.stats.value)

            assertTrue(harness.session.tryUpdate(initialParameters))
            harness.driveUntil {
                val state = harness.session.state.value
                state is ScreenCaptureState.Active &&
                        state.outputInfo.parameters == initialParameters &&
                        harness.session.stats.value.capturedFrameCount == 1L
            }

            val recovered = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(initialParameters, recovered.requestedParameters)
            assertEquals(initialParameters, recovered.outputInfo.parameters)
            assertEquals(ScreenCaptureStats.create(1L, readbackNanos.nanoseconds, 0L, 0L), harness.session.stats.value)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun metricsRecoveryResumesFramesButSourceFailureEndsTheRun() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        withFrameSession(platform, sink, parameters) { harness ->
            val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

            harness.emitMetrics(null)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
            assertSuspended(
                state = harness.session.state.value,
                expectedProblem = ScreenCaptureProblem.CaptureUnavailable,
                expectedRequested = parameters,
                expectedLastOutputInfo = initialActive.outputInfo,
            )

            harness.emitMetrics(CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320))
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
            val recovered = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(parameters, recovered.requestedParameters)
            assertEquals(initialActive.outputInfo, recovered.outputInfo)

            assertTrue(sink.submissions.isEmpty())
            platform.deliverSourceFrame(rgbaSeed = 53)
            harness.driveUntil { sink.submissions.size == 1 }
            assertEquals(recovered.outputInfo, sink.submissions.single().revision.outputInfo)
            assertSyntheticRgba(sink.submissions.single().copyPixels(), widthPx = 8, heightPx = 6, seed = 53)

            harness.failMetrics(IllegalStateException("Injected metrics-source failure"))
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(parameters, failed.requestedParameters)
            assertEquals(recovered.outputInfo, failed.lastOutputInfo)

            harness.drainAcceptedWork()
            harness.session.requestStop()
            assertEquals(failed, harness.session.state.value)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun onlyExplicitRetryReattemptsTheRetainedDownscaleAfterAllocationDenial() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val initialParameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val downscaledParameters = initialParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
        withFrameSession(platform, sink, initialParameters) { harness ->
            val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            platform.failNextReplacementSurfaceTextureCreation(
                Surface.OutOfResourcesException("Injected replacement SurfaceTexture allocation denial"),
            )

            assertTrue(harness.session.tryUpdate(downscaledParameters))
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
            harness.drainAcceptedWork()
            val suspended = assertSuspended(
                state = harness.session.state.value,
                expectedProblem = ScreenCaptureProblem.ResourceExhausted,
                expectedRequested = downscaledParameters,
                expectedLastOutputInfo = initialActive.outputInfo,
            )
            assertSame(downscaledParameters, suspended.requestedParameters)
            platform.verifyNoProjectionTopologyChanges()

            harness.drainAcceptedWork()
            assertEquals(suspended, harness.session.state.value)
            platform.deliverSourceFrame(rgbaSeed = 37)
            harness.drainAcceptedWork()
            assertEquals(0, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            platform.failNextReplacementSurfaceTextureCreation(
                Surface.OutOfResourcesException("Injected repeated replacement SurfaceTexture allocation denial"),
            )
            assertTrue(harness.session.tryUpdate(downscaledParameters.copy()))
            assertFalse(harness.session.tryRetrySuspended(downscaledParameters.copy(frameRate = FrameRate.MaxFps(15))))
            harness.drainAcceptedWork()
            assertEquals(suspended, harness.session.state.value)
            assertTrue(harness.session.tryRetrySuspended(downscaledParameters.copy()))
            assertFalse(harness.session.tryRetrySuspended(downscaledParameters.copy()))
            harness.drainAcceptedWork()
            val renewedSuspension = assertIs<ScreenCaptureState.Suspended>(harness.session.state.value)
            assertEquals(suspended, renewedSuspension)
            assertSame(downscaledParameters, renewedSuspension.requestedParameters)

            harness.drainAcceptedWork()
            // A second reevaluation would have consumed the one-shot denial and recovered.
            assertEquals(renewedSuspension, harness.session.state.value)
            platform.verifyNoProjectionTopologyChanges()

            assertTrue(harness.session.tryRetrySuspended(downscaledParameters.copy()))
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
            val recovered = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertSame(downscaledParameters, recovered.requestedParameters)
            assertSame(downscaledParameters, recovered.outputInfo.parameters)
            assertEquals(4, recovered.outputInfo.finalImageSize.widthPx)
            assertEquals(3, recovered.outputInfo.finalImageSize.heightPx)

            val inputChangesAtRecovery = sink.inputChanges.toList()
            val observedStates = CopyOnWriteArrayList<ScreenCaptureState>()
            val collector = launch(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                harness.session.state.collect { observedStates += it }
            }
            try {
                assertFalse(harness.session.tryRetrySuspended(downscaledParameters.copy()))
                assertTrue(harness.session.tryUpdate(downscaledParameters.copy()))
                harness.drainAcceptedWork()
                assertEquals(listOf(recovered), observedStates.toList())
                assertEquals(recovered, harness.session.state.value)
                assertEquals(inputChangesAtRecovery, sink.inputChanges.toList())
            } finally {
                collector.cancelAndJoin()
            }

            platform.deliverSourceFrame(rgbaSeed = 61)
            harness.driveUntil { sink.submissions.size == 1 }
            val submitted = sink.submissions.single()
            assertSame(downscaledParameters, submitted.revision.outputInfo.parameters)
            assertSyntheticRgba(submitted.copyPixels(), widthPx = 4, heightPx = 3, seed = 61)
        }
    }

    private fun assertSuspended(
        state: ScreenCaptureState,
        expectedProblem: ScreenCaptureProblem,
        expectedRequested: ScreenCaptureParameters,
        expectedLastOutputInfo: CaptureOutputInfo,
    ): ScreenCaptureState.Suspended {
        val suspended = assertIs<ScreenCaptureState.Suspended>(state)
        assertSame(expectedProblem, suspended.problem)
        assertEquals(expectedRequested, suspended.requestedParameters)
        assertEquals(expectedLastOutputInfo, suspended.lastOutputInfo)
        return suspended
    }
}
