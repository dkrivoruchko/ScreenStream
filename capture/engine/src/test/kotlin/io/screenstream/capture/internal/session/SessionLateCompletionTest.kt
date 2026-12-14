package io.screenstream.capture.internal.session

import android.hardware.DataSpace
import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ImageSize
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.SinkReadProbe
import io.screenstream.capture.sink.SinkReadProbe.Sample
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionLateCompletionTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun lateDeferredFailureCannotChangeFrozenValuesOrSuccessorInput() = runTest {
        val oldPlatform = CapturePlatformFixture()
        val successorPlatform = CapturePlatformFixture()
        val processingEntered = CountDownLatch(1)
        val allowCompletion = CountDownLatch(1)
        val lateFailure = InputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("late sink failure"))

        ControlledNonInlineDispatcher().use { sinkWorker ->
            val oldSink = RecordingRgbaSession(submitInput = { submission ->
                check(
                    sinkWorker.tryDispatch {
                        processingEntered.countDown()
                        check(allowCompletion.await(5, TimeUnit.SECONDS)) { "Previous sink completion was not released" }
                        submission.frame.complete(lateFailure)
                    },
                )
                Handback.Deferred
            })
            val successorSink = RecordingRgbaSession()
            shutdownHarness(oldPlatform, sink = oldSink).useForShutdownTest { old ->
                shutdownHarness(
                    successorPlatform,
                    sink = successorSink,
                    metrics = CaptureMetrics(10, 6, 320),
                ).useForShutdownTest { successor ->
                    var processingTask: ControlledNonInlineDispatcher.TaskHandle? = null
                    try {
                        startReadySession(old, FULL_SIZE_PARAMETERS)
                        val active = assertIs<ScreenCaptureState.Active>(old.session.state.value)
                        oldPlatform.deliverSourceFrame(rgbaSeed = 41)
                        old.driveUntil { oldSink.submissions.isNotEmpty() }
                        val oldSubmission = oldSink.submissions.single()
                        assertSame(oldSink.borrowed.single(), oldSubmission.loan)
                        assertSubmittedRgba(oldSubmission, active.outputInfo, seed = 41)
                        processingTask = checkNotNull(sinkWorker.enterNext())
                        assertTrue(processingEntered.await(5, TimeUnit.SECONDS))

                        old.session.requestStop()
                        startReadySession(successor, FULL_SIZE_PARAMETERS)
                        val successorOutput = assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo
                        assertEquals(ImageSize.create(10, 6), successorOutput.finalImageSize)
                        successorPlatform.deliverSourceFrame(rgbaSeed = 73)
                        successor.driveUntil { successorSink.submissions.size == 1 }
                        val first = successorSink.submissions.single()
                        assertSubmittedRgba(first, successorOutput, seed = 73)

                        driveControlOnlyUntilTerminal(old)
                        val terminal = assertIs<ScreenCaptureState.Stopped>(old.session.state.value)
                        val stats = old.session.stats.value
                        assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                        assertEquals(active.outputInfo, terminal.lastOutputInfo)
                        assertEquals(1L, stats.capturedFrameCount)
                        assertEquals(0L, stats.failedInputDropCount)
                        assertEquals(0L, stats.staleInputDropCount)

                        old.drainAcceptedWork()
                        assertEquals(terminal, old.session.assertPublishedShutdown())
                        assertEquals(1, oldSink.closeRequestCount)
                        assertSame(CaptureRevision.Status.Closed, oldSubmission.revision.status)
                        assertNotSame(oldSubmission.loan, first.loan)
                        assertNotSame(oldSubmission.revision, first.revision)
                        allowCompletion.countDown()
                        processingTask.awaitSuccessfulCompletion()
                        old.drainAcceptedWork()
                        assertEquals(terminal, old.session.state.value)
                        assertEquals(stats, old.session.stats.value)
                        assertEquals(listOf(oldSubmission), oldSink.submissions)
                        assertEquals(listOf(oldSubmission.loan), oldSink.borrowed)
                        assertTrue(oldSink.discarded.isEmpty())

                        successorPlatform.deliverSourceFrame(rgbaSeed = 109)
                        successor.driveUntil { successorSink.submissions.size == 2 }
                        val second = successorSink.submissions.last()
                        assertSubmittedRgba(second, successorOutput, seed = 109)
                        assertSubmittedRgba(first, successorOutput, seed = 73)
                        assertEquals(successorOutput, assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo)
                        assertEquals(terminal, old.session.state.value)
                        assertEquals(stats, old.session.stats.value)
                        assertEquals(0, successorPlatform.projectionStopCount())
                    } finally {
                        allowCompletion.countDown()
                        processingTask?.awaitSuccessfulCompletion()
                    }
                }
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun requestedTerminalDetachesEnteredReadAndDiscardsItsExactLoanAfterReturn() = runTest {
        val platform = CapturePlatformFixture()
        val discardedPixels = AtomicReference<ByteArray?>()
        lateinit var reads: SinkReadProbe
        lateinit var revision: CaptureRevision
        val sink = RecordingRgbaSession(
            prepareInput = { input, lend ->
                reads.record("prepare")
                input.ready(lend)
            },
            onInputChanged = { change ->
                if (change is CaptureInputChange.Active) {
                    revision = change.revision
                    reads.record("active", revision)
                }
            },
            borrowInput = { _, lend ->
                reads.record("borrow", revision)
                lend()
            },
            discardInput = { loan ->
                reads.record("discard", revision)
                discardedPixels.set(loan.copyDiscardedPixels())
                Handback.Done
            },
            onCutoff = { reads.record("cutoff", revision) },
            onClose = { reads.record("close", revision) },
        )
        val readEntered = CountDownLatch(1)
        val requestReturned = CountDownLatch(1)
        val requestFailure = AtomicReference<Throwable?>()

        shutdownHarness(platform, sink = sink).useForShutdownTest { harness ->
            reads = SinkReadProbe(harness.isAdmissionOpen)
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
            }, "SessionLateCompletionTest-stop").apply { isDaemon = true }

            try {
                startReadySession(harness, FULL_SIZE_PARAMETERS)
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
                    harness.runBeforeNextControlPost { throw AssertionError("Detached discard must not wake Control") }
                    harness.drainWorkerTasks()
                    assertEquals(0, sink.closeRequestCount)
                    assertTrue(sink.discarded.isEmpty())
                    assertTrue(sink.submissions.isEmpty())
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

                val loan = sink.borrowed.single()
                assertSame(loan, sink.discarded.single())
                val size = active.outputInfo.finalImageSize
                assertSyntheticRgba(checkNotNull(discardedPixels.get()), size.widthPx, size.heightPx, seed = 61)
                assertTrue(sink.submissions.isEmpty())
                assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                assertEquals(active.outputInfo, terminal.lastOutputInfo)
                assertEquals(statsBeforeRead, finalStats)

                harness.drainAcceptedWork()
                assertSame(loan, sink.discarded.single())
                assertEquals(1, sink.closeRequestCount)
                reads.assertSamples(
                    Sample("prepare", true),
                    Sample("active", true, CaptureRevision.Status.Active),
                    Sample("borrow", true, CaptureRevision.Status.Active),
                    Sample("cutoff", false, CaptureRevision.Status.Closed),
                    Sample("discard", false, CaptureRevision.Status.Closed),
                    Sample("close", false, CaptureRevision.Status.Closed),
                )
                assertEquals(terminal, harness.session.assertPublishedShutdown())
                assertEquals(finalStats, harness.session.stats.value)
            } finally {
                readEntered.countDown()
                stopper.join(5_000)
            }
        }
    }

    @Test
    fun successorSubmitsExactInputWhilePreviousProjectionStopIsEntered() = runTest {
        val oldPlatform = CapturePlatformFixture()
        val successorPlatform = CapturePlatformFixture()
        val successorSink = RecordingRgbaSession()

        shutdownHarness(oldPlatform).useForShutdownTest { old ->
            shutdownHarness(successorPlatform, sink = successorSink).useForShutdownTest { successor ->
                try {
                    startReadySession(old, FULL_SIZE_PARAMETERS)
                    old.session.requestStop()
                    driveControlOnlyUntilTerminal(old)
                    val terminal = assertIs<ScreenCaptureState.Stopped>(old.session.state.value)
                    val stopped = async(UnconfinedTestDispatcher(testScheduler)) { old.session.awaitStopped() }
                    assertSame(ScreenCaptureStopReason.Requested, terminal.reason)
                    assertFalse(stopped.isCompleted)

                    startReadySession(successor, FULL_SIZE_PARAMETERS)
                    val successorOutput = assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo
                    oldPlatform.onProjectionStop = {
                        // Both mocked Capture handlers use the established main Looper. Advance the independent
                        // Session while the old stop invocation is still on the stack.
                        successorPlatform.deliverSourceFrame(rgbaSeed = 79)
                        successor.driveUntil { successorSink.submissions.isNotEmpty() }
                        assertSubmittedRgba(successorSink.submissions.single(), successorOutput, seed = 79)
                        assertFalse(stopped.isCompleted)
                        assertEquals(0, oldPlatform.projectionStopReturnCount())
                    }

                    check(old.enterNextCaptureTask()) { "Old Capture retirement was not retained" }
                    assertEquals(terminal, withTimeout(1.seconds) { stopped.await() })
                    old.session.assertPublishedShutdown()
                    assertEquals(terminal, old.session.state.value)
                    assertEquals(successorOutput, assertIs<ScreenCaptureState.Active>(successor.session.state.value).outputInfo)
                    assertEquals(1, oldPlatform.projectionStopCount())
                    assertEquals(1, oldPlatform.projectionStopReturnCount())
                    assertEquals(0, successorPlatform.projectionStopCount())
                } finally {
                    oldPlatform.onProjectionStop = {}
                }
            }
        }
    }
}
