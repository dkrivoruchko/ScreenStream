package io.screenstream.capture

import android.hardware.DataSpace
import android.os.Build
import io.screenstream.capture.encoder.CaptureInputChange
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderInputResult
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.encoder.TransferredInputResult
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.assertFixtureRgba
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class ScreenCaptureSessionFrameOutcomeIntegrationTest {
    // Verification: P3-02
    // Verification: SES-07
    @Test
    fun currentDisplayP3KeepsItsProblemAndCountsOneDropEvenWhenDiscardFails() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession {
            EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Discard failed"))
        }
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

                platform.deliverSourceFrame(rgbaSeed = 29, dataSpace = DataSpace.DATASPACE_DISPLAY_P3)
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Failed }

                val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
                assertSame(ScreenCaptureProblem.UnsupportedColorSpace, failed.problem)
                assertEquals(parameters, failed.requestedParameters)
                assertSame(active.outputInfo, failed.lastOutputInfo)
                val finalStats = harness.session.stats.value
                assertEquals(0L, finalStats.capturedFrameCount)
                assertEquals(0L, finalStats.staleInputDropCount)
                assertEquals(1L, finalStats.failedInputDropCount)
                assertEquals(1L, finalStats.inputDropReasonCount)
                assertNull(finalStats.averageReadbackDuration)

                drainAcceptedSessionWork(harness)
                assertSame(encoder.borrowed.single(), encoder.discarded.single())
                assertTrue(encoder.submissions.isEmpty())
                assertEquals(failed, harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    // Verification: SES-06
    // Verification: P3-03
    // Verification: SES-07
    @Test
    fun staleDisplayP3DiscardsItsLoanAndAllowsFreshSrgbSubmission() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val updatedParameters = parameters.copy(frameRate = FrameRate.MaxFps(15))
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)

                platform.deliverSourceFrame(rgbaSeed = 41, dataSpace = DataSpace.DATASPACE_DISPLAY_P3)
                check(harness.enterNextControlTask())
                val staleLoan = encoder.borrowed.single()
                val acceptedRead = checkNotNull(harness.claimNextCaptureTask())
                harness.session.updateParameters(updatedParameters)
                acceptedRead.run()
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == updatedParameters
                }
                drainAcceptedSessionWork(harness)

                val updatedActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                val updatedRevision = encoder.inputChanges.filterIsInstance<CaptureInputChange.Active>().last().revision
                assertSame(staleLoan, encoder.discarded.single())
                assertTrue(encoder.submissions.isEmpty())

                platform.deliverSourceFrame(rgbaSeed = 97, dataSpace = DataSpace.DATASPACE_SRGB)
                harness.driveUntil { encoder.submissions.size == 1 }

                val submitted = encoder.submissions.single()
                assertSame(updatedRevision, submitted.revision)
                assertSame(updatedActive.outputInfo, submitted.revision.outputInfo)
                assertSame(encoder.borrowed.last(), submitted.loan)
                assertNotSame(staleLoan, submitted.loan)
                assertFixtureRgba(submitted.copyPixels(), widthPx = 8, heightPx = 6, seed = 97)

                harness.session.requestStop()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                val finalStats = harness.session.stats.value
                assertEquals(1L, finalStats.capturedFrameCount)
                assertEquals(0L, finalStats.staleInputDropCount)
                assertEquals(1L, finalStats.failedInputDropCount)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    // Verification: SES-06
    // Verification: SES-07
    @Test
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun callbackWithoutTransferFailsEvenWhenTheFrameBecomesObsoleteInSubmit() = runTest {
        val updatedParameters = parameters.copy(frameRate = FrameRate.MaxFps(15))
        for (throwAfterReport in listOf(false, true)) {
            val platform = CapturePlatformFixture()
            val submitFailure = IllegalStateException("Submit threw after reporting completion")
            val closeRequests = AtomicInteger()
            lateinit var session: ScreenCaptureSession
            val recorder = RecordingRgbaEncoderSession(submitInput = { submission, complete ->
                complete(TransferredInputResult.TargetReadinessInvalidated)
                session.updateParameters(updatedParameters)
                assertSame(CaptureRevision.Status.Obsolete, submission.revision.status)
                if (throwAfterReport) {
                    complete(EncodingInputSettlement.Settled)
                    throw submitFailure
                }
                EncodingInputSettlement.Settled
            })
            val encoder = object : EncoderSession by recorder {
                override fun requestClose() {
                    closeRequests.incrementAndGet()
                }
            }
            sessionHarness(platform, encoder).use { harness ->
                session = harness.session
                val diagnostics = CopyOnWriteArrayList<ScreenCaptureDiagnosticEvent>()
                val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    session.diagnosticEvents.collect { diagnostics += it }
                }
                try {
                    startActiveSession(harness, parameters)
                    drainAcceptedSessionWork(harness)
                    platform.deliverSourceFrame(rgbaSeed = 29)
                    harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                    drainAcceptedSessionWork(harness)

                    val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertEquals(updatedParameters, failed.requestedParameters)
                    if (throwAfterReport) assertTrue(diagnostics.any { it.cause === submitFailure })
                    assertEquals(1L, session.stats.value.capturedFrameCount)
                    assertEquals(1L, session.stats.value.failedInputDropCount)
                    assertEquals(0L, session.stats.value.staleInputDropCount)
                    val submitted = recorder.submissions.single()
                    assertSame(recorder.borrowed.single(), submitted.loan)
                    assertFixtureRgba(submitted.copyPixels(), widthPx = 8, heightPx = 6, seed = 29)
                    assertTrue(recorder.discarded.isEmpty())
                    assertTrue(recorder.inputChanges.none { it is CaptureInputChange.Paused })
                    assertEquals(1, recorder.preparations.size)
                    assertEquals(if (throwAfterReport) 0 else 1, closeRequests.get())
                } finally {
                    observer.cancel()
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun callbackWithoutTransferAfterStopAndLateReportsLeaveTerminalValuesFrozen() = runTest {
        val platform = CapturePlatformFixture()
        lateinit var complete: (TransferredInputResult) -> Unit
        lateinit var session: ScreenCaptureSession
        val encoder = RecordingRgbaEncoderSession(submitInput = { _, onComplete ->
            session.requestStop()
            complete = onComplete
            complete(TransferredInputResult.TargetReadinessInvalidated)
            EncodingInputSettlement.Settled
        })
        sessionHarness(platform, encoder).use { harness ->
            session = harness.session
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                platform.deliverSourceFrame(rgbaSeed = 31)
                harness.driveUntil { session.state.value is ScreenCaptureState.Stopped }
                drainAcceptedSessionWork(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                val stats = session.stats.value
                assertEquals(1L, stats.capturedFrameCount)

                complete(EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted))
                drainAcceptedSessionWork(harness)
                assertSame(terminal, session.state.value)
                assertSame(stats, session.stats.value)
                assertSame(encoder.borrowed.single(), encoder.submissions.single().loan)
                assertTrue(encoder.discarded.isEmpty())
                assertTrue(encoder.inputChanges.none { it is CaptureInputChange.Paused })
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun readinessInvalidationBlocksBorrowUntilSuccessorPreparationCompletes() = runTest {
        val platform = CapturePlatformFixture()
        var initialPreparation = true
        lateinit var successorPreparation: EncoderInputEvents
        var needsInvalidation = true
        lateinit var complete: (TransferredInputResult) -> Unit
        val encoder = RecordingRgbaEncoderSession(
            prepareInput = { _, events ->
                if (initialPreparation) {
                    initialPreparation = false
                    events.prepared()
                } else {
                    successorPreparation = events
                }
            },
            submitInput = { _, onComplete ->
                if (needsInvalidation) {
                    needsInvalidation = false
                    complete = onComplete
                    EncodingInputSettlement.Transferred
                } else {
                    EncodingInputSettlement.Settled
                }
            },
        )
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val initialActive = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

                platform.deliverSourceFrame(rgbaSeed = 29)
                harness.driveUntil { encoder.submissions.size == 1 }
                val initialSubmission = encoder.submissions.single()
                assertFixtureRgba(initialSubmission.copyPixels(), widthPx = 8, heightPx = 6, seed = 29)
                complete(TransferredInputResult.TargetReadinessInvalidated)
                harness.driveUntil { encoder.preparations.size == 2 }
                val reconfiguring = assertIs<ScreenCaptureState.Reconfiguring>(harness.session.state.value)
                assertEquals(initialActive.requestedParameters, reconfiguring.requestedParameters)
                assertSame(initialActive.outputInfo, reconfiguring.lastOutputInfo)
                assertEquals(initialActive.isCapturedContentVisible, reconfiguring.isCapturedContentVisible)
                val paused = encoder.inputChanges.filterIsInstance<CaptureInputChange.Paused>().single()
                assertTrue(paused.imageContinuityLost)
                assertFalse(paused.frameRateChanged)

                // The recorder would lend if asked. A new source while preparation is pending must stay queued.
                platform.deliverSourceFrame(rgbaSeed = 83)
                drainAcceptedSessionWork(harness)
                assertEquals(reconfiguring, harness.session.state.value)
                assertEquals(listOf(initialSubmission.loan), encoder.borrowed)
                assertEquals(listOf(initialSubmission), encoder.submissions)

                successorPreparation.prepared()
                harness.driveUntil { encoder.submissions.size == 2 }
                val recovered = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                val successor = encoder.submissions.last()
                assertEquals(initialActive, recovered)
                assertNotSame(initialSubmission.revision, successor.revision)
                assertSame(successor.revision, encoder.inputChanges.filterIsInstance<CaptureInputChange.Active>().last().revision)
                assertSame(recovered.outputInfo, successor.revision.outputInfo)
                assertSame(CaptureRevision.Status.Active, successor.statusAtSubmit)
                assertFixtureRgba(successor.copyPixels(), widthPx = 8, heightPx = 6, seed = 83)
                assertTrue(encoder.discarded.isEmpty())

                harness.session.requestStop()
                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                val finalStats = harness.session.stats.value
                assertEquals(2L, finalStats.capturedFrameCount)
                assertEquals(0L, finalStats.inputDropReasonCount)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    @Test
    fun transferKeepsOneProductionAndExactCompletionReleasesLatestSource() = runTest {
        val platform = CapturePlatformFixture()
        var firstSubmission = true
        lateinit var complete: (TransferredInputResult) -> Unit
        val encoder = RecordingRgbaEncoderSession(submitInput = { _, onComplete ->
            if (firstSubmission) {
                firstSubmission = false
                complete = onComplete
            } else {
                // A synchronous callback is legal when this handback returns Transferred.
                onComplete(EncodingInputSettlement.Settled)
            }
            EncodingInputSettlement.Transferred
        })
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)

                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 17)
                check(harness.enterNextControlTask())
                harness.clock.setDefaultNanos(1_200_000_000L)
                platform.runOnceDuringNextReadback {
                    // A new source cannot change bytes for the frame already latched by this read.
                    platform.deliverSourceFrame(rgbaSeed = 31)
                }
                check(harness.enterNextCaptureTask())
                harness.clock.setDefaultNanos(1_400_000_000L)
                harness.driveUntil { encoder.submissions.size == 1 }

                val first = encoder.submissions.single()
                assertSame(encoder.borrowed.single(), first.loan)
                assertSame(active.outputInfo, first.revision.outputInfo)
                assertEquals(1_000_000_000L, first.presentationTimeNs)
                assertFixtureRgba(first.copyPixels(), widthPx = 8, heightPx = 6, seed = 17)

                platform.deliverSourceFrame(rgbaSeed = 41)
                drainAcceptedSessionWork(harness)
                platform.deliverSourceFrame(rgbaSeed = 67)
                drainAcceptedSessionWork(harness)
                assertEquals(listOf(first.loan), encoder.borrowed)
                assertEquals(listOf(first), encoder.submissions)
                assertEquals(1, platform.sourceUpdateCount())

                complete(EncodingInputSettlement.Settled)
                harness.driveUntil { encoder.submissions.size == 2 }
                val second = encoder.submissions.last()
                assertSame(first.revision, second.revision)
                assertSame(encoder.borrowed.last(), second.loan)
                assertFixtureRgba(second.copyPixels(), widthPx = 8, heightPx = 6, seed = 67)

                platform.deliverSourceFrame(rgbaSeed = 93)
                harness.driveUntil { encoder.submissions.size == 3 }
                drainAcceptedSessionWork(harness)
                assertFixtureRgba(encoder.submissions.last().copyPixels(), widthPx = 8, heightPx = 6, seed = 93)
                assertEquals(encoder.borrowed, encoder.submissions.map { it.loan })
                assertTrue(encoder.discarded.isEmpty())
                assertEquals(active, harness.session.state.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-03
    // Verification: SES-06
    @Test
    fun onlyCurrentPreparationAvailabilityCanResumeABusySource() = runTest {
        val platform = CapturePlatformFixture()
        val preparations = mutableListOf<EncoderInputEvents>()
        val recorder = RecordingRgbaEncoderSession(prepareInput = { _, events ->
            preparations += events
            events.prepared()
        })
        var inputAvailable = false
        var borrowAttempts = 0
        val encoder = object : EncoderSession by recorder {
            override fun tryBorrow(): EncoderInputResult {
                borrowAttempts += 1
                return if (inputAvailable) recorder.tryBorrow() else EncoderInputResult.Busy
            }
        }
        sessionHarness(platform, encoder).use { harness ->
            try {
                startActiveSession(harness, parameters)
                drainAcceptedSessionWork(harness)
                val previousPreparation = preparations.single()
                val updated = parameters.copy(outputSize = OutputSize.TargetSize(4, 4, OutputSize.ContentMode.Stretch))
                harness.session.updateParameters(updated)
                harness.driveUntil {
                    (harness.session.state.value as? ScreenCaptureState.Active)?.requestedParameters == updated
                }
                drainAcceptedSessionWork(harness)
                assertEquals(2, preparations.size)
                val currentPreparation = preparations.last()
                assertNotSame(previousPreparation, currentPreparation)
                val currentRevision = recorder.inputChanges.filterIsInstance<CaptureInputChange.Active>().last().revision

                platform.deliverSourceFrame(rgbaSeed = 59)
                drainAcceptedSessionWork(harness)
                assertEquals(1, borrowAttempts)
                assertEquals(0, platform.sourceUpdateCount())
                assertTrue(recorder.borrowed.isEmpty())

                // The sink can lend now, but the obsolete preparation has no authority to wake Control.
                inputAvailable = true
                previousPreparation.inputAvailable()
                drainAcceptedSessionWork(harness)
                assertEquals(1, borrowAttempts)
                assertEquals(0, platform.sourceUpdateCount())
                assertTrue(recorder.submissions.isEmpty())

                currentPreparation.inputAvailable()
                harness.driveUntil { recorder.submissions.size == 1 }
                drainAcceptedSessionWork(harness)
                val submitted = recorder.submissions.single()
                assertEquals(2, borrowAttempts)
                assertEquals(1, platform.sourceUpdateCount())
                assertSame(recorder.borrowed.single(), submitted.loan)
                assertSame(currentRevision, submitted.revision)
                assertFixtureRgba(submitted.copyPixels(), widthPx = 4, heightPx = 4, seed = 59)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun sessionHarness(platform: CapturePlatformFixture, encoder: EncoderSession): SessionHarness =
        SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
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
        val parameters = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    }
}
