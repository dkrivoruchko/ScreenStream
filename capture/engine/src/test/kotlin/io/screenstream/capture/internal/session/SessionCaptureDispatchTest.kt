package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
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
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionCaptureDispatchTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val halfSize = FULL_SIZE_PARAMETERS.copy(outputSize = OutputSize.ScaleFactor(0.5))
    private val rateChange = FULL_SIZE_PARAMETERS.copy(frameRate = FrameRate.MaxFps(15))

    @Test
    fun obsoleteReadDispatchRejectionKeepsItsCauseAndDiscardsTheExactLoan() = runTest {
        checkObsoleteReadDispatchRejection(postFailure = null)
    }

    @Test
    fun throwingReadPostKeepsItsCauseAcrossSuccessfulAndFailedDiscardReturns() = runTest {
        checkObsoleteReadDispatchRejection(postFailure = IllegalArgumentException("Read post failed"))
        checkObsoleteReadDispatchRejection(
            postFailure = IllegalArgumentException("Read post failed before discard"),
            discard = { InputFailure(ScreenCaptureProblem.ResourceExhausted, IllegalStateException("Discard failed")) },
        )
    }

    @Test
    fun rejectedReadKeepsDispatchCauseWhenDiscardThrowsAndPreventsClose() = runTest {
        checkObsoleteReadDispatchRejection(
            postFailure = IllegalArgumentException("Read post failed"),
            expectClose = false,
            discard = { throw IllegalStateException("Loan handback unresolved") },
        )
    }

    private suspend fun TestScope.checkObsoleteReadDispatchRejection(
        postFailure: Exception?,
        expectClose: Boolean = true,
        discard: () -> Handback.Immediate = { Handback.Done },
    ) {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession(discardInput = { discard() })
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                harness.drainAcceptedWork()
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                val previousStats = session.stats.value

                // The Read is selected before the post hook admits the newer request.
                harness.runBeforeNextCapturePost { assertTrue(session.tryUpdate(rateChange)) }
                harness.setNextCapturePostOutcome(dispatchRejection(postFailure))
                platform.deliverSourceFrame(rgbaSeed = 17)
                harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                harness.drainAcceptedWork()

                assertCaptureFailure(session, ScreenCaptureProblem.InternalFailure, rateChange, previousOutput)
                assertRejectionCause("Read", postFailure, withTimeout(1.seconds) { diagnostic.await() }.cause)
                assertSame(sink.borrowed.single(), sink.discarded.single())
                assertTrue(sink.submissions.isEmpty())
                assertEquals(previousStats, session.stats.value)
                assertEquals(1, sink.cutoffRequestCount)
                assertEquals(if (expectClose) 1 else 0, sink.closeRequestCount)
                session.assertPublishedShutdown()
                harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
            } finally {
                diagnostic.cancel()
            }
        }
    }

    @Test
    fun obsoleteApplyDispatchRejectionKeepsItsCauseAndPreviousOutput() = runTest {
        for (postFailure in listOf(null, IllegalArgumentException("Apply post failed"))) {
            val platform = CapturePlatformFixture()
            shutdownHarness(platform).useForShutdownTest { harness ->
                val session = harness.session
                val diagnostic = collectTerminalDiagnostic(session)
                try {
                    startReadySession(harness, FULL_SIZE_PARAMETERS)
                    harness.drainAcceptedWork()
                    val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo

                    harness.runBeforeNextCapturePost { assertTrue(session.tryUpdate(rateChange)) }
                    harness.setNextCapturePostOutcome(dispatchRejection(postFailure))
                    assertTrue(session.tryUpdate(halfSize))
                    harness.driveUntil { session.state.value is ScreenCaptureState.Failed }

                    assertCaptureFailure(session, ScreenCaptureProblem.InternalFailure, rateChange, previousOutput)
                    assertRejectionCause("Apply", postFailure, withTimeout(1.seconds) { diagnostic.await() }.cause)
                    harness.drainAcceptedWork()
                    session.assertPublishedShutdown()
                    harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
                } finally {
                    diagnostic.cancel()
                }
            }
        }
    }

    @Test
    fun stopDuringRejectedApplyKeepsThePreviousOutputAndRequestsBothLanesToQuit() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
            val initialPreparation = sink.preparations.single()

            harness.runBeforeNextCapturePost { session.requestStop() }
            harness.setNextCapturePostOutcome(DispatchOutcome.Reject)
            assertTrue(session.tryUpdate(halfSize))

            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.drainAndAwaitShutdown())
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(halfSize, stopped.requestedParameters)
            assertEquals(previousOutput, stopped.lastOutputInfo)
            assertSame(initialPreparation, sink.preparations.single())
            assertTrue(sink.borrowed.isEmpty())
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
        }
    }

    @Test
    fun openDispatchRejectionFailsStartWithItsCause() = runTest {
        for (postFailure in listOf(null, IllegalArgumentException("Open post failed"))) {
            val platform = UnopenedCapturePlatform()
            shutdownHarness(platform).useForShutdownTest { harness ->
                val session = harness.session
                harness.setNextCapturePostOutcome(dispatchRejection(postFailure))
                val startup = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { session.start(FULL_SIZE_PARAMETERS) } }
                harness.driveUntil { startup.isCompleted }

                val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertRejectionCause("Open", postFailure, failure.cause)
                assertCaptureFailure(session, ScreenCaptureProblem.InternalFailure, FULL_SIZE_PARAMETERS, previousOutput = null)
                harness.drainAcceptedWork()
                platform.verifyNoCaptureOpened()
                session.assertPublishedShutdown()
                harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = true)
            }
        }
    }

    @Test
    fun rejectedOpenCompletionWakeFailsStartupBeforeSinkPreparation() = runTest {
        checkOpenCompletionWakeFailure(earlyContentFacts = false)
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun throwingOpenCompletionWakeFailsStartupDespiteEarlyResizeAndVisibility() = runTest {
        checkOpenCompletionWakeFailure(earlyContentFacts = true)
    }

    private suspend fun TestScope.checkOpenCompletionWakeFailure(earlyContentFacts: Boolean) {
        val platform = CapturePlatformFixture()
        val wakeFailure = IllegalStateException("Open completion wake could not be posted")
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            if (earlyContentFacts) {
                platform.onInitialDisplayCreation = {
                    platform.deliverCapturedContentResize(6, 4)
                    platform.deliverCapturedContentVisibilityChanged(true)
                    harness.setNextControlPostOutcome(DispatchOutcome.Throw(wakeFailure))
                }
            }
            val session = harness.session
            val observedStates = mutableListOf<ScreenCaptureState>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                session.state.collect { observedStates += it }
            }
            val startup = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { session.start(FULL_SIZE_PARAMETERS) } }
            try {
                harness.driveUntil { harness.pendingCaptureTaskCount() > 0 }
                val open = checkNotNull(harness.claimNextCaptureTask())
                harness.drainAcceptedWork()
                // Keep Control undrained from the early callbacks through the Open return.
                if (!earlyContentFacts) harness.setNextControlPostOutcome(DispatchOutcome.Reject)
                open.run()
                harness.driveUntil { startup.isCompleted }
                harness.drainAcceptedWork()

                val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                assertEquals(ScreenCaptureProblem.InternalFailure, failure.problem)
                assertCaptureFailure(session, ScreenCaptureProblem.InternalFailure, FULL_SIZE_PARAMETERS, previousOutput = null)
                assertTrue(ScreenCaptureState.Starting in observedStates)
                assertTrue(observedStates.none { it is ScreenCaptureState.Active })
                if (earlyContentFacts) assertSame(wakeFailure, failure.cause) else assertIs<IllegalStateException>(failure.cause)
                assertTrue(sink.preparedLayouts.isEmpty())
                assertTrue(sink.borrowed.isEmpty())
            } finally {
                collector.cancel()
                startup.cancel()
            }
        }
    }

    private fun dispatchRejection(cause: Exception?): DispatchOutcome =
        if (cause == null) DispatchOutcome.Reject else DispatchOutcome.Throw(cause)

    private fun assertRejectionCause(operation: String, expected: Exception?, actual: Throwable?) {
        if (expected != null) {
            assertSame(expected, actual)
        } else {
            val fallback = assertIs<IllegalStateException>(actual)
            assertTrue(Regex("""\b$operation\b""").containsMatchIn(fallback.message.orEmpty()), fallback.message)
        }
    }
}
