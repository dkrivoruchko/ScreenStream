package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ColorMode
import io.screenstream.capture.FrameRate
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.metrics.ControllableMetricsSource
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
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

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class SessionMetricsRecoveryTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    private val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)

    @Test
    fun completionAfterActivationFreezesGeometryAcrossParameterUpdates() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val active = startWithMetrics(harness, source)

            source.complete()
            harness.driveUntil { source.handleCloseCount() == 1 }
            harness.drainAcceptedWork()

            source.emit(CaptureMetrics(20, 10, 160))
            val changed = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
            assertTrue(harness.session.tryUpdate(changed))
            harness.driveUntil {
                (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == changed
            }

            val reconfigured = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertSame(changed, reconfigured.requestedParameters)
            assertEquals(active.outputInfo.captureGeometry, reconfigured.outputInfo.captureGeometry)
            assertEquals(4, reconfigured.outputInfo.finalImageSize.widthPx)
            assertEquals(3, reconfigured.outputInfo.finalImageSize.heightPx)
            assertEquals(1, source.handleCloseCount())
            assertEquals(1, source.handleCloseReturnCount())
        }
    }

    @Test
    fun completionDuringAnOutageKeepsTheLastOutputSuspended() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val active = startWithMetrics(harness, source)

            source.emit(null)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Suspended }
            val suspended = assertIs<ScreenCaptureState.Suspended>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.CaptureUnavailable, suspended.problem)
            assertSame(parameters, suspended.requestedParameters)
            assertEquals(active.outputInfo, suspended.lastOutputInfo)

            source.complete()
            harness.driveUntil { source.handleCloseCount() == 1 }
            harness.drainAcceptedWork()

            source.emit(metrics)
            harness.drainAcceptedWork()
            assertEquals(suspended, harness.session.state.value)
            assertEquals(1, source.handleCloseCount())
            assertEquals(1, source.handleCloseReturnCount())
        }
    }

    @Test
    fun updateDuringMetricsLossPublishesSuspensionWithTheLatestRequest() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val requested = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5), frameRate = FrameRate.MaxFps(10))
        val observedStates = mutableListOf<ScreenCaptureState>()
        var stateCountBeforeUpdate: Int? = null
        lateinit var session: ScreenCaptureSession
        var pauseCountBeforeUpdate: Int? = null
        val pauses = mutableListOf<Pair<CaptureInputChange.Paused, ScreenCaptureState>>()
        val sink = RecordingRgbaSession(onInputChanged = { change ->
            if (change is CaptureInputChange.Paused) pauses += change to session.state.value
        })

        CoordinatorMetricsHarness(
            source,
            platform,
            Build.VERSION_CODES.N,
            afterMetricsSuspensionPrepared = {
                stateCountBeforeUpdate = observedStates.size
                pauseCountBeforeUpdate = pauses.size
                check(session.tryUpdate(requested))
            },
            sinkSession = sink,
        ).use { harness ->
            session = harness.session
            startWithMetrics(harness, source)
            harness.drainAcceptedWork()
            val lastApplied = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo

            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { observedStates.add(it) }
            }

            source.emit(null)
            // Drive Control from the test body and let the request settle before sending any further Metrics.
            harness.drainAcceptedWork()
            // Metrics loss may already have published Reconfiguring for the old request before the hook.
            val statesAfterUpdate = observedStates.drop(checkNotNull(stateCountBeforeUpdate))
            val suspended = assertIs<ScreenCaptureState.Suspended>(statesAfterUpdate.firstOrNull())
            assertSame(ScreenCaptureProblem.CaptureUnavailable, suspended.problem)
            assertSame(requested, suspended.requestedParameters)
            assertEquals(lastApplied, suspended.lastOutputInfo)
            assertEquals(suspended, session.state.value)
            assertFalse(
                statesAfterUpdate.any { it is ScreenCaptureState.Reconfiguring && it.requestedParameters == requested },
            )

            val pausesBeforeUpdate = pauses.take(checkNotNull(pauseCountBeforeUpdate))
            val priorReconfiguration = observedStates.take(checkNotNull(stateCountBeforeUpdate))
                .filterIsInstance<ScreenCaptureState.Reconfiguring>().lastOrNull()
            if (pausesBeforeUpdate.isNotEmpty() || priorReconfiguration != null) {
                val (earlierChange, earlierState) = pausesBeforeUpdate.single()
                assertTrue(earlierChange.imageContinuityLost)
                assertFalse(earlierChange.frameRateChanged)
                val reconfiguring = assertIs<ScreenCaptureState.Reconfiguring>(earlierState)
                assertEquals(parameters, reconfiguring.requestedParameters)
                assertEquals(lastApplied, reconfiguring.lastOutputInfo)
                if (priorReconfiguration != null) assertEquals(priorReconfiguration, reconfiguring)
            }
            val (change, stateAtNotification) = pauses.drop(checkNotNull(pauseCountBeforeUpdate)).single()
            assertTrue(change.imageContinuityLost)
            assertTrue(change.frameRateChanged)
            assertEquals(suspended, stateAtNotification)

            source.emit(metrics)
            harness.driveUntil { session.state.value is ScreenCaptureState.Active }
            val recovered = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertSame(requested, recovered.requestedParameters)
            assertEquals(ImageSize.create(4, 3), recovered.outputInfo.finalImageSize)
            platform.deliverSourceFrame(rgbaSeed = 53)
            harness.drainAcceptedWork()
            val frame = sink.submissions.single()
            assertSame(requested, frame.revision.outputInfo.parameters)
            assertEquals(recovered.outputInfo, frame.revision.outputInfo)
            assertSame(sink.borrowed.single(), frame.loan)
            assertEquals(CaptureRevision.Status.Active, frame.statusAtSubmit)
            assertSyntheticRgba(frame.copyPixels(), 4, 3, 53)
        }
    }

    @Test
    fun closeExceptionAfterActivationFailsSessionAndRetainsLastOutput() = runTest {
        val closeFailure = IllegalStateException("expected Metrics close failure")
        val source = ControllableMetricsSource { throw closeFailure }
        val platform = CapturePlatformFixture()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.N).use { harness ->
            val active = startWithMetrics(harness, source)

            source.complete()
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertSame(parameters, failed.requestedParameters)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            harness.drainAcceptedWork()
            assertEquals(failed, harness.session.awaitStopped())
            assertEquals(0, source.handleCloseReturnCount())
            assertEquals(1, source.handleCloseCount())
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun outageDefersTheLatestResizeAndRequestUntilDensityReturns() = runTest {
        val source = ControllableMetricsSource()
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, sinkSession = sink).use { harness ->
            val session = harness.session
            val start = async(UnconfinedTestDispatcher(testScheduler)) { session.start(parameters) }
            harness.driveUntil(source::isSubscribed)
            source.emit(metrics)
            harness.driveUntil(platform::initialVirtualDisplayReturned)
            platform.deliverCapturedContentResize(8, 6)
            harness.driveUntil { start.isCompleted }
            assertEquals(ScreenCaptureStart.Ready, start.await())
            val applied = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo

            source.emit(null)
            harness.drainAcceptedWork()
            val firstPause = assertIs<ScreenCaptureState.Suspended>(session.state.value)
            assertEquals(ScreenCaptureProblem.CaptureUnavailable, firstPause.problem)
            val states = mutableListOf<ScreenCaptureState>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { states += it }
            }

            platform.deliverCapturedContentResize(6, 4)
            harness.drainAcceptedWork()
            assertEquals(listOf<ScreenCaptureState>(firstPause), states)
            platform.deliverCapturedContentVisibilityChanged(true)
            platform.deliverSourceFrame(rgbaSeed = 71)
            harness.drainAcceptedWork()
            val visiblePause = assertIs<ScreenCaptureState.Suspended>(session.state.value)
            assertEquals(ScreenCaptureProblem.CaptureUnavailable, visiblePause.problem)
            assertSame(parameters, visiblePause.requestedParameters)
            assertEquals(applied, visiblePause.lastOutputInfo)
            assertEquals(true, visiblePause.isCapturedContentVisible)
            assertEquals(listOf<ScreenCaptureState>(firstPause, visiblePause), states)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            val previousChangeCount = sink.inputChanges.size
            assertTrue(session.tryUpdate(parameters.copy()))
            harness.drainAcceptedWork()
            assertEquals(visiblePause, session.state.value)
            assertSame(parameters, assertIs<ScreenCaptureState.Suspended>(session.state.value).requestedParameters)
            assertTrue(sink.inputChanges.drop(previousChangeCount).isEmpty())

            assertTrue(session.tryRetrySuspended(parameters.copy()))
            assertFalse(session.tryRetrySuspended(parameters.copy()))
            harness.drainAcceptedWork()
            val retryPause = assertIs<CaptureInputChange.Paused>(sink.inputChanges.drop(previousChangeCount).single())
            assertFalse(retryPause.imageContinuityLost)
            assertFalse(retryPause.frameRateChanged)
            assertSame(parameters, assertIs<ScreenCaptureState.Suspended>(session.state.value).requestedParameters)

            val changed = parameters.copy(colorMode = ColorMode.Grayscale)
            assertTrue(session.tryUpdate(changed))
            harness.drainAcceptedWork()
            val changedPause = assertIs<ScreenCaptureState.Suspended>(session.state.value)
            assertSame(changed, changedPause.requestedParameters)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())

            source.emit(CaptureMetrics(20, 10, 480))
            harness.drainAcceptedWork()
            val recovered = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertSame(changed, recovered.requestedParameters)
            assertEquals(CaptureGeometry.create(6, 4, 480), recovered.outputInfo.captureGeometry)
            platform.deliverSourceFrame(rgbaSeed = 79)
            harness.drainAcceptedWork()
            assertEquals(recovered, states.last())
            assertTrue(states.dropLast(1).all {
                it is ScreenCaptureState.Suspended && it.problem == ScreenCaptureProblem.CaptureUnavailable &&
                        it.lastOutputInfo == applied
            })
            val frame = sink.submissions.single()
            assertSame(changed, frame.revision.outputInfo.parameters)
            assertEquals(recovered.outputInfo, frame.revision.outputInfo)
            assertSame(sink.borrowed.single(), frame.loan)
            assertEquals(CaptureRevision.Status.Active, frame.statusAtSubmit)
            assertSyntheticRgba(frame.copyPixels(), 6, 4, 79)
        }
    }

    private suspend fun TestScope.startWithMetrics(
        harness: CoordinatorMetricsHarness,
        source: ControllableMetricsSource,
    ): ScreenCaptureState.Active {
        val start = async(UnconfinedTestDispatcher(testScheduler)) {
            assertEquals(ScreenCaptureStart.Ready, harness.session.start(parameters))
            harness.session.state.value
        }
        harness.driveUntil(source::isSubscribed)
        source.emit(metrics)
        harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
        val active = assertIs<ScreenCaptureState.Active>(start.await())
        assertSame(parameters, active.requestedParameters)
        assertEquals(CaptureGeometry.create(8, 6, 320), active.outputInfo.captureGeometry)
        return active
    }
}
