package io.screenstream.capture.internal.session

import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionRetirementTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun projectionWaiterDispatchFaultPreservesStopOutcomeAndUnregistersExactCallbackOnce() = runTest {
        for (stopFailure in listOf(null, IllegalStateException("Projection stop failed"))) {
            val platform = CapturePlatformFixture()
            if (stopFailure != null) platform.onProjectionStop = { throw stopFailure }
            shutdownHarness(platform).useForShutdownTest { harness ->
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                harness.session.requestStop()
                driveControlOnlyUntilTerminal(harness)
                val callback = slot<MediaProjection.Callback>()
                verify(exactly = 1) {
                    platform.projectionPlatform.registerCallback(refEq(platform.projection), capture(callback), any())
                }
                // Only the projection result is pending when this waiter suspends.
                val fault = ResumeFault()
                val faulted = async(fault.dispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                    runCatching { harness.session.awaitStopped() }
                }
                withResumeCleanup({ fault.cancelAndJoin(faulted) }) {
                    harness.drainAcceptedWork()
                    fault.checkReached()
                    val later = runCatching { harness.session.assertPublishedShutdown() }
                    val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                    assertEquals(if (stopFailure == null) 1 else 0, platform.projectionStopReturnCount())
                    if (stopFailure == null) assertEquals(terminal, later.getOrThrow())
                    else assertSame(stopFailure, assertFailedShutdownResult(later, terminal).cause?.cause)
                    assertEquals(1, platform.projectionStopCount())
                    verify(exactly = 1) {
                        platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
                    }
                }
            }
        }
    }

    @Test
    fun awaitStoppedCompletesBeforeCallbackUnregisterEvenWhenUnregisterThrows() = runTest {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.awaitStopped() }
            harness.session.requestStop()
            driveControlOnlyUntilTerminal(harness)
            assertFalse(stopped.isCompleted)
            val finalStats = harness.session.stats.value
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            val callback = slot<MediaProjection.Callback>()
            verify(exactly = 1) {
                platform.projectionPlatform.registerCallback(refEq(platform.projection), capture(callback), any())
            }
            every { platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured)) } answers {
                // Unconfined resumption exposes completed stop while this cleanup invocation is still entered.
                assertTrue(stopped.isCompleted)
                assertEquals(1, platform.projectionStopReturnCount())
                assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
                throw IllegalStateException("unregister cleanup failed after stop completion")
            }
            check(harness.enterNextCaptureTask())
            assertEquals(terminal, withTimeout(1.seconds) { stopped.await() })
            harness.session.assertPublishedShutdown()
            assertEquals(1, platform.projectionStopCount())
            verify(exactly = 1) {
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
            }
            assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
            assertEquals(terminal, harness.session.state.value)
            assertEquals(finalStats, harness.session.stats.value)
            assertFailsWith<IllegalStateException> { harness.session.start() }
            assertFalse(harness.session.tryUpdate(FULL_SIZE_PARAMETERS))
        }
    }

    @Test
    fun stopSettlesPendingStartupAndMakesLateAcceptedOpenInert() = runTest {
        val platform = UnopenedCapturePlatform()
        shutdownHarness(platform).useForShutdownTest { harness ->
            val startup = async(UnconfinedTestDispatcher(testScheduler)) {
                runCatching { harness.session.start(FULL_SIZE_PARAMETERS) }
            }
            try {
                harness.driveUntil { harness.pendingCaptureTaskCount() != 0 }
                val stopped = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.awaitStopped() }
                harness.session.requestStop()
                driveControlOnlyUntilTerminal(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val finalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(FULL_SIZE_PARAMETERS, terminal.requestedParameters)
                assertNull(terminal.lastOutputInfo)
                assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { startup.await() }.getOrThrow())
                assertFalse(stopped.isCompleted)
                assertEquals(0, platform.projectionStopCount())

                // Enter Open before the later Retire on the same Capture queue. Cutoff Open is inert except
                // for returning its exact projection-stop result.
                check(harness.enterNextCaptureTask())
                assertEquals(terminal, withTimeout(1.seconds) { stopped.await() })
                harness.drainAcceptedWork()
                platform.verifyNoCaptureOpened()
                verify(exactly = 0) {
                    platform.projectionPlatform.setSurface(any(), any())
                    platform.projectionPlatform.release(any())
                }
                assertEquals(1, platform.projectionStopCount())
                assertEquals(terminal, harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                startup.cancel()
            }
        }
    }

    @Test
    fun rejectedCaptureRetirementFailsShutdownWithoutRetry() = runTest {
        checkRetirementDispatch(null)
    }

    @Test
    fun throwingRetirementPostPreservesItsCauseWithoutRetry() = runTest {
        checkRetirementDispatch(IllegalStateException("Retirement post failed"))
    }

    private suspend fun TestScope.checkRetirementDispatch(postFailure: Exception?) {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
            harness.setNextCapturePostOutcome(if (postFailure == null) DispatchOutcome.Reject else DispatchOutcome.Throw(postFailure))
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { harness.session.awaitStopped() } }
            harness.session.requestStop()
            driveControlOnlyUntilTerminal(harness)
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
            assertEquals(FULL_SIZE_PARAMETERS, terminal.requestedParameters)
            assertEquals(output, terminal.lastOutputInfo)
            val failure = assertFailedShutdownResult(withTimeout(1.seconds) { stopped.await() }, terminal)

            platform.deliverProjectionStopped()
            harness.session.assertShutdownFailure(terminal, postFailure, failure)
            harness.drainAcceptedWork()
            assertEquals(terminal, harness.session.state.value)
            assertEquals(0, platform.projectionStopCount())
        }
    }

    @Test
    fun controlQuitExceptionLeavesNormalShutdownAndOwnerRetirementIntact() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            every { harness.controlThread().quitSafely() } throws IllegalStateException("Control quit failed")
            requestStopAndDrainSession(harness)
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.assertPublishedShutdown())
            assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
            verify(exactly = 1) { harness.controlThread().quitSafely() }
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, sink.closeRequestCount)
            assertEquals(1, harness.metricsHandleCloseCount())
        }
    }

    @Test
    fun terminalPublicationWaiterDispatchFaultPreservesNormalShutdown() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            val quit = observeControlQuit(harness)
            val fault = ResumeFault()
            val faulted = async(fault.dispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
            withResumeCleanup({ fault.cancelAndJoin(faulted) }) {
                val healthy = async(start = CoroutineStart.UNDISPATCHED) { session.awaitStopped() }
                session.requestStop()
                check(harness.enterNextControlTask())
                fault.checkReached()
                withTimeout(1.seconds) { quit.await() }
                harness.drainAcceptedWork()
                val observed = withTimeout(1.seconds) { healthy.await() }
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(terminal, observed)
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, sink.closeRequestCount)
            }
        }
    }
}
