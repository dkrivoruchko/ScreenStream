package io.screenstream.capture

import android.os.Build
import io.screenstream.capture.encoder.EncoderInputEvents
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.internal.runtime.DelayedEntryScheduler
import io.screenstream.capture.testutil.DispatchOutcome
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.N])
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class ScreenCaptureSessionStartupDeadlineTest {
    // Verification: SES-11
    @Test
    fun recordedHandoffFailureBeatsExpiryInAStartupControlTurn() = runTest {
        val platform = CapturePlatformFixture()
        val handoffFailure = IllegalStateException("Deadline worker handoff failed")
        deadlineHarness(platform).use { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start() }
            }
            try {
                check(harness.enterNextWorkerSuccessfully())
                check(harness.enterNextControlTask())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)

                recordHandoffFailure(harness, handoffFailure)
                assertFalse(start.isCompleted)
                harness.clock.setDefaultNanos(STARTUP_WINDOW_NANOS)
                harness.signalControl()
                check(harness.enterNextControlTask())

                val result = withTimeout(1.seconds) { start.await() }
                assertStartupFailure(harness, result, ScreenCaptureProblem.InternalFailure, handoffFailure)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-11
    @Test
    fun recordedHandoffFailureBeatsExpiryAtFirstActiveReservation() = runTest {
        val platform = CapturePlatformFixture()
        val prepare = AtomicReference<EncoderInputEvents>()
        val encoder = RecordingRgbaEncoderSession(prepareInput = { _, events -> prepare.set(events) })
        val handoffFailure = IllegalStateException("Deadline handoff failed at reservation")
        deadlineHarness(platform, encoder = encoder).use { harness ->
            val start = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start() }
            }
            try {
                harness.driveUntil { prepare.get() != null }
                drainAcceptedSessionWork(harness)
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                checkNotNull(prepare.get()).prepared()

                // Turn entry passes at 1 s. The subsequent reservation sample returns expiry only after
                // the timer has recorded the handoff failure while the clock read is still outside the gates.
                harness.clock.enqueueValue(1.seconds.inWholeNanoseconds)
                harness.clock.enqueueValue(STARTUP_WINDOW_NANOS) {
                    recordHandoffFailure(harness, handoffFailure)
                }
                check(harness.enterNextControlTask())

                val result = withTimeout(1.seconds) { start.await() }
                assertStartupFailure(harness, result, ScreenCaptureProblem.InternalFailure, handoffFailure)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-11
    @Test
    fun lateSchedulingThrowDoesNotCancelSameDeadlineSuccessor() = runTest {
        val platform = CapturePlatformFixture()
        val throwAfterPlacement = AtomicBoolean()
        val rearmPlaced = CountDownLatch(1)
        val rearmMayThrow = CountDownLatch(1)
        deadlineHarness(platform, workerThreadCount = 2, wrapDelayedEntryScheduler = { scheduler ->
            DelayedEntryScheduler { task, delayNanos ->
                val accepted = scheduler.trySchedule(task, delayNanos)
                if (accepted && throwAfterPlacement.compareAndSet(true, false)) {
                    rearmPlaced.countDown()
                    check(rearmMayThrow.await(5, TimeUnit.SECONDS)) { "The rearm return was not released" }
                    throw IllegalStateException("Startup rearm threw after placement")
                }
                accepted
            }
        }).use { harness ->
            val start = async(UnconfinedTestDispatcher(testScheduler), start = CoroutineStart.UNDISPATCHED) {
                runCatching { harness.session.start() }
            }
            try {
                check(harness.enterNextWorkerSuccessfully())
                harness.clock.setDefaultNanos(1.seconds.inWholeNanoseconds)
                throwAfterPlacement.set(true)
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                val earlierCheck = checkNotNull(harness.enterNextWorker())
                try {
                    check(rearmPlaced.await(5, TimeUnit.SECONDS)) { "The earlier check did not place its rearm" }
                    // The placed task enters early and rearms for the same deadline before its own
                    // scheduling call returns. No Control turn competes with these timer checks.
                    harness.clock.setDefaultNanos(2.seconds.inWholeNanoseconds)
                    checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                    check(harness.enterNextWorkerSuccessfully())
                } finally {
                    rearmMayThrow.countDown()
                }
                earlierCheck.awaitSuccessfulCompletion()
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                assertFalse(start.isCompleted)

                harness.clock.setDefaultNanos(STARTUP_WINDOW_NANOS)
                checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
                check(harness.enterNextWorkerSuccessfully())
                val result = withTimeout(1.seconds) { start.await() }
                assertStartupFailure(harness, result, ScreenCaptureProblem.CaptureUnavailable)
            } finally {
                requestStopAndDrainSession(harness)
            }
            assertEquals(1, platform.projectionStopCount())
        }
    }

    // Verification: API-03
    // Verification: SES-11
    @Test
    fun currentSchedulingExceptionFailsStartWithItsCause() = runTest {
        val failure = IllegalStateException("Initial deadline scheduling failed")
        deadlineHarness(CapturePlatformFixture()).use { harness ->
            try {
                harness.delayedEntryScheduler.enqueueThrow(failure)
                val result = withTimeout(1.seconds) { runCatching { harness.session.start() } }
                assertStartupFailure(harness, result, ScreenCaptureProblem.InternalFailure, failure)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: API-03
    // Verification: SES-11
    @Test
    fun regressedArmingSampleFailsStart() = runTest {
        deadlineHarness(CapturePlatformFixture()).use { harness ->
            try {
                harness.clock.enqueueValue(2.seconds.inWholeNanoseconds)
                harness.clock.enqueueValue(1.seconds.inWholeNanoseconds)
                val result = withTimeout(1.seconds) { runCatching { harness.session.start() } }
                assertStartupFailure(harness, result, ScreenCaptureProblem.InternalFailure)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: API-03
    // Verification: SES-11
    @Test
    fun rejectedInitialSchedulingFailsStart() = runTest {
        deadlineHarness(CapturePlatformFixture()).use { harness ->
            try {
                harness.delayedEntryScheduler.enqueueReject()
                val result = withTimeout(1.seconds) { runCatching { harness.session.start() } }
                assertStartupFailure(harness, result, ScreenCaptureProblem.InternalFailure)
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: SES-11
    @Test
    fun timerHandoffErrorEscapesWithoutSettlingStartup() = runTest {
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
                withTimeout(1.seconds) { start.await() }
                assertIs<ScreenCaptureState.Active>(harness.session.state.value)
            } finally {
                requestStopAndDrainSession(harness)
            }
            assertEquals(1, platform.projectionStopCount())
        }
    }

    private fun recordHandoffFailure(harness: SessionHarness, cause: Exception) {
        harness.workerDispatcher.enqueue(DispatchOutcome.Throw(cause))
        checkNotNull(harness.enterNextDelayedEntry()).awaitSuccessfulCompletion()
    }

    private fun assertStartupFailure(
        harness: SessionHarness,
        result: Result<Unit>,
        problem: ScreenCaptureProblem,
        cause: Throwable? = null,
    ) {
        val failure = assertIs<ScreenCaptureException>(result.exceptionOrNull())
        assertEquals(problem, failure.problem)
        if (cause != null) assertSame(cause, failure.cause)
        assertEquals(problem, assertIs<ScreenCaptureState.Failed>(harness.session.state.value).problem)
    }

    private fun deadlineHarness(
        platform: CapturePlatformFixture,
        encoder: EncoderSession? = null,
        workerThreadCount: Int = 1,
        wrapDelayedEntryScheduler: (DelayedEntryScheduler) -> DelayedEntryScheduler = { it },
    ): SessionHarness = SessionHarness(
        workerThreadCount = workerThreadCount,
        bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
        metrics = CaptureMetrics(8, 6, 320),
        platformSdkInt = Build.VERSION_CODES.N,
        projection = platform.projection,
        projectionPlatform = platform.projectionPlatform,
        eglPlatform = platform.eglPlatform,
        glesPlatform = platform.glesPlatform,
        targetPlatform = platform.targetPlatform,
        encoderSessionOverride = encoder,
        wrapDelayedEntryScheduler = wrapDelayedEntryScheduler,
    )

    private companion object {
        private val STARTUP_WINDOW_NANOS: Long = 10.seconds.inWholeNanoseconds
    }
}
