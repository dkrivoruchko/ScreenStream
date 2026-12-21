package io.screenstream.vnc

import android.os.SystemClock
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.OutputSize
import io.screenstream.capture.Rotation
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureStart
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.ScreenCaptureStats
import io.screenstream.capture.ScreenCaptureStopReason
import io.screenstream.vnc.VncCaptureAttempt.Failure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class VncCaptureSessionTest {
    @Test
    fun captureStartsWithTheLatestImageSettings() = withCaptureSession {
        awaitConsent()
        attempt.update(settings.copy(image = settings.image.copy(scalePercent = 75.0, rotation = Rotation.Degrees90)))
        grantConsent()

        val expected = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.75), rotation = Rotation.Degrees90)
        assertEquals(expected, startParameters.await())
        state.value = mockk<ScreenCaptureState.Active>()
        stats.subscriptionCount.first { it > 0 }
        assertFalse(attempt.streaming)
        assertFalse(shown.isCompleted)

        startResult.complete(ScreenCaptureStart.Ready)
        shown.await()
        assertTrue(attempt.streaming)
        attempt.requestStop()
        finishShutdown()
        assertCleanup()
        verify(exactly = 0) { engine.tryUpdate(any()) }
    }

    @Test
    fun suspendedCaptureAcceptsCorrectedSettingsWithoutRestarting() = withCaptureSession {
        val update = CompletableDeferred<ScreenCaptureParameters>()
        every { engine.tryUpdate(any()) } answers { update.complete(firstArg()) }
        startStreaming()
        state.value = mockk<ScreenCaptureState.Suspended> { every { problem } returns ScreenCaptureProblem.InvalidRequest }
        awaitChange { attempt.suspensionProblem == ScreenCaptureProblem.InvalidRequest }
        assertTrue(attempt.streaming)

        attempt.update(settings.copy(image = settings.image.copy(scalePercent = 80.0)))
        val corrected = ScreenCaptureParameters(outputSize = OutputSize.ScaleFactor(0.8))
        assertEquals(corrected, update.await())
        state.value = mockk<ScreenCaptureState.Active>()
        awaitChange { attempt.suspensionProblem == null }
        assertTrue(attempt.streaming)
        assertFalse(stopRequested.isCompleted)

        attempt.requestStop()
        finishShutdown()
        assertCleanup()
        verify(exactly = 1) { engine.tryUpdate(any()) }
        coVerify(exactly = 1) { engine.start(any()) }
    }

    @Test
    fun resumingCaptureKeepsThePreviousFrameCountAndTime() = withCaptureSession {
        startStreaming()
        val start = SystemClock.elapsedRealtime()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1000))
        stats.value = mockk<ScreenCaptureStats> { every { capturedFrameCount } returns 30L }
        awaitChange { attempt.currentFps(start + 1000) != null }
        assertEquals(30.0, attempt.currentFps(start + 1000))

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(300))
        state.value = mockk<ScreenCaptureState.Reconfiguring>()
        // Reading null alone would not prove that the previous stats collector has stopped.
        stats.subscriptionCount.first { it == 0 }
        assertNull(attempt.currentFps(start + 1300))
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(200))
        state.value = mockk<ScreenCaptureState.Active>()
        stats.subscriptionCount.first { it > 0 }
        assertNull(attempt.currentFps(start + 1500))

        // The replayed total at 1500 ms must not halve the interval for the next ten frames.
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(500))
        stats.value = mockk<ScreenCaptureStats> { every { capturedFrameCount } returns 40L }
        awaitChange { attempt.currentFps(start + 2000) != null }
        assertEquals(10.0, attempt.currentFps(start + 2000))
        assertEquals(10.0, attempt.currentFps(start + 3999))
        assertEquals(0.0, attempt.currentFps(start + 4000))
        attempt.requestStop()
        assertNull(attempt.currentFps(start + 4000))
        finishShutdown()
        assertCleanup()
    }

    @Test
    fun onlyAConfirmedUserStopAllowsConsentReuse() = withCaptureSession {
        startStreaming()
        attempt.requestStop(byUser = true)
        hidden.await()
        assertFalse(attempt.streaming)
        assertEquals(listOf("finish", "show", "hide"), events)

        finishShutdown()
        assertCleanup()
        assertEquals(listOf("leave", "save"), events.takeLast(2))
        assertEquals(1, events.count { it == "save" })
    }

    @Test
    fun automaticStopCannotBeConvertedToAUserStop() = withCaptureSession {
        startStreaming()
        attempt.requestStop()
        attempt.requestStop(byUser = true)
        finishShutdown()

        assertCleanup()
        assertFalse("save" in events)
    }

    @Test
    fun projectionShutdownEndsCaptureWithoutWaitingForAStateUpdate() = withCaptureSession {
        startStreaming()
        finishShutdown(ScreenCaptureStopReason.ProjectionStopped)

        assertCleanup()
        assertTrue(hidden.isCompleted)
        assertFalse("save" in events)
    }

    @Test
    fun revokedProjectionPreventsConsentReuseEvenWhenTheUserPressedStop() = withCaptureSession {
        startStreaming()
        attempt.requestStop(byUser = true)
        finishShutdown(ScreenCaptureStopReason.ProjectionStopped)

        assertCleanup()
        assertFalse("save" in events)
    }

    @Test
    fun engineFailureEndsStreamingWithoutSavingConsent() = withCaptureSession {
        startStreaming()
        val failed = mockk<ScreenCaptureState.Failed> { every { problem } returns ScreenCaptureProblem.InternalFailure }
        state.value = failed
        hidden.await()
        assertFalse(attempt.streaming)
        shutdown.complete(failed)

        assertCleanup(Failure.Generic)
        assertFalse("save" in events)
    }

    @Test
    fun failedShutdownResultEndsCaptureWithoutAStateUpdate() = withCaptureSession {
        startStreaming()
        val failed = mockk<ScreenCaptureState.Failed> { every { problem } returns ScreenCaptureProblem.InternalFailure }
        shutdown.complete(failed)
        assertCleanup(Failure.Generic)
    }

    @Test
    fun notificationFailureIsReportedEvenWhenCoreStopsCaptureBeforeThrowing() = withCaptureSession {
        coEvery { service.updateCaptureNotification(id, true) } coAnswers {
            admitted = false
            attempt.requestStop()
            throw SecurityException("Notification failed")
        }
        grantConsent()
        startParameters.await()
        startResult.complete(ScreenCaptureStart.Ready)
        stopRequested.await()
        finishShutdown()
        assertCleanup(Failure.Generic)
    }

    @Test
    fun failedForegroundReleasePreventsConsentReuse() = withCaptureSession {
        coEvery { service.leaveCaptureForeground(id) } throws IllegalStateException("Foreground release failed")
        startStreaming()
        attempt.requestStop(byUser = true)
        finishShutdown()

        assertCleanup(succeeded = false, leaveAttempted = true)
        assertFalse("save" in events)
    }

    @Test
    fun failedShutdownKeepsForegroundAndDiscardsConsent() = withCaptureSession {
        startStreaming()
        attempt.requestStop(byUser = true)
        hidden.await()
        shutdown.completeExceptionally(IllegalStateException("Shutdown failed"))

        assertCleanup(succeeded = false)
        assertFalse("save" in events)
    }

    @Test
    fun engineStartAndStopFailuresFailBothCaptureAndCleanup() = withCaptureSession {
        val shared = SecurityException("Engine failed")
        every { engine.requestStop() } throws IllegalStateException("Repeated", shared)
        grantConsent()
        startParameters.await()
        startResult.completeExceptionally(IllegalStateException("Start failed", shared))
        awaitChange { attempt.cleanupFailed }
        shutdown.completeExceptionally(SecurityException("Shutdown failed"))

        assertCleanup(Failure.Generic, succeeded = false)
    }

    @Test
    fun readyReturnedAfterStopDoesNotConfirmStartup() = withCaptureSession {
        coEvery { engine.start(any()) } coAnswers {
            withContext(NonCancellable) {
                startParameters.complete(firstArg())
                startResult.await()
            }
        }
        grantConsent()
        startParameters.await()
        state.value = mockk<ScreenCaptureState.Active>()
        attempt.requestStop(byUser = true)
        startResult.complete(ScreenCaptureStart.Ready)
        finishShutdown()

        assertCleanup()
        assertFalse(attempt.startupConfirmed)
        assertFalse("save" in events)
    }

    @Test
    fun invalidStartupRequestIsReportedEvenWhenStartThrowsFirst() = withCaptureSession {
        grantConsent()
        startParameters.await()
        startResult.completeExceptionally(mockk<ScreenCaptureException>(relaxed = true) {
            every { problem } returns ScreenCaptureProblem.InvalidRequest
        })
        stopRequested.await()
        shutdown.complete(mockk<ScreenCaptureState.Failed> { every { problem } returns ScreenCaptureProblem.InvalidRequest })

        assertCleanup(Failure.InvalidImageSettings)
        assertFalse(attempt.startupConfirmed)
    }

    @Test
    fun shutdownFailureEndsPendingStartWithoutATerminalState() = withCaptureSession {
        grantConsent()
        startParameters.await()
        shutdown.completeExceptionally(IllegalStateException("Engine dispatch failed"))

        assertCleanup(Failure.Generic, succeeded = false)
        assertFalse(attempt.startupConfirmed)
        assertTrue(stopRequested.isCompleted)
    }
}
