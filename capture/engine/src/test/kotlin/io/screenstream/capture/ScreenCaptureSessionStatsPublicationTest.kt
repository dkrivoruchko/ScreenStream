package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionStatsPublicationTest {
    // Verification: OBS-01
    // Verification: SES-07
    @Test
    fun activeWorkPublishesDueStatsAndStopPublishesTheFinalSampleEarly() = runTest {
        val platform = CapturePlatformFixture()
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = metrics,
            platformSdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
        ).use { harness ->
            val session = harness.session
            val initial = session.stats.value
            assertEquals(ScreenCaptureStats.EMPTY, initial)
            try {
                val start = async(start = CoroutineStart.UNDISPATCHED) { session.start(parameters) }
                harness.driveUntil(platform::initialVirtualDisplayReturned)
                platform.deliverCapturedContentResize(metrics.widthPx, metrics.heightPx)
                harness.driveUntil { session.state.value is ScreenCaptureState.Active }
                start.await()
                drainAcceptedSessionWork(harness)
                val startupSchedules = harness.delayedEntryScheduler.scheduledTasks()

                // Each capture completes with the clock held still, so its readback is a measured zero.
                // Neither a changed snapshot nor reaching its deadline schedules a statistics wake on its own.
                harness.clock.setDefaultNanos(ONE_SECOND_NANOS - 1L)
                platform.deliverSourceFrame(rgbaSeed = 31)
                drainAcceptedSessionWork(harness)
                assertEquals(1, platform.sourceUpdateCount())
                assertEquals(initial, session.stats.value)
                assertEquals(startupSchedules, harness.delayedEntryScheduler.scheduledTasks())

                harness.clock.setDefaultNanos(ONE_SECOND_NANOS)
                assertEquals(initial, session.stats.value)
                platform.deliverCapturedContentVisibilityChanged(isVisible = true)
                drainAcceptedSessionWork(harness)
                assertEquals(expected = true, actual = assertIs<ScreenCaptureState.Active>(session.state.value).isCapturedContentVisible)
                val first = filledStats(1)
                assertEquals(first, session.stats.value)

                harness.clock.setDefaultNanos((2L * ONE_SECOND_NANOS) - 1L)
                platform.deliverSourceFrame(rgbaSeed = 47)
                drainAcceptedSessionWork(harness)
                assertEquals(2, platform.sourceUpdateCount())
                assertEquals(first, session.stats.value)
                assertEquals(startupSchedules, harness.delayedEntryScheduler.scheduledTasks())

                harness.clock.setDefaultNanos(2L * ONE_SECOND_NANOS)
                platform.deliverCapturedContentVisibilityChanged(isVisible = false)
                drainAcceptedSessionWork(harness)
                assertEquals(false, assertIs<ScreenCaptureState.Active>(session.state.value).isCapturedContentVisible)
                val second = filledStats(2)
                assertEquals(second, session.stats.value)

                harness.clock.setDefaultNanos(2L * ONE_SECOND_NANOS + 1L)
                platform.deliverSourceFrame(rgbaSeed = 59)
                drainAcceptedSessionWork(harness)
                assertEquals(3, platform.sourceUpdateCount())
                assertEquals(second, session.stats.value)
                assertEquals(startupSchedules, harness.delayedEntryScheduler.scheduledTasks())

                requestStopAndDrainSession(harness)
                assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(filledStats(3), session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun filledStats(capturedFrameCount: Long): ScreenCaptureStats = ScreenCaptureStats.create(
        capturedFrameCount = capturedFrameCount,
        averageReadbackDuration = Duration.ZERO,
        staleInputDropCount = 0L,
        failedInputDropCount = 0L,
    )

    private companion object {
        const val ONE_SECOND_NANOS = 1_000_000_000L
    }
}
