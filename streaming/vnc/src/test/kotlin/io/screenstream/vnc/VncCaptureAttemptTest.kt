package io.screenstream.vnc

import android.os.SystemClock
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.screenstream.capture.vnc.PendingWrite
import io.screenstream.core.capture.ConsentLaunchException
import io.screenstream.core.capture.ScreenCaptureAccess.ConsentResult
import io.screenstream.core.capture.ScreenCaptureAccess.NoGrantReason
import io.screenstream.vnc.VncCaptureAttempt.Failure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
internal class VncCaptureAttemptTest {
    @Test
    fun stopBeforeStartReleasesTheRunWithoutRequestingConsent() = withCaptureAttempt {
        attempt.requestStop()
        attempt.start()

        assertCleanup()
        assertFalse(foreground.isCompleted)
        assertFalse(creationEntered.isCompleted)
        encoder.newRun().stop()
    }

    @Test
    fun losingAdmissionBeforeForegroundPreventsProjectionCreation() = withCaptureAttempt {
        val prepareForeground = awaitConsent()
        admitted = false

        assertFalse(prepareForeground())
        assertCleanup()
        assertTrue(owner.isCancelled)
        verify(exactly = 0) { service.enterCaptureForeground(any(), any()) }
        assertFalse(creationEntered.isCompleted)
    }

    @Test
    fun declinedConsentLeavesTheEncoderAvailableForAnotherAttempt() = withCaptureAttempt {
        awaitConsent()
        consent.complete(ConsentResult.NotGranted(NoGrantReason.Declined))

        assertCleanup()
        verify(exactly = 0) { service.enterCaptureForeground(any(), any()) }
        assertFalse(creationEntered.isCompleted)
        assertEquals(listOf("finish", "leave"), events)
        encoder.newRun().stop()
    }

    @Test
    fun cancelledConsentReleasesPreparedForegroundWithoutReportingFailure() = withCaptureAttempt {
        assertTrue(awaitConsent().invoke())
        consent.cancel()

        assertCleanup()
        assertFalse(attempt.startupConfirmed)
        assertFalse(creationEntered.isCompleted)
        assertEquals(listOf("finish", "leave"), events)
    }

    @Test
    fun consentLaunchFailureEndsTheAttempt() = withCaptureAttempt {
        awaitConsent()
        consent.completeExceptionally(ConsentLaunchException(SecurityException("Launch failed")))
        assertCleanup(Failure.Generic)
    }

    @Test
    fun consentFailureBeforeLaunchIsReported() = withCaptureAttempt {
        awaitConsent()
        consent.completeExceptionally(IllegalStateException("Consent unavailable"))
        assertCleanup(Failure.Generic)
    }

    @Test
    fun foregroundFailureEndsTheAttempt() = checkForegroundFailure(revokeAdmission = false)

    @Test
    fun foregroundFailureEndsTheAttemptEvenAfterCoreRevokesAdmission() = checkForegroundFailure(revokeAdmission = true)

    private fun checkForegroundFailure(revokeAdmission: Boolean) = withCaptureAttempt {
        every { service.enterCaptureForeground(id, false) } answers {
            if (revokeAdmission) admitted = false
            throw SecurityException("Foreground failed")
        }
        val prepare = awaitConsent()
        consent.completeExceptionally(assertFailsWith<SecurityException> { prepare() })
        assertCleanup(Failure.Generic)
    }

    @Test
    fun cancellingACleanupWaiterLeavesConsentPending() = withCaptureAttempt {
        awaitConsent()
        coroutineScope {
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { attempt.awaitCleanup() }
            waiter.cancelAndJoin()
            assertTrue(waiter.isCancelled)
        }

        assertTrue(owner.isActive)
        assertFalse(attempt.stopping)
        consent.complete(ConsentResult.NotGranted(NoGrantReason.Declined))
        assertCleanup()
    }

    @Test
    fun pendingWritesUseTheFirstStopTimeEvenWhenTheRunIsSlowToStop() = withCaptureAttempt {
        val pending = mockk<PendingWrite>()
        run.pending = pending
        assertTrue(awaitConsent().invoke())
        val stoppedAt = SystemClock.elapsedRealtime()

        attempt.requestStop()
        attempt.requestStop()

        assertCleanup()
        verify(exactly = 1) { server.trackStop(listOf(pending), stoppedAt) }
        assertTrue(owner.isCancelled)
        assertFalse(creationEntered.isCompleted)
        assertEquals(listOf("finish", "leave"), events)
        encoder.newRun().stop()
    }

    @Test
    fun projectionCreationFailureReleasesTheGuardBeforeLeavingForeground() = withCaptureAttempt {
        creationFailure = SecurityException("Projection denied")
        grantConsent()

        assertCleanup(Failure.Generic)
        assertTrue(creationEntered.isCompleted)
        assertNull(run.openOnAttach)
        assertEquals(listOf("finish", "leave"), events)
    }

    @Test
    fun stopWaitsForALateProjectionAndClosesItBeforeReleasingTheGuard() = withCaptureAttempt {
        holdCreation = true
        grantConsent()
        creationEntered.await()
        attempt.requestStop()
        assertTrue(events.isEmpty())

        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(2999))
        assertFalse(attempt.isStopDelayed)
        attempt.requestStop()
        ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1))
        assertTrue(attempt.isStopDelayed)

        resumeCreation.countDown()
        assertCleanup()
        assertFalse(attempt.isStopDelayed)
        assertNull(run.openOnAttach)
        assertEquals(listOf("stop projection", "finish", "leave"), events)
    }

    @Test
    fun failedSinkAttachmentLeavesTheAttemptResponsibleForTheProjection() = withCaptureAttempt {
        run.failAttach = true
        grantConsent()

        assertCleanup(Failure.Generic)
        assertEquals(true, run.openOnAttach)
        assertEquals(listOf("stop projection", "finish", "leave"), events)
    }

    @Test
    fun failedRollbackReleasesTheGuardButKeepsForeground() = withCaptureAttempt {
        run.failAttach = true
        failProjectionStop = true
        grantConsent()

        assertCleanup(Failure.Generic, succeeded = false)
        assertEquals(true, run.openOnAttach)
        assertEquals(listOf("stop projection", "finish"), events)
    }

    @Test
    fun stopAfterHandoffClosesEngineAdmissionBeforeStoppingTheRun() = withCaptureAttempt {
        stopBeforeEngineStart()
        assertCleanup()
        assertEquals("leave", events.last())
        assertTrue(events.lastIndexOf("finish") < events.indexOf("leave"))
        verify(exactly = 1) { projection.stop() }

        // The sink may close after logical Engine shutdown.
        run.closed.await()
        assertTrue(run.cutoff.isCompleted)
    }

    @Test
    fun failedEngineShutdownKeepsForegroundWithoutRetryingProjectionStop() = withCaptureAttempt {
        failProjectionStop = true
        stopBeforeEngineStart()

        assertCleanup(succeeded = false)
        verify(exactly = 1) { projection.stop() }
    }

    private suspend fun VncCaptureAttemptFixture.stopBeforeEngineStart() {
        // Hold Core's first guard release after the real Engine adopts the projection.
        holdHandoff = true
        grantConsent()
        handoff.await()
        assertEquals(true, run.openOnAttach)
        assertEquals(listOf("finish"), events)
        attempt.requestStop()
        assertEquals(false, run.openOnStop)
        resumeHandoff.countDown()
    }
}
