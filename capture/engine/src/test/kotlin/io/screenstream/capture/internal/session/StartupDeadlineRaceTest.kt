package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.capture.assertSyntheticRgba
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.internal.runtime.ManualDelayedEntryScheduler
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
internal class StartupDeadlineRaceTest {
    private val startupWindowNanos = 10.seconds.inWholeNanoseconds
    private val earlyCheckNanos = 1.seconds.inWholeNanoseconds

    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun deadlineWorkerAtExactExpiryFailsStartAndStopsProjectionOnce() = runTest {
        val platform = UnopenedCapturePlatform()
        deadlineHarness(platform).useUntilShutdown { harness ->
            val parameters = ScreenCaptureParameters(rotation = Rotation.Degrees90)
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(parameters) }
            }
            check(harness.enterNextWorkerSuccessfully())
            harness.clock.setDefaultNanos(startupWindowNanos)

            val deadlineEntry = checkNotNull(harness.enterNextDelayedEntry()) { "No startup deadline was scheduled" }
            deadlineEntry.awaitSuccessfulCompletion()
            check(harness.enterNextWorkerSuccessfully())
            val failed = harness.assertStartupFailure(start.await(), ScreenCaptureProblem.CaptureUnavailable, parameters)
            harness.drainWorkerTasks()
            assertEquals(failed, harness.session.state.value)
            assertEquals(ScreenCaptureStats.EMPTY, harness.session.stats.value)
            assertEquals(1, platform.projectionStopCount())
            assertEquals(1, platform.projectionStopReturnCount())
            platform.verifyNoCaptureOpened()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun rejectedRearmBeforeFirstControlEntryFailsStartup() = runTest {
        deadlineHarness().useUntilShutdown { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(ScreenCaptureParameters()) }
            }
            check(harness.enterNextWorkerSuccessfully())
            // Run the accepted startup deadline check early with the first Control task still queued.
            harness.clock.setDefaultNanos(earlyCheckNanos)
            harness.delayedEntryScheduler.enqueueReject()
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            check(harness.enterNextWorkerSuccessfully())

            harness.assertStartupFailure(start.await(), ScreenCaptureProblem.InternalFailure)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun rearmRejectionAfterFirstActiveAllowsFreshFrames() = runTest {
        val rearm = HeldCall("rearm submission")
        var firstSubmission = true
        val scheduler = ManualDelayedEntryScheduler {
            if (firstSubmission) {
                firstSubmission = false
            } else {
                rearm.hold()
            }
        }

        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        scheduler.use {
            deadlineHarness(platform, delayedEntryScheduler = scheduler, sink = sink, workerThreadCount = 2).useUntilShutdown { harness ->
                val start = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(ScreenCaptureParameters()) }
                check(harness.enterNextWorkerSuccessfully())
                harness.clock.setDefaultNanos(earlyCheckNanos)
                scheduler.enqueueReject()
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                val deadlineCheck = checkNotNull(harness.enterNextWorker())
                val active = try {
                    // Pause the rearm submission after the scheduler selects rejection. Control can publish Active
                    // and settle start before the scheduling call returns.
                    rearm.awaitEntered()
                    harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                    assertSame(ScreenCaptureStart.Ready, start.await())
                    assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                } finally {
                    rearm.release()
                    deadlineCheck.awaitSuccessfulCompletion()
                    rearm.checkReleaseObserved()
                }
                harness.drainAcceptedWork()

                assertFreshFrameAfterDeadline(harness, platform, sink, active, seed = 71)
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun clockReturningAfterFirstActiveSkipsRearmAndAllowsFreshFrames() = runTest {
        val sample = HeldCall("rearm clock sample")
        val startSettled = AtomicBoolean()
        val rearmedAfterStart = AtomicBoolean()
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        val scheduler = ManualDelayedEntryScheduler {
            if (startSettled.get()) rearmedAfterStart.set(true)
        }
        scheduler.use {
            deadlineHarness(platform, delayedEntryScheduler = scheduler, sink = sink, workerThreadCount = 2).useUntilShutdown { harness ->
                val start = async(start = CoroutineStart.UNDISPATCHED) { harness.session.start(ScreenCaptureParameters()) }
                check(harness.enterNextWorkerSuccessfully())
                harness.clock.setDefaultNanos(earlyCheckNanos)
                // The check starts before first Control entry. Hold the rearm's second clock read while Control
                // settles start, before the attempted second scheduling.
                harness.clock.enqueueValue(earlyCheckNanos)
                harness.clock.enqueueValue(earlyCheckNanos) {
                    sample.hold()
                }
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                val deadlineCheck = checkNotNull(harness.enterNextWorker())
                val active = try {
                    sample.awaitEntered()
                    harness.driveUntil { harness.session.state.value is ScreenCaptureState.Active }
                    assertSame(ScreenCaptureStart.Ready, start.await())
                    startSettled.set(true)
                    assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                } finally {
                    sample.release()
                    deadlineCheck.awaitSuccessfulCompletion()
                    sample.checkReleaseObserved()
                }
                harness.drainAcceptedWork()
                assertFalse(rearmedAfterStart.get(), "An obsolete rearm reached the scheduler")
                assertFreshFrameAfterDeadline(harness, platform, sink, active, seed = 73)
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun timerEnteringAfterFirstActiveSkipsTheClockAndAllowsFreshFrames() = runTest {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()
        deadlineHarness(platform, sink = sink).useUntilShutdown { harness ->
            startReadySession(harness, ScreenCaptureParameters())
            harness.drainAcceptedWork()
            val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            val clockRead = AtomicBoolean()
            harness.clock.enqueueValue(0L) { clockRead.set(true) }

            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            harness.drainAcceptedWork()

            assertFalse(clockRead.get(), "An obsolete deadline read the clock")
            assertFreshFrameAfterDeadline(harness, platform, sink, active, seed = 79)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun workerHandoffFailureTakesPriorityOverExpiryAtFirstControlEntry() = runTest {
        val dispatchFailure = IllegalStateException("deadline worker submit failed")
        for (outcome in listOf(DispatchOutcome.Reject, DispatchOutcome.Throw(dispatchFailure))) {
            deadlineHarness().useUntilShutdown { harness ->
                val start = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { harness.session.start(ScreenCaptureParameters()) }
                }
                harness.workerDispatcher.enqueue(outcome)

                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                assertSame(ScreenCaptureState.Starting, harness.session.state.value)
                testScheduler.runCurrent()
                assertFalse(start.isCompleted)

                // Bootstrap can proceed. The first Control sample is already expired.
                check(harness.enterNextWorkerSuccessfully())
                harness.clock.setDefaultNanos(startupWindowNanos)
                check(harness.enterNextControlTask())
                harness.assertStartupFailure(
                    start.await(),
                    ScreenCaptureProblem.InternalFailure,
                    cause = (outcome as? DispatchOutcome.Throw)?.failure,
                )
                harness.drainWorkerTasks()
            }
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.S_V2])
    fun handoffThrowAfterWorkerEntryLeavesTheRearmedDeadlineEffective() = runTest {
        val throwAfterPlacement = AtomicBoolean()
        val handoff = HeldCall("deadline worker handoff")
        deadlineHarness(
            afterWorkerDispatch = { accepted ->
                if (accepted && throwAfterPlacement.compareAndSet(true, false)) {
                    handoff.hold()
                    throw IllegalStateException("Deadline worker submit threw after placement")
                }
            },
        ).useUntilShutdown { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(ScreenCaptureParameters()) }
            }
            check(harness.enterNextWorkerSuccessfully())
            harness.clock.setDefaultNanos(earlyCheckNanos)
            throwAfterPlacement.set(true)
            val timerEntry = checkNotNull(harness.enterNextDelayedEntry())
            try {
                handoff.awaitEntered()
                check(harness.enterNextWorkerSuccessfully())
            } finally {
                handoff.release()
                timerEntry.awaitSuccessfulCompletion()
                handoff.checkReleaseObserved()
            }
            // Only Control would report a handoff failure retained after the worker claimed its check.
            check(harness.enterNextControlTask())
            harness.drainWorkerTasks()
            assertTrue(harness.isAdmissionOpen())
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            testScheduler.runCurrent()
            assertFalse(start.isCompleted)

            // The successor must close admission before Control can independently detect expiry.
            harness.clock.setDefaultNanos(startupWindowNanos)
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            check(harness.enterNextWorkerSuccessfully())
            assertFalse(harness.isAdmissionOpen())

            check(harness.enterNextControlTask())
            harness.assertStartupFailure(start.await(), ScreenCaptureProblem.CaptureUnavailable)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun deadlineWorkerEnteringAfterStopSkipsTheClock() = runTest {
        deadlineHarness().useUntilShutdown { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start(ScreenCaptureParameters()) }
            }
            check(harness.enterNextWorkerSuccessfully())
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            harness.session.requestStop()

            val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
            assertSame(ScreenCaptureStopReason.Requested, stopped.reason)
            assertSame(ScreenCaptureStart.Stopped, start.await().getOrThrow())
            val clockRead = AtomicBoolean()
            harness.clock.enqueueValue(0L) { clockRead.set(true) }
            // The timer already handed off this worker task before the stop fenced the deadline.
            check(harness.enterNextWorkerSuccessfully())
            harness.drainWorkerTasks()
            assertFalse(clockRead.get(), "An obsolete deadline read the clock")
            assertEquals(stopped, harness.session.state.value)
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.N])
    fun blockedFatalCutoffLeavesSharedTimerFreeAndFirstStartupPending() = runTest {
        val cutoff = HeldCall("first cutoff")
        val sink = RecordingRgbaSession(onCutoff = {
            cutoff.hold()
            throw AssertionError("Uncontained cutoff failure")
        })
        val scheduler = ManualDelayedEntryScheduler()
        scheduler.use {
            deadlineHarness(
                sink = sink,
                delayedEntryScheduler = scheduler,
            ).use { first ->
                deadlineHarness(delayedEntryScheduler = scheduler).useUntilShutdown { second ->
                    val firstStart = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { first.session.start(ScreenCaptureParameters()) }
                    }
                    try {
                        val secondStart = async(start = CoroutineStart.UNDISPATCHED) {
                            runCatching { second.session.start(ScreenCaptureParameters()) }
                        }
                        check(first.enterNextWorkerSuccessfully())
                        check(second.enterNextWorkerSuccessfully())
                        first.clock.setDefaultNanos(startupWindowNanos)
                        second.clock.setDefaultNanos(startupWindowNanos)

                        checkNotNull(first.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                        val firstCheck = checkNotNull(first.enterNextWorker())
                        try {
                            cutoff.awaitEntered()
                            checkNotNull(second.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                            check(second.enterNextWorkerSuccessfully())
                            second.assertStartupFailure(secondStart.await(), ScreenCaptureProblem.CaptureUnavailable)
                            assertSame(ScreenCaptureState.Starting, first.session.state.value)
                        } finally {
                            cutoff.release()
                            // The inner FutureTask contains hook errors. Check the release after joining the outer task.
                            firstCheck.awaitSuccessfulCompletion()
                            cutoff.checkReleaseObserved()
                        }
                        testScheduler.runCurrent()
                        assertFalse(firstStart.isCompleted)
                        assertSame(ScreenCaptureState.Starting, first.session.state.value)
                        assertFalse(first.isAdmissionOpen())
                        assertEquals(0, sink.closeRequestCount)
                        second.drainWorkerTasks()
                    } finally {
                        firstStart.cancelAndJoin()
                    }
                }
            }
        }
    }

    private fun assertFreshFrameAfterDeadline(
        harness: SessionHarness,
        platform: CapturePlatformFixture,
        sink: RecordingRgbaSession,
        active: ScreenCaptureState.Active,
        seed: Int,
    ) {
        assertEquals(active, harness.session.state.value)
        assertTrue(sink.submissions.isEmpty())
        platform.deliverSourceFrame(rgbaSeed = seed)
        harness.driveUntil { sink.submissions.isNotEmpty() }
        val submitted = sink.submissions.single()
        assertEquals(active.outputInfo, submitted.revision.outputInfo)
        val size = active.outputInfo.finalImageSize
        assertSyntheticRgba(submitted.copyPixels(), widthPx = size.widthPx, heightPx = size.heightPx, seed = seed)
    }

    private fun deadlineHarness(
        platform: SessionCapturePlatform = UnopenedCapturePlatform(),
        delayedEntryScheduler: ManualDelayedEntryScheduler? = null,
        sink: RecordingRgbaSession? = null,
        workerThreadCount: Int = 1,
        afterWorkerDispatch: (Boolean) -> Unit = {},
    ): SessionHarness = SessionHarness(
        workerThreadCount = workerThreadCount,
        platform = platform,
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = Build.VERSION.SDK_INT,
        delayedEntryScheduler = delayedEntryScheduler,
        sinkSession = sink,
        afterWorkerDispatch = afterWorkerDispatch,
    )

    private fun SessionHarness.assertStartupFailure(
        result: Result<ScreenCaptureStart>,
        problem: ScreenCaptureProblem,
        parameters: ScreenCaptureParameters = ScreenCaptureParameters(),
        cause: Throwable? = null,
    ): ScreenCaptureState.Failed {
        val exception = assertIs<ScreenCaptureException>(result.exceptionOrNull())
        assertSame(problem, exception.problem)
        if (cause != null) assertSame(cause, exception.cause)
        val failed = assertIs<ScreenCaptureState.Failed>(session.state.value)
        assertSame(problem, failed.problem)
        assertEquals(parameters, failed.requestedParameters)
        assertNull(failed.lastOutputInfo)
        assertEquals(ScreenCaptureStats.EMPTY, session.stats.value)
        return failed
    }

    private suspend fun SessionHarness.useUntilShutdown(exercise: suspend (SessionHarness) -> Unit) {
        var observed: ScreenCaptureState.Terminal? = null
        useForShutdownTest {
            exercise(this)
            observed = session.state.value as? ScreenCaptureState.Terminal
        }
        val outcome = session.assertPublishedShutdown()
        if (observed == null) {
            assertSame(ScreenCaptureStopReason.Requested, assertIs<ScreenCaptureState.Stopped>(outcome).reason)
        } else {
            assertEquals(observed, outcome)
        }
    }
}
