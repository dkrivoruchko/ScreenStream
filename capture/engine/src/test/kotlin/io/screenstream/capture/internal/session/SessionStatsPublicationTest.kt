package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ColorMode
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.RecordingRgbaSession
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
import kotlin.test.assertTrue
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionStatsPublicationTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun activityPublishesFromCreationAndStopPublishesBeforeTerminalState() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, startTimeNanos = 100_000_000L) { harness ->
            val session = harness.session
            // Creation was at zero, 100 ms before start. Only creation determines the first deadline.
            val initial = session.stats.value
            assertEquals(ScreenCaptureStats.EMPTY, initial)
            // With a fixed clock during each fill, the readback duration is a measured zero.
            fun fillAt(nowNanos: Long, seed: Int) {
                val previousCount = sink.submissions.size
                harness.clock.setDefaultNanos(nowNanos)
                platform.deliverSourceFrame(seed)
                harness.drainAcceptedWork()
                val submission = sink.submissions.drop(previousCount).single()
                assertSyntheticRgba(submission.copyPixels(), 8, 6, seed)
            }

            fun changeVisibilityAt(nowNanos: Long, visible: Boolean) {
                harness.clock.setDefaultNanos(nowNanos)
                platform.deliverCapturedContentVisibilityChanged(visible)
                harness.drainAcceptedWork()
                assertEquals(visible, assertIs<ScreenCaptureState.Active>(session.state.value).isCapturedContentVisible)
            }

            fillAt(ONE_SECOND_NANOS - 1L, seed = 31)
            assertEquals(initial, session.stats.value)
            changeVisibilityAt(ONE_SECOND_NANOS, visible = true)
            assertEquals(filledStats(1), session.stats.value)

            fillAt(2L * ONE_SECOND_NANOS - 1L, seed = 47)
            assertEquals(filledStats(1), session.stats.value)
            changeVisibilityAt(2L * ONE_SECOND_NANOS, visible = false)
            assertEquals(filledStats(2), session.stats.value)

            changeVisibilityAt(3L * ONE_SECOND_NANOS, visible = true)
            assertEquals(filledStats(2), session.stats.value)
            fillAt(3L * ONE_SECOND_NANOS + 1L, seed = 59)
            assertEquals(filledStats(3), session.stats.value)

            fillAt(3L * ONE_SECOND_NANOS + 2L, seed = 71)
            assertEquals(filledStats(3), session.stats.value)
            var statsAtStop: ScreenCaptureStats? = null
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { state ->
                    if (state is ScreenCaptureState.Stopped) statsAtStop = session.stats.value
                }
            }
            session.requestStop()
            harness.drainAndAwaitShutdown()
            assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(filledStats(4), statsAtStop)
            assertEquals(filledStats(4), session.stats.value)
        }
    }

    @Test
    fun dueStatisticsWaitForActiveAfterSuspensionAndDuringPreparation() = runTest {
        val platform = CapturePlatformFixture()
        var holdPreparation = false
        val pending = HeldPreparation()
        val sink = RecordingRgbaSession(prepareInput = { input, lend ->
            if (holdPreparation) pending.hold(input, lend) else input.ready(lend)
        })
        withFrameSession(platform, sink) { harness ->
            val session = harness.session
            harness.clock.setDefaultNanos(ONE_SECOND_NANOS - 1L)
            platform.deliverSourceFrame(19)
            harness.drainAcceptedWork()
            assertSyntheticRgba(sink.submissions.single().copyPixels(), 8, 6, 19)
            assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)

            harness.emitMetrics(null)
            harness.drainAcceptedWork()
            harness.clock.setDefaultNanos(3L * ONE_SECOND_NANOS)
            platform.deliverCapturedContentVisibilityChanged(false)
            harness.drainAcceptedWork()
            val suspended = assertIs<ScreenCaptureState.Suspended>(session.state.value)
            assertEquals(ScreenCaptureProblem.CaptureUnavailable, suspended.problem)
            assertEquals(false, suspended.isCapturedContentVisible)
            assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)

            harness.emitMetrics(CaptureMetrics(8, 6, 320))
            harness.drainAcceptedWork()
            assertIs<ScreenCaptureState.Active>(session.state.value)
            assertEquals(filledStats(1), session.stats.value)

            platform.deliverSourceFrame(41)
            harness.drainAcceptedWork()
            assertSyntheticRgba(sink.submissions.drop(1).single().copyPixels(), 8, 6, 41)
            holdPreparation = true
            try {
                assertTrue(session.tryUpdate(suspended.requestedParameters.copy(colorMode = ColorMode.Grayscale)))
                harness.clock.setDefaultNanos(4L * ONE_SECOND_NANOS)
                harness.drainAcceptedWork()
                assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                assertEquals(filledStats(1), session.stats.value)
                pending.ready()
                harness.drainAcceptedWork()
                assertIs<ScreenCaptureState.Active>(session.state.value)
                assertEquals(filledStats(2), session.stats.value)
            } finally {
                pending.releaseIfHeld()
            }
        }
    }

    @Test
    fun negativeStatsSampleFailsCaptureButPreservesThePendingFill() = runTest {
        checkStatsClockFailure(clockThrows = false)
    }

    @Test
    fun statsClockExceptionFailsCaptureButPreservesThePendingFill() = runTest {
        checkStatsClockFailure(clockThrows = true)
    }

    private suspend fun checkStatsClockFailure(clockThrows: Boolean) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink) { harness ->
            platform.deliverSourceFrame(31)
            harness.drainAcceptedWork()
            assertSyntheticRgba(sink.submissions.single().copyPixels(), 8, 6, 31)
            assertEquals(ScreenCaptureStats.EMPTY, harness.session.stats.value)
            // No source is pending. Visibility triggers activity without sampling another read grant.
            if (clockThrows) harness.clock.enqueueFailure(IllegalStateException("Missing stats time"))
            else harness.clock.enqueueValue(-1L)
            platform.deliverCapturedContentVisibilityChanged(true)
            val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(filledStats(1), harness.session.stats.value)
        }
    }

    @Test
    fun deadlineOverflowFailsCaptureButPreservesTheLastFill() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink) { harness ->
            harness.clock.setDefaultNanos(Long.MAX_VALUE - 1L)
            platform.deliverSourceFrame(41)
            harness.drainAcceptedWork()
            assertEquals(filledStats(1), harness.session.stats.value)
            harness.clock.setDefaultNanos(Long.MAX_VALUE)
            platform.deliverSourceFrame(73)
            val failed = assertIs<ScreenCaptureState.Failed>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(filledStats(2), harness.session.stats.value)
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
