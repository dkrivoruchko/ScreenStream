package io.screenstream.capture.internal.session

import android.os.Build
import io.mockk.verify
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.ImageRect
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.metrics.ControllableMetricsSource
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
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
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionCoordinatorGeometryTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun startReturnsWithActiveGeometryBeforeTheFirstSourceFrame() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

        withConfiguredSession(platform, sink, metrics) {
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, session.start(parameters))
                session.state.value
            }

            assertEquals(ScreenCaptureState.Starting, session.state.value)
            assertFalse(start.isCompleted)

            driveUntil { session.state.value is ScreenCaptureState.Active }
            val stateAtStartReturn = start.await()

            val active = assertIs<ScreenCaptureState.Active>(stateAtStartReturn)
            val outputInfo = active.outputInfo
            assertEquals(parameters, outputInfo.parameters)
            assertEquals(CaptureGeometry.create(8, 6, 320), outputInfo.captureGeometry)
            assertEquals(ImageRect.create(0, 0, 8, 6), outputInfo.appliedSourceRect)
            assertEquals(ImageSize.create(8, 6), outputInfo.finalImageSize)
            assertNull(active.isCapturedContentVisible)

            assertTrue(sink.submissions.isEmpty())
            platform.verifyInitialProjectionBoundaries(widthPx = 8, heightPx = 6, densityDpi = 320)
            platform.deliverSourceFrame(rgbaSeed = 31)
            drainAcceptedWork()
            val submitted = sink.submissions.single()
            assertSame(sink.announcedRevision(), submitted.revision)
            assertSame(sink.borrowed.single(), submitted.loan)
            assertEquals(outputInfo, submitted.revision.outputInfo)
            assertSyntheticRgba(submitted.copyPixels(), widthPx = 8, heightPx = 6, seed = 31)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun projectionResizeSuppliesDimensionsWhileMetricsStillSupplyDensity() = runTest {
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val platform = CapturePlatformFixture()
        val source = ControllableMetricsSource()
        val sink = RecordingRgbaSession()

        CoordinatorMetricsHarness(source, platform, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, sinkSession = sink).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, harness.session.start(parameters))
                harness.session.state.value
            }
            harness.driveUntil(source::isSubscribed)
            source.emit(CaptureMetrics(8, 6, 240))
            harness.driveUntil(platform::initialVirtualDisplayReturned)
            harness.drainAcceptedWork()
            // With Open settled, a new positive estimate still cannot establish captured dimensions.
            source.emit(CaptureMetrics(9, 5, 320))
            harness.drainAcceptedWork()
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(start.isCompleted)
            assertTrue(sink.preparations.isEmpty())
            platform.verifyInitialProjectionBoundaries(8, 6, 240)
            platform.verifyNoProjectionTopologyChanges()

            platform.deliverCapturedContentResize(6, 4)
            harness.driveUntil { start.isCompleted }
            val first = assertIs<ScreenCaptureState.Active>(start.await())
            assertEquals(CaptureGeometry.create(6, 4, 320), first.outputInfo.captureGeometry)
            assertEquals(ImageRect.create(0, 0, 6, 4), first.outputInfo.appliedSourceRect)
            assertEquals(ImageSize.create(6, 4), first.outputInfo.finalImageSize)
            assertEquals(parameters, first.outputInfo.parameters)
            harness.drainAcceptedWork()

            val states = mutableListOf<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect { states += it }
            }
            val revision = sink.announcedRevision()
            val notifications = sink.inputChanges
            val preparations = sink.preparations
            for ((seed, stimulus) in listOf(
                47 to { platform.deliverCapturedContentResize(6, 4) },
                53 to { source.emit(CaptureMetrics(10, 7, 320)) },
            )) {
                stimulus()
                harness.drainAcceptedWork()
                assertEquals(listOf<ScreenCaptureState>(first), states)
                assertEquals(notifications, sink.inputChanges)
                assertEquals(preparations, sink.preparations)

                val beforeFrame = sink.submissions.size
                platform.deliverSourceFrame(seed)
                harness.drainAcceptedWork()
                val frame = sink.submissions.drop(beforeFrame).single()
                assertSame(revision, frame.revision)
                assertEquals(first.outputInfo, frame.revision.outputInfo)
                assertSyntheticRgba(frame.copyPixels(), widthPx = 6, heightPx = 4, seed = seed)
            }
            platform.verifyAuthoritativeResizeBoundaries(6, 4, 320)

            source.emit(CaptureMetrics(10, 7, 480))
            harness.drainAcceptedWork()
            val densityUpdated = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(CaptureGeometry.create(6, 4, 480), densityUpdated.outputInfo.captureGeometry)
            assertEquals(CaptureRevision.Status.Obsolete, revision.status)
            assertFalse(first.outputInfo.hasSameImageConfigurationAs(densityUpdated.outputInfo))
            verify { platform.projectionPlatform.resize(refEq(platform.virtualDisplay), 6, 4, 480) }
            platform.verifyInitialProjectionBoundaries(8, 6, 240)

            val beforeFrame = sink.submissions.size
            platform.deliverSourceFrame(rgbaSeed = 59)
            harness.drainAcceptedWork()
            val frame = sink.submissions.drop(beforeFrame).single()
            assertSame(sink.announcedRevision(), frame.revision)
            assertEquals(densityUpdated.outputInfo, frame.revision.outputInfo)
            assertSyntheticRgba(frame.copyPixels(), widthPx = 6, heightPx = 4, seed = 59)
            collector.cancel()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun visibilityChangesRepublishActiveWithoutReplacingTheTargetOrSinkRevision() = runTest {
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()

        withConfiguredSession(platform, sink, metrics) {
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, session.start(parameters))
                session.state.value
            }

            driveUntil(platform::initialVirtualDisplayReturned)
            platform.deliverCapturedContentResize(widthPx = 8, heightPx = 6)
            driveUntil { session.state.value is ScreenCaptureState.Active }
            val initialActive = assertIs<ScreenCaptureState.Active>(start.await())
            val initialStats = session.stats.value
            drainAcceptedWork()
            val revision = sink.announcedRevision()
            val notifications = sink.inputChanges
            val states = mutableListOf<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { states += it }
            }

            val preparations = sink.preparations
            val expectedStates = mutableListOf<ScreenCaptureState>(initialActive)
            for (visible in listOf(true, false)) {
                platform.deliverCapturedContentVisibilityChanged(isVisible = visible)
                drainAcceptedWork()
                val expected = ScreenCaptureState.Active.create(initialActive.outputInfo, visible)
                expectedStates += expected
                val actual = activeState()
                assertEquals(visible, actual.isCapturedContentVisible)
                assertEquals(initialActive.outputInfo, actual.outputInfo)
                assertEquals(initialActive.requestedParameters, actual.requestedParameters)
                assertEquals(initialStats, session.stats.value)
                assertEquals(expectedStates, states)
                assertEquals(notifications, sink.inputChanges)
                assertEquals(preparations, sink.preparations)
                assertEquals(CaptureRevision.Status.Active, revision.status)
            }

            platform.deliverSourceFrame(rgbaSeed = 51)
            drainAcceptedWork()
            val submitted = sink.submissions.single()
            assertEquals(expectedStates, states)
            assertEquals(notifications, sink.inputChanges)
            assertSame(revision, submitted.revision)
            assertEquals(CaptureRevision.Status.Active, submitted.statusAtSubmit)
            assertEquals(initialActive.outputInfo, submitted.revision.outputInfo)
            assertSyntheticRgba(submitted.copyPixels(), 8, 6, 51)

            platform.verifyNoProjectionTopologyChanges()
            platform.verifyInitialProjectionBoundaries(widthPx = 8, heightPx = 6, densityDpi = 320)
            collector.cancel()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.TIRAMISU])
    fun metricsAndNewestPendingRequestReachOneActiveOutputBeforeApi34() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val initial = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(6, 4, OutputSize.ContentMode.Stretch))
        val first = initial.copy(outputSize = OutputSize.TargetSize(5, 3, OutputSize.ContentMode.Stretch))
        val newest = initial.copy(
            crop = CropInsetsPx(left = 1, top = 0, right = 0, bottom = 0),
            outputSize = OutputSize.TargetSize(4, 3, OutputSize.ContentMode.Stretch),
        )
        val source = ControllableMetricsSource()
        CoordinatorMetricsHarness(source, platform, Build.VERSION.SDK_INT, sinkSession = sink).use { harness ->
            val start = async { assertEquals(ScreenCaptureStart.Ready, harness.session.start(initial)) }
            testScheduler.runCurrent()
            harness.driveUntil(source::isSubscribed)
            source.emit(CaptureMetrics(8, 6, 320))
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
            start.await()
            val activeStates = mutableListOf<ScreenCaptureState.Active>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect { if (it is ScreenCaptureState.Active) activeStates += it }
            }

            val original = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertTrue(harness.session.tryUpdate(first))
            assertTrue(harness.session.tryUpdate(newest))
            source.emit(CaptureMetrics(10, 7, 480))
            harness.drainAcceptedWork()

            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(listOf(original, active), activeStates)
            assertSame(newest, active.requestedParameters)
            assertEquals(CaptureGeometry.create(10, 7, 480), active.outputInfo.captureGeometry)
            assertEquals(ImageRect.create(1, 0, 10, 7), active.outputInfo.appliedSourceRect)
            assertEquals(ImageSize.create(4, 3), active.outputInfo.finalImageSize)
            platform.deliverSourceFrame(rgbaSeed = 61)
            harness.drainAcceptedWork()
            val frame = sink.submissions.single()
            assertSame(newest, frame.revision.outputInfo.parameters)
            assertSame(sink.announcedRevision(), frame.revision)
            assertEquals(active.outputInfo, frame.revision.outputInfo)
            assertSyntheticRgba(frame.copyPixels(), widthPx = 4, heightPx = 3, seed = 61)
            collector.cancel()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun callbacksDuringDisplayCreationSupplyTheLatestSizeAndVisibilityAtFirstActive() = runTest {
        val platform = CapturePlatformFixture().apply {
            onInitialDisplayCreation = {
                deliverCapturedContentResize(10, 8)
                deliverCapturedContentVisibilityChanged(true)
                deliverCapturedContentResize(6, 4)
                deliverCapturedContentVisibilityChanged(false)
            }
        }
        val sink = RecordingRgbaSession()
        val metrics = ControllableMetricsSource()
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        CoordinatorMetricsHarness(metrics, platform, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, sinkSession = sink).use { harness ->
            val activeStates = mutableListOf<ScreenCaptureState.Active>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.state.collect { if (it is ScreenCaptureState.Active) activeStates += it }
            }
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, harness.session.start(parameters))
                assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            }
            harness.driveUntil(metrics::isSubscribed)
            metrics.emit(CaptureMetrics(8, 6, 320))
            harness.driveUntil { start.isCompleted }

            val active = start.await()
            assertEquals(activeStates.first(), active)
            assertEquals(CaptureGeometry.create(6, 4, 320), active.outputInfo.captureGeometry)
            assertEquals(false, active.isCapturedContentVisible)
            platform.deliverSourceFrame(rgbaSeed = 67)
            harness.drainAcceptedWork()
            val frame = sink.submissions.single()
            assertSame(sink.announcedRevision(), frame.revision)
            assertEquals(active.outputInfo, frame.revision.outputInfo)
            assertSyntheticRgba(frame.copyPixels(), widthPx = 6, heightPx = 4, seed = 67)
            collector.cancel()
        }
    }
}
