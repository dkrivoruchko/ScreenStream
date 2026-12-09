package io.screenstream.capture.internal.session

import android.os.Build
import android.view.Surface
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ColorMode
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.RecordingRgbaSession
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
import kotlin.time.Duration.Companion.nanoseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionFramePacingTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun earlyWakesRecheckTheDeadlineAndLateWakesDoNotCauseCatchUp() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, parameters, SessionHarness.DelayedControlOutcome.Accept) { harness ->
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

            // The sink wakes Control without a source. A frame arriving during the Stats sample
            // needs its own grant sample on the next turn.
            harness.clock.enqueueValue(900_000_000L) { platform.deliverSourceFrame(rgbaSeed = 17) }
            harness.clock.setDefaultNanos(1_000_000_000L)
            sink.preparations.single().inputAvailable()
            harness.driveUntil { sink.submissions.size == 1 }
            val first = sink.submissions.single()
            val firstLoan = first.loan
            assertEquals(1_000_000_000L, first.readGrantTimeNs)

            harness.clock.setDefaultNanos(1_050_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 41)
            harness.drainAcceptedWork()
            assertEquals(listOf(firstLoan), sink.borrowed)
            assertTrue(sink.discarded.isEmpty())
            assertEquals(listOf(50L), harness.pendingControlDelaysMillis())
            sink.preparations.single().inputAvailable()
            harness.drainAcceptedWork()
            assertEquals(listOf(firstLoan), sink.borrowed)
            assertTrue(sink.discarded.isEmpty())

            platform.deliverSourceFrame(rgbaSeed = 73)
            harness.drainAcceptedWork()
            assertEquals(1, sink.submissions.size)
            assertEquals(sink.submissions.map { it.loan }, sink.borrowed)
            assertEquals(listOf(50L), harness.pendingControlDelaysMillis())

            // Early entry rechecks eligibility with 50 ms left. By posting, only 41 ms + 1 ns remain.
            harness.clock.enqueueValue(1_050_000_000L)
            harness.clock.setDefaultNanos(1_058_999_999L)
            check(harness.enterNextDelayedControlTask())
            harness.drainAcceptedWork()
            assertEquals(listOf(firstLoan), sink.borrowed)
            assertTrue(sink.discarded.isEmpty())
            assertEquals(1, sink.submissions.size)
            assertEquals(sink.submissions.map { it.loan }, sink.borrowed)
            assertEquals(listOf(42L), harness.pendingControlDelaysMillis())

            harness.clock.setDefaultNanos(1_100_000_000L)
            check(harness.enterNextDelayedControlTask())
            check(harness.enterNextControlTask())
            harness.clock.setDefaultNanos(1_110_000_000L)
            check(harness.enterNextCaptureTask())
            harness.clock.setDefaultNanos(1_120_000_000L)
            harness.driveUntil { sink.submissions.size == 2 }
            val second = sink.submissions.last()
            assertEquals(listOf(firstLoan, second.loan), sink.borrowed)
            assertTrue(sink.discarded.isEmpty())
            assertEquals(1_100_000_000L, second.readGrantTimeNs)
            assertEquals(active.outputInfo, second.revision.outputInfo)
            assertSyntheticRgba(second.copyPixels(), widthPx = 8, heightPx = 6, seed = 73)

            harness.clock.setDefaultNanos(1_150_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 89)
            harness.drainAcceptedWork()
            assertEquals(listOf(firstLoan, second.loan), sink.borrowed)
            harness.clock.setDefaultNanos(2_000_000_000L)
            check(harness.enterNextDelayedControlTask())
            harness.driveUntil { sink.submissions.size == 3 }
            val late = sink.submissions.last()
            assertEquals(2_000_000_000L, late.readGrantTimeNs)
            assertSyntheticRgba(late.copyPixels(), widthPx = 8, heightPx = 6, seed = 89)

            platform.deliverSourceFrame(rgbaSeed = 101)
            harness.drainAcceptedWork()
            assertEquals(3, sink.submissions.size)
            assertEquals(sink.submissions.map { it.loan }, sink.borrowed)
            assertEquals(listOf(100L), harness.pendingControlDelaysMillis())
            harness.session.requestStop()
            assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(emptyList(), harness.pendingControlDelaysMillis())
            assertEquals(ScreenCaptureStats.create(3L, 0.nanoseconds, 0L, 0L), harness.session.stats.value)
        }
    }

    @Test
    fun imageOnlyAdoptionPreservesCadenceAndRateAdoptionResetsIt() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, parameters, SessionHarness.DelayedControlOutcome.Accept) { harness ->
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 17)
            harness.driveUntil { sink.submissions.size == 1 }

            val grayscale = parameters.copy(colorMode = ColorMode.Grayscale)
            harness.clock.setDefaultNanos(1_040_000_000L)
            assertTrue(harness.session.tryUpdate(grayscale))
            harness.driveUntil {
                (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == grayscale
            }
            platform.deliverSourceFrame(rgbaSeed = 43)
            harness.drainAcceptedWork()
            assertEquals(1, sink.submissions.size)
            assertEquals(sink.submissions.map { it.loan }, sink.borrowed)
            assertEquals(listOf(60L), harness.pendingControlDelaysMillis())

            val faster = grayscale.copy(frameRate = FrameRate.MaxFps(20))
            assertTrue(harness.session.tryUpdate(faster))
            harness.driveUntil {
                (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == faster
            }
            harness.drainAcceptedWork()
            assertEquals(emptyList(), harness.pendingControlDelaysMillis())
            val current = sink.submissions.last()
            assertEquals(2, sink.submissions.size)
            assertEquals(sink.submissions.map { it.loan }, sink.borrowed)
            assertSame(faster, current.revision.outputInfo.parameters)
            assertEquals(1_040_000_000L, current.readGrantTimeNs)
            assertSyntheticRgba(current.copyPixels(), widthPx = 8, heightPx = 6, seed = 43)

            harness.clock.setDefaultNanos(1_089_999_999L)
            platform.deliverSourceFrame(rgbaSeed = 59)
            harness.drainAcceptedWork()
            assertEquals(2, sink.submissions.size)
            assertEquals(sink.submissions.map { it.loan }, sink.borrowed)
            assertEquals(listOf(1L), harness.pendingControlDelaysMillis())
            harness.clock.setDefaultNanos(1_090_000_000L)
            check(harness.enterNextDelayedControlTask())
            harness.driveUntil { sink.submissions.size == 3 }
            val next = sink.submissions.last()
            assertSame(current.revision, next.revision)
            assertEquals(1_090_000_000L, next.readGrantTimeNs)
            assertSyntheticRgba(next.copyPixels(), widthPx = 8, heightPx = 6, seed = 59)
        }
    }

    @Test
    fun grayscaleOnTheRetainedTargetWaitsForAnotherSignalAfterTheGrantDeadline() = runTest {
        withFirstGrant { harness, platform, sink ->
            val first = sink.submissions.single()
            val (surface, texture) = platform.attachedTarget()
            val grayscale = parameters.copy(colorMode = ColorMode.Grayscale)
            harness.clock.setDefaultNanos(1_100_000_000L)
            assertTrue(harness.session.tryUpdate(grayscale))
            harness.drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertEquals(grayscale, active.requestedParameters)
            val (currentSurface, currentTexture) = platform.attachedTarget()
            assertSame(surface, currentSurface)
            assertSame(texture, currentTexture)
            val current = sink.announcedRevision()
            assertEquals(CaptureRevision.Status.Active, current.status)

            sink.preparations.last().inputAvailable()
            harness.drainAcceptedWork()
            assertSame(first.loan, sink.borrowed.single())
            assertEquals(1, sink.submissions.size)

            platform.deliverSourceFrame(43)
            harness.drainAcceptedWork()
            val fresh = sink.submissions.drop(1).single()
            assertSame(current, fresh.revision)
            assertSubmittedRgba(fresh, active.outputInfo, seed = 43)
            assertEquals(1_100_000_000L, fresh.readGrantTimeNs)
            assertEquals(listOf(first.loan, fresh.loan), sink.borrowed)
            assertTrue(sink.discarded.isEmpty())
        }
    }

    @Test
    fun rejectedPacingPostEndsCaptureBeforeAnotherLoan() = runTest {
        assertPacingPostFailure(SessionHarness.DelayedControlOutcome.Reject)
    }

    @Test
    fun throwingPacingPostEndsCaptureBeforeAnotherLoan() = runTest {
        assertPacingPostFailure(SessionHarness.DelayedControlOutcome.Throw(IllegalStateException("Delayed post failed")))
    }

    private suspend fun assertPacingPostFailure(outcome: SessionHarness.DelayedControlOutcome) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, parameters, outcome) { harness ->
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 29)
            harness.driveUntil { sink.submissions.size == 1 }
            val first = sink.submissions.single()
            assertSyntheticRgba(first.copyPixels(), widthPx = 8, heightPx = 6, seed = 29)

            harness.clock.setDefaultNanos(1_050_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 53)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
            harness.drainAcceptedWork()

            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(parameters, failed.requestedParameters)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            assertEquals(listOf(first.loan), sink.borrowed)
            assertTrue(sink.discarded.isEmpty())
            assertSame(first.loan, sink.submissions.single().loan)
            assertEquals(ScreenCaptureStats.create(1L, 0.nanoseconds, 0L, 0L), harness.session.stats.value)
            assertEquals(failed, harness.drainAndAwaitShutdown())
        }
    }

    @Test
    fun regressingGrantTimeFailsBeforeAnotherLoan() = runTest {
        assertClockFailure { setDefaultNanos(999_999_999L) }
    }

    @Test
    fun grantClockExceptionFailsBeforeAnotherLoan() = runTest {
        assertClockFailure { enqueueFailure(IllegalStateException("Grant clock unavailable")) }
    }

    @Test
    fun delayClockExceptionFailsBeforeAnotherLoan() = runTest {
        assertClockFailure {
            enqueueValue(1_050_000_000L)
            enqueueFailure(IllegalStateException("Delay clock unavailable"))
        }
    }

    private suspend fun assertClockFailure(inject: SessionHarness.ScriptedClock.() -> Unit) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, parameters) { harness ->
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 29)
            harness.driveUntil { sink.submissions.size == 1 }
            val first = sink.submissions.single()

            harness.clock.inject()
            platform.deliverSourceFrame(rgbaSeed = 53)
            harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
            val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(listOf(first.loan), sink.borrowed)
            assertTrue(sink.discarded.isEmpty())
            assertSame(first.loan, sink.submissions.single().loan)
            assertEquals(failed, harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStats.create(1L, 0.nanoseconds, 0L, 0L), harness.session.stats.value)
        }
    }

    @Test
    fun samplingIntervalUsesTheOriginalGrantEvenWhenTheReadFinishesLater() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val sampling = parameters.copy(frameRate = FrameRate.SamplingInterval(1_500_000_001.nanoseconds))
        withFrameSession(platform, sink, sampling, SessionHarness.DelayedControlOutcome.Accept) { harness ->
            harness.clock.setDefaultNanos(100_000_000L)
            platform.runOnceDuringNextReadback { harness.clock.setDefaultNanos(300_000_000L) }
            platform.deliverSourceFrame(17)
            harness.drainAcceptedWork()
            val first = sink.submissions.single()
            assertEquals(100_000_000L, first.readGrantTimeNs)

            harness.clock.setDefaultNanos(1_600_000_000L)
            platform.deliverSourceFrame(53)
            harness.drainAcceptedWork()
            assertEquals(listOf(first.loan), sink.borrowed)
            assertEquals(listOf(1L), harness.pendingControlDelaysMillis())
            harness.clock.setDefaultNanos(1_600_000_001L)
            check(harness.enterNextDelayedControlTask())
            harness.drainAcceptedWork()
            val next = sink.submissions.drop(1).single()
            assertEquals(1_600_000_001L, next.readGrantTimeNs)
            assertSame(first.revision, next.revision)
            assertSyntheticRgba(next.copyPixels(), 8, 6, 53)
        }
    }

    @Test
    fun equalUpdateAndCoalescedRequestsPreserveCadence() = runTest {
        withFirstGrant { harness, platform, sink ->
            val session = harness.session
            assertTrue(session.tryUpdate(parameters.copy()))
            harness.drainAcceptedWork()
            assertSame(parameters, assertIs<ScreenCaptureState.Active>(session.state.value).requestedParameters)
            assertNextGrant(harness, platform, sink, 1_100_000_000L, 37, parameters, 8, 6)

            val equalAdoption = parameters.copy()
            assertTrue(session.tryUpdate(parameters.copy(colorMode = ColorMode.Grayscale)))
            assertTrue(session.tryUpdate(equalAdoption))
            harness.drainAcceptedWork()
            assertSame(equalAdoption, assertIs<ScreenCaptureState.Active>(session.state.value).requestedParameters)
            assertNextGrant(harness, platform, sink, 1_200_000_000L, 43, equalAdoption, 8, 6)
        }
    }

    @Test
    fun retryAfterReplacementDenialKeepsTheGrantDeadline() = runTest {
        withFirstGrant { harness, platform, sink ->
            val session = harness.session
            val smaller = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
            platform.failNextReplacementSurfaceTextureCreation(Surface.OutOfResourcesException("Replacement capacity denied"))
            assertTrue(session.tryUpdate(smaller))
            harness.drainAcceptedWork()
            assertEquals(ScreenCaptureProblem.ResourceExhausted, assertIs<ScreenCaptureState.Suspended>(session.state.value).problem)
            val suspended = session.state.value
            assertTrue(session.tryUpdate(smaller.copy()))
            harness.drainAcceptedWork()
            assertEquals(suspended, session.state.value)
            assertTrue(session.tryRetrySuspended(smaller.copy()))
            harness.drainAcceptedWork()
            assertSame(smaller, assertIs<ScreenCaptureState.Active>(session.state.value).requestedParameters)
            assertNextGrant(harness, platform, sink, 1_100_000_000L, 59, smaller, 4, 3)
        }
    }

    @Test
    fun retryWhileMetricsAreUnavailableKeepsCadenceAcrossRecovery() = runTest {
        withFirstGrant { harness, platform, sink ->
            val session = harness.session
            val smaller = parameters.copy(outputSize = OutputSize.ScaleFactor(0.5))
            assertTrue(session.tryUpdate(smaller))
            harness.drainAcceptedWork()
            assertSame(smaller, assertIs<ScreenCaptureState.Active>(session.state.value).requestedParameters)
            assertNextGrant(harness, platform, sink, 1_100_000_000L, 59, smaller, 4, 3)

            harness.emitMetrics(null)
            harness.drainAcceptedWork()
            assertEquals(ScreenCaptureProblem.CaptureUnavailable, assertIs<ScreenCaptureState.Suspended>(session.state.value).problem)
            val previousNotifications = sink.inputChanges.size
            assertTrue(session.tryUpdate(smaller.copy()))
            harness.drainAcceptedWork()
            assertEquals(previousNotifications, sink.inputChanges.size)
            assertTrue(session.tryRetrySuspended(smaller.copy()))
            harness.drainAcceptedWork()
            val retry = assertIs<CaptureInputChange.Paused>(sink.inputChanges.drop(previousNotifications).single())
            assertFalse(retry.imageContinuityLost)
            assertFalse(retry.frameRateChanged)
            assertSame(smaller, assertIs<ScreenCaptureState.Suspended>(session.state.value).requestedParameters)
            harness.emitMetrics(metrics)
            harness.drainAcceptedWork()
            assertSame(smaller, assertIs<ScreenCaptureState.Active>(session.state.value).requestedParameters)
            assertNextGrant(harness, platform, sink, 1_200_000_000L, 71, smaller, 4, 3)
        }
    }

    private suspend fun withFirstGrant(
        exercise: (SessionHarness, CapturePlatformFixture, RecordingRgbaSession) -> Unit,
    ) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        withFrameSession(platform, sink, parameters, SessionHarness.DelayedControlOutcome.Accept) { harness ->
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 17)
            harness.drainAcceptedWork()
            assertEquals(1_000_000_000L, sink.submissions.single().readGrantTimeNs)
            exercise(harness, platform, sink)
        }
    }

    private fun assertNextGrant(
        harness: SessionHarness,
        platform: CapturePlatformFixture,
        sink: RecordingRgbaSession,
        deadlineNanos: Long,
        seed: Int,
        request: ScreenCaptureParameters,
        width: Int,
        height: Int,
    ) {
        val priorSubmissions = sink.submissions
        harness.clock.setDefaultNanos(deadlineNanos - 1)
        platform.deliverSourceFrame(seed)
        harness.drainAcceptedWork()
        assertEquals(priorSubmissions.map { it.loan }, sink.submissions.map { it.loan })
        assertEquals(priorSubmissions.map { it.loan }, sink.borrowed)

        harness.clock.setDefaultNanos(deadlineNanos)
        check(harness.enterNextDelayedControlTask())
        harness.drainAcceptedWork()
        val frame = sink.submissions.drop(priorSubmissions.size).single()
        assertEquals(deadlineNanos, frame.readGrantTimeNs)
        assertSame(request, frame.revision.outputInfo.parameters)
        assertSyntheticRgba(frame.copyPixels(), width, height, seed)
    }

    private companion object {
        val metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320)
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0), frameRate = FrameRate.MaxFps(10))
    }
}
