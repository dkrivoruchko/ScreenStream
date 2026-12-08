package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.testutil.DispatchOutcome
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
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
import kotlin.time.Duration.Companion.nanoseconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.R])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionPrefreezeAccountingTest {
    // Verification: SES-07
    @Test
    fun returnedReadCountsAndDiscardsItsLoanWhenStopWinsBeforeControlEntry() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                val initialStats = harness.session.stats.value

                offerTimedSource(harness, platform)
                check(harness.enterNextControlTask())
                // Capture really returns, but the Control turn that would process it stays queued.
                check(harness.enterNextCaptureTask())
                val loan = encoder.borrowed.single()
                assertEquals(1, platform.sourceUpdateCount())
                assertEquals(emptyList(), encoder.discarded)
                assertEquals(emptyList(), encoder.submissions)

                harness.session.requestStop()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val finalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(active.outputInfo, stopped.lastOutputInfo)
                assertEquals(initialStats.capturedFrameCount + 1, finalStats.capturedFrameCount)
                assertEquals(READBACK_DURATION_NANOS.nanoseconds, finalStats.averageReadbackDuration)
                assertEquals(initialStats.staleInputDropCount, finalStats.staleInputDropCount)
                assertEquals(initialStats.failedInputDropCount, finalStats.failedInputDropCount)

                drainAcceptedSessionWork(harness)
                assertSame(loan, encoder.discarded.single())
                assertEquals(emptyList(), encoder.submissions)
                assertEquals(stopped, harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun stopBeforeControlSelectsDeliveredReadinessInvalidationKeepsOnlyTheFill() = runTest {
        val platform = CapturePlatformFixture()
        lateinit var complete: (TransferredInputResult) -> Unit
        val encoder = RecordingRgbaEncoderSession(
            submitInput = { _, onComplete ->
                complete = onComplete
                EncodingInputSettlement.Transferred
            },
        )
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                val initialStats = harness.session.stats.value
                val preparations = encoder.preparations
                val notifications = encoder.inputChanges

                offerTimedSource(harness, platform)
                harness.driveUntil { encoder.submissions.size == 1 }
                val submitted = encoder.submissions.single()
                assertSame(encoder.borrowed.single(), submitted.loan)
                // Deliver the exact completion without entering the Control turn it wakes.
                complete(TransferredInputResult.TargetReadinessInvalidated)
                assertEquals(active, harness.session.state.value)
                harness.session.requestStop()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }

                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val finalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(active.outputInfo, stopped.lastOutputInfo)
                assertEquals(initialStats.capturedFrameCount + 1, finalStats.capturedFrameCount)
                assertEquals(READBACK_DURATION_NANOS.nanoseconds, finalStats.averageReadbackDuration)
                assertEquals(initialStats.inputDropReasonCount, finalStats.inputDropReasonCount)

                drainAcceptedSessionWork(harness)
                assertEquals(preparations, encoder.preparations)
                assertEquals(notifications, encoder.inputChanges)
                assertEquals(listOf(submitted.loan), encoder.borrowed)
                assertEquals(listOf(submitted), encoder.submissions)
                assertEquals(emptyList(), encoder.discarded)
                assertEquals(stopped, harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun rejectedReadDiscardsItsExactLoanWithoutReadingOrAccounting() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                val initialStats = harness.session.stats.value

                harness.setNextCapturePostOutcome(DispatchOutcome.Reject)
                platform.deliverSourceFrame(rgbaSeed = 73)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }
                drainAcceptedSessionWork(harness)

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertEquals(active.requestedParameters, failed.requestedParameters)
                assertEquals(active.outputInfo, failed.lastOutputInfo)
                assertSame(encoder.borrowed.single(), encoder.discarded.single())
                assertEquals(0, platform.sourceUpdateCount())
                assertEquals(emptyList(), encoder.submissions)
                assertEquals(initialStats, harness.session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun offerTimedSource(harness: SessionHarness, platform: CapturePlatformFixture) {
        harness.clock.setDefaultNanos(READBACK_STARTED_NANOS)
        platform.runOnceDuringNextReadback {
            harness.clock.setDefaultNanos(READBACK_STARTED_NANOS + READBACK_DURATION_NANOS)
        }
        platform.deliverSourceFrame(rgbaSeed = 41)
    }

    private fun sessionHarness(platform: CapturePlatformFixture, encoder: RecordingRgbaEncoderSession): SessionHarness =
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = CaptureMetrics(widthPx = 8, heightPx = 6, densityDpi = 320),
            platformSdkInt = Build.VERSION_CODES.R,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
        )

    private companion object {
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        const val READBACK_STARTED_NANOS = 2_000_000_000L
        const val READBACK_DURATION_NANOS = 5_000_000L
    }
}
