package io.screenstream.capture


import android.hardware.DataSpace
import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.screenstream.capture.encoder.CaptureRevision
import io.screenstream.capture.encoder.EncoderInputFailure
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.encoder.EncodingInputSettlement
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.DispatchOutcome
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.RgbaSubmission
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import io.screenstream.capture.testutil.withStateCollectorDispatchFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/*
 * Public Session terminal fencing through Coordinator and Capture.
 *
 * Explicit entry and return boundaries keep work outstanding at terminal claim. The encoder recorder
 * observes the exact Capture loan or submitted input before plugin policy can filter it. Public outcomes
 * and frozen values establish cutoff. The Control-post count is used only for TERM-01's no-wake obligation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class ScreenCaptureSessionTerminalFenceTest {
    // Verification: SES-02
    // Verification: SES-07
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun lateTransferredFailureCannotChangeFrozenValuesOrSuccessorInput() = runTest {
        val oldPlatform = CapturePlatformFixture()
        val successorPlatform = CapturePlatformFixture()
        val encodeEntered = CountDownLatch(1)
        val encodeMayReturn = CountDownLatch(1)
        val resultSupplied = CountDownLatch(1)
        val lateFailure = EncoderInputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("late encoding result"))

        ControlledNonInlineDispatcher().use { encodingWorker ->
            val oldEncoder = RecordingRgbaEncoderSession(submitInput = { _, complete ->
                check(
                    encodingWorker.tryDispatch {
                        encodeEntered.countDown()
                        check(encodeMayReturn.await(5, TimeUnit.SECONDS)) { "Old encoding result was not released" }
                        complete(lateFailure)
                        resultSupplied.countDown()
                    },
                )
                EncodingInputSettlement.Transferred
            })
            val successorEncoder = RecordingRgbaEncoderSession()
            projectionStopHarness(oldPlatform, encoder = oldEncoder).use { old ->
                projectionStopHarness(
                    successorPlatform,
                    encoder = successorEncoder,
                    metrics = CaptureMetrics(10, 6, 320),
                ).use { successor ->
                    var encodingTask: ControlledNonInlineDispatcher.TaskHandle? = null
                    try {
                        startActiveSession(old, PROJECTION_STOP_PARAMETERS)
                        val active = assertIs<ScreenCaptureState.Active>(old.session.state.value)
                        oldPlatform.deliverSourceFrame(rgbaSeed = 41)
                        old.driveUntil { oldEncoder.submissions.isNotEmpty() }
                        val oldSubmission = oldEncoder.submissions.single()
                        assertSame(oldEncoder.borrowed.single(), oldSubmission.loan)
                        assertRgbaSample(oldSubmission, active.outputInfo, seed = 41)
                        encodingTask = checkNotNull(encodingWorker.enterNext())
                        assertTrue(encodeEntered.await(5, TimeUnit.SECONDS))

                        old.session.requestStop()
                        startActiveSession(successor, PROJECTION_STOP_PARAMETERS)
                        val successorOutput = assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo
                        assertEquals(ImageSize.create(10, 6), successorOutput.finalImageSize)
                        successorPlatform.deliverSourceFrame(rgbaSeed = 73)
                        successor.driveUntil { successorEncoder.submissions.size == 1 }
                        val first = successorEncoder.submissions.single()
                        assertRgbaSample(first, successorOutput, seed = 73)

                        driveControlOnlyUntilTerminal(old)
                        val terminal = assertIs<ScreenCaptureState.Stopped>(old.session.state.value)
                        val stats = old.session.stats.value
                        assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                        assertEquals(active.outputInfo, terminal.lastOutputInfo)
                        assertEquals(1L, stats.capturedFrameCount)
                        assertEquals(0L, stats.failedInputDropCount)
                        assertEquals(0L, stats.staleInputDropCount)
                        assertEquals(1L, resultSupplied.count)

                        encodeMayReturn.countDown()
                        encodingTask.awaitSuccessfulCompletion()
                        assertEquals(0L, resultSupplied.count)
                        drainAcceptedSessionWork(old)
                        assertEquals(terminal, old.session.state.value)
                        assertEquals(stats, old.session.stats.value)
                        assertEquals(listOf(oldSubmission), oldEncoder.submissions)
                        assertEquals(listOf(oldSubmission.loan), oldEncoder.borrowed)
                        assertTrue(oldEncoder.discarded.isEmpty())

                        successorPlatform.deliverSourceFrame(rgbaSeed = 109)
                        successor.driveUntil { successorEncoder.submissions.size == 2 }
                        val second = successorEncoder.submissions.last()
                        assertRgbaSample(second, successorOutput, seed = 109)
                        assertRgbaSample(first, successorOutput, seed = 73)
                        assertEquals(successorOutput, assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo)
                        assertEquals(terminal, old.session.state.value)
                        assertEquals(stats, old.session.stats.value)
                        verify(exactly = 0) {
                            successorPlatform.projectionPlatform.stop(refEq(successorPlatform.projection))
                        }
                    } finally {
                        encodeMayReturn.countDown()
                        encodingTask?.awaitSuccessfulCompletion()
                        requestStopAndDrainSession(old)
                        requestStopAndDrainSession(successor)
                    }
                }
            }
        }
    }

    // Verification: TERM-01
    // Verification: SES-07
    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun requestedTerminalDetachesEnteredReadAndDiscardsItsExactLoanAfterReturn() = runTest {
        val platform = CapturePlatformFixture()
        val discardedSample = AtomicReference<Byte?>()
        val encoder = RecordingRgbaEncoderSession { loan ->
            discardedSample.set(loan.buffer[0])
            EncodingInputSettlement.Settled
        }
        val readEntered = CountDownLatch(1)
        val requestReturned = CountDownLatch(1)
        val requestFailure = AtomicReference<Throwable?>()

        projectionStopHarness(platform, encoder = encoder, sdk = Build.VERSION_CODES.R).use { harness ->
            lateinit var terminal: ScreenCaptureState.Stopped
            lateinit var finalStats: ScreenCaptureStats
            var postsAtFreeze = -1
            val stopper = Thread({
                try {
                    check(readEntered.await(5, TimeUnit.SECONDS)) { "Capture did not enter readPixels" }
                    harness.session.requestStop()
                } catch (failure: Throwable) {
                    requestFailure.set(failure)
                } finally {
                    requestReturned.countDown()
                }
            }, "ScreenCaptureEngine-Terminal-Stopper").apply { isDaemon = true }

            try {
                startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                val statsBeforeRead = harness.session.stats.value
                platform.runOnceDuringNextReadback { destination ->
                    assertSame(encoder.borrowed.single().buffer, destination)
                    readEntered.countDown()
                    check(requestReturned.await(5, TimeUnit.SECONDS)) { "requestStop waited for the entered read" }
                    requestFailure.get()?.let { throw AssertionError("requestStop failed during readPixels", it) }

                    // Keep the actual readPixels call entered while Control publishes the terminal outcome.
                    driveControlOnlyUntilTerminal(harness)
                    terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                    finalStats = harness.session.stats.value
                    postsAtFreeze = harness.controlPostCount()
                    assertTrue(encoder.discarded.isEmpty())
                    assertTrue(encoder.submissions.isEmpty())
                }

                stopper.start()
                platform.deliverSourceFrame(rgbaSeed = 61, dataSpace = DataSpace.DATASPACE_SRGB)
                harness.driveUntil { encoder.discarded.isNotEmpty() }
                stopper.join(5_000)
                assertFalse(stopper.isAlive)

                val loan = encoder.borrowed.single()
                assertSame(loan, encoder.discarded.single())
                assertEquals(61.toByte(), discardedSample.get())
                assertTrue(encoder.submissions.isEmpty())
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                assertEquals(statsBeforeRead, finalStats)
                assertEquals(postsAtFreeze, harness.controlPostCount())

                drainAcceptedSessionWork(harness)
                assertSame(loan, encoder.discarded.single())
                assertEquals(postsAtFreeze, harness.controlPostCount())
                assertEquals(terminal, harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                readEntered.countDown()
                stopper.join(5_000)
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-02
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun successorSubmitsExactInputWhilePreviousProjectionStopIsEntered() = runTest {
        val oldPlatform = CapturePlatformFixture()
        val successorPlatform = CapturePlatformFixture()
        val successorEncoder = RecordingRgbaEncoderSession()

        projectionStopHarness(oldPlatform).use { old ->
            projectionStopHarness(successorPlatform, encoder = successorEncoder).use { successor ->
                try {
                    startActiveSession(old, PROJECTION_STOP_PARAMETERS)
                    old.session.requestStop()
                    driveControlOnlyUntilTerminal(old)
                    val terminal = assertIs<ScreenCaptureState.Stopped>(old.session.state.value)
                    val stopped = async(UnconfinedTestDispatcher(testScheduler)) { old.session.stop() }
                    assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                    assertFalse(stopped.isCompleted)

                    startActiveSession(successor, PROJECTION_STOP_PARAMETERS)
                    val successorOutput = assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo
                    every { oldPlatform.projectionPlatform.stop(refEq(oldPlatform.projection)) } answers {
                        // Both mocked Capture handlers use the established main Looper. Advance the independent
                        // Session while the old stop invocation is still on the stack.
                        successorPlatform.deliverSourceFrame(rgbaSeed = 79)
                        successor.driveUntil { successorEncoder.submissions.isNotEmpty() }
                        assertRgbaSample(successorEncoder.submissions.single(), successorOutput, seed = 79)
                        assertFalse(stopped.isCompleted)
                    }

                    check(old.enterNextCaptureTask()) { "Old Capture retirement was not retained" }
                    withTimeout(1.seconds) { stopped.await() }
                    old.session.stop()
                    assertEquals(terminal, old.session.state.value)
                    assertEquals(successorOutput, assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo)
                    verify(exactly = 1) { oldPlatform.projectionPlatform.stop(refEq(oldPlatform.projection)) }
                    verify(exactly = 0) { successorPlatform.projectionPlatform.stop(refEq(successorPlatform.projection)) }
                } finally {
                    requestStopAndDrainSession(old)
                    requestStopAndDrainSession(successor)
                }
            }
        }
    }

    // Verification: SES-02
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun throwingProjectionStopLeavesTerminalValuesFrozenAndFailsRepeatedWaiters() = runTest {
        val platform = CapturePlatformFixture()
        val cause = IllegalStateException("injected projection stop failure")
        every { platform.projectionPlatform.stop(refEq(platform.projection)) } throws cause

        projectionStopHarness(platform).use { harness ->
            try {
                startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
                harness.session.requestStop()
                driveControlOnlyUntilTerminal(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val stats = harness.session.stats.value
                val stopped = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { harness.session.stop() } }

                assertFalse(stopped.isCompleted)
                check(harness.enterNextCaptureTask())
                val failure = assertInternalStopFailure(withTimeout(1.seconds) { stopped.await() })
                assertSame(cause, failure.cause)
                assertSame(failure, runCatching { harness.session.stop() }.exceptionOrNull())
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(terminal, harness.session.state.value)
                assertEquals(stats, harness.session.stats.value)
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-08
    // Verification: API-04
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun stopCompletesBeforeProjectionCallbackUnregisterAndSurvivesItsFailure() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.stop() }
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
                assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
                throw IllegalStateException("unregister cleanup failed after stop completion")
            }
            check(harness.enterNextCaptureTask())
            withTimeout(1.seconds) { stopped.await() }
            harness.session.stop()
            verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
            verify(exactly = 1) {
                platform.projectionPlatform.unregisterCallback(refEq(platform.projection), refEq(callback.captured))
            }
            assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
            assertEquals(terminal, harness.session.state.value)
            assertEquals(finalStats, harness.session.stats.value)
            assertFailsWith<IllegalStateException> { harness.session.start() }
            assertFailsWith<IllegalStateException> { harness.session.updateParameters(PROJECTION_STOP_PARAMETERS) }
            requestStopAndDrainSession(harness)
        }
    }

    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun enteredControlTurnCarriesShutdownForRemainingWaiter() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            drainAcceptedSessionWork(harness)
            // Projection ownership has transferred to Capture. Rejecting Bootstrap's remaining retirement
            // dispatch leaves the projection-stop result with Capture.
            harness.workerDispatcher.enqueueReject()
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            lateinit var cancelled: Deferred<Unit>
            lateinit var surviving: Deferred<Unit>
            harness.signalControl()
            harness.clock.enqueueValue(0L) {
                // The entered turn can finish shutdown. A post attempted here would be rejected.
                harness.setNextControlPostOutcome(DispatchOutcome.Reject)
                cancelled = async(dispatcher) { harness.session.stop() }
                surviving = async(dispatcher) { harness.session.stop() }
                cancelled.cancel()
            }
            driveControlOnlyUntilTerminal(harness)
            assertFailsWith<CancellationException> { cancelled.await() }
            assertFalse(surviving.isCompleted)
            check(harness.enterNextCaptureTask())
            surviving.await()
            harness.session.stop()
            verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
            requestStopAndDrainSession(harness)
        }
    }

    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun stopRequestedAtControlTurnExitWaitsForNextTurn() = runTest {
        val platform = CapturePlatformFixture()
        val parameters = PROJECTION_STOP_PARAMETERS.copy(frameRate = FrameRate.MaxFps(10))
        val encoder = RecordingRgbaEncoderSession()
        projectionStopHarness(
            platform,
            delayedControlOutcome = SessionHarness.DelayedControlOutcome.Accept,
            encoder = encoder,
        ).use { harness ->
            startActiveSession(harness, parameters)
            val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
            harness.clock.setDefaultNanos(1_000_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 31)
            harness.driveUntil { encoder.submissions.isNotEmpty() }
            assertRgbaSample(encoder.submissions.single(), output, seed = 31)
            drainAcceptedSessionWork(harness)

            // This source opportunity waits for pacing. Leave its delayed Control task unentered.
            harness.clock.setDefaultNanos(1_050_000_000L)
            platform.deliverSourceFrame(rgbaSeed = 32)
            drainAcceptedSessionWork(harness)
            assertEquals(1, encoder.submissions.size)

            lateinit var stopped: Deferred<Unit>
            harness.runAfterNextControlCallbackRemoval {
                // Fresh capture cleared the pending pacing wake. Control removes it after the final terminal check.
                stopped = async(start = CoroutineStart.UNDISPATCHED) { harness.session.stop() }
            }
            harness.clock.setDefaultNanos(1_200_000_000L)
            // Wake Control for the now-eligible source opportunity without entering the delayed task.
            harness.signalControl()
            check(harness.enterNextControlTask())

            // Hold the accepted successor before entry. No Capture work enters during this interval.
            assertFalse(stopped.isCompleted)
            assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            check(harness.enterNextControlTask())
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
            drainAcceptedSessionWork(harness)
            withTimeout(1.seconds) { stopped.await() }
            verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
        }
    }

    // Verification: SES-08
    // Verification: API-04
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun requiredControlWakeRejectionFailsStopBeforeTerminalPublication() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            drainAcceptedSessionWork(harness)
            val active = harness.session.state.value
            val activeStats = harness.session.stats.value
            lateinit var cancelled: Deferred<Unit>
            lateinit var surviving: Deferred<Result<Unit>>
            harness.runBeforeNextControlPost {
                // Both stop calls join the wake reserved by the update before the poster rejects it.
                cancelled = async(start = CoroutineStart.UNDISPATCHED) { harness.session.stop() }
                surviving = async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.session.stop() } }
                cancelled.cancel()
            }
            harness.setNextControlPostOutcome(DispatchOutcome.Reject)
            harness.session.updateParameters(PROJECTION_STOP_PARAMETERS.copy(rotation = Rotation.Degrees90))

            assertFailsWith<CancellationException> { cancelled.await() }
            val failure = assertInternalStopFailure(withTimeout(1.seconds) { surviving.await() })
            assertSame(failure, runCatching { withTimeout(1.seconds) { harness.session.stop() } }.exceptionOrNull())
            assertFailsWith<IllegalStateException> {
                harness.session.updateParameters(PROJECTION_STOP_PARAMETERS.copy(rotation = Rotation.Degrees180))
            }
            assertEquals(active, harness.session.state.value)
            assertEquals(activeStats, harness.session.stats.value)
            verify(exactly = 0) { platform.projectionPlatform.stop(refEq(platform.projection)) }

            // The injected projection callback can drive a later terminal turn without changing the shared failure.
            platform.deliverProjectionStopped()
            requestStopAndDrainSession(harness)
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
            assertSame(failure, runCatching { withTimeout(1.seconds) { harness.session.stop() } }.exceptionOrNull())
        }
    }

    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun requiredControlPostExceptionFailsStopWhileStartupIsPending() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            val startup = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(PROJECTION_STOP_PARAMETERS) }
            }
            harness.driveUntil { harness.pendingCaptureTaskCount() != 0 }
            // Capture Open is accepted after the transfer to Control. Hold it to keep startup unsettled.
            val lateOpen = checkNotNull(harness.claimNextCaptureTask())
            drainAcceptedSessionWork(harness)
            val postFailure = IllegalStateException("Control post failed")
            harness.setNextControlPostOutcome(DispatchOutcome.Throw(postFailure))

            val failure = assertInternalStopFailure(runCatching { withTimeout(1.seconds) { harness.session.stop() } })
            assertSame(postFailure, failure.cause)
            assertSame(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(startup.isCompleted)
            assertFailsWith<IllegalStateException> { harness.session.start() }
            verify(exactly = 0) { platform.projectionPlatform.stop(refEq(platform.projection)) }

            // Entering the retained Capture Open delivers its return fact through the link, giving Control
            // another opportunity to progress the requested shutdown.
            lateOpen.run()
            requestStopAndDrainSession(harness)
            assertIs<CancellationException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
            assertSame(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(harness.session.state.value).reason)
            assertSame(failure, runCatching { withTimeout(1.seconds) { harness.session.stop() } }.exceptionOrNull())
            verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
        }
    }

    private fun assertInternalStopFailure(result: Result<Unit>): ScreenCaptureException {
        val failure = result.exceptionOrNull()
        assertIs<ScreenCaptureException>(failure, "Expected ScreenCaptureException, got $failure")
        assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
        return failure
    }

    // Verification: SES-01
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun stopSettlesPendingStartupAndMakesLateAcceptedOpenInert() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            val startup = async(UnconfinedTestDispatcher(testScheduler)) {
                runCatching { harness.session.start(PROJECTION_STOP_PARAMETERS) }
            }
            try {
                harness.driveUntil { harness.pendingCaptureTaskCount() != 0 }
                val stopped = async(UnconfinedTestDispatcher(testScheduler)) { harness.session.stop() }
                driveControlOnlyUntilTerminal(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                val finalStats = harness.session.stats.value
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(PROJECTION_STOP_PARAMETERS, terminal.requestedParameters)
                assertNull(terminal.lastOutputInfo)
                assertIs<CancellationException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
                assertFalse(stopped.isCompleted)
                verify(exactly = 0) { platform.projectionPlatform.stop(refEq(platform.projection)) }

                // Enter Open before the later Retire on the same Capture queue. Cutoff Open is inert except
                // for returning its exact projection-stop result.
                check(harness.enterNextCaptureTask())
                withTimeout(1.seconds) { stopped.await() }
                drainAcceptedSessionWork(harness)
                verify(exactly = 0) {
                    platform.projectionPlatform.registerCallback(any(), any(), any())
                    platform.projectionPlatform.createVirtualDisplay(any(), any(), any(), any(), any())
                    platform.projection.stop()
                }
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
                assertSame(terminal, harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun reconfiguringCollectorDispatchFailureFailsRunAfterStart() = runTest {
        checkReconfiguringCollectorDispatchFailure(requestStopBeforeThrow = false)
    }

    // Verification: SES-08
    // Verification: SES-02
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun reconfiguringCollectorDispatchFailurePreservesReentrantStop() = runTest {
        checkReconfiguringCollectorDispatchFailure(requestStopBeforeThrow = true)
    }

    private suspend fun TestScope.checkReconfiguringCollectorDispatchFailure(requestStopBeforeThrow: Boolean) {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val updated = PROJECTION_STOP_PARAMETERS.copy(rotation = Rotation.Degrees90)
        projectionStopHarness(platform, encoder = encoder).use { harness ->
            val session = harness.session
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            val output = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
            val stats = session.stats.value
            val establishedPreparation = encoder.preparations.single()
            withStateCollectorDispatchFailure(
                session.state,
                matchesPublication = { it is ScreenCaptureState.Reconfiguring },
                beforeThrow = { if (requestStopBeforeThrow) session.requestStop() },
            ) {
                session.updateParameters(updated)
                // Let terminal arbitration finish before stop() can offer Requested itself.
                driveControlOnlyUntilTerminal(harness)
                val terminal = session.state.value
                if (requestStopBeforeThrow) {
                    val stopped = assertIs<ScreenCaptureState.Stopped>(terminal)
                    assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
                    assertEquals(updated, stopped.requestedParameters)
                    assertEquals(output, stopped.lastOutputInfo)
                } else {
                    val failed = assertIs<ScreenCaptureState.Failed>(terminal)
                    assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertEquals(updated, failed.requestedParameters)
                    assertEquals(output, failed.lastOutputInfo)
                }
                assertEquals(stats, session.stats.value)
                assertEquals(listOf(establishedPreparation), encoder.preparations)
                assertTrue(encoder.borrowed.isEmpty())

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                assertFalse(stop.isCompleted)
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { stop.await() }
                verify(exactly = 1) { platform.projectionPlatform.stop(refEq(platform.projection)) }
                verify(exactly = 0) { platform.projection.stop() }
            }
        }
    }

    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun rejectedCaptureRetirementFailsStopWithoutRetry() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            harness.setNextCapturePostOutcome(DispatchOutcome.Reject)
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { harness.session.stop() } }
            driveControlOnlyUntilTerminal(harness)
            val failure = assertIs<ScreenCaptureException>(stopped.await().exceptionOrNull())
            assertSame(ScreenCaptureProblem.InternalFailure, failure.problem)
            assertSame(failure, runCatching { harness.session.stop() }.exceptionOrNull())
            requestStopAndDrainSession(harness)
            verify(exactly = 0) { platform.projectionPlatform.stop(refEq(platform.projection)) }
        }
    }

    private fun projectionStopHarness(
        platform: CapturePlatformFixture,
        delayedControlOutcome: SessionHarness.DelayedControlOutcome = SessionHarness.DelayedControlOutcome.FailFast,
        encoder: EncoderSession? = null,
        metrics: CaptureMetrics = CaptureMetrics(8, 6, 320),
        sdk: Int = Build.VERSION_CODES.N,
    ): SessionHarness = SessionHarness(
        bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
        delayedControlOutcome = delayedControlOutcome,
        metrics = metrics,
        platformSdkInt = sdk,
        encoderSessionOverride = encoder,
        projection = platform.projection,
        projectionPlatform = platform.projectionPlatform,
        eglPlatform = platform.eglPlatform,
        glesPlatform = platform.glesPlatform,
        targetPlatform = platform.targetPlatform,
    )

    private fun driveControlOnlyUntilTerminal(harness: SessionHarness) {
        repeat(32) {
            if ((harness.session.state.value is ScreenCaptureState.Stopped) ||
                (harness.session.state.value is ScreenCaptureState.Failed)
            ) return
            check(harness.enterNextControlTask()) { "Control became idle before terminal publication" }
        }
        error("Control did not publish a terminal state within the bounded drive")
    }

    private fun assertRgbaSample(submission: RgbaSubmission, expectedOutput: CaptureOutputInfo, seed: Int) {
        assertEquals(expectedOutput, submission.revision.outputInfo)
        assertSame(CaptureRevision.Status.Active, submission.statusAtSubmit)
        assertContentEquals(
            byteArrayOf(seed.toByte(), (seed + 37).toByte(), (seed + 83).toByte(), 0xFF.toByte()),
            submission.copyPixels().copyOfRange(0, 4),
        )
    }

    private companion object {
        val PROJECTION_STOP_PARAMETERS = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    }
}
