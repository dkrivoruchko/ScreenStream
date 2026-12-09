package io.screenstream.capture.internal.session

import android.os.Build
import io.screenstream.capture.CaptureMetrics
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.capture.internal.capture.CapturePlatformFixture
import io.screenstream.capture.internal.capture.EglSentinelRule
import io.screenstream.capture.internal.capture.UnopenedCapturePlatform
import io.screenstream.capture.internal.runtime.ControlledNonInlineDispatcher
import io.screenstream.capture.sink.RecordingRgbaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionStartupReadinessTest {
    @get:Rule
    val eglSentinels = EglSentinelRule()

    @Test
    fun stopBeforeFirstEntryOrLaterControlTurnSkipsTheStartupClock() = runTest {
        for (afterTransfer in listOf(false, true)) {
            val platform = UnopenedCapturePlatform()
            unopenedSession(platform, metrics = null).use { harness ->
                val start = beginStart(harness)
                try {
                    check(harness.enterNextWorkerSuccessfully())
                    if (afterTransfer) {
                        check(harness.enterNextControlTask())
                        harness.drainAcceptedWork()
                    }
                    assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
                    harness.session.requestStop()
                    harness.clock.enqueueValue(0L) { throw AssertionError("Obsolete startup clock was read") }

                    harness.drainAcceptedWork()
                    assertRequestedStop(harness, start)
                    platform.verifyNoCaptureOpened()
                    assertEquals(1, platform.projectionStopCount())
                    assertEquals(1, platform.projectionStopReturnCount())
                } finally {
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    @Test
    fun stopDuringFirstControlReadDiscardsLateExpiryAndClockFailure() = runTest {
        for (throwOnReturn in listOf(false, true)) {
            val platform = UnopenedCapturePlatform()
            unopenedSession(platform, metrics = CaptureMetrics(8, 6, 320)).use { harness ->
                val start = beginStart(harness)
                try {
                    check(harness.enterNextWorkerSuccessfully())
                    val clockFailure = if (throwOnReturn) IllegalStateException("Returning obsolete clock fault") else null
                    runWhileStartupClockReadIsHeld(harness, DEADLINE_NANOS, clockFailure) {
                        harness.session.requestStop()
                        harness.drainWorkerTasks()
                        assertRequestedStop(harness, start)
                    }

                    harness.drainAcceptedWork()
                    assertRequestedStop(harness, start)
                    platform.verifyNoCaptureOpened()
                    assertEquals(1, platform.projectionStopCount())
                    assertEquals(1, platform.projectionStopReturnCount())
                } finally {
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }

    @Test
    fun metricsReplacementCannotHideACurrentReadinessClockFailure() = runTest {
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
                harness.drainAcceptedWork()

                val failure = assertFailedStart(harness, start, ScreenCaptureProblem.InternalFailure)
                assertSame(clockFailure, failure.cause)
                assertEquals(1, fixture.platform.projectionStopCount())
            } finally {
                requestStopAndDrainSession(harness)
            }
        }
    }

    @Test
    fun lastNanosecondBeforeExpiryAllowsFirstActive() = runTest {
        checkReadinessSample(DEADLINE_NANOS - 1L, expectedProblem = null)
    }

    @Test
    fun readinessAtTheDeadlineFailsStartup() = runTest {
        checkReadinessSample(DEADLINE_NANOS, ScreenCaptureProblem.CaptureUnavailable)
    }

    @Test
    fun readinessSampleBeforeAdmissionFailsStartup() = runTest {
        checkReadinessSample(ADMISSION_NANOS - 1L, ScreenCaptureProblem.InternalFailure)
    }

    private suspend fun TestScope.checkReadinessSample(sampleNanos: Long, expectedProblem: ScreenCaptureProblem?) {
        val fixture = StartupFixture()
        fixture.harness().useForShutdownTest { harness ->
            val start = beginStart(harness)
            fixture.driveToPreparedInput(harness)
            // The turn begins in time. Only the sample at the reservation boundary varies.
            harness.clock.enqueueValue(ADMISSION_NANOS)
            harness.clock.enqueueValue(sampleNanos) { harness.clock.setDefaultNanos(DEADLINE_NANOS) }
            check(harness.enterNextControlTask())
            harness.drainAcceptedWork()

            if (expectedProblem == null) {
                assertEquals(ScreenCaptureStart.Ready, withTimeout(1.seconds) { start.await() }.getOrThrow())
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                assertEquals(PARAMETERS, active.outputInfo.parameters)
            } else {
                assertFailedStart(harness, start, expectedProblem)
                assertEquals(1, fixture.platform.projectionStopCount())
                assertEquals(1, fixture.platform.projectionStopReturnCount())
            }
        }
    }

    @Test
    fun cancellationDuringTheWakePostStopsCaptureEvenAfterTheFirstFrame() = runTest(timeout = 20.seconds) {
        val fixture = StartupFixture()
        val workerReturn = HeldCall("Bootstrap worker dispatch")
        val wakeReturn = HeldCall("Control wake post")
        val firstDispatch = AtomicBoolean(true)
        fixture.harness(afterWorkerDispatch = { accepted ->
            if (firstDispatch.getAndSet(false)) {
                check(accepted)
                workerReturn.hold()
            }
        }).use { harness ->
            val callerOutcome = CompletableDeferred<Result<ScreenCaptureStart>>()
            val start = async(Dispatchers.Default) {
                callerOutcome.complete(runCatching { harness.session.start(PARAMETERS) })
            }
            try {
                workerReturn.awaitEntered()
                harness.drainAcceptedWork()
                check(fixture.sink.preparedLayouts.isNotEmpty())
                assertEquals(ScreenCaptureState.Starting, harness.session.state.value)

                harness.runAfterNextAcceptedControlPost(wakeReturn::hold)
                workerReturn.release()
                wakeReturn.awaitEntered()
                // The original caller remains in the post while this driver settles startup.
                harness.drainAcceptedWork()
                val active = assertIs<ScreenCaptureState.Active>(harness.session.state.value)
                fixture.platform.deliverSourceFrame(rgbaSeed = 23)
                harness.drainAcceptedWork()
                assertSubmittedRgba(fixture.sink.submissions.single(), active.outputInfo, seed = 23)

                start.cancel()
                wakeReturn.release()
                start.join()
                val outcome = withTimeout(1.seconds) { callerOutcome.await() }
                assertIs<CancellationException>(outcome.exceptionOrNull())

                harness.driveUntil { harness.session.state.value is ScreenCaptureState.Stopped }
                harness.drainAcceptedWork()
                val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                assertEquals(active.outputInfo, stopped.lastOutputInfo)
                assertEquals(stopped, harness.session.assertPublishedShutdown())
                assertEquals(1, fixture.platform.projectionStopCount())
                assertEquals(1, fixture.platform.projectionStopReturnCount())
            } finally {
                workerReturn.release()
                wakeReturn.release()
                start.cancel()
                start.join()
                requestStopAndDrainSession(harness)
            }
        }
    }

    private fun TestScope.beginStart(harness: SessionHarness): Deferred<Result<ScreenCaptureStart>> =
        async(start = CoroutineStart.UNDISPATCHED) { runCatching { harness.session.start(PARAMETERS) } }

    private suspend fun runWhileStartupClockReadIsHeld(
        harness: SessionHarness,
        sampleNanos: Long,
        clockFailure: Exception?,
        action: suspend () -> Unit,
    ) {
        val clockRead = HeldCall("Startup clock read")
        harness.clock.enqueueValue(sampleNanos) {
            clockRead.hold()
            clockFailure?.let { throw it }
        }
        ControlledNonInlineDispatcher(threadName = "Startup-Control-Driver").use { driver ->
            check(driver.tryDispatch { check(harness.enterNextControlTask()) })
            val control = checkNotNull(driver.enterNext())
            try {
                clockRead.awaitEntered()
                action()
            } finally {
                clockRead.release()
                control.awaitSuccessfulCompletion()
            }
        }
    }

    private suspend fun assertRequestedStop(harness: SessionHarness, start: Deferred<Result<ScreenCaptureStart>>) {
        val stopped = assertIs<ScreenCaptureState.Stopped>(harness.session.state.value)
        assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
        assertEquals(PARAMETERS, stopped.requestedParameters)
        assertNull(stopped.lastOutputInfo)
        assertEquals(ScreenCaptureStart.Stopped, withTimeout(1.seconds) { start.await() }.getOrThrow())
        assertEquals(stopped, withTimeout(1.seconds) { harness.session.awaitStopped() })
    }

    private suspend fun assertFailedStart(
        harness: SessionHarness,
        start: Deferred<Result<ScreenCaptureStart>>,
        expectedProblem: ScreenCaptureProblem,
    ): ScreenCaptureException {
        val failure = assertIs<ScreenCaptureException>(withTimeout(1.seconds) { start.await() }.exceptionOrNull())
        assertEquals(expectedProblem, failure.problem)
        val failed = assertIs<ScreenCaptureState.Failed>(harness.session.state.value)
        assertEquals(expectedProblem, failed.problem)
        assertEquals(PARAMETERS, failed.requestedParameters)
        assertNull(failed.lastOutputInfo)
        assertEquals(failed, withTimeout(1.seconds) { harness.session.awaitStopped() })
        return failure
    }

    private fun unopenedSession(platform: UnopenedCapturePlatform, metrics: CaptureMetrics?) = SessionHarness(
        platform = platform,
        metrics = metrics,
        sinkSession = RecordingRgbaSession(),
        platformSdkInt = Build.VERSION_CODES.TIRAMISU,
    ).also { it.clock.setDefaultNanos(ADMISSION_NANOS) }

    private class StartupFixture {
        val platform = CapturePlatformFixture()
        val sink = RecordingRgbaSession()

        fun harness(
            afterWorkerDispatch: (Boolean) -> Unit = {},
        ) = SessionHarness(
            metrics = CaptureMetrics(8, 6, 320),
            platformSdkInt = Build.VERSION_CODES.TIRAMISU,
            platform = platform,
            sinkSession = sink,
            afterWorkerDispatch = afterWorkerDispatch,
        ).also { it.clock.setDefaultNanos(ADMISSION_NANOS) }

        fun driveToPreparedInput(harness: SessionHarness) {
            // Control called prepare inline. Its ready result is consumed on the next turn.
            harness.driveUntil { sink.preparedLayouts.isNotEmpty() }
            assertEquals(ScreenCaptureState.Starting, harness.session.state.value)
        }
    }

    private companion object {
        val PARAMETERS = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        const val ADMISSION_NANOS = 1_000L
        const val DEADLINE_NANOS = ADMISSION_NANOS + 10_000_000_000L
    }
}
