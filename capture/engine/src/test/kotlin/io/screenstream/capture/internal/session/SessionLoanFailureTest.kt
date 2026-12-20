package io.screenstream.capture.internal.session

import android.hardware.DataSpace
import android.os.Build
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaLoan
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionLoanFailureTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val halfSize = FULL_SIZE_PARAMETERS.copy(outputSize = OutputSize.ScaleFactor(0.5))
    private val rateChange = FULL_SIZE_PARAMETERS.copy(frameRate = FrameRate.MaxFps(15))

    @Test
    fun unpairedSubmitThrowAfterObsolescenceFailsAndWithholdsClose() = runTest {
        val platform = CapturePlatformFixture()
        val cause = IllegalStateException("Submit threw without reporting completion")
        lateinit var session: ScreenCaptureSession
        val recorder = RecordingRgbaSession(submitInput = { submission ->
            assertTrue(session.tryUpdate(rateChange))
            assertSame(CaptureRevision.Status.Obsolete, submission.revision.status)
            throw cause
        })
        shutdownHarness(platform, sink = recorder).useForShutdownTest { harness ->
            session = harness.session
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                platform.deliverSourceFrame(rgbaSeed = 29)
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                harness.drainAcceptedWork()
                session.assertPublishedShutdown()

                assertCaptureFailure(session, ScreenCaptureProblem.InternalFailure, rateChange, previousOutput)
                assertSame(cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
                val submission = recorder.submissions.single()
                assertSame(recorder.borrowed.single(), submission.loan)
                assertSubmittedRgba(submission, previousOutput, seed = 29)
                assertTrue(recorder.discarded.isEmpty())
                assertEquals(1L, session.stats.value.capturedFrameCount)
                assertEquals(1L, session.stats.value.failedInputDropCount)
                assertEquals(0L, session.stats.value.staleInputDropCount)
                assertEquals(0, recorder.closeRequestCount)
            } finally {
                diagnostic.cancel()
            }
        }
    }

    @Test
    fun obsoleteSrgbFillDiscardThrowFailsAndWithholdsClose() = runTest {
        checkReadDiscardThrow(DataSpace.DATASPACE_SRGB, obsolete = true, expectedProblem = ScreenCaptureProblem.InternalFailure)
    }

    @Test
    fun currentDisplayP3KeepsItsProblemWhenDiscardThrows() = runTest {
        checkReadDiscardThrow(DataSpace.DATASPACE_DISPLAY_P3, obsolete = false, expectedProblem = ScreenCaptureProblem.UnsupportedColorSpace)
    }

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
        val recorder = RecordingRgbaSession(discardInput = { throw cause })
        shutdownHarness(platform, sink = recorder).useForShutdownTest { harness ->
            val session = harness.session
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                harness.drainAcceptedWork()
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                platform.deliverSourceFrame(rgbaSeed = 43, dataSpace = dataSpace)
                if (obsolete) {
                    check(harness.enterNextControlTask())
                    assertTrue(session.tryUpdate(rateChange))
                    check(harness.enterNextCaptureTask())
                }
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                harness.drainAcceptedWork()
                session.assertPublishedShutdown()

                assertCaptureFailure(session, expectedProblem, if (obsolete) rateChange else FULL_SIZE_PARAMETERS, previousOutput)
                if (expectedProblem == ScreenCaptureProblem.InternalFailure) {
                    assertSame(cause, withTimeout(1.seconds) { diagnostic.await() }.cause)
                }
                assertSame(recorder.borrowed.single(), recorder.discarded.single())
                assertTrue(recorder.submissions.isEmpty())
                assertEquals(1L, session.stats.value.failedInputDropCount)
                val expectedFills = if (dataSpace == DataSpace.DATASPACE_SRGB) 1L else 0L
                assertEquals(expectedFills, session.stats.value.capturedFrameCount)
                assertEquals(expectedFills, session.stats.value.staleInputDropCount)
                assertEquals(0, recorder.closeRequestCount)
            } finally {
                diagnostic.cancel()
            }
        }
    }

    @Test
    fun malformedCurrentLoanIsDiscardedWithoutAccountingAndNormalReturnAllowsClose() = runTest {
        checkDiscardBeforeReadInstallation(obsolete = false, expectedFailure = InputFailure(ScreenCaptureProblem.InternalFailure)) {
            Handback.Done
        }
    }

    @Test
    fun malformedLoanDiscardFailureKeepsTheReturnedProblemAndCause() = runTest {
        val failure = InputFailure(
            ScreenCaptureProblem.ResourceExhausted,
            IllegalStateException("Construction discard returned a failure"),
        )
        checkDiscardBeforeReadInstallation(obsolete = false, expectedFailure = failure) { failure }
    }

    @Test
    fun updateDuringBorrowAllowsFreshOutputAfterEitherDiscardReturn() = runTest {
        checkDiscardBeforeReadInstallation(obsolete = true) { Handback.Done }
        checkDiscardBeforeReadInstallation(obsolete = true) {
            InputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Obsolete discard returned a failure"))
        }
    }

    @Test
    fun discardThrowBeforeReadInstallationFailsEvenObsoleteWorkAndWithholdsClose() = runTest {
        for (obsolete in listOf(false, true)) {
            val cause = IllegalStateException("Construction discard threw")
            checkDiscardBeforeReadInstallation(
                obsolete = obsolete,
                expectedFailure = InputFailure(ScreenCaptureProblem.InternalFailure, cause),
                closeWithheld = true,
            ) { throw cause }
        }
    }

    private suspend fun TestScope.checkDiscardBeforeReadInstallation(
        obsolete: Boolean,
        expectedFailure: InputFailure? = null,
        closeWithheld: Boolean = false,
        discardResult: () -> Handback.Immediate,
    ) {
        val platform = CapturePlatformFixture()
        val discardedLoans = mutableListOf<RgbaLoan>()
        val submittedLoans = mutableListOf<RgbaLoan>()
        lateinit var session: ScreenCaptureSession
        lateinit var firstLoan: RgbaLoan
        var firstBorrow = true
        val recorder = RecordingRgbaSession(borrowInput = { input, lend ->
            if (!firstBorrow) {
                lend()
            } else {
                firstBorrow = false
                // Use a valid loan when invalidating the revision during borrow. Otherwise isolate
                // construction failure with an undersized buffer and the original current revision.
                val byteCount = if (obsolete) input.layout.byteCount else 1
                firstLoan = object : RgbaLoan(ByteBuffer.allocateDirect(byteCount)) {
                    override fun discard(): Handback.Immediate {
                        discardedLoans += this
                        return discardResult()
                    }

                    override fun submit(frame: FrameSubmission): Handback {
                        submittedLoans += this
                        return Handback.Done
                    }
                }
                if (obsolete) assertTrue(session.tryUpdate(halfSize))
                firstLoan
            }
        })
        shutdownHarness(platform, sink = recorder).useForShutdownTest { harness ->
            session = harness.session
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                harness.drainAcceptedWork()
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                val previousStats = session.stats.value
                // Make an accounting change observable even if the returned discard lets the run continue.
                harness.clock.setDefaultNanos(1_000_000_000L)
                val readAttempted = AtomicBoolean()
                platform.probeReadCalls(readAttempted).use {
                    platform.deliverSourceFrame(rgbaSeed = 53)
                    harness.drainAcceptedWork()
                }
                assertFalse(readAttempted.get())

                assertSame(firstLoan, recorder.borrowed.single())
                assertSame(firstLoan, discardedLoans.single())
                assertTrue(submittedLoans.isEmpty())
                assertTrue(recorder.submissions.isEmpty())
                assertEquals(previousStats, session.stats.value)
                if (expectedFailure != null) {
                    assertCaptureFailure(session, expectedFailure.problem, if (obsolete) halfSize else FULL_SIZE_PARAMETERS, previousOutput)
                    val cause = withTimeout(1.seconds) { diagnostic.await() }.cause
                    if (expectedFailure.cause == null) assertNotNull(cause)
                    else assertSame(expectedFailure.cause, cause)
                    assertEquals(1, recorder.cutoffRequestCount)
                    assertEquals(if (closeWithheld) 0 else 1, recorder.closeRequestCount)
                    session.assertPublishedShutdown()
                } else {
                    val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                    assertEquals(halfSize, active.requestedParameters)
                    platform.deliverSourceFrame(rgbaSeed = 89)
                    harness.driveUntil { recorder.submissions.isNotEmpty() }
                    val fresh = recorder.submissions.single()
                    assertSubmittedRgba(fresh, active.outputInfo, seed = 89)
                }
            } finally {
                diagnostic.cancel()
            }
        }
    }
}
