package io.screenstream.capture

import android.media.projection.MediaProjection
import android.os.Build
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import io.screenstream.capture.encoder.EncoderSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.CapturePlatformFixture
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.drainAcceptedSessionWork
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.requestStopAndDrainSession
import io.screenstream.capture.testutil.ScreenCaptureSessionIntegrationFixture.startActiveSession
import io.screenstream.capture.testutil.SessionHarness
import io.screenstream.capture.testutil.withStateCollectorDispatchFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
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
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [Build.VERSION_CODES.CINNAMON_BUN])
@LooperMode(LooperMode.Mode.PAUSED)
internal class SessionShutdownBoundaryTest {
    // Verification: SES-08
    @Test
    fun rejectedBootstrapRetirementStillClosesEncoderWhenWaiterDispatchThrows() = runTest(timeout = 20.seconds) {
        val submissionHeld = CountDownLatch(1)
        val returnRejection = CountDownLatch(1)
        val resumeFault = IllegalStateException("Waiter resume dispatch failed")
        val rejectedResume = AtomicReference<Runnable?>()
        val fallbackDispatcher = StandardTestDispatcher(testScheduler)
        val throwingDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (rejectedResume.compareAndSet(null, block)) throw resumeFault
                fallbackDispatcher.dispatch(context, block)
            }
        }
        val projection = mockk<MediaProjection>(relaxed = true)
        val encoder = mockk<EncoderSession>(relaxed = true)
        SessionHarness(
            projection = projection,
            encoderSessionOverride = encoder,
            afterWorkerDispatch = { accepted ->
                if (!accepted) {
                    submissionHeld.countDown()
                    check(returnRejection.await(5L, TimeUnit.SECONDS)) { "Retirement rejection was not released" }
                }
            },
        ).use { harness ->
            val session = harness.session
            harness.workerDispatcher.enqueueReject()
            val stopRequest = async(Dispatchers.Default) { session.requestStop() }
            try {
                check(submissionHeld.await(5L, TimeUnit.SECONDS)) { "Bootstrap retirement did not reach the held rejection" }
                val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                // State and startup settlement are complete, so this undispatched waiter parks on projection stop.
                val waiter = backgroundScope.launch(throwingDispatcher, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        session.stop()
                    } catch (_: ScreenCaptureException) {
                        // The healthy waiter below verifies the shared failure.
                    }
                }
                try {
                    returnRejection.countDown()
                    stopRequest.await()
                    checkNotNull(rejectedResume.get()) { "Projection-stop completion did not resume the injected waiter" }
                    harness.drainWorkerTasks()

                    val sharedFailure = assertFailsWith<ScreenCaptureException> { withTimeout(1.seconds) { session.stop() } }
                    assertEquals(ScreenCaptureProblem.InternalFailure, sharedFailure.problem)
                    assertEquals(stopped, session.state.value)
                    verify(exactly = 0) { projection.stop() }
                    verifyOrder {
                        encoder.requestCutoff()
                        encoder.requestClose()
                    }
                    verify(exactly = 1) { encoder.requestClose() }
                } finally {
                    waiter.cancel()
                    rejectedResume.get()?.run()
                    withTimeout(1.seconds) { waiter.join() }
                }
            } finally {
                returnRejection.countDown()
                stopRequest.join()
            }
        }
    }

    // Verification: OBS-01
    @Test
    fun terminalStateAssignmentFailurePropagatesFromRequestStopAndStop() = runTest {
        for (useSuspendingStop in listOf(false, true)) {
            SessionHarness().use { harness ->
                val session = harness.session
                val fault = IllegalStateException("Terminal assignment dispatch failed")
                withStateCollectorDispatchFailure(
                    session.state,
                    matchesPublication = { it is ScreenCaptureState.Stopped },
                    failure = fault,
                ) {
                    val failure = assertFailsWith<Exception> {
                        if (useSuspendingStop) session.stop() else session.requestStop()
                    }
                    assertFalse(failure is ScreenCaptureException)
                    assertTrue(generateSequence(failure, Throwable::cause).any { it === fault })
                    val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                    assertEquals(ScreenCaptureStopReason.Requested, stopped.reason)
                    // The publication failure can interrupt the shutdown work that a later stop would await.
                }
            }
        }
    }

    // Verification: SES-09
    @Test
    fun projectionStopWhilePausedRetainsLastAppliedOutput() = runTest {
        val initial = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(1.0))
        val changed = initial.copy(outputSize = OutputSize.ScaleFactor(0.5))
        for (loseMetrics in listOf(false, true)) {
            val platform = CapturePlatformFixture()
            val projectionStops = AtomicInteger()
            every { platform.projection.stop() } answers { projectionStops.incrementAndGet() }
            every { platform.projectionPlatform.stop(refEq(platform.projection)) } answers { projectionStops.incrementAndGet() }
            SessionHarness(
                bootstrapMode = SessionHarness.BootstrapMode.ImmediateMetrics,
                metrics = CaptureMetrics(8, 6, 320),
                platformSdkInt = Build.VERSION_CODES.TIRAMISU,
                projection = platform.projection,
                projectionPlatform = platform.projectionPlatform,
                eglPlatform = platform.eglPlatform,
                glesPlatform = platform.glesPlatform,
                targetPlatform = platform.targetPlatform,
            ).use { harness ->
                try {
                    val session = harness.session
                    startActiveSession(harness, initial)
                    val active = assertIs<ScreenCaptureState.Active>(session.state.value)
                    drainAcceptedSessionWork(harness)

                    session.updateParameters(changed)
                    if (loseMetrics) {
                        harness.emitMetrics(null)
                        drainAcceptedSessionWork(harness)
                        val suspended = assertIs<ScreenCaptureState.Suspended>(session.state.value)
                        assertEquals(changed, suspended.requestedParameters)
                        assertEquals(active.outputInfo, suspended.lastOutputInfo)
                    } else {
                        // Leave the successor work queued after the Control turn publishes the pause.
                        check(harness.enterNextControlTask())
                        val reconfiguring = assertIs<ScreenCaptureState.Reconfiguring>(session.state.value)
                        assertEquals(changed, reconfiguring.requestedParameters)
                        assertEquals(active.outputInfo, reconfiguring.lastOutputInfo)
                    }

                    platform.deliverProjectionStopped()
                    drainAcceptedSessionWork(harness)
                    val stopped = assertIs<ScreenCaptureState.Stopped>(session.state.value)
                    assertEquals(ScreenCaptureStopReason.ProjectionStopped, stopped.reason)
                    assertEquals(changed, stopped.requestedParameters)
                    assertEquals(active.outputInfo, stopped.lastOutputInfo)
                    withTimeout(1.seconds) { session.stop() }
                    assertEquals(1, projectionStops.get())
                } finally {
                    requestStopAndDrainSession(harness)
                }
            }
        }
    }
}
