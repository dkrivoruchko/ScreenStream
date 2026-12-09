package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.assertFixtureRgba
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionPacingIntegrationTest {
    // Verification: SES-05
    @Test
    fun earlySourceAndEncoderWakesDoNotBorrowUntilTheFreshDeadline() = runTest {
        val platform = CapturePlatformFixture()
        lateinit var inputEvents: EncoderInputEvents
        val encoder = RecordingRgbaEncoderSession(
            prepareInput = { _, events ->
                inputEvents = events
                events.prepared()
            },
            discardInput = {
                inputEvents.inputAvailable()
                EncodingInputSettlement.Settled
            },
        )
        sessionHarness(platform, encoder, SessionHarness.DelayedControlOutcome.Accept).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 17)
                harness.driveUntil { encoder.submissions.size == 1 }
                val firstLoan = encoder.submissions.single().loan

                harness.clock.setDefaultNanos(1_050_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 41)
                // Check the first early turn before draining. An early discard can schedule a successor itself.
                check(harness.enterNextControlTask())
                assertEquals(listOf(firstLoan), encoder.borrowed)
                assertTrue(encoder.discarded.isEmpty())
                inputEvents.inputAvailable()
                check(harness.enterNextControlTask())
                assertEquals(listOf(firstLoan), encoder.borrowed)
                assertTrue(encoder.discarded.isEmpty())

                platform.deliverSourceFrame(rgbaSeed = 73)
                drainAcceptedSessionWork(harness)
                assertEquals(1, platform.sourceUpdateCount())
                assertEquals(1, encoder.submissions.size)

                // Handler entry can occur independently of the capture clock. Early entry must rearm.
                harness.clock.setDefaultNanos(1_099_999_999L)
                check(harness.enterNextDelayedControlTask())
                drainAcceptedSessionWork(harness)
                assertEquals(listOf(firstLoan), encoder.borrowed)
                assertTrue(encoder.discarded.isEmpty())
                assertEquals(1, platform.sourceUpdateCount())
                assertEquals(1, encoder.submissions.size)

                harness.clock.setDefaultNanos(1_100_000_000L)
                check(harness.enterNextDelayedControlTask())
                check(harness.enterNextControlTask())
                harness.clock.setDefaultNanos(1_110_000_000L)
                check(harness.enterNextCaptureTask())
                harness.clock.setDefaultNanos(1_120_000_000L)
                harness.driveUntil { encoder.submissions.size == 2 }
                val second = encoder.submissions.last()
                assertEquals(listOf(firstLoan, second.loan), encoder.borrowed)
                assertTrue(encoder.discarded.isEmpty())
                assertEquals(1_100_000_000L, second.presentationTimeNs)
                assertSame(active.outputInfo, second.revision.outputInfo)
                assertFixtureRgba(second.copyPixels(), widthPx = 8, heightPx = 6, seed = 73)

                harness.clock.setDefaultNanos(1_150_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 89)
                drainAcceptedSessionWork(harness)
                harness.clock.setDefaultNanos(2_000_000_000L)
                check(harness.enterNextDelayedControlTask())
                harness.driveUntil { encoder.submissions.size == 3 }
                val late = encoder.submissions.last()
                assertEquals(2_000_000_000L, late.presentationTimeNs)
                assertFixtureRgba(late.copyPixels(), widthPx = 8, heightPx = 6, seed = 89)

                platform.deliverSourceFrame(rgbaSeed = 101)
                drainAcceptedSessionWork(harness)
                assertEquals(3, platform.sourceUpdateCount())
                assertEquals(3, encoder.submissions.size)
                harness.session.requestStop()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                assertEquals(3L, harness.session.stats.value.capturedFrameCount)
                assertEquals(0L, harness.session.stats.value.inputDropReasonCount)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-05
    // Verification: SES-06
    @Test
    fun imageOnlyAdoptionPreservesCadenceAndRateAdoptionResetsIt() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        sessionHarness(platform, encoder, SessionHarness.DelayedControlOutcome.Accept).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 17)
                harness.driveUntil { encoder.submissions.size == 1 }

                val grayscale = parameters.copy(colorMode = ColorMode.Grayscale)
                harness.clock.setDefaultNanos(1_040_000_000L)
                harness.session.updateParameters(grayscale)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == grayscale
                }
                platform.deliverSourceFrame(rgbaSeed = 43)
                drainAcceptedSessionWork(harness)
                assertEquals(1, platform.sourceUpdateCount())
                assertEquals(1, encoder.submissions.size)

                val faster = grayscale.copy(frameRate = FrameRate.MaxFps(20))
                harness.session.updateParameters(faster)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == faster
                }
                drainAcceptedSessionWork(harness)
                val current = encoder.submissions.last()
                assertEquals(2, encoder.submissions.size)
                assertSame(faster, current.revision.outputInfo.parameters)
                assertEquals(1_040_000_000L, current.presentationTimeNs)
                assertFixtureRgba(current.copyPixels(), widthPx = 8, heightPx = 6, seed = 43)

                harness.clock.setDefaultNanos(1_089_999_999L)
                platform.deliverSourceFrame(rgbaSeed = 59)
                drainAcceptedSessionWork(harness)
                assertEquals(2, platform.sourceUpdateCount())
                assertEquals(2, encoder.submissions.size)
                harness.clock.setDefaultNanos(1_090_000_000L)
                check(harness.enterNextDelayedControlTask())
                harness.driveUntil { encoder.submissions.size == 3 }
                val next = encoder.submissions.last()
                assertSame(current.revision, next.revision)
                assertEquals(1_090_000_000L, next.presentationTimeNs)
                assertFixtureRgba(next.copyPixels(), widthPx = 8, heightPx = 6, seed = 59)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-05
    // Verification: SES-07
    @Test
    fun rejectedDelayedPacingPostFailsSessionBeforeBorrowingAgain() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        sessionHarness(platform, encoder, SessionHarness.DelayedControlOutcome.Reject).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 29)
                harness.driveUntil { encoder.submissions.size == 1 }
                val first = encoder.submissions.single()
                assertFixtureRgba(first.copyPixels(), widthPx = 8, heightPx = 6, seed = 29)

                harness.clock.setDefaultNanos(1_050_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 53)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                drainAcceptedSessionWork(harness)

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertSame(active.outputInfo, failed.lastOutputInfo)
                assertEquals(1, platform.sourceUpdateCount())
                assertEquals(listOf(first.loan), encoder.borrowed)
                assertTrue(encoder.discarded.isEmpty())
                assertEquals(listOf(first), encoder.submissions)
                assertEquals(1L, harness.session.stats.value.capturedFrameCount)
                assertEquals(0L, harness.session.stats.value.inputDropReasonCount)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-05
    @Test
    fun regressingFreshGrantClockFailsSessionBeforeBorrowingAgain() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        sessionHarness(platform, encoder, SessionHarness.DelayedControlOutcome.Accept).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 29)
                harness.driveUntil { encoder.submissions.size == 1 }
                val first = encoder.submissions.single()

                harness.clock.setDefaultNanos(999_999_999L)
                platform.deliverSourceFrame(rgbaSeed = 53)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertEquals(listOf(first.loan), encoder.borrowed)
                assertTrue(encoder.discarded.isEmpty())
                assertEquals(listOf(first), encoder.submissions)
                assertEquals(1, platform.sourceUpdateCount())
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun sessionHarness(
        platform: CapturePlatformFixture,
        encoder: RecordingRgbaEncoderSession,
        delayedOutcome: SessionHarness.DelayedControlOutcome,
    ): SessionHarness = SessionHarness(
        bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
        delayedControlOutcome = delayedOutcome,
        metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
        platformSdkInt = Build.VERSION_CODES.TIRAMISU,
        projection = platform.projection,
        projectionPlatform = platform.projectionPlatform,
        eglPlatform = platform.eglPlatform,
        glesPlatform = platform.glesPlatform,
        targetPlatform = platform.targetPlatform,
        encoderSessionOverride = encoder,
    )

    private companion object {
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0), frameRate = FrameRate.MaxFps(10))
    }
}
