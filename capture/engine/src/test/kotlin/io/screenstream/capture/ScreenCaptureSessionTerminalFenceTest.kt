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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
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
 * and frozen values establish cutoff.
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
        val lateFailure = EncoderInputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("late encoding result"))

        ControlledNonInlineDispatcher().use { encodingWorker ->
            val oldEncoder = RecordingRgbaEncoderSession(submitInput = { _, complete ->
                check(
                    encodingWorker.tryDispatch {
                        encodeEntered.countDown()
                        check(encodeMayReturn.await(5, TimeUnit.SECONDS)) { "Old encoding result was not released" }
                        complete(lateFailure)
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

                        encodeMayReturn.countDown()
                        encodingTask.awaitSuccessfulCompletion()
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
                        assertEquals(0, successorPlatform.projectionStopCount())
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
    // Verification: SES-06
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
                platform.runOnceDuringNextReadback {
                    readEntered.countDown()
                    check(requestReturned.await(5, TimeUnit.SECONDS)) { "requestStop waited for the entered read" }
                    requestFailure.get()?.let { throw AssertionError("requestStop failed during readPixels", it) }

                    // Keep the actual readPixels call entered while Control publishes the terminal outcome.
                    driveControlOnlyUntilTerminal(harness)
                    terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                    finalStats = harness.session.stats.value
                    assertTrue(encoder.discarded.isEmpty())
                    assertTrue(encoder.submissions.isEmpty())
                }

                stopper.start()
                platform.deliverSourceFrame(rgbaSeed = 61, dataSpace = DataSpace.DATASPACE_SRGB)
                check(harness.enterNextControlTask())
                val read = checkNotNull(harness.claimNextCaptureTask())
                // The entered Read drives claim inside readPixels. After it returns, no further Control task enters
                // before the exact discard is checked.
                read.run()
                stopper.join(5_000)
                assertFalse(stopper.isAlive)

                val loan = encoder.borrowed.single()
                assertSame(loan, encoder.discarded.single())
                assertEquals(61.toByte(), discardedSample.get())
                assertTrue(encoder.submissions.isEmpty())
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                assertEquals(statsBeforeRead, finalStats)

                drainAcceptedSessionWork(harness)
                assertSame(loan, encoder.discarded.single())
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
                    assertEquals(1, oldPlatform.projectionStopCount())
                    assertEquals(0, successorPlatform.projectionStopCount())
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
                assertSame(cause, assertInternalStopFailure(runCatching { withTimeout(1.seconds) { harness.session.stop() } }).cause)
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(terminal, harness.session.state.value)
                assertEquals(stats, harness.session.stats.value)
                assertEquals(1, platform.projectionStopCount())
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
            assertEquals(1, platform.projectionStopCount())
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
            // Rejecting the Metrics retirement dispatch leaves the projection-stop result with Capture.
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
            withTimeout(1.seconds) { surviving.await() }
            harness.session.stop()
            assertEquals(1, platform.projectionStopCount())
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
            assertEquals(1, platform.projectionStopCount())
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
            assertInternalStopFailure(withTimeout(1.seconds) { surviving.await() })
            assertInternalStopFailure(runCatching { withTimeout(1.seconds) { harness.session.stop() } })
            assertFailsWith<IllegalStateException> {
                harness.session.updateParameters(PROJECTION_STOP_PARAMETERS.copy(rotation = Rotation.Degrees180))
            }
            assertEquals(active, harness.session.state.value)
            assertEquals(activeStats, harness.session.stats.value)
            assertEquals(0, platform.projectionStopCount())

            // The injected projection callback can drive a later terminal turn without changing the shared failure.
            platform.deliverProjectionStopped()
            requestStopAndDrainSession(harness)
            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
            assertEquals(1, platform.projectionStopCount())
            assertInternalStopFailure(runCatching { withTimeout(1.seconds) { harness.session.stop() } })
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
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            assertFalse(startup.isCompleted)
            assertFailsWith<IllegalStateException> { harness.session.start() }
            assertEquals(0, platform.projectionStopCount())

            // Entering the retained Capture Open delivers its return fact through the link, giving Control
            // another opportunity to progress the requested shutdown.
            lateOpen.run()
            requestStopAndDrainSession(harness)
            assertIs<CancellationException>(withTimeout(1.seconds) { startup.await() }.exceptionOrNull())
            assertSame(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(harness.session.state.value).reason)
            assertSame(postFailure, assertInternalStopFailure(runCatching { withTimeout(1.seconds) { harness.session.stop() } }).cause)
            assertEquals(1, platform.projectionStopCount())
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
                assertEquals(0, platform.projectionStopCount())

                // Enter Open before the later Retire on the same Capture queue. Cutoff Open is inert except
                // for returning its exact projection-stop result.
                check(harness.enterNextCaptureTask())
                withTimeout(1.seconds) { stopped.await() }
                drainAcceptedSessionWork(harness)
                verify(exactly = 0) {
                    platform.projectionPlatform.registerCallback(any(), any(), any())
                    platform.projectionPlatform.createVirtualDisplay(any(), any(), any(), any())
                    platform.projectionPlatform.setSurface(any(), any())
                    platform.projectionPlatform.release(any())
                }
                assertEquals(1, platform.projectionStopCount())
                assertEquals(terminal, harness.session.state.value)
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                requestStopAndDrainSession(harness)
                startup.cancel()
            }
        }
    }

    // Verification: OBS-01
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun reconfiguringCollectorDispatchFailureFailsRunAfterStart() = runTest {
        checkReconfiguringCollectorDispatchFailure(requestStopBeforeThrow = false)
    }

    // Verification: OBS-01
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
            val establishedActive = encoder.inputChanges.single()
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
                assertEquals(listOf(establishedActive), encoder.inputChanges)
                assertEquals(1, platform.projectionStopCount())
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
            val output = assertIs<ScreenCaptureState.Active>(harness.session.state.value).outputInfo
            harness.setNextCapturePostOutcome(DispatchOutcome.Reject)
            val stopped = async(UnconfinedTestDispatcher(testScheduler)) { runCatching { harness.session.stop() } }
            driveControlOnlyUntilTerminal(harness)
            val terminal = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
            assertEquals(PROJECTION_STOP_PARAMETERS, terminal.requestedParameters)
            assertEquals(output, terminal.lastOutputInfo)
            assertInternalStopFailure(withTimeout(1.seconds) { stopped.await() })

            platform.deliverProjectionStopped()
            assertInternalStopFailure(runCatching { withTimeout(1.seconds) { harness.session.stop() } })
            drainAcceptedSessionWork(harness)
            assertEquals(terminal, harness.session.state.value)
            assertEquals(0, platform.projectionStopCount())
        }
    }

    // Verification: OBS-01
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun terminalStateCollectorFaultEscapesControlAndStillRetiresOwners() = runTest {
        checkTerminalCollectorFault(failFinalStats = false)
    }

    // Verification: OBS-01
    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun finalStatsCollectorFaultEscapesControlAndStillRetiresOwners() = runTest {
        checkTerminalCollectorFault(failFinalStats = true)
    }

    private suspend fun TestScope.checkTerminalCollectorFault(failFinalStats: Boolean) {
        val platform = CapturePlatformFixture()
        val recorder = RecordingRgbaEncoderSession()
        val encoder = CloseRecordingEncoder(recorder)
        val fault = IllegalStateException("Terminal collector resume failed")
        projectionStopHarness(platform, encoder = encoder).use { harness ->
            val session = harness.session
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            if (failFinalStats) {
                // One completed fill is pending for the freeze, below the ordinary Stats interval.
                platform.deliverSourceFrame(rgbaSeed = 119)
                harness.driveUntil { recorder.submissions.isNotEmpty() }
                drainAcceptedSessionWork(harness)
            }
            val quit = observeControlQuit(harness)
            val checkShutdown: suspend () -> Unit = {
                val waiter = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                try {
                    val escaped = assertFailsWith<Exception> { harness.enterNextControlTask() }
                    assertTrue(generateSequence<Throwable>(escaped) { it.cause }.any { it === fault })
                    withTimeout(1.seconds) { quit.await() }
                    drainAcceptedSessionWork(harness)
                    assertEquals(1, platform.projectionStopCount())
                    assertEquals(1, encoder.closeRequests.get())
                    testScheduler.runCurrent()
                    assertFalse(waiter.isCompleted)
                } finally {
                    waiter.cancel()
                    withTimeout(1.seconds) { waiter.join() }
                }
            }
            if (failFinalStats) {
                withStateCollectorDispatchFailure(
                    session.stats,
                    matchesPublication = { it.capturedFrameCount == 1L },
                    failure = fault,
                    test = checkShutdown,
                )
            } else {
                withStateCollectorDispatchFailure(
                    session.state,
                    matchesPublication = { it is ScreenCaptureState.Stopped },
                    failure = fault,
                    test = checkShutdown,
                )
            }
        }
    }

    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun terminalPublicationWaiterDispatchFaultPreservesNormalShutdown() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = CloseRecordingEncoder(RecordingRgbaEncoderSession())
        projectionStopHarness(platform, encoder = encoder).use { harness ->
            val session = harness.session
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            val quit = observeControlQuit(harness)
            val dispatcher = RejectFirstResume(StandardTestDispatcher(testScheduler))
            val faulted = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { session.stop() }
            val healthy = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
            try {
                check(harness.enterNextControlTask())
                dispatcher.checkResumeWasHeld()
                withTimeout(1.seconds) { quit.await() }
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { healthy.await() }
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(1, platform.projectionStopCount())
                assertEquals(1, encoder.closeRequests.get())
            } finally {
                faulted.cancel()
                dispatcher.releaseRejectedResume()
                withTimeout(1.seconds) { faulted.join() }
            }
        }
    }

    // Verification: SES-08
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun rejectedWakeWaiterDispatchFaultPreservesSharedFailureAndLaterPublication() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            val session = harness.session
            startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
            drainAcceptedSessionWork(harness)
            val before = session.state.value
            val beforeStats = session.stats.value
            val dispatcher = RejectFirstResume(StandardTestDispatcher(testScheduler))
            var faulted: Deferred<Result<Unit>>? = null
            lateinit var healthy: Deferred<Result<Unit>>
            try {
                harness.runBeforeNextControlPost {
                    // Both waiters join the shutdown while the update's reserved wake has no post receipt.
                    faulted = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { runCatching { session.stop() } }
                    healthy = async(start = CoroutineStart.UNDISPATCHED) { runCatching { session.stop() } }
                }
                harness.setNextControlPostOutcome(DispatchOutcome.Reject)
                val update = PROJECTION_STOP_PARAMETERS.copy(rotation = Rotation.Degrees90)
                session.updateParameters(update)

                dispatcher.checkResumeWasHeld()
                assertInternalStopFailure(withTimeout(1.seconds) { healthy.await() })
                assertEquals(before, session.state.value)
                assertEquals(beforeStats, session.stats.value)
                assertEquals(0, platform.projectionStopCount())

                platform.deliverProjectionStopped()
                requestStopAndDrainSession(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.ProjectionStopped, terminal.reason)
                assertEquals(update, terminal.requestedParameters)
                assertEquals(1, platform.projectionStopCount())
                assertInternalStopFailure(runCatching { withTimeout(1.seconds) { session.stop() } })
            } finally {
                val waiter = faulted
                waiter?.cancel()
                dispatcher.releaseRejectedResume()
                withTimeout(1.seconds) { waiter?.join() }
                requestStopAndDrainSession(harness)
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun rawStartingCollectorThrowLetsExplicitStopSettleThePendingRequest() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            val session = harness.session
            val fatal = AssertionError("Raw Starting collector resume failed")
            var retainedResume: (() -> Unit)? = null
            val interceptor = object : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
                override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> =
                    object : Continuation<T> {
                        override val context: CoroutineContext = continuation.context

                        override fun resumeWith(result: Result<T>) {
                            if (retainedResume == null && session.state.value == ScreenCaptureState.Starting) {
                                retainedResume = { continuation.resumeWith(result) }
                                session.requestStop()
                                throw fatal
                            }
                            continuation.resumeWith(result)
                        }
                    }
            }
            // A non-dispatcher interceptor exercises a raw resume failure, without dispatcher exception wrapping.
            val collector = backgroundScope.launch(interceptor, start = CoroutineStart.UNDISPATCHED) {
                session.state.collect {}
            }
            try {
                assertSame(fatal, assertFailsWith<AssertionError> { session.start(PROJECTION_STOP_PARAMETERS) })
                assertEquals(ScreenCaptureState.Starting, session.state.value)
                assertEquals(0, platform.projectionStopCount())

                val stop = async(start = CoroutineStart.UNDISPATCHED) { session.stop() }
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { stop.await() }
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(PROJECTION_STOP_PARAMETERS, terminal.requestedParameters)
                assertEquals(1, platform.projectionStopCount())
            } finally {
                collector.cancel()
                retainedResume?.invoke()
                withTimeout(1.seconds) { collector.join() }
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: OBS-01
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun ordinaryStatsCollectorFaultFailsTheRunAndAllowsNormalStop() = runTest {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        projectionStopHarness(platform, encoder = encoder).use { harness ->
            val session = harness.session
            try {
                startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
                val previousOutput = assertIs<ScreenCaptureState.Active>(session.state.value).outputInfo
                withStateCollectorDispatchFailure(session.stats, matchesPublication = { it.capturedFrameCount == 1L }) {
                    harness.clock.setDefaultNanos(1_000_000_000L)
                    platform.deliverSourceFrame(rgbaSeed = 147)
                    harness.driveUntil { session.state.value is ScreenCaptureState.Failed }
                    val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
                    assertEquals(ScreenCaptureProblem.InternalFailure, failed.problem)
                    assertEquals(previousOutput, failed.lastOutputInfo)
                    drainAcceptedSessionWork(harness)
                    withTimeout(1.seconds) { session.stop() }
                    assertEquals(1, platform.projectionStopCount())
                }
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-02
    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun projectionStopAfterClaimLeavesTheClaimedOutcomeUnchanged() = runTest {
        val platform = CapturePlatformFixture()
        projectionStopHarness(platform).use { harness ->
            val session = harness.session
            try {
                startActiveSession(harness, PROJECTION_STOP_PARAMETERS)
                session.requestStop()
                driveControlOnlyUntilTerminal(harness)
                val terminal = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                val finalStats = session.stats.value
                assertEquals(ScreenCaptureStopReason.Requested, terminal.reason)

                // The registered callback can arrive after the run's claim and before Capture retirement enters.
                platform.deliverProjectionStopped()
                drainAcceptedSessionWork(harness)
                withTimeout(1.seconds) { session.stop() }

                assertEquals(terminal, session.state.value)
                assertEquals(finalStats, session.stats.value)
                assertEquals(1, platform.projectionStopCount())
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun observeControlQuit(harness: SessionHarness): Deferred<Unit> {
        val quit = CompletableDeferred<Unit>()
        every { harness.controlThread().quitSafely() } answers {
            quit.complete(Unit)
            true
        }
        return quit
    }

    private class RejectFirstResume(private val fallback: CoroutineDispatcher) : CoroutineDispatcher() {
        private var rejectedResume: Runnable? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (rejectedResume == null) {
                rejectedResume = block
                throw IllegalStateException("Shutdown waiter resume failed")
            }
            fallback.dispatch(context, block)
        }

        fun checkResumeWasHeld() {
            checkNotNull(rejectedResume) { "Shutdown waiter never reached the scripted dispatch failure" }
        }

        fun releaseRejectedResume() {
            rejectedResume?.run()
        }
    }

    private class CloseRecordingEncoder(delegate: EncoderSession) : EncoderSession by delegate {
        val closeRequests = AtomicInteger()

        override fun requestClose() {
            closeRequests.incrementAndGet()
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
