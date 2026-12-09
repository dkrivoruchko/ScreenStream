package io.screenstream.capture.internal.session

import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Build
import io.screenstream.capture.CaptureGeometry
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ImageSize
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.ProjectionPlatform
import io.screenstream.capture.internal.capture.assertSyntheticRgba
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
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionCoordinatorTargetReuseTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2, Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun shrinkingAndChangingSizingPolicyReuseTheDownscaledTargetAndKeepSourceGeometry() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val parameters = ScreenCaptureParameters()
        val hasResizeAuthority = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        val display = RecordingDisplay(platform.projectionPlatform)
        withConfiguredSession(platform, sink, CaptureMetrics(widthPx = 12, heightPx = 8, densityDpi = 320), display) {
            val start = async(UnconfinedTestDispatcher(testScheduler)) {
                assertEquals(ScreenCaptureStart.Ready, session.start(parameters))
            }
            if (hasResizeAuthority) {
                driveUntil(platform::initialVirtualDisplayReturned)
                platform.deliverCapturedContentResize(widthPx = 12, heightPx = 8)
            }
            driveUntil { session.state.value is ScreenCaptureState.Active }
            start.await()
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertEquals(CaptureGeometry.create(12, 8, 320), active.outputInfo.captureGeometry)
            assertEquals(ImageSize.create(6, 4), active.outputInfo.finalImageSize)
            platform.verifyInitialProjectionBoundaries(
                widthPx = if (hasResizeAuthority) 12 else 6,
                heightPx = if (hasResizeAuthority) 8 else 4,
                densityDpi = 320,
            )
            drainAcceptedWork()
            val (retainedSurface, retainedTexture) = platform.attachedTarget()
            val targetExtent = CaptureMetrics(6, 4, 320)
            assertEquals(targetExtent, display.configuration)
            if (hasResizeAuthority) {
                val states = mutableListOf<ScreenCaptureState>()
                val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    session.state.collect { states += it }
                }
                try {
                    val revision = sink.announcedRevision()
                    val changes = sink.inputChanges
                    val preparations = sink.preparations
                    platform.deliverCapturedContentResize(widthPx = 12, heightPx = 8)
                    drainAcceptedWork()
                    assertEquals(listOf<ScreenCaptureState>(active), states)
                    assertEquals(changes, sink.inputChanges)
                    assertEquals(preparations, sink.preparations)
                    platform.deliverSourceFrame(rgbaSeed = 37)
                    drainAcceptedWork()
                    val frame = sink.submissions.single()
                    assertSame(revision, frame.revision)
                    assertEquals(active.outputInfo, frame.revision.outputInfo)
                    assertSyntheticRgba(frame.copyPixels(), widthPx = 6, heightPx = 4, seed = 37)
                } finally {
                    collector.cancel()
                }
            }

            val smaller = parameters.copy(outputSize = OutputSize.ScaleFactor(0.25))
            assertTrue(session.tryUpdate(smaller))
            driveUntil {
                val state = session.state.value
                (state is ScreenCaptureState.Active) && (state.outputInfo.parameters == smaller)
            }
            val shrunk = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertEquals(active.outputInfo.captureGeometry, shrunk.outputInfo.captureGeometry)
            assertEquals(ImageSize.create(3, 2), shrunk.outputInfo.finalImageSize)
            if (hasResizeAuthority) {
                platform.verifyAuthoritativeResizeBoundaries(widthPx = 6, heightPx = 4, densityDpi = 320)
                assertSame(platform.replacementSurface, retainedSurface)
            } else {
                assertSame(platform.initialSurface, retainedSurface)
            }
            val beforeShrunkFrame = sink.submissions.size
            platform.deliverSourceFrame(rgbaSeed = 41)
            drainAcceptedWork()
            assertEquals(targetExtent, display.configuration)
            val (shrunkSurface, shrunkTexture) = platform.attachedTarget()
            assertSame(retainedSurface, shrunkSurface)
            assertSame(retainedTexture, shrunkTexture)
            val fresh = sink.submissions.drop(beforeShrunkFrame).single()
            assertSame(sink.announcedRevision(), fresh.revision)
            assertEquals(shrunk.outputInfo, fresh.revision.outputInfo)
            assertSyntheticRgba(fresh.copyPixels(), widthPx = 3, heightPx = 2, seed = 41)

            // Switch sizing policies while staying inside the retained 6 x 4 target.
            fun assertRetainedTarget(size: OutputSize, expected: ImageSize, seed: Int) {
                val next = parameters.copy(outputSize = size)
                assertTrue(session.tryUpdate(next))
                drainAcceptedWork()
                val output = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                assertEquals(next, output.parameters)
                assertEquals(expected, output.finalImageSize)
                assertEquals(CaptureGeometry.create(12, 8, 320), output.captureGeometry)
                assertEquals(targetExtent, display.configuration)
                val (surface, texture) = platform.attachedTarget()
                assertSame(retainedSurface, surface)
                assertSame(retainedTexture, texture)
                val beforeFrame = sink.submissions.size
                platform.deliverSourceFrame(rgbaSeed = seed)
                drainAcceptedWork()
                val submitted = sink.submissions.drop(beforeFrame).single()
                assertSame(sink.announcedRevision(), submitted.revision)
                assertEquals(output, submitted.revision.outputInfo)
                assertSyntheticRgba(submitted.copyPixels(), expected.widthPx, expected.heightPx, seed)
            }

            assertRetainedTarget(OutputSize.TargetSize(4, 8), ImageSize.create(4, 3), seed = 43)
            assertRetainedTarget(OutputSize.TargetSize(6, 3, OutputSize.ContentMode.Stretch), ImageSize.create(6, 3), seed = 47)
        }
    }

    private class RecordingDisplay(private val platform: ProjectionPlatform) : ProjectionPlatform by platform {
        var configuration: CaptureMetrics? = null
            private set

        override fun createVirtualDisplay(
            projection: MediaProjection,
            widthPx: Int,
            heightPx: Int,
            densityDpi: Int,
        ): VirtualDisplay? = platform.createVirtualDisplay(projection, widthPx, heightPx, densityDpi).also { display ->
            if (display != null) configuration = CaptureMetrics(widthPx, heightPx, densityDpi)
        }

        override fun resize(display: VirtualDisplay, widthPx: Int, heightPx: Int, densityDpi: Int) {
            platform.resize(display, widthPx, heightPx, densityDpi)
            configuration = CaptureMetrics(widthPx, heightPx, densityDpi)
        }
    }
}
