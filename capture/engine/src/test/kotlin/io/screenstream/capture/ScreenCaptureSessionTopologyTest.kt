package io.screenstream.capture

import android.hardware.display.VirtualDisplay
import android.os.Build
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.testutil.ControllableMetricsSource
import io.screenstream.capture.testutil.CoordinatorMetricsHarness
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionTopologyTest {
    // Verification: SES-01
    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun publicStartTraversesCaptureBoundariesAndReturnsAfterFirstActive() = runTest {
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))

        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = metrics,
            platformSdkInt = Build.VERSION_CODES.N,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            try {
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.start(parameters)
                    harness.session.state.value
                }

                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                platform.verifyUntouched()

                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                val stateAtStartReturn = start.await()

                val active = assertIs<ScreenCaptureState.Active>(stateAtStartReturn)
                val outputInfo = active.outputInfo
                assertEquals(parameters, outputInfo.parameters)
                assertEquals(8, outputInfo.captureGeometry.widthPx)
                assertEquals(6, outputInfo.captureGeometry.heightPx)
                assertEquals(320, outputInfo.captureGeometry.densityDpi)
                assertEquals(0, outputInfo.appliedSourceRect.leftPx)
                assertEquals(0, outputInfo.appliedSourceRect.topPx)
                assertEquals(8, outputInfo.appliedSourceRect.rightPx)
                assertEquals(6, outputInfo.appliedSourceRect.bottomPx)
                assertEquals(8, outputInfo.finalImageSize.widthPx)
                assertEquals(6, outputInfo.finalImageSize.heightPx)
                assertNull(active.isCapturedContentVisible)

                platform.verifyOpenBoundaries(widthPx = 8, heightPx = 6, densityDpi = 320)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    // Verification: TGT-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2, Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun downscaledDisplayExtentDoesNotReplaceAuthoritativeSourceGeometry() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters()
        val hasResizeAuthority = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 12, heightPx = 8, densityDpi = 320),
            platformSdkInt = Build.VERSION.SDK_INT,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            try {
                val start = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.start(parameters) }
                if (hasResizeAuthority) {
                    harness.driveUntil(platform::initialVirtualDisplayReturned)
                    platform.deliverCapturedContentResize(widthPx = 12, heightPx = 8)
                }
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                start.await()
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(CaptureGeometry.create(12, 8, 320), active.outputInfo.captureGeometry)
                assertEquals(ImageSize.create(6, 4), active.outputInfo.finalImageSize)
                platform.verifyInitialProjectionBoundaries(
                    widthPx = if (hasResizeAuthority) 12 else 6,
                    heightPx = if (hasResizeAuthority) 8 else 4,
                    densityDpi = 320,
                )
                if (hasResizeAuthority) {
                    // Simulate Android reporting the same logical content dimensions after the smaller target is active.
                    platform.deliverCapturedContentResize(widthPx = 12, heightPx = 8)
                    drainAcceptedSessionWork(harness)
                    assertEquals(active, harness.session.state.value)
                }

                val smaller = parameters.copy(outputSize = OutputSize.ScaleFactor(0.25))
                harness.session.updateParameters(smaller)
                harness.driveUntil {
                    val state = harness.session.state.value
                    (state is ScreenCaptureState.Active) && (state.outputInfo.parameters == smaller)
                }
                val shrunk = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(active.outputInfo.captureGeometry, shrunk.outputInfo.captureGeometry)
                assertEquals(ImageSize.create(3, 2), shrunk.outputInfo.finalImageSize)
                if (hasResizeAuthority) {
                    platform.verifyAuthoritativeResizeBoundaries(widthPx = 6, heightPx = 4, densityDpi = 320)
                    verify(exactly = 1) { platform.projectionPlatform.resize(any(), any(), any(), any()) }
                    verify(exactly = 1) { platform.projectionPlatform.setSurface(any(), any()) }
                } else {
                    platform.verifyNoProjectionTopologyChanges()
                    platform.verifyNoReplacementTargetWasCreated()
                }
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun provisionalCaptureWaitsForAuthorityBeforePreparingRequestedOutput() = runTest {
        val provisionalMetrics = CaptureMetrics(widthPx = 2, heightPx = 2, densityDpi = 320)
        val parameters = ScreenCaptureParameters(
            crop = CropInsetsPx(left = 2, top = 0, right = 0, bottom = 0),
            outputSize = OutputSize.TargetSize(64, 32, OutputSize.ContentMode.Stretch),
        )
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()

        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = provisionalMetrics,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        ).use { harness ->
            try {
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.start(parameters)
                    harness.session.state.value
                }
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                platform.verifyUntouched()

                harness.driveUntil(platform::initialVirtualDisplayReturned)
                platform.deliverSourceFrame(rgbaSeed = 17)
                drainAcceptedSessionWork(harness)

                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)
                platform.verifyInitialProjectionBoundaries(widthPx = 2, heightPx = 2, densityDpi = 320)
                platform.verifyNoProjectionTopologyChanges()
                verify(exactly = 1) { platform.glesPlatform.texImage2D(1, 1) }
                verify(exactly = 0) { platform.glesPlatform.texImage2D(64, 32) }
                assertEquals(0, platform.sourceUpdateCount())
                assertTrue(encoder.preparations.isEmpty())
                assertTrue(encoder.borrowed.isEmpty())
                assertTrue(encoder.submissions.isEmpty())

                platform.deliverCapturedContentResize(widthPx = 6, heightPx = 4)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }

                val firstActive = assertIs<ScreenCaptureState.Active>(start.await())
                val outputInfo = firstActive.outputInfo
                assertSame(parameters, firstActive.requestedParameters)
                assertSame(parameters, outputInfo.parameters)
                assertEquals(CaptureGeometry.create(6, 4, 320), outputInfo.captureGeometry)
                assertEquals(ImageRect.create(2, 0, 6, 4), outputInfo.appliedSourceRect)
                assertEquals(ImageSize.create(64, 32), outputInfo.finalImageSize)
                assertNull(firstActive.isCapturedContentVisible)
                platform.verifyAuthoritativeResizeBoundaries(widthPx = 6, heightPx = 4, densityDpi = 320)
                verify(exactly = 1) { platform.glesPlatform.texImage2D(64, 32) }
                val layout = encoder.preparations.single()
                assertEquals(64, layout.widthPx)
                assertEquals(32, layout.heightPx)
                assertEquals(64 * 32 * 4, layout.byteCount)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun authoritativeResizeExposesInvalidCropAfterProvisionalOpen() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = ScreenCaptureParameters(
            crop = CropInsetsPx(left = 2, top = 0, right = 0, bottom = 0),
            outputSize = OutputSize.ScaleFactor(1.0),
        )
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 2, heightPx = 2, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            try {
                val states = CopyOnWriteArrayList<ScreenCaptureState>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.state.collect { states += it }
                }
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    runCatching { harness.session.start(parameters) }.exceptionOrNull()
                }
                harness.driveUntil(platform::initialVirtualDisplayReturned)
                platform.deliverCapturedContentResize(widthPx = 2, heightPx = 2)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InvalidRequest, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertNull(failed.lastOutputInfo)
                assertEquals(0, harness.encoderTargetPreparationCount.get())
                verify(exactly = 1) { platform.glesPlatform.texImage2D(1, 1) }
                assertTrue(states.none { it is ScreenCaptureState.Running })
                val startFailure = assertIs<ScreenCaptureException>(start.await())
                assertSame(ScreenCaptureProblem.InvalidRequest, startFailure.problem)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun provisionalCaptureOpenFailureFailsStartup() = runTest {
        val platform = CapturePlatformFixture()
        every { platform.glesPlatform.texImage2D(1, 1) } throws IllegalStateException("Injected neutral output setup failure")
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.TargetSize(64, 32, OutputSize.ContentMode.Stretch))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            try {
                val states = CopyOnWriteArrayList<ScreenCaptureState>()
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.state.collect { states += it }
                }
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    runCatching { harness.session.start(parameters) }.exceptionOrNull()
                }
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertNull(failed.lastOutputInfo)
                assertSame(parameters, failed.requestedParameters)
                assertEquals(0, harness.encoderTargetPreparationCount.get())
                assertTrue(states.none { it is ScreenCaptureState.Running })
                val startFailure = assertIs<ScreenCaptureException>(start.await())
                assertSame(ScreenCaptureProblem.InternalFailure, startFailure.problem)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun projectionResizeSuppliesDimensionsWhileMetricsStillSupplyDensity() = runTest {
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val platform = CapturePlatformFixture()
        val metricsSource = ControllableMetricsSource()

        CoordinatorMetricsHarness(
            source = metricsSource,
            platform = platform,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        ).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                harness.session.start(parameters)
                harness.session.state.value
            }

            harness.driveUntil(metricsSource::isSubscribed)
            metricsSource.emit(metrics)
            harness.driveUntil(platform::initialVirtualDisplayReturned)
            platform.deliverCapturedContentResize(widthPx = 8, heightPx = 6)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
            val initialActive = assertIs<ScreenCaptureState.Active>(start.await())

            platform.deliverCapturedContentResize(widthPx = 6, heightPx = 4)
            harness.driveUntil {
                val state = harness.session.state.value
                (state is ScreenCaptureState.Active) &&
                        (state.outputInfo.captureGeometry.widthPx == 6) &&
                        (state.outputInfo.captureGeometry.heightPx == 4)
            }

            val resizedActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            val outputInfo = resizedActive.outputInfo
            assertEquals(parameters, resizedActive.requestedParameters)
            assertEquals(parameters, outputInfo.parameters)
            assertEquals(6, outputInfo.captureGeometry.widthPx)
            assertEquals(4, outputInfo.captureGeometry.heightPx)
            assertEquals(320, outputInfo.captureGeometry.densityDpi)
            assertEquals(0, outputInfo.appliedSourceRect.leftPx)
            assertEquals(0, outputInfo.appliedSourceRect.topPx)
            assertEquals(6, outputInfo.appliedSourceRect.rightPx)
            assertEquals(4, outputInfo.appliedSourceRect.bottomPx)
            assertEquals(6, outputInfo.finalImageSize.widthPx)
            assertEquals(4, outputInfo.finalImageSize.heightPx)
            assertEquals(initialActive.isCapturedContentVisible, resizedActive.isCapturedContentVisible)

            // Change only Metrics dimensions first. Once resize owns both axes, this observation stays inert for topology.
            metricsSource.emit(CaptureMetrics(widthPx = 10, heightPx = 7, densityDpi = 320))
            harness.processMetricsNotification()
            harness.drainAcceptedWork()

            assertSame(resizedActive, harness.session.state.value)
            val configuredDisplay = slot<VirtualDisplay>()
            verify(exactly = 1) { platform.projectionPlatform.resize(capture(configuredDisplay), 6, 4, 320) }
            verify(exactly = 1) { platform.projectionPlatform.resize(any(), any(), any(), any()) }
            verify(exactly = 1) { platform.projectionPlatform.setSurface(any(), any()) }
            platform.verifyAuthoritativeResizeBoundaries(widthPx = 6, heightPx = 4, densityDpi = 320)

            metricsSource.emit(CaptureMetrics(widthPx = 10, heightPx = 7, densityDpi = 480))
            harness.driveUntil {
                val state = harness.session.state.value
                (state is ScreenCaptureState.Active) &&
                        (state.outputInfo.captureGeometry.densityDpi == 480)
            }

            val densityUpdated = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(6, densityUpdated.outputInfo.captureGeometry.widthPx)
            assertEquals(4, densityUpdated.outputInfo.captureGeometry.heightPx)
            assertEquals(480, densityUpdated.outputInfo.captureGeometry.densityDpi)
            verify(exactly = 1) {
                platform.projectionPlatform.resize(refEq(configuredDisplay.captured), 6, 4, 480)
            }
            verify(exactly = 1) { platform.projectionPlatform.setSurface(any(), any()) }
            verify(exactly = 2) {
                platform.projectionPlatform.resize(any(), any(), any(), any())
            }

            platform.verifyInitialProjectionBoundaries(widthPx = 8, heightPx = 6, densityDpi = 320)
        }
    }

    // Verification: SES-03
    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun capturedContentVisibilityRepublishesActiveWithoutChangingCaptureTopology() = runTest {
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()

        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = metrics,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        ).use { harness ->
            try {
                val start = async(UnconfinedTestDispatcher(testScheduler)) {
                    harness.session.start(parameters)
                    harness.session.state.value
                }

                harness.driveUntil(platform::initialVirtualDisplayReturned)
                platform.deliverCapturedContentResize(widthPx = 8, heightPx = 6)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                val initialActive = assertIs<ScreenCaptureState.Active>(start.await())
                val initialStats = harness.session.stats.value

                platform.deliverCapturedContentVisibilityChanged(isVisible = true)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.isCapturedContentVisible == true
                }
                val visibleActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(initialActive.outputInfo, visibleActive.outputInfo)
                assertEquals(initialActive.requestedParameters, visibleActive.requestedParameters)
                assertEquals(initialStats, harness.session.stats.value)
                assertEquals(expected = true, actual = visibleActive.isCapturedContentVisible)

                platform.deliverCapturedContentVisibilityChanged(isVisible = false)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.isCapturedContentVisible == false
                }
                val hiddenActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(initialActive.outputInfo, hiddenActive.outputInfo)
                assertEquals(initialActive.requestedParameters, hiddenActive.requestedParameters)
                assertEquals(initialStats, harness.session.stats.value)
                assertEquals(false, hiddenActive.isCapturedContentVisible)

                platform.deliverSourceFrame(rgbaSeed = 51)
                harness.driveUntil { encoder.submissions.size == 1 }
                val submitted = encoder.submissions.single()
                assertSame(initialActive.outputInfo, submitted.revision.outputInfo)
                assertEquals(51.toByte(), submitted.copyPixels()[0])

                platform.verifyInitialProjectionBoundaries(widthPx = 8, heightPx = 6, densityDpi = 320)
                platform.verifyNoProjectionTopologyChanges()
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

}
