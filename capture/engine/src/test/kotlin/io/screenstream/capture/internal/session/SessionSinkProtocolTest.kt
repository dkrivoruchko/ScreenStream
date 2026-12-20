package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureDiagnosticEvent
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.sink.CaptureInputChange
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.SinkReadProbe
import io.screenstream.capture.sink.SinkReadProbe.Sample
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.TIRAMISU])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionSinkProtocolTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    private val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
    private val rateChange = initial.copy(frameRate = FrameRate.MaxFps(30))

    @Test
    fun pendingLayoutFailureEndsTheRunButCloseWaitsForRejection() = runTest {
        var holdPreparation = false
        var closeEntered = false
        val sink = RecordingRgbaSession(
            prepareInput = { input, lend -> if (!holdPreparation) input.ready(lend) },
            onClose = { closeEntered = true },
        )
        withSink(sink) {
            holdPreparation = true
            assertTrue(session.tryUpdate(rateChange))
            drainAcceptedWork()
            val pending = sink.preparations.drop(1).single()
            val next = initial.copy(frameRate = FrameRate.MaxFps(15))
            val diagnostic = collectTerminalDiagnostic(session)
            try {
                assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                assertNotSame(sink.preparations.first(), pending)
                assertTrue(session.tryUpdate(next))
                pending.reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted))
                pending.reportLayoutFailure(InputFailure(ScreenCaptureProblem.InternalFailure, IllegalStateException("late failure")))
                drainAcceptedWork()

                val failed = assertIs<ScreenCaptureState.Failed>(session.assertPublishedShutdown())
                assertSame(ScreenCaptureProblem.ResourceExhausted, failed.problem)
                assertNull(withTimeout(1.seconds) { diagnostic.await() }.cause)
                assertEquals(next, failed.requestedParameters)
                assertEquals(initial, failed.lastOutputInfo?.parameters)
                assertFalse(closeEntered)
                assertEquals(0, sink.closeRequestCount)
            } finally {
                diagnostic.cancel()
                pending.reject(InputFailure(ScreenCaptureProblem.InternalFailure))
                drainAcceptedWork()
            }
            assertTrue(closeEntered)
            assertEquals(1, sink.closeRequestCount)
            assertSame(ScreenCaptureProblem.ResourceExhausted, assertIs<ScreenCaptureState.Failed>(session.state.value).problem)
        }
    }

    @Test
    fun failureOfTheInstalledLayoutStillEndsTheRunAfterAnUpdate() = runTest {
        val sink = RecordingRgbaSession()
        withSink(sink) {
            val input = sink.preparations.single()
            assertTrue(session.tryUpdate(rateChange))
            val cause = IllegalStateException("storage lost before replacement")
            input.reportLayoutFailure(InputFailure(ScreenCaptureProblem.InternalFailure, cause))
            drainAcceptedWork()
            val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(rateChange, failed.requestedParameters)
            assertEquals(initial, failed.lastOutputInfo?.parameters)
            assertEquals(0, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
        }
    }

    @Test
    fun duplicateReportOnInstalledPreparationFailsBeforeBorrow() = runTest {
        val sink = RecordingRgbaSession()
        withSink(sink) { platform ->
            val installed = sink.preparations.single()
            installed.reject(InputFailure(ScreenCaptureProblem.InvalidRequest))
            platform.deliverSourceFrame(35)
            drainAcceptedWork()
            val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(0, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
            installed.ready { error("a duplicate report installed a lender") }
            drainAcceptedWork()
            assertEquals(failed, session.state.value)
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun invalidatedLayoutCannotRestoreReadinessForTheSameConfiguration() = runTest {
        assertReplacementRequired(updateBeforeCompletion = false)
    }

    @Test
    fun invalidationAfterRateChangeBreaksContinuityAndFencesTheOldLayout() = runTest {
        assertReplacementRequired(updateBeforeCompletion = true)
    }

    private suspend fun assertReplacementRequired(updateBeforeCompletion: Boolean) {
        var holdReadiness = false
        val pending = HeldPreparation()
        val lendingPreparations = mutableListOf<RgbaPreparation>()
        val sink = RecordingRgbaSession(
            prepareInput = { input, lend ->
                if (holdReadiness) pending.hold(input, lend) else input.ready(lend)
            },
            submitInput = { if (holdReadiness) Handback.Done else Handback.Deferred },
            borrowInput = { input, lend ->
                lendingPreparations += input
                lend()
            },
        )
        withSink(sink) { platform ->
            val initialState = assertIs<ScreenCaptureState.Active>(session.state.value)
            val desired = if (updateBeforeCompletion) rateChange else initial
            val original = sink.preparations.single()
            // A callback can have selected the old route just before revocation. Hold its failure offer
            // until the coordinator must revalidate that exact identity, even with equal layout and revision.
            val displacedId = (original as SinkCallbacks.Preparation).id
            val firstSeed = if (updateBeforeCompletion) 29 else 13
            val replacementSeed = if (updateBeforeCompletion) 83 else 29
            clock.setDefaultNanos(41L)
            platform.deliverSourceFrame(firstSeed)
            drainAcceptedWork()
            val submission = sink.submissions.single()
            try {
                assertSame(original, lendingPreparations.single())
                assertSame(sink.borrowed.single(), submission.loan)
                assertEquals(41L, submission.readGrantTimeNs)
                assertSame(CaptureRevision.Status.Active, submission.revision.status)
                assertSyntheticRgba(submission.copyPixels(), 8, 6, firstSeed)
                if (updateBeforeCompletion) {
                    assertTrue(session.tryUpdate(rateChange))
                    assertSame(CaptureRevision.Status.Obsolete, submission.revision.status)
                    drainAcceptedWork()
                    assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                    assertSame(CaptureRevision.Status.Obsolete, submission.revision.status)
                    assertSame(original, sink.preparations.single())
                    val pause = assertIs<CaptureInputChange.Paused>(sink.inputChanges.last())
                    assertTrue(pause.frameRateChanged)
                    assertFalse(pause.imageContinuityLost)
                }
                holdReadiness = true
            } finally {
                submission.frame.completeAndInvalidateReadiness()
            }
            try {
                drainAcceptedWork()
                val paused = assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                assertEquals(desired, paused.requestedParameters)
                assertEquals(initialState.outputInfo, paused.lastOutputInfo)
                assertEquals(initialState.isCapturedContentVisible, paused.isCapturedContentVisible)
                assertSame(CaptureRevision.Status.Obsolete, submission.revision.status)
                val pauses = sink.inputChanges.filterIsInstance<CaptureInputChange.Paused>()
                val expectedPauses = if (updateBeforeCompletion) listOf(false to true, true to false) else listOf(true to false)
                assertEquals(expectedPauses, pauses.map { it.imageContinuityLost to it.frameRateChanged })
                assertSame(pauses.last(), sink.inputChanges.last())
                val replacement = sink.preparations.drop(1).single()
                assertNotSame(original, replacement)
                assertTrue(original.layout.hasSameDimensionsAs(replacement.layout))

                val lateFailure = InputFailure(ScreenCaptureProblem.ResourceExhausted)
                offerLayoutFailure(displacedId, lateFailure)
                original.reportLayoutFailure(lateFailure)
                original.ready { error("revoked preparation") }
                original.inputAvailable()
                drainAcceptedWork()
                assertTrue(isAdmissionOpen())
                assertEquals(paused, session.state.value)

                platform.deliverSourceFrame(replacementSeed)
                drainAcceptedWork()
                assertEquals(paused, session.state.value)
                assertSame(pauses.last(), sink.inputChanges.last())
                assertSame(CaptureRevision.Status.Obsolete, submission.revision.status)
                assertEquals(1, sink.borrowAttempts)
                assertEquals(listOf(submission.loan), sink.borrowed)
                assertEquals(listOf(submission.loan), sink.submissions.map { it.loan })

                // Replacement readiness alone must wake the frame. No more source or displaced callbacks.
                pending.ready()
            } finally {
                pending.releaseIfHeld()
            }
            drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            assertEquals(desired, active.requestedParameters)
            if (!updateBeforeCompletion) assertEquals(initialState, active)
            val successor = sink.submissions.drop(1).single()
            assertSame(sink.preparations.drop(1).single(), lendingPreparations.drop(1).single())
            assertSame(sink.borrowed.drop(1).single(), successor.loan)
            assertSame(sink.announcedRevision(), successor.revision)
            assertSame(CaptureRevision.Status.Active, successor.statusAtSubmit)
            assertTrue(sink.discarded.isEmpty())
            assertNotSame(submission.revision, successor.revision)
            assertSame(CaptureRevision.Status.Obsolete, submission.revision.status)
            assertSame(CaptureRevision.Status.Active, successor.revision.status)
            assertEquals(active.outputInfo, successor.revision.outputInfo)
            assertSyntheticRgba(successor.copyPixels(), 8, 6, replacementSeed)

            session.requestStop()
            drainAcceptedWork()
            // Freeze preserves the settled configuration number. A re-preparation can issue two
            // revision objects for that same configuration. A rate change supersedes the first one.
            val previousStatus = if (updateBeforeCompletion) CaptureRevision.Status.Obsolete else CaptureRevision.Status.Closed
            assertSame(previousStatus, submission.revision.status)
            assertSame(CaptureRevision.Status.Closed, successor.revision.status)
            assertSame(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(session.assertPublishedShutdown()).reason)
            assertEquals(ScreenCaptureStats.create(2, Duration.ZERO, 0, 0), session.stats.value)
        }
    }

    @Test
    fun throwingSubmitPreventsCloseDespiteEarlyAndLateCompletion() = runTest {
        lateinit var reads: SinkReadProbe
        val sink = RecordingRgbaSession(submitInput = {
            reads.record("submit", it.revision)
            it.frame.complete(InputFailure(ScreenCaptureProblem.ResourceExhausted))
            error("submit failed before returning Deferred")
        })
        withSink(sink) { platform ->
            reads = SinkReadProbe(isAdmissionOpen)
            platform.deliverSourceFrame(59)
            drainAcceptedWork()
            reads.assertSamples(Sample("submit", true, CaptureRevision.Status.Active))
            val failed = assertIs<ScreenCaptureState.Failed>(session.assertPublishedShutdown())
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            val frame = sink.submissions.single().frame
            frame.completeAndInvalidateReadiness()
            drainAcceptedWork()
            assertEquals(failed, session.state.value)
            assertEquals(ScreenCaptureStats.create(1, Duration.ZERO, 0, 1), session.stats.value)
            assertTrue(sink.discarded.isEmpty())
            assertEquals(1, sink.cutoffRequestCount)
            assertEquals(0, sink.closeRequestCount)
        }
    }

    @Test
    fun duplicateForThePreviousFrameFailsTheRunBeforeTheNextReport() = runTest {
        var closeEntered = false
        val sink = RecordingRgbaSession(submitInput = { Handback.Deferred }, onClose = { closeEntered = true })
        withSink(sink) { platform ->
            platform.deliverSourceFrame(71)
            drainAcceptedWork()
            val first = sink.submissions.single()
            first.frame.complete()
            drainAcceptedWork()
            platform.deliverSourceFrame(73)
            drainAcceptedWork()
            val next = sink.submissions.drop(1).single()
            try {
                assertSame(first.revision, next.revision)
                assertEquals(first.readGrantTimeNs, next.readGrantTimeNs)
                assertNotSame(first.frame, next.frame)
                first.frame.completeAndInvalidateReadiness()
                drainAcceptedWork()
                val failed = assertIs<ScreenCaptureState.Failed>(session.assertPublishedShutdown())
                assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
                assertTrue(closeEntered)
            } finally {
                next.frame.complete(InputFailure(ScreenCaptureProblem.InvalidRequest))
            }
            drainAcceptedWork()
            assertSame(ScreenCaptureProblem.InternalFailure, assertIs<ScreenCaptureState.Failed>(session.state.value).problem)
            assertEquals(ScreenCaptureStats.create(2, Duration.ZERO, 0, 0), session.stats.value)
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun throwingCurrentLenderFailsWithoutReadbackOrDrop() = runTest {
        val thrown = ScreenCaptureException.create(ScreenCaptureProblem.ResourceExhausted)
        var attemptedPreparation: RgbaPreparation? = null
        val sink = RecordingRgbaSession(borrowInput = { input, _ ->
            attemptedPreparation = input
            throw thrown
        })
        withSink(sink) { platform ->
            val active = assertIs<ScreenCaptureState.Active>(session.state.value)
            val readAttempted = AtomicBoolean()
            platform.probeReadCalls(readAttempted).use {
                platform.deliverSourceFrame(83)
                drainAcceptedWork()
            }
            assertSame(sink.preparations.single(), attemptedPreparation)
            val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(initial, failed.requestedParameters)
            assertEquals(active.outputInfo, failed.lastOutputInfo)
            assertEquals(failed, session.assertPublishedShutdown())
            assertFalse(readAttempted.get())
            assertEquals(1, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
            assertTrue(sink.submissions.isEmpty())
            assertTrue(sink.discarded.isEmpty())
            assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun concurrentUpdateDuringBorrowSurvivesTheObsoleteLenderException() = runTest {
        lateinit var owner: ScreenCaptureSession
        val update = FutureTask { owner.tryUpdate(rateChange) }
        var admittedBeforeThrow = false
        var updateDuringBorrow = true
        val sink = RecordingRgbaSession(borrowInput = { _, lend ->
            if (updateDuringBorrow) {
                updateDuringBorrow = false
                // A second caller must be able to finish admission before the lender returns.
                Thread(update).apply { isDaemon = true }.start()
                admittedBeforeThrow = update.get(5, TimeUnit.SECONDS)
                error("failure of the obsolete borrow")
            }
            lend()
        })
        withSink(sink) { platform ->
            owner = session
            platform.deliverSourceFrame(91)
            drainAcceptedWork()
            // A timeout in the lender would itself become an input failure. Verify the exact
            // competing call returned true while the lender was still on the stack.
            assertTrue(update.get(5, TimeUnit.SECONDS))
            assertTrue(admittedBeforeThrow)
            val successor = sink.submissions.single()
            assertSame(sink.borrowed.single(), successor.loan)
            assertEquals(rateChange, successor.revision.outputInfo.parameters)
            assertSyntheticRgba(successor.copyPixels(), 8, 6, 91)
            session.requestStop()
            drainAcceptedWork()
            assertSame(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(session.assertPublishedShutdown()).reason)
            assertEquals(ScreenCaptureStats.create(1, Duration.ZERO, 0, 0), session.stats.value)
        }
    }

    @Test
    fun inputChangeExceptionFencesTheSuccessorBeforeBorrow() = runTest {
        val sink = RecordingRgbaSession(onInputChanged = { if (it is CaptureInputChange.Paused) error("failed pause") })
        withSink(sink) { platform ->
            assertTrue(session.tryUpdate(rateChange))
            platform.deliverSourceFrame(51)
            drainAcceptedWork()
            val failed = assertIs<ScreenCaptureState.Failed>(session.assertPublishedShutdown())
            assertIs<CaptureInputChange.Paused>(sink.inputChanges.last())
            assertSame(ScreenCaptureProblem.InternalFailure, failed.problem)
            assertEquals(rateChange, failed.requestedParameters)
            assertEquals(initial, failed.lastOutputInfo?.parameters)
            assertEquals(0, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
            assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)
        }
    }

    @Test
    fun stopInsidePrepareFencesReadinessAndLeavesPriorRevisionObsolete() = runTest {
        lateinit var stop: () -> Unit
        var stopDuringPrepare = false
        val sink = RecordingRgbaSession(prepareInput = { input, lend ->
            if (stopDuringPrepare) {
                stop()
                input.reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted))
            }
            input.ready(lend)
        })
        withSink(sink) {
            val prior = assertIs<CaptureInputChange.Active>(sink.inputChanges.single()).revision
            stop = session::requestStop
            stopDuringPrepare = true
            assertTrue(session.tryUpdate(rateChange))
            assertSame(CaptureRevision.Status.Obsolete, prior.status)
            drainAcceptedWork()
            val stopped = assertIs<ScreenCaptureState.Stopped>(session.assertPublishedShutdown())
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertEquals(rateChange, stopped.requestedParameters)
            assertEquals(prior.outputInfo, stopped.lastOutputInfo)
            assertSame(CaptureRevision.Status.Obsolete, prior.status)
            assertEquals(0, sink.borrowAttempts)
            assertTrue(sink.borrowed.isEmpty())
            assertIs<CaptureInputChange.Paused>(sink.inputChanges.last())
            assertEquals(1, sink.closeRequestCount)
        }
    }

    @Test
    fun nextSubmissionCanEnterBeforeTheCompletionCallReturns() = runTest {
        var deferFirst = true
        val sink = RecordingRgbaSession(submitInput = { if (deferFirst) Handback.Deferred else Handback.Done })
        withSink(sink) { platform ->
            platform.deliverSourceFrame(17)
            drainAcceptedWork()
            val original = sink.submissions.single()
            platform.deliverSourceFrame(37)
            drainAcceptedWork()
            assertSame(original.frame, sink.submissions.single().frame)
            deferFirst = false
            val post = HeldCall("completion control post")
            runAfterNextAcceptedControlPost(post::hold)
            val reporter = FutureTask { original.frame.complete() }
            Thread(reporter).apply { isDaemon = true }.start()
            try {
                post.awaitEntered()
                drainAcceptedWork()
                val next = sink.submissions.drop(1).single()
                assertSame(original.revision, next.revision)
                assertSyntheticRgba(next.copyPixels(), 8, 6, 37)
            } finally {
                post.release()
                reporter.get(5, TimeUnit.SECONDS)
                post.checkReleaseObserved()
            }
        }
    }

    @Test
    fun supersededRevisionCanStillReportDiagnosticsButCannotChangeTheStoppedRun() = runTest {
        val sink = RecordingRgbaSession()
        withSink(sink) {
            val revision = assertIs<CaptureInputChange.Active>(sink.inputChanges.single()).revision
            assertTrue(session.tryUpdate(rateChange))
            session.requestStop()
            drainAcceptedWork()
            val terminal = assertIs<ScreenCaptureState.Stopped>(session.assertPublishedShutdown())
            assertSame(CaptureRevision.Status.Obsolete, revision.status)
            val events = mutableListOf<ScreenCaptureDiagnosticEvent>()
            val collector = launch(start = CoroutineStart.UNDISPATCHED) { session.diagnosticEvents.collect(events::add) }
            try {
                revision.reportDiagnostic("sink", "late", "after shutdown", null)
                revision.reportSessionFailure(ScreenCaptureProblem.InternalFailure)
                drainAcceptedWork()
                testScheduler.runCurrent()
                val event = events.single()
                assertEquals("sink", event.source)
                assertEquals("late", event.eventName)
                assertEquals("after shutdown", event.message)
                assertEquals(terminal, session.state.value)
                assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)
            } finally {
                collector.cancelAndJoin()
            }
        }
    }

    private suspend fun withSink(sink: RecordingRgbaSession, exercise: suspend SessionHarness.(CapturePlatformFixture) -> Unit) {
        val platform = CapturePlatformFixture()
        withFrameSession(platform, sink, initial) { harness -> harness.exercise(platform) }
    }
}
