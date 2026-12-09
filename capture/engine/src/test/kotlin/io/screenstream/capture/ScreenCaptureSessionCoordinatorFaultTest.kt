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
import io.screenstream.capture.testutil.DispatchOutcome
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class ScreenCaptureSessionCoordinatorFaultTest {
    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun obsoleteReadDispatchRejectionKeepsItsCauseAndDiscardsTheExactLoan() = runTest {
        checkObsoleteReadDispatchRejection(postFailure = null)
        checkObsoleteReadDispatchRejection(postFailure = IllegalArgumentException("Read post failed"))
        checkObsoleteReadDispatchRejection(
            postFailure = IllegalArgumentException("Read post failed before discard"),
            discardFailure = EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Discard failed")),
        )
    }

    private suspend fun TestScope.checkObsoleteReadDispatchRejection(
        postFailure: Exception?,
        discardFailure: EncoderInputFailure? = null,
    ) {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession(discardInput = { discardFailure ?: EncodingInputSettlement.Settled })
        sessionHarness(platform, encoder).use { harness ->
            val session = harness.session
            val diagnostic = terminalDiagnostic(session)
            try {
                startActiveSession(harness, INITIAL)
                drainAcceptedSessionWork(harness)
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                val previousStats = session.stats.value

                // The Read is selected before the post hook admits the newer request.
                harness.runBeforeNextCapturePost { session.updateParameters(NEWER) }
                harness.setNextCapturePostOutcome(dispatchRejection(postFailure))
                platform.deliverSourceFrame(rgbaSeed = 17)
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                drainAcceptedSessionWork(harness)

                assertFailed(session, ScreenCaptureProblem.InternalFailure, NEWER, previousOutput)
                assertRejectionCause(postFailure, withTimeout(1.seconds) { diagnostic.await() }.cause)
                assertSame(encoder.borrowed.single(), encoder.discarded.single())
                assertTrue(encoder.submissions.isEmpty())
                assertEquals(previousStats, session.stats.value)
            } finally {
                diagnostic.cancel()
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    @Test
    fun obsoleteApplyDispatchRejectionKeepsItsCauseAndPreviousOutput() = runTest {
        for (postFailure in listOf(null, IllegalArgumentException("Apply post failed"))) {
            val platform = CapturePlatformFixture()
            sessionHarness(platform, RecordingRgbaEncoderSession()).use { harness ->
                val session = harness.session
                val diagnostic = terminalDiagnostic(session)
                try {
                    startActiveSession(harness, INITIAL)
                    drainAcceptedSessionWork(harness)
                    val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo

                    harness.runBeforeNextCapturePost { session.updateParameters(NEWER) }
                    harness.setNextCapturePostOutcome(dispatchRejection(postFailure))
                    session.updateParameters(SMALLER)
                    harness.driveUntil { session.state.value is ScreenCaptureState.Failed }

                    assertFailed(session, ScreenCaptureProblem.InternalFailure, NEWER, previousOutput)
                    assertRejectionCause(postFailure, withTimeout(1.seconds) { diagnostic.await() }.cause)
                } finally {
                    diagnostic.cancel()
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    // Verification: API-03
    // Verification: SES-06
    @Test
    fun openDispatchRejectionFailsStartWithItsCause() = runTest {
        for (postFailure in listOf(null, IllegalArgumentException("Open post failed"))) {
            val platform = CapturePlatformFixture()
            sessionHarness(platform, RecordingRgbaEncoderSession()).use { harness ->
                val session = harness.session
                try {
                    harness.setNextCapturePostOutcome(dispatchRejection(postFailure))
                    val startup = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { session.start(INITIAL) } }
                    harness.driveUntil { startup.isCompleted }

                    val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                    assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
                    assertRejectionCause(postFailure, failure.cause)
                    assertFailed(session, ScreenCaptureProblem.InternalFailure, INITIAL, previousOutput = null)
                } finally {
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    // Verification: SES-06
    // Verification: SES-07
    // Verification: INP-01
    @Test
    fun unpairedSubmitThrowAfterObsolescenceFailsAndWithholdsClose() = runTest {
        val platform = CapturePlatformFixture()
        val cause = IllegalStateException("Submit threw without reporting completion")
        lateinit var session: ScreenCaptureSession
        val recorder = RecordingRgbaEncoderSession(submitInput = { submission, _ ->
            session.updateParameters(NEWER)
            check(submission.revision.status == CaptureRevision.Status.Obsolete)
            throw cause
        })
        val encoder = CloseRecordingEncoder(recorder)
        sessionHarness(platform, encoder).use { harness ->
            session = harness.session
            val diagnostic = terminalDiagnostic(session)
            try {
                startActiveSession(harness, INITIAL)
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                platform.deliverSourceFrame(rgbaSeed = 29)
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { session.stop() }

                assertFailed(session, ScreenCaptureProblem.InternalFailure, NEWER, previousOutput)
                assertSame(cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
                assertSame(recorder.borrowed.single(), recorder.submissions.single().loan)
                assertTrue(recorder.discarded.isEmpty())
                assertEquals(1L, session.stats.value.capturedFrameCount)
                assertEquals(1L, session.stats.value.failedInputDropCount)
                assertEquals(0L, session.stats.value.staleInputDropCount)
                assertEquals(0, encoder.closeRequests.get())
            } finally {
                diagnostic.cancel()
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    // Verification: SES-07
    // Verification: INP-01
    @Test
    fun obsoleteSrgbFillDiscardThrowFailsAndWithholdsClose() = runTest {
        checkReadDiscardThrow(DataSpace.DATASPACE_SRGB, obsolete = true, expectedProblem = ScreenCaptureProblem.InternalFailure)
    }

    // Verification: P3-02
    // Verification: SES-06
    // Verification: SES-07
    // Verification: INP-01
    @Test
    fun currentDisplayP3KeepsItsProblemWhenDiscardThrows() = runTest {
        checkReadDiscardThrow(DataSpace.DATASPACE_DISPLAY_P3, obsolete = false, expectedProblem = ScreenCaptureProblem.UnsupportedColorSpace)
    }

    // Verification: P3-03
    // Verification: SES-06
    // Verification: SES-07
    // Verification: INP-01
    @Test
    fun obsoleteDisplayP3DiscardThrowFailsWithTheOriginalCause() = runTest {
        checkReadDiscardThrow(DataSpace.DATASPACE_DISPLAY_P3, obsolete = true, expectedProblem = ScreenCaptureProblem.InternalFailure)
    }

    private suspend fun TestScope.checkReadDiscardThrow(
        dataSpace: Int,
        obsolete: Boolean,
        expectedProblem: ScreenCaptureProblem,
    ) {
        val platform = CapturePlatformFixture()
        val cause = IllegalStateException("Discard threw")
        val recorder = RecordingRgbaEncoderSession(discardInput = { throw cause })
        val encoder = CloseRecordingEncoder(recorder)
        sessionHarness(platform, encoder).use { harness ->
            val session = harness.session
            val diagnostic = terminalDiagnostic(session)
            try {
                startActiveSession(harness, INITIAL)
                drainAcceptedSessionWork(harness)
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                platform.deliverSourceFrame(rgbaSeed = 43, dataSpace = dataSpace)
                if (obsolete) {
                    check(harness.enterNextControlTask())
                    val pendingRead = checkNotNull(harness.claimNextCaptureTask())
                    session.updateParameters(NEWER)
                    pendingRead.run()
                }
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { session.stop() }

                assertFailed(session, expectedProblem, if (obsolete) NEWER else INITIAL, previousOutput)
                if (expectedProblem == ScreenCaptureProblem.InternalFailure) {
                    assertSame(cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
                }
                assertSame(recorder.borrowed.single(), recorder.discarded.single())
                assertTrue(recorder.submissions.isEmpty())
                assertEquals(1L, session.stats.value.failedInputDropCount)
                val expectedFills = if (dataSpace == DataSpace.DATASPACE_SRGB) 1L else 0L
                assertEquals(expectedFills, session.stats.value.capturedFrameCount)
                assertEquals(expectedFills, session.stats.value.staleInputDropCount)
                assertEquals(0, encoder.closeRequests.get())
            } finally {
                diagnostic.cancel()
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun currentConstructionDiscardKeepsReturnedProblemAndCause() = runTest {
        val failure = EncoderInputFailure(
            ScreenCaptureProblem.ResourceExhausted,
            IllegalStateException("Construction discard returned a failure"),
        )
        checkConstructionDiscard(obsolete = false, expectedFailure = failure) { failure }
    }

    // Verification: SES-06
    // Verification: SES-07
    @Test
    fun obsoleteConstructionDiscardAllowsFreshOutputWithEitherNormalReturn() = runTest {
        checkConstructionDiscard(obsolete = true) { EncodingInputSettlement.Settled }
        checkConstructionDiscard(obsolete = true) {
            EncoderInputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Obsolete discard returned a failure"))
        }
    }

    // Verification: SES-06
    // Verification: SES-07
    // Verification: INP-01
    @Test
    fun constructionDiscardThrowFailsCurrentAndObsoleteWorkAndWithholdsClose() = runTest {
        for (obsolete in listOf(false, true)) {
            val cause = IllegalStateException("Construction discard threw")
            checkConstructionDiscard(
                obsolete = obsolete,
                expectedFailure = EncoderInputFailure(ScreenCaptureProblem.InternalFailure, cause),
                closeWithheld = true,
            ) { throw cause }
        }
    }

    private suspend fun TestScope.checkConstructionDiscard(
        obsolete: Boolean,
        expectedFailure: EncoderInputFailure? = null,
        closeWithheld: Boolean = false,
        discardConstruction: () -> EncodingInputSettlement.Immediate,
    ) {
        val platform = CapturePlatformFixture()
        val recorder = RecordingRgbaEncoderSession()
        val constructionDiscards = mutableListOf<EncoderInputResult.Borrowed>()
        val constructionSubmissions = mutableListOf<EncoderInputResult.Borrowed>()
        lateinit var session: ScreenCaptureSession
        lateinit var constructionLoan: EncoderInputResult.Borrowed
        var firstBorrow = true
        val encoder = CloseRecordingEncoder(object : EncoderSession by recorder {
            override fun tryBorrow(): EncoderInputResult {
                if (!firstBorrow) return recorder.tryBorrow()
                firstBorrow = false
                val byteCount = if (obsolete) recorder.preparations.single().byteCount else 1
                constructionLoan = object : EncoderInputResult.Borrowed(ByteBuffer.allocateDirect(byteCount)) {
                    override fun discard(): EncodingInputSettlement.Immediate {
                        constructionDiscards += this
                        return discardConstruction()
                    }

                    override fun submit(
                        revision: CaptureRevision,
                        presentationTimeNs: Long,
                        onComplete: (TransferredInputResult) -> Unit,
                    ): EncodingInputSettlement {
                        constructionSubmissions += this
                        return EncodingInputSettlement.Settled
                    }
                }
                // Changing the layout also invalidates the retained source. Recovery then needs a fresh frame.
                if (obsolete) session.updateParameters(SMALLER)
                return constructionLoan
            }
        })
        sessionHarness(platform, encoder).use { harness ->
            session = harness.session
            val diagnostic = terminalDiagnostic(session)
            try {
                startActiveSession(harness, INITIAL)
                drainAcceptedSessionWork(harness)
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                val previousStats = session.stats.value
                // Make an accounting change observable even if the returned discard lets the run continue.
                harness.clock.setDefaultNanos(1_000_000_000L)
                platform.deliverSourceFrame(rgbaSeed = 53)
                drainAcceptedSessionWork(harness)

                assertSame(constructionLoan, constructionDiscards.single())
                assertTrue(constructionSubmissions.isEmpty())
                assertTrue(recorder.submissions.isEmpty())
                assertEquals(previousStats, session.stats.value)
                if (expectedFailure != null) {
                    assertFailed(session, expectedFailure.problem, if (obsolete) SMALLER else INITIAL, previousOutput)
                    assertSame(expectedFailure.cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
                    if (closeWithheld) assertEquals(0, encoder.closeRequests.get())
                } else {
                    val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                    assertEquals(SMALLER, active.requestedParameters)
                    platform.deliverSourceFrame(rgbaSeed = 89)
                    harness.driveUntil { recorder.submissions.isNotEmpty() }
                    val fresh = recorder.submissions.single()
                    assertEquals(active.outputInfo, fresh.revision.outputInfo)
                    assertEquals(89.toByte(), fresh.copyPixels()[0])
                }
            } finally {
                diagnostic.cancel()
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: INP-01
    @Test
    fun failureFromDisplacedPreparationIsIgnoredAndCurrentFailureEndsTheRun() = runTest {
        val platform = CapturePlatformFixture()
        val preparations = mutableListOf<EncoderInputEvents>()
        val encoder = RecordingRgbaEncoderSession(prepareInput = { _, events ->
            preparations += events
            events.prepared()
        })
        sessionHarness(platform, encoder).use { harness ->
            val session = harness.session
            val diagnostic = terminalDiagnostic(session)
            try {
                startActiveSession(harness, INITIAL)
                val displaced = preparations.single()
                session.updateParameters(SMALLER)
                harness.driveUntil {
                    (session.state.value as? ScreenCaptureState.Active)?.requestedParameters == SMALLER
                }
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                val current = preparations.last()

                displaced.failed(IllegalStateException("Displaced preparation failed"))
                drainAcceptedSessionWork(harness)
                assertEquals(active, session.state.value)
                platform.deliverSourceFrame(rgbaSeed = 107)
                harness.driveUntil { encoder.submissions.isNotEmpty() }
                val fresh = encoder.submissions.single()
                assertEquals(active.outputInfo, fresh.revision.outputInfo)
                assertEquals(107.toByte(), fresh.copyPixels()[0])

                val cause = IllegalStateException("Current preparation failed")
                current.failed(cause)
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                assertFailed(session, ScreenCaptureProblem.InternalFailure, SMALLER, active.outputInfo)
                assertSame(cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
            } finally {
                diagnostic.cancel()
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: API-03
    @Test
    fun openCompletionWakeRejectionFailsStartup() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        sessionHarness(platform, encoder).use { harness ->
            val session = harness.session
            val observedStates = mutableListOf<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { observedStates += it }
            }
            val startup = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { session.start(INITIAL) } }
            try {
                harness.driveUntil { harness.pendingCaptureTaskCount() > 0 }
                val open = checkNotNull(harness.claimNextCaptureTask())
                drainAcceptedSessionWork(harness)
                // With Open held, no other Capture completion can consume this Control-post rejection.
                harness.setNextControlPostOutcome(DispatchOutcome.Reject)
                open.run()
                harness.driveUntil { startup.isCompleted }

                val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertFailed(session, ScreenCaptureProblem.InternalFailure, INITIAL, previousOutput = null)
                assertTrue(observedStates.none { it is ScreenCaptureState.Active })
                assertEquals(0, encoder.borrowAttempts)
            } finally {
                collector.cancel()
                startup.cancel()
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: OBS-01
    @Test
    fun retainedRevisionCanReportADiagnosticAfterTerminalState() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        sessionHarness(platform, encoder).use { harness ->
            val session = harness.session
            try {
                startActiveSession(harness, INITIAL)
                val revision = encoder.inputChanges.filterIsInstance<CaptureInputChange.Active>().single().revision
                requestStopAndDrainSession(harness)
                withTimeout(1.seconds) { session.stop() }
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                val finalStats = session.stats.value
                val report = async(start = CoroutineStart.UNDISPATCHED) {
                    session.diagnosticEvents.first { it.source == "TestEncoder" && it.eventName == "LateReport" }
                }

                revision.reportDiagnostic("TestEncoder", "LateReport", "Reported after terminal State", cause = null)

                withTimeout(1.seconds) { report.await() }
                drainAcceptedSessionWork(harness)
                assertEquals(terminal, session.state.value)
                assertEquals(finalStats, session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun TestScope.terminalDiagnostic(session: ScreenCaptureSession) =
        backgroundScope.async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            session.diagnosticEvents.first { it.eventName == "TerminalFailure" }
        }

    private fun assertFailed(
        session: ScreenCaptureSession,
        problem: ScreenCaptureProblem,
        requested: ScreenCaptureParameters,
        previousOutput: CaptureOutputInfo?,
    ) {
        val state = assertIs<ScreenCaptureState.Failed>(session.state.value)
        assertEquals(problem, state.problem)
        assertEquals(requested, state.requestedParameters)
        assertEquals(previousOutput, state.lastOutputInfo)
    }

    private fun dispatchRejection(cause: Exception?): DispatchOutcome =
        if (cause == null) DispatchOutcome.Reject else DispatchOutcome.Throw(cause)

    private fun assertRejectionCause(expected: Exception?, actual: Throwable?) {
        if (expected == null) assertIs<IllegalStateException>(actual) else assertSame(expected, actual)
    }

    private fun sessionHarness(platform: CapturePlatformFixture, encoder: EncoderSession): SessionHarness = SessionHarness(
        bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = Build.VERSION_CODES.TIRAMISU,
        projection = platform.projection,
        projectionPlatform = platform.projectionPlatform,
        eglPlatform = platform.eglPlatform,
        glesPlatform = platform.glesPlatform,
        targetPlatform = platform.targetPlatform,
        encoderSessionOverride = encoder,
    )

    private class CloseRecordingEncoder(delegate: EncoderSession) : EncoderSession by delegate {
        val closeRequests = AtomicInteger()

        override fun requestClose() {
            closeRequests.incrementAndGet()
        }
    }

    private companion object {
        val INITIAL = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val SMALLER = INITIAL.copy(outputSize = OutputSize.ScaleFactor(0.5))
        val NEWER = INITIAL.copy(frameRate = FrameRate.MaxFps(15))
    }
}
