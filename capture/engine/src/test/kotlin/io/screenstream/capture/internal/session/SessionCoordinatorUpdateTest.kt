package io.screenstream.capture.internal.session

import android.os.Build
import io.mockk.every
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.SourceRegion
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaPreparation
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionCoordinatorUpdateTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val full = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    private val half = full.copy(outputSize = OutputSize.ScaleFactor(0.5))

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun stopBeforeControlDispatchRetainsOnlyTheNewestAcceptedRequest() = runTest {
        val platform = CapturePlatformFixture()
        val configuredOutputSizes = platform.recordConfiguredOutputSizes()
        val sink = RecordingRgbaSession()
        withConfiguredSession(platform, sink) {
            startReadySession(this, full)
            drainAcceptedWork()
            val original = activeState()
            val changes = sink.inputChanges
            val preparedLayouts = sink.preparedLayouts
            val firstUpdate = full.copy(outputSize = OutputSize.ScaleFactor(0.75))
            // Reenter before the outward Control post can deliver the adopting turn.
            runBeforeNextControlPost {
                assertTrue(session.tryUpdate(half))
                session.requestStop()
            }
            assertTrue(session.tryUpdate(firstUpdate))
            assertEquals(original, session.state.value)
            assertFalse(session.tryUpdate(full.copy(outputSize = OutputSize.ScaleFactor(0.25))))
            assertFalse(session.tryRetrySuspended(half))
            drainAcceptedWork()

            val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertSame(half, stopped.requestedParameters)
            assertEquals(original.outputInfo, stopped.lastOutputInfo)
            assertEquals(stopped, withTimeout(1.seconds) { session.awaitStopped() })
            assertEquals(changes, sink.inputChanges)
            assertEquals(preparedLayouts, sink.preparedLayouts)
            // Both pending requests would replace the installed 8 px wide output.
            assertEquals(setOf(ImageSize.create(8, 6)), configuredOutputSizes)
            assertTrue(sink.submissions.isEmpty())
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
        }
    }

    @Test
    fun reentrantUpdatesCompareConsecutiveAdoptionsBeforeTheyReachActive() = runTest {
        val rotated = full.copy(rotation = Rotation.Degrees90)
        val capped = rotated.copy(frameRate = FrameRate.MaxFps(35))
        val sink = RecordingRgbaSession()
        withConfiguredSession(CapturePlatformFixture(), sink) {
            startReadySession(this, full)
            drainAcceptedWork()
            val publications = mutableListOf<Pair<ScreenCaptureParameters, Int>>()
            // Inline reentry supersedes two adoptions before either can reach Active.
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { state ->
                    if (state !is ScreenCaptureState.Reconfiguring) return@collect
                    publications += state.requestedParameters to sink.pauseFlags().size
                    when (state.requestedParameters) {
                        rotated -> assertTrue(session.tryUpdate(capped))
                        capped -> assertTrue(session.tryUpdate(full))
                    }
                }
            }

            assertTrue(session.tryUpdate(rotated))
            drainAcceptedWork()

            assertEquals(listOf(rotated to 0, capped to 1, full to 2), publications)
            assertEquals(
                listOf(
                    PauseFlags(imageContinuityLost = true, frameRateChanged = false),
                    PauseFlags(imageContinuityLost = false, frameRateChanged = true),
                    PauseFlags(imageContinuityLost = true, frameRateChanged = true),
                ),
                sink.pauseFlags(),
            )
            val revisions = sink.inputChanges.filterIsInstance<CaptureInputChange.Active>().map { it.revision }
            assertEquals(listOf(full, full), revisions.map { it.outputInfo.parameters })
            assertEquals(revisions.last().outputInfo, activeState().outputInfo)
            assertEquals(CaptureRevision.Status.Obsolete, revisions.first().status)
            assertEquals(CaptureRevision.Status.Active, revisions.last().status)

            session.requestStop()
            assertEquals(CaptureRevision.Status.Obsolete, revisions.first().status)
            assertEquals(CaptureRevision.Status.Closed, revisions.last().status)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun geometryChangeDuringRateOnlyPauseReportsContinuityLossBeforeFreshOutput() = runTest {
        val platform = CapturePlatformFixture()
        val capped = full.copy(frameRate = FrameRate.MaxFps(30))
        val sink = RecordingRgbaSession(onInputChanged = { change ->
            if (change is CaptureInputChange.Paused && change.frameRateChanged) {
                // Geometry arrives after the old revision was withdrawn, before the next preparation.
                platform.deliverCapturedContentResize(6, 4)
            }
        })
        withConfiguredSession(platform, sink) {
            val start = async(UnconfinedTestDispatcher(testScheduler)) { session.start(full) }
            driveUntil(platform::initialVirtualDisplayReturned)
            platform.deliverCapturedContentResize(8, 6)
            drainAcceptedWork()
            assertEquals(ScreenCaptureStart.Ready, start.await())
            val initial = assertIs<CaptureInputChange.Active>(sink.inputChanges.single()).revision
            assertTrue(session.tryUpdate(capped))
            drainAcceptedWork()
            assertEquals(
                listOf(
                    PauseFlags(imageContinuityLost = false, frameRateChanged = true),
                    PauseFlags(imageContinuityLost = true, frameRateChanged = false),
                ),
                sink.pauseFlags(),
            )
            assertEquals(CaptureRevision.Status.Obsolete, initial.status)
            val current = activeState().outputInfo
            assertSame(capped, current.parameters)
            assertEquals(CaptureGeometry.create(6, 4, 320), current.captureGeometry)
            assertEquals(ImageSize.create(6, 4), current.finalImageSize)
            platform.deliverSourceFrame(29)
            drainAcceptedWork()
            val submitted = sink.submissions.single()
            assertSame(sink.announcedRevision(), submitted.revision)
            assertEquals(current, submitted.revision.outputInfo)
            assertSyntheticRgba(submitted.copyPixels(), 6, 4, 29)
        }
    }

    @Test
    fun reconfiguringPrecedesPauseNotificationOutputResizeAndPreparation() = runTest {
        val platform = CapturePlatformFixture()
        val pauseStates = mutableListOf<ScreenCaptureState>()
        val preparationStates = mutableListOf<ScreenCaptureState>()
        val resizeStates = mutableListOf<ScreenCaptureState>()
        lateinit var observed: ScreenCaptureSession
        every { platform.glesPlatform.texImage2D(4, 3) } answers {
            resizeStates += observed.state.value
        }
        val sink = RecordingRgbaSession(
            prepareInput = { input, lend ->
                preparationStates += observed.state.value
                input.ready(lend)
            },
            onInputChanged = { if (it is CaptureInputChange.Paused) pauseStates += observed.state.value },
        )
        withConfiguredSession(platform, sink) {
            observed = session
            startReadySession(this, full)
            drainAcceptedWork()
            val initial = activeState()
            preparationStates.clear()
            val pause = ScreenCaptureState.Reconfiguring.create(half, initial.outputInfo, initial.isCapturedContentVisible)
            // With no source or Capture work pending, the next post dispatches Apply.
            var stateAtApplyDispatch: ScreenCaptureState? = null
            runBeforeNextCapturePost { stateAtApplyDispatch = session.state.value }
            assertTrue(session.tryUpdate(half))
            drainAcceptedWork()
            assertEquals(pause, stateAtApplyDispatch)
            assertEquals(pause, pauseStates.single())
            assertEquals(pause, resizeStates.single())
            assertEquals(pause, preparationStates.single())

            val current = activeState()
            assertSame(half, current.requestedParameters)
            platform.deliverSourceFrame(35)
            drainAcceptedWork()
            val fresh = sink.submissions.single()
            assertSame(sink.announcedRevision(), fresh.revision)
            assertEquals(current.outputInfo, fresh.revision.outputInfo)
            assertEquals(ImageSize.create(4, 3), fresh.revision.outputInfo.finalImageSize)
            assertSyntheticRgba(fresh.copyPixels(), 4, 3, 35)
        }
    }

    @Test
    fun sourceArrivingWhileEqualSizePreparationIsPendingWaitsForTheNewLender() = runTest {
        val initial = croppedRightHalf()
        val updated = initial.copy(sourceRegion = SourceRegion.RightHalf, crop = CropInsetsPx.ZERO)
        val platform = CapturePlatformFixture()
        var holdPreparation = false
        var finishPreparation: (() -> Unit)? = null
        val lendingPreparations = mutableListOf<RgbaPreparation>()
        val sink = RecordingRgbaSession(
            prepareInput = { input, lend ->
                if (holdPreparation) finishPreparation = { input.ready(lend) } else input.ready(lend)
            },
            borrowInput = { input, lend ->
                lendingPreparations += input
                lend()
            },
        )
        withConfiguredSession(platform, sink) {
            startReadySession(this, initial)
            platform.deliverSourceFrame(23)
            drainAcceptedWork()
            val original = sink.submissions.single()
            assertSame(initial, original.revision.outputInfo.parameters)
            assertSyntheticRgba(original.copyPixels(), 4, 6, 23)
            holdPreparation = true
            try {
                assertTrue(session.tryUpdate(updated))
                assertEquals(CaptureRevision.Status.Obsolete, original.revision.status)
                drainAcceptedWork()
                assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                assertEquals(listOf(PauseFlags(imageContinuityLost = true, frameRateChanged = false)), sink.pauseFlags())
                assertEquals(listOf(original), sink.submissions)
                assertEquals(1, sink.borrowed.size)
                platform.deliverSourceFrame(91)
                drainAcceptedWork()
                assertEquals(1, sink.borrowAttempts)
                assertEquals(listOf(original), sink.submissions)
                assertNotNull(finishPreparation)
            } finally {
                finishPreparation?.invoke()
            }

            drainAcceptedWork()
            val current = activeState()
            assertSame(updated, current.requestedParameters)
            assertEquals(2, sink.submissions.size)
            assertEquals(2, sink.preparations.size)
            assertNotSame(sink.preparations.first(), sink.preparations.last())
            assertEquals(2, lendingPreparations.size)
            assertSame(sink.preparations.first(), lendingPreparations.first())
            assertSame(sink.preparations.last(), lendingPreparations.last())
            val fresh = sink.submissions.last()
            assertSame(sink.announcedRevision(), fresh.revision)
            assertEquals(current.outputInfo, fresh.revision.outputInfo)
            assertEquals(CaptureRevision.Status.Active, fresh.statusAtSubmit)
            assertEquals(CaptureRevision.Status.Obsolete, original.revision.status)
            assertSyntheticRgba(fresh.copyPixels(), 4, 6, 91)
        }
    }

    @Test
    fun stopDuringReconfiguringPublicationSkipsSuccessorInputWork() = runTest {
        val platform = CapturePlatformFixture()
        val configuredOutputSizes = platform.recordConfiguredOutputSizes()
        val sink = RecordingRgbaSession()
        withConfiguredSession(platform, sink) {
            startReadySession(this, full)
            drainAcceptedWork()
            val history = activeState().outputInfo
            val changes = sink.inputChanges
            val preparedLayouts = sink.preparedLayouts
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { state ->
                    if (state is ScreenCaptureState.Reconfiguring) session.requestStop()
                }
            }

            assertTrue(session.tryUpdate(half))
            platform.deliverSourceFrame(45)
            drainAcceptedWork()
            val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertSame(half, stopped.requestedParameters)
            assertEquals(history, stopped.lastOutputInfo)
            assertEquals(changes, sink.inputChanges)
            assertEquals(preparedLayouts, sink.preparedLayouts)
            assertEquals(setOf(ImageSize.create(8, 6)), configuredOutputSizes)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())
            assertEquals(stopped, withTimeout(1.seconds) { session.awaitStopped() })
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
        }
    }

    @Test
    fun updateDuringFirstActivePublicationSettlesStartWithSuccessorOutput() = runTest {
        val platform = CapturePlatformFixture()
        var finishPreparation: (() -> Unit)? = null
        val sink = RecordingRgbaSession(prepareInput = { input, lend ->
            if (input.layout.widthPx == 8) finishPreparation = { input.ready(lend) } else input.ready(lend)
        })
        withConfiguredSession(platform, sink) {
            var admitted = false
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { state ->
                    if (state is ScreenCaptureState.Active && state.requestedParameters == full) {
                        admitted = session.tryUpdate(half)
                    }
                }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler)) { session.start(full) }
            try {
                driveUntil { finishPreparation != null }
                // The initial image is available before the first Active assignment.
                platform.deliverSourceFrame(31)
                drainAcceptedWork()
            } finally {
                finishPreparation?.invoke()
            }
            driveUntil { admitted }
            assertEquals(full, activeState().requestedParameters)
            assertFalse(start.isCompleted)
            assertEquals(0, sink.borrowAttempts)

            driveUntil { start.isCompleted }
            assertEquals(ScreenCaptureStart.Ready, start.await())
            val current = activeState()
            assertSame(half, current.requestedParameters)
            platform.deliverSourceFrame(67)
            drainAcceptedWork()
            val fresh = sink.submissions.single()
            assertSame(sink.announcedRevision(), fresh.revision)
            assertEquals(current.outputInfo, fresh.revision.outputInfo)
            assertSyntheticRgba(fresh.copyPixels(), 4, 3, 67)
        }
    }

    @Test
    fun rejectedUpdateWakeFailsWithTheAdmittedRequest() = runTest {
        assertRejectedWake(retry = false)
    }

    @Test
    fun rejectedRetryWakeFailsWithTheRetainedRequest() = runTest {
        assertRejectedWake(retry = true)
    }

    private suspend fun assertRejectedWake(retry: Boolean) {
        val sink = RecordingRgbaSession()
        withConfiguredSession(CapturePlatformFixture(), sink) {
            startReadySession(this, full)
            drainAcceptedWork()
            val history = activeState().outputInfo
            val request = if (retry) full.copy(crop = CropInsetsPx(8, 0, 0, 0)) else half
            if (retry) {
                assertTrue(session.tryUpdate(request))
                drainAcceptedWork()
                assertIs<ScreenCaptureState.Suspended>(session.state.value)
            }
            val changes = sink.inputChanges
            val preparedLayouts = sink.preparedLayouts
            setNextControlPostOutcome(DispatchOutcome.Reject)
            val admitted = if (retry) session.tryRetrySuspended(request.copy()) else session.tryUpdate(request)
            assertTrue(admitted)
            assertFalse(session.tryUpdate(full))
            assertFalse(session.tryRetrySuspended(request))
            // Let failure win without introducing a competing requested stop.
            drainAcceptedWork()
            val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
            assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertSame(request, failed.requestedParameters)
            assertEquals(history, failed.lastOutputInfo)
            assertEquals(changes, sink.inputChanges)
            assertEquals(preparedLayouts, sink.preparedLayouts)
            assertEquals(failed, withTimeout(1.seconds) { session.awaitStopped() })
        }
    }

    private fun CapturePlatformFixture.recordConfiguredOutputSizes(): Set<ImageSize> {
        val sizes = mutableSetOf<ImageSize>()
        every { glesPlatform.texImage2D(any(), any()) } answers {
            sizes += ImageSize.create(firstArg(), secondArg())
        }
        return sizes
    }
}
