package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.SessionCapturePlatform
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.runtime.DelayedEntryScheduler
import io.screenstream.capture.internal.runtime.DispatchOutcome
import io.screenstream.capture.sink.RecordingRgbaSession
import io.screenstream.capture.sink.RgbaSession
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
internal class SessionStartupDeadlineTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun rearmingUsesTheRemainingWindowAndClampsOverdueDelayToZero() = runTest {
        val platform = UnopenedCapturePlatform()
        deadlineHarness(platform).use { harness ->
            // Admission at 2 s fixes expiry at 12 s. Each arm samples independently of the preceding check.
            harness.clock.enqueueValue(2_000_000_000L)
            harness.clock.enqueueValue(3_000_000_001L)
            val start = beginStart(harness)
            try {
                check(harness.enterNextWorkerSuccessfully()) // Hold the posted first Control task throughout.
                fun scheduledDelays() = harness.delayedEntryScheduler.scheduledTasks().map { it.delayNanos }
                assertEquals(listOf(8_999_999_999L), scheduledDelays())

                harness.clock.enqueueValue(5_000_000_000L)
                harness.clock.enqueueValue(7_000_000_001L)
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                check(harness.enterNextWorkerSuccessfully())
                assertEquals(listOf(8_999_999_999L, 4_999_999_999L), scheduledDelays())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)

                harness.clock.enqueueValue(11_999_999_999L)
                harness.clock.setDefaultNanos(12_000_000_001L)
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                check(harness.enterNextWorkerSuccessfully())
                val expectedDelays = listOf(8_999_999_999L, 4_999_999_999L, 0L)
                assertEquals(expectedDelays, scheduledDelays())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)

                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                check(harness.enterNextWorkerSuccessfully())
                assertStartupFailure(harness, start, ScreenCaptureProblem.CaptureUnavailable)
                assertEquals(expectedDelays, scheduledDelays())
                assertRetiredWithoutCapture(platform)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    @Test
    fun throwingWorkerClockFailsStartupBeforeFirstControlEntry() = runTest {
        val failure = IllegalStateException("Deadline clock failed")
        checkWorkerClockFailure(failure) { enqueueFailure(failure) }
    }

    @Test
    fun regressedWorkerClockFailsStartupBeforeFirstControlEntry() = runTest {
        checkWorkerClockFailure { enqueueValue(99L) }
    }

    private suspend fun TestScope.checkWorkerClockFailure(
        expectedCause: Exception? = null,
        arrangeRead: SessionHarness.ScriptedClock.() -> Unit,
    ) {
        val platform = UnopenedCapturePlatform()
        deadlineHarness(platform).useForShutdownTest { harness ->
            harness.clock.setDefaultNanos(100L)
            val start = beginStart(harness)
            check(harness.enterNextWorkerSuccessfully())
            checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
            harness.clock.arrangeRead()
            check(harness.enterNextWorkerSuccessfully())
            assertStartupFailure(harness, start, ScreenCaptureProblem.InternalFailure, expectedCause)
            assertRetiredWithoutCapture(platform)
        }
    }

    @Test
    fun controlDetectsExpiryWithoutTimerEntry() = runTest {
        checkControlExpiry(ScreenCaptureProblem.CaptureUnavailable)
    }

    @Test
    fun rejectedDeadlineHandoffTakesPriorityOverExpiryOnControl() = runTest {
        checkControlExpiry(ScreenCaptureProblem.InternalFailure) {
            workerDispatcher.enqueueReject()
            checkNotNull(enterNextDelayedEntry()).awaitSuccessfulCompletion()
        }
    }

    @Test
    fun throwingDeadlineHandoffTakesPriorityOverExpiryOnControl() = runTest {
        val failure = IllegalStateException("Deadline worker handoff failed")
        checkControlExpiry(ScreenCaptureProblem.InternalFailure, failure) { recordHandoffFailure(this, failure) }
    }

    private suspend fun TestScope.checkControlExpiry(
        problem: ScreenCaptureProblem,
        cause: Exception? = null,
        beforeExpiry: SessionHarness.() -> Unit = {},
    ) {
        val platform = UnopenedCapturePlatform()
        deadlineHarness(platform).useForShutdownTest { harness ->
            val start = beginStart(harness)
            check(harness.enterNextWorkerSuccessfully())
            check(harness.enterNextControlTask())
            harness.beforeExpiry()
            assertFalse(start.isCompleted)
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
            harness.clock.setDefaultNanos(STARTUP_WINDOW_NANOS)
            harness.signalControl()
            check(harness.enterNextControlTask())
            assertStartupFailure(harness, start, problem, cause)
            assertRetiredWithoutCapture(platform)
        }
    }

    @Test
    fun handoffFailureDuringTheReadinessSampleWinsOverExpiry() = runTest {
        val platform = CapturePlatformFixture()
        val ready = AtomicReference<() -> Unit>()
        val sink = RecordingRgbaSession(prepareInput = { input, lend -> ready.set { input.ready(lend) } })
        val handoffFailure = IllegalStateException("Deadline handoff failed at reservation")
        deadlineHarness(platform, sink = sink).use { harness ->
            val start = beginStart(harness)
            try {
                harness.driveUntil { ready.get() != null }
                harness.drainAcceptedWork()
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                checkNotNull(ready.getAndSet(null)).invoke()

                // Turn entry passes at 1 s. The subsequent reservation sample returns expiry only after
                // the timer has recorded the handoff failure while the clock read is still outside the session gate.
                harness.clock.enqueueValue(1.seconds.inWholeNanoseconds)
                harness.clock.enqueueValue(STARTUP_WINDOW_NANOS) {
                    recordHandoffFailure(harness, handoffFailure)
                }
                check(harness.enterNextControlTask())

                assertStartupFailure(harness, start, ScreenCaptureProblem.InternalFailure, handoffFailure)
            } finally {
                harness.session.requestStop()
                ready.getAndSet(null)?.invoke()
                requestStopAndDrainSession(harness)
            }
        }
    }

    @Test
    fun lateSchedulingExceptionCannotCancelTheNextCheckForTheSameDeadline() = runTest {
        val platform = UnopenedCapturePlatform()
        val throwAfterPlacement = AtomicBoolean()
        val rearm = HeldCall("Deadline rearm after placement")
        val rearmReleased = AtomicBoolean()
        deadlineHarness(platform, workerThreadCount = 2, wrapDelayedEntryScheduler = { scheduler ->
            DelayedEntryScheduler { task, delayNanos ->
                val accepted = scheduler.trySchedule(task, delayNanos)
                if (accepted && throwAfterPlacement.compareAndSet(true, false)) {
                    rearm.hold()
                    rearmReleased.set(true)
                    throw IllegalStateException("Startup rearm threw after placement")
                }
                accepted
            }
        }).use { harness ->
            val start = beginStart(harness)
            try {
                check(harness.enterNextWorkerSuccessfully())
                harness.clock.setDefaultNanos(1.seconds.inWholeNanoseconds)
                throwAfterPlacement.set(true)
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                val earlierCheck = checkNotNull(harness.enterNextWorker())
                try {
                    rearm.awaitEntered()
                    // The placed task enters early and rearms for the same deadline before its own
                    // scheduling call returns. No Control turn competes with these timer checks.
                    harness.clock.setDefaultNanos(2.seconds.inWholeNanoseconds)
                    checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                    check(harness.enterNextWorkerSuccessfully())
                } finally {
                    rearm.release()
                }
                earlierCheck.awaitSuccessfulCompletion()
                // The worker Future can contain a timeout thrown before the scripted failure.
                check(rearmReleased.get()) { "The earlier rearm did not reach its scripted exception" }
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)

                harness.clock.setDefaultNanos(STARTUP_WINDOW_NANOS)
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                check(harness.enterNextWorkerSuccessfully())
                assertStartupFailure(harness, start, ScreenCaptureProblem.CaptureUnavailable)
            } finally {
                requestStopAndDrainSession(harness)
            }
            assertRetiredWithoutCapture(platform)
        }
    }

    @Test
    fun timerHandoffErrorEscapesAndControlCanStillSettleReadiness() = runTest {
        val platform = CapturePlatformFixture()
        val sentinel = AssertionError("Timer handoff error")
        deadlineHarness(platform).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                harness.session.start()
            }
            try {
                harness.workerDispatcher.enqueue(DispatchOutcome.Throw(sentinel))
                val timer = checkNotNull(harness.enterNextDelayedEntry())
                assertSame(sentinel, timer.awaitCompletion())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)

                harness.driveUntil { start.isCompleted }
                assertEquals(ScreenCaptureStart.Ready, withTimeout(1.seconds) { start.await() })
                assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
            assertEquals(1, platform.projectionStopCount())
        }
    }

    private fun TestScope.beginStart(harness: SessionHarness): Deferred<Result<ScreenCaptureStart>> =
        async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
            runCatching { harness.session.start() }
        }

    private fun assertRetiredWithoutCapture(platform: UnopenedCapturePlatform) {
        platform.verifyNoCaptureOpened()
        assertEquals(1, platform.projectionStopCount())
        assertEquals(1, platform.projectionStopReturnCount())
    }

    private fun recordHandoffFailure(harness: SessionHarness, cause: Exception) {
        harness.workerDispatcher.enqueue(DispatchOutcome.Throw(cause))
        checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
    }

    private suspend fun assertStartupFailure(
        harness: SessionHarness,
        start: Deferred<Result<ScreenCaptureStart>>,
        problem: ScreenCaptureProblem,
        cause: Throwable? = null,
    ) {
        val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { start.await() }.exceptionOrNull())
        assertEquals(problem, failure.problem)
        if (cause != null) assertSame(cause, failure.cause)
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(problem, failed.problem)
        assertEquals(ScreenCaptureParameters(), failed.requestedParameters)
        assertNull(failed.lastOutputInfo)
        harness.drainAcceptedWork()
        assertEquals(failed, withTimeout(1.seconds) { harness.session.awaitStopped() })
    }

    private fun deadlineHarness(
        platform: SessionCapturePlatform,
        sink: RgbaSession? = null,
        workerThreadCount: Int = 1,
        wrapDelayedEntryScheduler: (DelayedEntryScheduler) -> DelayedEntryScheduler = { it },
    ): SessionHarness = SessionHarness(
        workerThreadCount = workerThreadCount,
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = Build.VERSION_CODES.N,
        platform = platform,
        sinkSession = sink,
        wrapDelayedEntryScheduler = wrapDelayedEntryScheduler,
    )

    private companion object {
        private val STARTUP_WINDOW_NANOS: Long = 10.seconds.inWholeNanoseconds
    }
}
