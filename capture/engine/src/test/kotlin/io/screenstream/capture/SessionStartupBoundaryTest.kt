package io.screenstream.capture

import android.os.Build
import io.mockk.every
import io.screenstream.capture.testutil.ControlledNonInlineDispatcher
import io.screenstream.capture.testutil.RecordingRgbaEncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.SessionHarness
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionStartupBoundaryTest {
    // Verification: API-03
    @Test
    fun cutoffBeforeControlEntryOrTurnSkipsStartupClock() = runTest {
        for (afterTransfer in listOf(false, true)) {
            val fixture = StartupFixture()
            fixture.harness(metrics = null).use { harness ->
                val start = beginStart(harness)
                try {
                    check(harness.enterNextWorkerSuccessfully())
                    if (afterTransfer) {
                        check(harness.enterNextControlTask())
                        drainAcceptedSessionWork(harness)
                    }
                    assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                    harness.session.requestStop()
                    harness.clock.enqueueValue(0L) { throw AssertionError("Obsolete startup clock was read") }

                    drainAcceptedSessionWork(harness)
                    assertRequestedStop(harness, start)
                    assertEquals(1, fixture.projectionStops.get())
                } finally {
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    // Verification: API-03
    @Test
    fun cutoffDuringFirstControlClockReadPreservesRequestedStop() = runTest {
        for (throwOnReturn in listOf(false, true)) {
            val fixture = StartupFixture()
            fixture.harness().use { harness ->
                val start = beginStart(harness)
                try {
                    check(harness.enterNextWorkerSuccessfully())
                    val clockFailure = if (throwOnReturn) IllegalStateException("Returning obsolete clock fault") else null
                    runWhileStartupClockReadIsHeld(harness, ADMISSION_NANOS + STARTUP_WINDOW_NANOS, clockFailure) {
                        harness.session.requestStop()
                        harness.drainWorkerTasks()
                        assertRequestedStop(harness, start)
                    }

                    drainAcceptedSessionWork(harness)
                    assertRequestedStop(harness, start)
                    assertEquals(1, fixture.projectionStops.get())
                } finally {
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    // Verification: API-03
    @Test
    fun currentClockFailureSurvivesMetricsReplacement() = runTest {
        val fixture = StartupFixture()
        val clockFailure = IllegalStateException("First Active readiness clock failed")
        fixture.harness().use { harness ->
            val start = beginStart(harness)
            try {
                fixture.driveToPreparedInput(harness)
                harness.clock.enqueueValue(ADMISSION_NANOS) // The startup check at the head of the turn.
                runWhileStartupClockReadIsHeld(harness, ADMISSION_NANOS, clockFailure) {
                    harness.emitMetrics(CaptureMetrics(10, 8, 320))
                }
                drainAcceptedSessionWork(harness)

                val failure = assertFailedStart(harness, start, ScreenCaptureProblem.InternalFailure)
                assertSame(clockFailure, failure.cause)
                assertEquals(1, fixture.projectionStops.get())
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    // Verification: API-03
    @Test
    fun firstActiveUsesTheReadinessSampleBeforeExpiry() = runTest {
        val deadline = ADMISSION_NANOS + STARTUP_WINDOW_NANOS
        for ((readinessSample, expectedProblem) in listOf(
            deadline - 1L to null,
            deadline to ScreenCaptureProblem.CaptureUnavailable,
            ADMISSION_NANOS - 1L to ScreenCaptureProblem.InternalFailure,
        )) {
            val fixture = StartupFixture()
            fixture.harness().use { harness ->
                val start = beginStart(harness)
                try {
                    fixture.driveToPreparedInput(harness)
                    // All earlier checks have an in-window sample. Delayed deadline work is never entered.
                    harness.clock.enqueueValue(ADMISSION_NANOS)
                    harness.clock.enqueueValue(readinessSample)
                    check(harness.enterNextControlTask())
                    drainAcceptedSessionWork(harness)

                    if (expectedProblem == null) {
                        assertNull(withTimeout(1.seconds) { start.await() })
                        val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                        assertEquals(PARAMETERS, active.outputInfo.parameters)
                    } else {
                        assertFailedStart(harness, start, expectedProblem)
                        assertEquals(1, fixture.projectionStops.get())
                    }
                } finally {
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    // Verification: API-03
    @Test
    fun cancelledAdmittedCallerCannotReturnCompletedStartupSuccess() = runTest(timeout = 20.seconds) {
        val fixture = StartupFixture()
        val workerReturn = HeldReturn()
        val wakeReturn = HeldReturn()
        val firstDispatch = AtomicBoolean(true)
        fixture.harness(afterWorkerDispatch = { accepted ->
            if (firstDispatch.getAndSet(false)) {
                check(accepted)
                workerReturn.hold()
            }
        }).use { harness ->
            val callerOutcome = CompletableDeferred<Throwable?>()
            val start = async(Dispatchers.Default) {
                callerOutcome.complete(runCatching { harness.session.start(PARAMETERS) }.exceptionOrNull())
            }
            try {
                workerReturn.awaitHeld()
                drainAcceptedSessionWork(harness)
                check(fixture.encoder.preparations.isNotEmpty())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)

                harness.runAfterNextAcceptedControlPost(wakeReturn::hold)
                workerReturn.release()
                wakeReturn.awaitHeld()
                // The original caller remains in the post while this driver settles startup.
                drainAcceptedSessionWork(harness)
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                fixture.platform.deliverSourceFrame(rgbaSeed = 23)
                drainAcceptedSessionWork(harness)
                assertEquals(active.outputInfo, fixture.encoder.submissions.single().revision.outputInfo)

                start.cancel()
                wakeReturn.release()
                start.join()
                val outcome = withTimeout(1.seconds) { callerOutcome.await() }
                assertIs<CancellationException>(outcome)

                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                drainAcceptedSessionWork(harness)
                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(active.outputInfo, stopped.lastOutputInfo)
                withTimeout(1.seconds) { harness.session.stop() }
                assertEquals(1, fixture.projectionStops.get())
            } finally {
                workerReturn.release()
                wakeReturn.release()
                start.cancel()
                start.join()
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun TestScope.beginStart(harness: SessionHarness): Deferred<Throwable?> =
        async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.session.start(PARAMETERS) }.exceptionOrNull() }

    private suspend fun runWhileStartupClockReadIsHeld(
        harness: SessionHarness,
        sampleNanos: Long,
        clockFailure: Exception?,
        action: suspend () -> Unit,
    ) {
        val readEntered = CountDownLatch(1)
        val readMayReturn = CountDownLatch(1)
        harness.clock.enqueueValue(sampleNanos) {
            readEntered.countDown()
            if (!readMayReturn.await(5L, TimeUnit.SECONDS)) throw AssertionError("Startup clock read was not released")
            clockFailure?.let { throw it }
        }
        ControlledNonInlineDispatcher(threadName = "Startup-Control-Driver").use { driver ->
            check(driver.tryDispatch { check(harness.enterNextControlTask()) })
            val control = checkNotNull(driver.enterNext())
            try {
                check(readEntered.await(5L, TimeUnit.SECONDS)) { "Control did not enter the startup clock read" }
                action()
            } finally {
                readMayReturn.countDown()
                control.awaitSuccessfulCompletion()
            }
        }
    }

    private suspend fun assertRequestedStop(harness: SessionHarness, start: Deferred<Throwable?>) {
        val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
        assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
        assertNull(stopped.lastOutputInfo)
        assertIs<CancellationException>(withTimeout(1.seconds) { start.await() })
        withTimeout(1.seconds) { harness.session.stop() }
    }

    private suspend fun assertFailedStart(
        harness: SessionHarness,
        start: Deferred<Throwable?>,
        expectedProblem: ScreenCaptureProblem,
    ): ScreenCaptureException {
        val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { start.await() })
        assertEquals(expectedProblem, failure.problem)
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(expectedProblem, failed.problem)
        assertNull(failed.lastOutputInfo)
        withTimeout(1.seconds) { harness.session.stop() }
        return failure
    }

    private class StartupFixture {
        val platform = CapturePlatformFixture()
        val encoder = RecordingRgbaEncoderSession()
        val projectionStops = AtomicInteger()

        init {
            every { platform.projection.stop() } answers { projectionStops.incrementAndGet() }
            every { platform.projectionPlatform.stop(refEq(platform.projection)) } answers { projectionStops.incrementAndGet() }
        }

        fun harness(
            metrics: CaptureMetrics? = CaptureMetrics(8, 6, 320),
            afterWorkerDispatch: (Boolean) -> Unit = {},
        ) = SessionHarness(
            bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
            metrics = metrics,
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            projection = platform.projection,
            projectionPlatform = platform.projectionPlatform,
            eglPlatform = platform.eglPlatform,
            glesPlatform = platform.glesPlatform,
            targetPlatform = platform.targetPlatform,
            encoderSessionOverride = encoder,
            afterWorkerDispatch = afterWorkerDispatch,
        ).also { it.clock.setDefaultNanos(ADMISSION_NANOS) }

        fun driveToPreparedInput(harness: SessionHarness) {
            // The preparation worker has returned and its ready fact is waiting for the next Control turn.
            harness.driveUntil { encoder.preparations.isNotEmpty() }
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
        }
    }

    private class HeldReturn {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)

        fun hold() {
            entered.countDown()
            check(released.await(5, TimeUnit.SECONDS)) { "Submission return was not released" }
        }

        fun awaitHeld() {
            check(entered.await(5, TimeUnit.SECONDS)) { "Submission did not reach its held return" }
        }

        fun release() = released.countDown()
    }

    private companion object {
        val PARAMETERS = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        const val ADMISSION_NANOS = 1_000L
        const val STARTUP_WINDOW_NANOS = 10_000_000_000L
    }
}
