package io.screenstream.vnc

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.core.capture.ScreenCaptureAccess
import io.screenstream.core.capture.ScreenCaptureAccess.ConsentResult
import io.screenstream.core.module.StreamingModule.Status
import io.screenstream.vnc.ui.UiController.Action
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class VncStreamingModuleControllerCaptureTest {
    private val captureError = Status.Error.Visible(R.string.vnc_error_capture_failed, offersRestart = false)
    private val declined = ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.Declined)

    @Test
    fun twoStartupFailuresOfferRestartEvenWithDeclinedConsentBetweenThem() = withVncController { host ->
        every { host.access.createProjection(any(), any()) } throws IllegalStateException("Projection unavailable")
        host.startCapture().grant()
        host.awaitReady()
        host.startCapture(captureError).result.complete(declined)
        host.awaitReady()
        host.startCapture(captureError).grant()
        host.awaitReady()

        val repeated = captureError.copy(offersRestart = true)
        host.startCapture(repeated).result.cancel()
        host.awaitReady()
        val retry = host.startCapture(repeated)
        host.controller.stop(retry.attempt)
        host.awaitReady()
        verify(exactly = 2) { host.access.createProjection(any(), any()) }
    }

    @Test
    fun runningCaptureFailureDoesNotCountAsAStartupFailure() = withVncController { host ->
        val (request, engine) = host.startStream()
        val failure = mockk<ScreenCaptureState.Failed> { every { problem } returns ScreenCaptureProblem.InternalFailure }
        engine.states.value = failure
        assertEquals(request.attempt to false, host.notifications.receive())
        engine.shutdown.complete(failure)
        host.awaitReady()
        every { host.access.createProjection(any(), any()) } throws IllegalStateException("Projection unavailable")
        repeat(2) {
            host.startCapture(captureError).grant()
            host.awaitReady()
        }
        val retry = host.startCapture(captureError.copy(offersRestart = true))
        host.controller.stop(retry.attempt)
        host.awaitReady()
    }

    @Test
    fun imageSettingsErrorSurvivesCancelledConsentUntilTheNextSuccessfulStart() = withVncController { host ->
        val invalid = mockk<ScreenCaptureState.Failed> { every { problem } returns ScreenCaptureProblem.InvalidRequest }
        val failed = host.installEngine()
        coEvery { failed.session.start(any()) } coAnswers {
            failed.states.value = invalid
            failed.shutdown.complete(invalid)
            awaitCancellation()
        }
        host.startCapture().grant()
        host.awaitReady()
        val error = Status.Error.Visible(R.string.vnc_error_invalid_image_settings, offersRestart = false)
        host.startCapture(error).result.complete(declined)
        host.awaitReady()
        host.startCapture(error).result.cancel()
        host.awaitReady()

        val ready = host.installEngine()
        // The projection can stop before the controller has a chance to report streaming.
        coEvery { host.service.updateCaptureNotification(any(), true) } coAnswers {
            ready.finish(ScreenCaptureStopReason.ProjectionStopped)
        }
        val retry = host.startCapture(error)
        retry.grant()
        assertEquals(retry.attempt to false, host.notifications.receive())
        host.awaitReady()
        val next = host.startCapture()
        host.controller.stop(next.attempt)
        host.awaitReady()
    }

    @Test
    fun delayedStopWarningClearsAfterTheEngineEventuallyStops() = withVncController { host ->
        val (request, engine) = host.startStream()
        host.awaitDelayedStop(request)
        // Advancing the Android clock cannot exercise a timeout on Dispatchers.IO.
        delay(2100.milliseconds)
        assertTrue(host.manager.failures.isEmpty())
        assertEquals(request.attempt, host.state.value.attempt)
        engine.finish()
        host.awaitReady()
        coVerify(exactly = 1) { host.service.leaveCaptureForeground(request.attempt) }
        val next = host.startCapture()
        host.controller.stop(next.attempt)
        host.awaitReady()
    }

    @Test
    fun moduleShutdownWaitsForTheEngineAndDiscardsTheGrant() = withVncController { host ->
        val (request, engine) = host.startStream()
        host.awaitDelayedStop(request)
        host.controller.requestModuleShutdown()
        assertNull(withTimeoutOrNull(2100.milliseconds) { host.controller.awaitCleanup() })
        assertFalse(host.serviceStopping.isCompleted)
        engine.finish()
        assertTrue(host.controller.awaitCleanup())
        coVerify(exactly = 1) { host.service.leaveCaptureForeground(request.attempt) }
        verify(exactly = 0) { host.access.saveConsentForReuse(any()) }
    }

    @Test
    fun prolongedSuspensionUpdatesTheReasonAndResumesTheSameAttempt() = withVncController { host ->
        val engine = host.installEngine()
        val unavailable = mockk<ScreenCaptureState.Suspended> { every { problem } returns ScreenCaptureProblem.CaptureUnavailable }
        val exhausted = mockk<ScreenCaptureState.Suspended> { every { problem } returns ScreenCaptureProblem.ResourceExhausted }
        coEvery { engine.session.start(any()) } coAnswers {
            engine.states.value = unavailable
            engine.states.first { it is ScreenCaptureState.Active }
            ScreenCaptureStart.Ready
        }
        val request = host.startCapture()
        request.grant()
        val paused = host.state.first { it.suspensionProblem == ScreenCaptureProblem.CaptureUnavailable }
        assertEquals(Action.Stop(request.attempt), paused.action)
        engine.states.value = exhausted
        val changed = host.state.first { it.suspensionProblem == ScreenCaptureProblem.ResourceExhausted }
        assertEquals(paused.action, changed.action)

        // Advancing Robolectric time cannot expose a suspension timeout on Dispatchers.IO.
        delay(11.seconds)
        assertFalse(engine.stopRequested.isCompleted)
        engine.states.value = mockk<ScreenCaptureState.Active>()
        assertEquals(request.attempt to true, host.notifications.receive())
        host.state.first { it.suspensionProblem == null && it.action == Action.Stop(request.attempt) }
        assertEquals(request.attempt, host.manager.awaitStatus { it.isStreaming }.captureAttempt)
        host.controller.stop(request.attempt)
        assertEquals(request.attempt to false, host.notifications.receive())
        engine.finish()
        assertNull(host.awaitReady().suspensionProblem)
        coVerify(exactly = 1) { host.service.leaveCaptureForeground(request.attempt) }
    }
}

internal suspend fun VncControllerFixture.awaitDelayedStop(request: VncTestConsent) {
    controller.stop(request.attempt)
    assertEquals(request.attempt to false, notifications.receive())
    state.first { it.attempt == request.attempt && it.action == Action.Busy }
    ShadowSystemClock.simulateDeepSleep(3.seconds.toJavaDuration())
    // Repeat Stop to wake the loop after simulated sleep without resetting the original deadline.
    controller.stop(request.attempt)
    val warning = Status.Error.Visible(R.string.vnc_stream_stop_delayed, offersRestart = true)
    val pending = manager.awaitStatus { it.error == warning }
    assertEquals(request.attempt, pending.captureAttempt)
    assertFalse(pending.isStreaming)
    assertTrue(manager.failures.isEmpty())
    coVerify(exactly = 0) { service.leaveCaptureForeground(any()) }
}
