package io.screenstream.capture.internal.session

import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.session.SessionHarness.BootstrapFault
import io.screenstream.capture.internal.session.SessionHarness.BootstrapMode
import io.screenstream.capture.internal.session.SessionHarness.BootstrapPlatformCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** These paths stop before Bootstrap requests the application Looper for the projection callback. */
internal class SessionBootstrapLaneTest {
    @Test
    fun stopBeforeWorkerEntryPreventsLaneConstructionAndWaitsForProjectionStop() = runTest {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness(bootstrapMode = BootstrapMode.FailFast).use { harness ->
            val session = harness.session
            val start = beginBootstrapStart(harness)
            check(harness.workerDispatcher.pendingCount() == 1)
            assertEquals(ScreenCaptureState.Starting, session.state.value)
            val receipt = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
            session.requestStop()
            testScheduler.runCurrent()

            val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(bootstrapParameters, stopped.requestedParameters)
            assertNull(stopped.lastOutputInfo)
            assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { start.await().getOrThrow() })
            assertFalse(receipt.isCompleted)
            assertEquals(0, fixture.platform.projectionStopCount())

            // FailFast rejects lane construction. Enter the original worker before independent retirement.
            check(harness.enterNextWorkerSuccessfully())
            harness.drainAcceptedWork()

            assertEquals(stopped, withTimeout(1.seconds) { receipt.await() })
            assertEquals(stopped, session.state.value)
            verify(exactly = 1) { fixture.platform.projection.stop() }
            verify { fixture.platform.projectionPlatform wasNot Called }
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
        }
    }

    @Test
    fun controlLaneFailureRetiresOnlyTheControlThread() = runTest {
        assertLaneFailure(BootstrapFault.ControlThreadStartThrows, captureCreated = false)
        assertLaneFailure(BootstrapFault.ControlLooperReturnsNull, captureCreated = false)
        assertLaneFailure(BootstrapFault.ControlHandlerConstructionThrows, captureCreated = false)
    }

    @Test
    fun captureLaneFailureRetiresBothThreads() = runTest {
        assertLaneFailure(BootstrapFault.CaptureThreadStartThrows, captureCreated = true)
        assertLaneFailure(BootstrapFault.CaptureLooperReturnsNull, captureCreated = true)
        assertLaneFailure(BootstrapFault.CaptureHandlerConstructionThrows, captureCreated = true)
    }

    private suspend fun TestScope.assertLaneFailure(fault: BootstrapFault, captureCreated: Boolean) {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness(bootstrapFault = fault, laneLooperToken = mockk()).use { harness ->
            val initialStats = harness.session.stats.value
            val start = beginBootstrapStart(harness)
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value, fault.name)
            assertFalse(start.isCompleted)
            fixture.assertNoCaptureSetup()
            assertEquals(0, fixture.platform.projectionStopCount())

            harness.drainAcceptedWork()
            val injected = checkNotNull(harness.injectedLaneFault) { "Bootstrap did not reach $fault" }
            check(injected.point == fault) { "Injected ${injected.point} instead of $fault" }
            val expectedCause = when (fault) {
                BootstrapFault.ControlLooperReturnsNull, BootstrapFault.CaptureLooperReturnsNull -> null
                else -> checkNotNull(injected.cause)
            }
            assertBootstrapFailed(harness, start, expectedCause)
            assertEquals(initialStats, harness.session.stats.value, fault.name)
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = captureCreated)
        }
    }

    @Test
    fun threadConstructionExceptionRetiresOnlyPreviouslyReturnedThreads() = runTest {
        assertPlatformFailure(BootstrapPlatformCall.ConstructControlThread, controlCreated = false, captureCreated = false)
        assertPlatformFailure(BootstrapPlatformCall.ConstructCaptureThread, controlCreated = true, captureCreated = false)
    }

    @Test
    fun looperExceptionRetiresTheStartedThreadAndAnyEarlierLane() = runTest {
        assertPlatformFailure(BootstrapPlatformCall.AwaitControlLooper, controlCreated = true, captureCreated = false)
        assertPlatformFailure(BootstrapPlatformCall.AwaitCaptureLooper, controlCreated = true, captureCreated = true)
    }

    private suspend fun TestScope.assertPlatformFailure(point: BootstrapPlatformCall, controlCreated: Boolean, captureCreated: Boolean) {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness(laneLooperToken = mockk()).use { harness ->
            val failure = IllegalStateException("Injected failure at $point")
            harness.onBootstrapPlatformCall { if (it == point) throw failure }
            val start = beginBootstrapStart(harness)
            harness.drainAcceptedWork()

            assertBootstrapFailed(harness, start, failure)
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
            harness.verifyLaneQuitRequests(controlCreated, captureCreated)
        }
    }

    @Test
    fun cutoffDuringConstructionRetiresTheReturnedThreadWithoutStartingIt() = runTest {
        assertCutoffDuring(BootstrapPlatformCall.ConstructControlThread, captureCreated = false)
        assertCutoffDuring(BootstrapPlatformCall.ConstructCaptureThread, captureCreated = true)
    }

    @Test
    fun cutoffDuringStartDefersQuitUntilStartReturns() = runTest {
        assertCutoffDuring(BootstrapPlatformCall.StartControlThread, captureCreated = false)
        assertCutoffDuring(BootstrapPlatformCall.StartCaptureThread, captureCreated = true)
    }

    @Test
    fun lateLooperReturnCannotStartHandlerSetupAfterCutoff() = runTest {
        assertCutoffDuring(BootstrapPlatformCall.AwaitControlLooper, captureCreated = false)
        assertCutoffDuring(BootstrapPlatformCall.AwaitCaptureLooper, captureCreated = true)
    }

    @Test
    fun lateHandlerReturnCannotResumeBootstrapAfterCutoff() = runTest {
        assertCutoffDuring(BootstrapPlatformCall.ConstructControlHandler, captureCreated = false)
        assertCutoffDuring(BootstrapPlatformCall.ConstructCaptureHandler, captureCreated = true)
    }

    private suspend fun TestScope.assertCutoffDuring(point: BootstrapPlatformCall, captureCreated: Boolean) {
        val fixture = BootstrapFixture(UnopenedCapturePlatform())
        fixture.harness(workerThreadCount = 2, laneLooperToken = mockk()).use { harness ->
            val heldCall = HeldCall(point.name)
            harness.onBootstrapPlatformCall { call ->
                if (heldCall.isReleased) throw AssertionError("$call after cutoff during $point")
                if (call == point) heldCall.hold()
            }
            val start = beginBootstrapStart(harness)
            val bootstrap = checkNotNull(harness.enterNextWorker())
            val (stopped, finalStats) = try {
                heldCall.awaitEntered()
                requestStopAndDrainSession(harness)
                // Projection retirement can finish before start() returns, but quit must not race start().
                when (point) {
                    BootstrapPlatformCall.StartControlThread -> verify(exactly = 0) { harness.controlThread().quitSafely() }
                    BootstrapPlatformCall.StartCaptureThread -> verify(exactly = 0) { harness.captureThread().quitSafely() }
                    else -> Unit
                }
                assertBootstrapStopped(harness, start) to harness.session.stats.value
            } finally {
                heldCall.release()
                bootstrap.awaitSuccessfulCompletion()
            }
            harness.drainAcceptedWork()

            val session = harness.session
            val restartFailure = assertFailsWith<IllegalStateException> {
                withTimeout(1.seconds) { session.start(bootstrapParameters) }
            }
            assertFalse(restartFailure is CancellationException, point.name)
            assertFalse(session.tryUpdate(bootstrapParameters.copy(outputSize = OutputSize.ScaleFactor(0.5))))
            assertFalse(session.tryRetrySuspended(bootstrapParameters))
            assertEquals(stopped, session.state.value, point.name)
            assertEquals(finalStats, session.stats.value, point.name)
            assertEquals(0, harness.metricsSubscriptionCount())
            fixture.assertNoCaptureSetup()
            fixture.assertRetired()
            harness.verifyLaneQuitRequests(controlCreated = true, captureCreated = captureCreated)
        }
    }
}
