package io.screenstream.capture.internal.session

import android.os.Build
import io.mockk.verify
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionShutdownDispatchTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun postExceptionRevokesOnlyAnUnenteredShutdownWake() = runTest {
        for (enterWhilePosting in listOf(false, true)) {
            val platform = CapturePlatformFixture()
            shutdownHarness(platform).useForShutdownTest { harness ->
                val session = harness.session
                startReadySession(harness, FULL_SIZE_PARAMETERS)
                harness.drainAcceptedWork()
                val wakePlaced = CountDownLatch(1)
                val release = CountDownLatch(1)
                val postFailure = IllegalStateException("post threw after placement")
                harness.runAfterNextAcceptedControlPost {
                    wakePlaced.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    throw postFailure
                }
                // Only the posting thread waits. The driver independently enters already placed work.
                ControlledNonInlineDispatcher().use { poster ->
                    check(poster.tryDispatch { session.requestStop() })
                    val task = checkNotNull(poster.enterNext())
                    try {
                        check(wakePlaced.await(5, TimeUnit.SECONDS))
                        if (enterWhilePosting) check(harness.enterNextControlTask())
                    } finally {
                        release.countDown()
                        task.awaitSuccessfulCompletion()
                    }
                }
                if (enterWhilePosting) {
                    harness.drainAcceptedWork()
                    val outcome = assertIs<ScreenCaptureState.Stopped>(session.assertPublishedShutdown())
                    assertEquals(ScreenCaptureStopReason.Requested, outcome.reason)
                } else {
                    val first = session.assertShutdownFailure(null, postFailure)
                    check(harness.enterNextControlTask())
                    assertIs<ScreenCaptureState.Active>(session.state.value)
                    assertEquals(0, platform.projectionStopCount())
                    platform.deliverProjectionStopped()
                    harness.drainAcceptedWork()
                    val outcome = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                    assertEquals(ScreenCaptureStopReason.ProjectionStopped, outcome.reason)
                    session.assertShutdownFailure(null, postFailure, first)
                }
                assertEquals(1, platform.projectionStopCount())
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N, Build.VERSION_CODES.TIRAMISU])
    fun rejectedShutdownWakeLeavesQueuedApplyInertWhenProjectionStopWins() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            val previous = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
            val changed = FULL_SIZE_PARAMETERS.copy(outputSize = OutputSize.ScaleFactor(0.5))
            assertTrue(session.tryUpdate(changed))
            // API 24 reuses its full target. API 33 would replace it. Both would allocate a smaller RGBA output.
            verify { platform.glesPlatform.texImage2D(8, 6) }
            // Drain only Control. Capture still owes the accepted size-changing Apply.
            check(harness.enterNextControlTask())
            check(harness.pendingCaptureTaskCount() != 0)
            val paused = assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
            assertEquals(previous, paused.lastOutputInfo)
            val inputChangesBeforeStop = sink.inputChanges
            harness.setNextControlPostOutcome(DispatchOutcome.Reject)
            session.requestStop()
            val first = session.assertShutdownFailure(null)
            assertEquals(paused, session.state.value)
            assertEquals(0, platform.projectionStopCount())
            // Refuse the upgrade wake as well, so only the queued Apply's cutoff-inert return
            // can carry the projection stop to Control. Neither rejection permits physical resize.
            val upgradeFailure = IllegalStateException("projection stop wake failed")
            harness.setNextControlPostOutcome(DispatchOutcome.Throw(upgradeFailure))
            platform.deliverProjectionStopped()
            session.assertShutdownFailure(null, previous = first)
            check(harness.enterNextCaptureTask())
            driveControlOnlyUntilTerminal(harness)
            assertEquals(0, platform.projectionStopCount())
            harness.drainAcceptedWork()
            val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
            assertEquals(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            assertSame(changed, stopped.requestedParameters)
            assertEquals(previous, stopped.lastOutputInfo)
            assertEquals(inputChangesBeforeStop, sink.inputChanges)
            assertEquals(1, sink.preparedLayouts.size)
            assertTrue(sink.borrowed.isEmpty())
            verify(exactly = 0) {
                platform.glesPlatform.texImage2D(4, 3)
                platform.projectionPlatform.setSurface(refEq(platform.virtualDisplay), refEq(platform.replacementSurface))
                platform.projectionPlatform.resize(any(), any(), any(), any())
            }
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
            session.assertShutdownFailure(null, previous = first)
        }
    }

    @Test
    fun enteredControlTurnCarriesShutdownForRemainingWaiter() = runTest {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            // Rejecting the Metrics retirement dispatch leaves the projection-stop result with Capture.
            harness.workerDispatcher.enqueueReject()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            lateinit var cancelled: Deferred<ScreenCaptureState.Terminal>
            lateinit var surviving: Deferred<ScreenCaptureState.Terminal>
            harness.signalControl()
            harness.clock.enqueueValue(0L) {
                // The entered turn can finish shutdown. A post attempted here would be rejected.
                harness.setNextControlPostOutcome(DispatchOutcome.Reject)
                cancelled = async(dispatcher) { harness.session.awaitStopped() }
                surviving = async(dispatcher) { harness.session.awaitStopped() }
                harness.session.requestStop()
                cancelled.cancel()
            }
            driveControlOnlyUntilTerminal(harness)
            assertFailsWith<CancellationException> { cancelled.await() }
            assertFalse(surviving.isCompleted)
            check(harness.enterNextCaptureTask())
            assertEquals(harness.session.state.value, withTimeout(1.seconds) { surviving.await() })
            harness.session.assertPublishedShutdown()
            assertEquals(1, platform.projectionStopCount())
        }
    }

    @Test
    fun stopRequestedAtControlTurnExitWaitsForNextTurn() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = FULL_SIZE_PARAMETERS.copy(frameRate = FrameRate.MaxFps(10))
        val sink = RecordingRgbaSession()
        shutdownHarness(
            platform,
            delayedControlOutcome = SessionHarness.DelayedControlOutcome.Accept,
            sink = sink,
        ).useForShutdownTest { harness ->
            startReadySession(harness, parameters)
            val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 31)
            harness.driveUntil { sink.submissions.isNotEmpty() }
            assertSubmittedRgba(sink.submissions.single(), output, seed = 31)
            harness.drainAcceptedWork()

            // This source opportunity waits for pacing. Leave its delayed Control task unentered.
            harness.clock.setDefaultNanos(1_050_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 32)
            harness.drainAcceptedWork()
            assertEquals(1, sink.submissions.size)

            lateinit var stopped: Deferred<ScreenCaptureState.Terminal>
            harness.runAfterNextControlCallbackRemoval {
                // Fresh capture cleared the pending pacing wake. Control removes it after the final terminal check.
                stopped = async(start = CoroutineStart.UNDISPATCHED) { harness.session.awaitStopped() }
                harness.session.requestStop()
            }
            harness.clock.setDefaultNanos(1_200_000_000L)
            // Wake Control for the now-eligible source opportunity without entering the delayed task.
            harness.driveImmediateWork(limit = 0)
            harness.signalControl()
            assertFailsWith<IllegalStateException> { harness.driveImmediateWork(limit = 0) }
            check(harness.enterNextControlTask())

            // Hold the accepted successor before entry. No Capture work enters during this interval.
            testScheduler.runCurrent()
            assertFalse(stopped.isCompleted)
            assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            assertFailsWith<IllegalStateException> { driveControlOnlyUntilTerminal(harness, limit = 0) }
            driveControlOnlyUntilTerminal(harness, limit = 1)
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
            harness.drainAcceptedWork()
            assertEquals(terminal, withTimeout(1.seconds) { stopped.await() })
            assertEquals(1, sink.submissions.size)
            assertEquals(2, sink.borrowed.size)
            assertSame(sink.borrowed.last(), sink.discarded.single())
            assertEquals(1, platform.projectionStopCount())
        }
    }

    @Test
    fun rejectedUpdateWakeFailsPendingShutdownBeforeTerminalPublication() = runTest {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            val activeStats = harness.session.stats.value
            lateinit var cancelled: Deferred<ScreenCaptureState.Terminal>
            lateinit var surviving: Deferred<Result<ScreenCaptureState.Terminal>>
            harness.runBeforeNextControlPost {
                // The stop request relies on the update wake, whose poster has not returned yet.
                cancelled = async(start = CoroutineStart.UNDISPATCHED) { harness.session.awaitStopped() }
                surviving = async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.session.awaitStopped() } }
                harness.session.requestStop()
                cancelled.cancel()
            }
            harness.setNextControlPostOutcome(DispatchOutcome.Reject)
            assertTrue(harness.session.tryUpdate(FULL_SIZE_PARAMETERS.copy(rotation = Rotation.Degrees90)))

            assertFailsWith<CancellationException> { cancelled.await() }
            val failure = assertFailedShutdownResult(withTimeout(1.seconds) { surviving.await() }, null)
            harness.session.assertShutdownFailure(null, previous = failure)
            assertFalse(harness.session.tryUpdate(FULL_SIZE_PARAMETERS.copy(rotation = Rotation.Degrees180)))
            assertFalse(harness.session.tryRetrySuspended(FULL_SIZE_PARAMETERS))
            assertEquals(active, harness.session.state.value)
            assertEquals(activeStats, harness.session.stats.value)
            assertEquals(0, platform.projectionStopCount())

            // The injected projection callback can drive a later terminal turn without changing the shared failure.
            platform.deliverProjectionStopped()
            harness.drainAcceptedWork()
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            assertEquals(1, platform.projectionStopCount())
            harness.session.assertShutdownFailure(null, previous = failure)
        }
    }

    @Test
    fun requiredWakeFailureOutranksLaterTerminalPublicationFailureDuringStartup() = runTest {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            val startup = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(FULL_SIZE_PARAMETERS) }
            }
            harness.driveUntil { harness.pendingCaptureTaskCount() != 0 }
            // Once claimed, Open belongs to this test and no longer counts toward the immediate drive.
            assertFailsWith<IllegalStateException> { harness.driveImmediateWork(limit = 0, includeWorker = false) }
            val postFailure = IllegalStateException("Control post failed")
            withStateCollectorDispatchFailure(harness.session.state, matchesPublication = { it is ScreenCaptureState.Stopped }) {
                val lateOpen = checkNotNull(harness.claimNextCaptureTask())
                // Return Open to give Control another shutdown wake, even if a check below fails.
                val failure = AutoCloseable { lateOpen.run() }.use {
                    harness.drainAcceptedWork()
                    harness.driveImmediateWork(limit = 0)
                    harness.setNextControlPostOutcome(DispatchOutcome.Throw(postFailure))

                    harness.session.requestStop()
                    val rejection = harness.session.assertShutdownFailure(null, postFailure)
                    assertSame(postFailure, rejection.cause?.cause)
                    assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                    testScheduler.runCurrent()
                    assertFalse(startup.isCompleted)
                    assertFailsWith<IllegalStateException> { harness.session.start() }
                    assertEquals(0, platform.projectionStopCount())
                    rejection
                }
                assertTrue(platform.initialVirtualDisplayReturned())
                harness.drainAcceptedWork()
                assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { startup.await() }.getOrThrow())
                assertSame(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(harness.session.state.value).reason)
                harness.session.assertShutdownFailure(null, postFailure, failure)
                assertEquals(1, platform.projectionStopCount())
            }
        }
    }

    @Test
    fun rejectedWakeWaiterDispatchFaultPreservesSharedFailureAndLaterPublication() = runTest {
        val platform = CapturePlatformFixture()
        shutdownHarness(platform).useForShutdownTest { harness ->
            val session = harness.session
            startReadySession(harness, FULL_SIZE_PARAMETERS)
            harness.drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            val beforeStats = session.stats.value
            val fault = ResumeFault()
            var faulted: Deferred<Result<ScreenCaptureState.Terminal>>? = null
            lateinit var healthy: Deferred<Result<ScreenCaptureState.Terminal>>
            withResumeCleanup(
                { faulted?.let { fault.cancelAndJoin(it) } },
            ) {
                harness.runBeforeNextControlPost {
                    // Both waiters join the shutdown while the update's reserved wake has no post receipt.
                    faulted = async(fault.dispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                        runCatching { session.awaitStopped() }
                    }
                    healthy = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.awaitStopped() } }
                    session.requestStop()
                }
                harness.setNextControlPostOutcome(DispatchOutcome.Reject)
                val update = FULL_SIZE_PARAMETERS.copy(rotation = Rotation.Degrees90)
                assertTrue(session.tryUpdate(update))

                fault.checkReached()
                val failure = assertFailedShutdownResult(withTimeout(1.seconds) { healthy.await() }, null)
                assertEquals(active, session.state.value)
                assertEquals(beforeStats, session.stats.value)
                assertEquals(0, platform.projectionStopCount())

                platform.deliverProjectionStopped()
                harness.drainAcceptedWork()
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.ProjectionStopped, terminal.reason)
                assertEquals(update, terminal.requestedParameters)
                assertEquals(1, platform.projectionStopCount())
                session.assertShutdownFailure(null, previous = failure)
            }
        }
    }
}
