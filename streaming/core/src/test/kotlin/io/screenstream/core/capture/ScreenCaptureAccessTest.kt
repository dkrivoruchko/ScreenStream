package io.screenstream.core.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Looper
import android.os.SystemClock
import androidx.activity.result.ActivityResult
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowPausedSystemClock
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ScreenCaptureAccessTest.ProjectionManagerShadow::class])
internal class ScreenCaptureAccessTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    private val scheduler = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(scheduler)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val attempts = mutableListOf<Job>()
    private val projectionWorker = Executors.newSingleThreadExecutor()
    private val host = Any()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var access: ScreenCaptureAccessImpl
    private lateinit var platform: ProjectionManagerShadow

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        access = coordinator()
        platform = Shadow.extract(context.getSystemService(MediaProjectionManager::class.java))
    }

    @After
    fun tearDown() {
        try {
            projectionWorker.shutdownNow()
            assertTrue(projectionWorker.awaitTermination(5, TimeUnit.SECONDS), "Projection worker did not terminate")
        } finally {
            try {
                scope.cancel()
                attempts.forEach { it.cancel() }
                scheduler.runCurrent()
            } finally {
                Dispatchers.resetMain()
            }
        }
    }

    // Cases: CORE-CAP-01, CORE-CAP-02, CORE-CAP-06
    @Test
    fun noHostAndBusyHaveDistinctImmediateOutcomes() {
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        access.onHostResumed(host)
        val first = request()
        val originalKey = key()
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        assertEquals(originalKey, key())
        assertTrue(access.canSubmit(originalKey, host))
        assertFalse(first.result.isCompleted)
        first.result.cancel()
        scheduler.runCurrent()
        assertNull(access.currentRequest.value)
        assertReason(requestWithoutHost(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
    }

    // Cases: CORE-CAP-01
    @Test
    fun latestReferenceHostOwnsUnsubmittedRequestAndFallbackCanSubmitNext() {
        val firstHost = String(charArrayOf('h'))
        val equalHost = String(charArrayOf('h'))
        access.onHostResumed(firstHost)
        access.onHostResumed(equalHost)
        val pending = request()
        val pendingKey = key()
        assertFalse(access.canSubmit(pendingKey, firstHost))
        assertNull(access.submit(pendingKey, firstHost, false))
        assertEquals(pendingKey, key())
        assertTrue(access.canSubmit(pendingKey, equalHost))
        assertFalse(pending.result.isCompleted)

        access.onHostInactive(equalHost)
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        val fallback = request()
        assertTrue(access.canSubmit(key(), firstHost))

        access.onHostResumed(equalHost)
        scheduler.runCurrent()
        assertReason(fallback, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        val reselected = request()
        access.onHostResumed(firstHost)
        scheduler.runCurrent()
        assertReason(reselected, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        val successor = request()
        val successorKey = key()
        access.onHostInactive(equalHost)
        assertNotNull(access.submit(successorKey, firstHost, false))
        access.deliver(successorKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-CAP-03
    @Test
    fun staleEducationCancellationAndWrongHostCannotSettleRequest() {
        access.onHostResumed(host)
        val pending = request()
        access.cancelBeforeSubmission("stale", host)
        access.cancelBeforeSubmission(key(), Any())
        assertFalse(pending.result.isCompleted)
        access.cancelBeforeSubmission(key(), host)
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertNull(access.currentRequest.value)
    }

    // Cases: CORE-CAP-14
    @Test
    fun ineligibleEducationReadFailuresPreserveLiveConsent() {
        val unselectedHost = String(charArrayOf('h'))
        val selectedHost = String(charArrayOf('h'))
        access.onHostResumed(unselectedHost)
        access.onHostResumed(selectedHost)
        val cancelled = request()
        val cancelledKey = key()
        cancelled.job.cancel()
        scheduler.runCurrent()
        assertTrue(cancelled.result.isCancelled)
        assertNull(access.currentRequest.value)

        var preparations = 0
        val successor = request {
            preparations++
            true
        }
        val successorKey = key()
        val failure = IllegalStateException("supplied education read failure")

        fun assertSuccessorPending(submitted: Boolean) {
            val current = assertNotNull(access.currentRequest.value)
            assertEquals(successorKey, current.key)
            assertEquals(submitted, current.submitted)
            assertFalse(successor.result.isCompleted)
            assertEquals(0, preparations)
        }

        access.failEducationRead(cancelledKey, selectedHost, failure)
        scheduler.runCurrent()
        assertSuccessorPending(submitted = false)

        access.failEducationRead(successorKey, unselectedHost, failure)
        scheduler.runCurrent()
        assertSuccessorPending(submitted = false)

        assertNotNull(access.submit(successorKey, selectedHost, false))
        access.failEducationRead(successorKey, selectedHost, failure)
        scheduler.runCurrent()
        assertSuccessorPending(submitted = true)

        access.deliver(successorKey, success())
        scheduler.runCurrent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(successor.result.getCompleted())
        assertEquals(1, preparations)
        assertNull(access.currentRequest.value)

        val next = request()
        assertFalse(next.result.isCompleted)
        assertTrue(access.canSubmit(key(), selectedHost))
    }

    // Cases: CORE-CAP-14
    @Test
    fun educationReadFailureForInactiveUnrelatedJobLeavesCallerPending() {
        access.onHostResumed(host)
        // Defensive input: the attempt Job is independent of the waiting caller.
        val attemptJob = Job(scope.coroutineContext[Job])
        var preparations = 0
        val caller = scope.async {
            access.requestConsent(attempt(), attemptJob) {
                preparations++
                true
            }
        }
        scheduler.runCurrent()
        val pendingKey = key()
        attemptJob.cancel()
        scheduler.runCurrent()
        assertFalse(attemptJob.isActive)
        assertTrue(caller.isActive)

        access.failEducationRead(pendingKey, host, IllegalStateException("supplied education read failure"))
        scheduler.runCurrent()
        val current = assertNotNull(access.currentRequest.value)
        assertEquals(pendingKey, current.key)
        assertFalse(current.submitted)
        assertFalse(caller.isCompleted)
        assertEquals(0, preparations)

        caller.cancel()
        scheduler.runCurrent()
        assertTrue(caller.isCancelled)
        assertNull(access.currentRequest.value)

        val successor = request()
        completeConsent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(successor.result.getCompleted())
    }

    // Cases: CORE-CAP-04, CORE-CAP-05
    @Test
    fun submittedRequestSurvivesHostChangesAndForegroundPreparationWhilePaused() {
        access.onHostResumed(host)
        var preparationCount = 0
        val pending = request(prepare = {
            preparationCount++
            true
        })
        val key = key()
        assertNotNull(access.submit(key, host, false))
        assertNull(access.submit(key, host, false))
        assertTrue(checkNotNull(access.currentRequest.value).submitted)
        access.onHostInactive(host)
        val replacementHost = Any()
        access.onHostResumed(replacementHost)
        assertNull(access.submit(key, replacementHost, false))
        access.onHostInactive(replacementHost)
        access.deliver("stale", ActivityResult(Activity.RESULT_CANCELED, null))
        assertEquals(0, preparationCount)
        assertFalse(pending.result.isCompleted)
        access.deliver(key, success())
        assertEquals(1, preparationCount)
        scheduler.runCurrent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(pending.result.getCompleted())
        assertNull(access.currentRequest.value)
        access.deliver(key, success())
        scheduler.runCurrent()
        assertEquals(1, preparationCount)

        access.onHostResumed(replacementHost)
        val successor = request { error("A stale result must not prepare the successor") }
        val successorKey = key()
        assertNotNull(access.submit(successorKey, replacementHost, false))
        access.deliver(key, success())
        scheduler.runCurrent()
        assertFalse(successor.result.isCompleted)
        access.deliver(successorKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-CAP-12
    @Test
    fun submittedAbandonmentSettlesWithoutPreparingForegroundAndAllowsFreshConsent() {
        access.onHostResumed(host)
        var preparationCount = 0
        val pending = request(prepare = {
            preparationCount++
            true
        })
        val submittedKey = key()
        assertNotNull(access.submit(submittedKey, host, false))
        access.onHostInactive(host)
        val replacementHost = Any()
        access.onHostResumed(replacementHost)

        access.abandonSubmitted(submittedKey)
        access.abandonSubmitted(submittedKey)
        access.deliver(submittedKey, success())
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertTrue(pending.job.isActive)
        assertEquals(0, preparationCount)
        assertNull(access.currentRequest.value)

        val next = request()
        val nextKey = key()
        assertNotNull(access.submit(nextKey, replacementHost, false))
        access.deliver(nextKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(next, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-CAP-12
    @Test
    fun unknownAndUnsubmittedAbandonmentLeaveConsentAvailable() {
        access.onHostResumed(host)
        val pending = request()
        val pendingKey = key()
        access.abandonSubmitted("unknown")
        access.abandonSubmitted(pendingKey)
        scheduler.runCurrent()
        assertFalse(pending.result.isCompleted)
        assertTrue(access.canSubmit(pendingKey, host))
        assertNotNull(access.submit(pendingKey, host, false))
        access.abandonSubmitted("unknown")
        access.deliver(pendingKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-CAP-12
    @Test
    fun abandonedKeyCannotSettleNewerSubmittedConsent() {
        access.onHostResumed(host)
        val first = request()
        val firstKey = key()
        assertNotNull(access.submit(firstKey, host, false))
        access.abandonSubmitted(firstKey)
        scheduler.runCurrent()
        assertReason(first, ScreenCaptureAccess.NoGrantReason.HostUnavailable)

        var preparationCount = 0
        val next = request(prepare = {
            preparationCount++
            true
        })
        val nextKey = key()
        assertNotNull(access.submit(nextKey, host, false))
        access.abandonSubmitted(firstKey)
        access.deliver(firstKey, success())
        assertFalse(access.failLaunch(firstKey, IllegalStateException("late launcher failure")))
        scheduler.runCurrent()
        assertFalse(next.result.isCompleted)
        assertEquals(0, preparationCount)
        assertEquals(nextKey, key())

        access.deliver(nextKey, success())
        scheduler.runCurrent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(next.result.getCompleted())
        assertEquals(1, preparationCount)
    }

    // Cases: CORE-CAP-12
    @Test
    fun successfulResultBeforeAbandonmentPreservesGrantAndForegroundPreparation() {
        access.onHostResumed(host)
        var preparationCount = 0
        val pending = request(prepare = {
            preparationCount++
            true
        })
        val submittedKey = key()
        assertNotNull(access.submit(submittedKey, host, false))
        access.deliver(submittedKey, success())
        access.abandonSubmitted(submittedKey)
        scheduler.runCurrent()
        assertEquals(1, preparationCount)
        assertTrue(pending.job.isActive)
        assertNull(access.currentRequest.value)
        assertSame(platform.projection, createProjectionOnWorker(grant(pending)))
        access.finishProjectionCreation(pending.attempt)
    }

    // Cases: CORE-CAP-06, CORE-CAP-12
    @Test
    fun attemptCancellationAroundAbandonmentCannotLeavePendingConsent() {
        access.onHostResumed(host)
        var preparationCount = 0
        for (abandonFirst in listOf(false, true)) {
            val pending = request(prepare = {
                preparationCount++
                true
            })
            val submittedKey = key()
            assertNotNull(access.submit(submittedKey, host, false))
            if (abandonFirst) access.abandonSubmitted(submittedKey)
            pending.job.cancel()
            if (!abandonFirst) access.abandonSubmitted(submittedKey)
            access.deliver(submittedKey, success())
            scheduler.runCurrent()
            assertTrue(pending.result.isCancelled)
            assertNull(access.currentRequest.value)
        }
        assertEquals(0, preparationCount)
        val next = request()
        val nextKey = key()
        assertNotNull(access.submit(nextKey, host, false))
        access.deliver(nextKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(next, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-CAP-04, CORE-CAP-06
    @Test
    fun cancelledChildClearsCorrelationAndLateResultCannotAffectSuccessor() {
        access.onHostResumed(host)
        val cancelled = request()
        val oldKey = key()
        access.submit(oldKey, host, false)
        cancelled.result.cancel()
        scheduler.runCurrent()
        assertNull(access.currentRequest.value)
        val successor = request()
        val newKey = key()
        access.deliver(oldKey, success())
        assertFalse(access.failLaunch(oldKey, IllegalStateException("late")))
        assertEquals(newKey, key())
        assertFalse(successor.result.isCompleted)
        access.submit(newKey, host, false)
        access.deliver(newKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    // Cases: CORE-CAP-06
    @Test
    fun cancellingAttemptAfterSubmissionIgnoresLateSuccessAndAdmitsNextAttempt() {
        access.onHostResumed(host)
        var preparationCount = 0
        val pending = request {
            preparationCount++
            true
        }
        val submittedKey = key()
        assertNotNull(access.submit(submittedKey, host, false))
        pending.job.cancel()
        scheduler.runCurrent()
        assertTrue(pending.result.isCancelled)
        assertNull(access.currentRequest.value)

        val successor = request()
        val successorKey = key()
        access.deliver(submittedKey, success())
        scheduler.runCurrent()
        assertEquals(0, preparationCount)
        assertEquals(successorKey, key())
        assertFalse(successor.result.isCompleted)
        completeConsent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(successor.result.getCompleted())
    }

    // Cases: CORE-CAP-05
    @Test
    fun declineRejectAndTechnicalResultFailuresRemainDistinct() {
        access.onHostResumed(host)
        var declinedPreparationCount = 0
        val declined = request(prepare = {
            declinedPreparationCount++
            true
        })
        val declinedKey = key()
        access.submit(declinedKey, host, false)
        access.deliver(declinedKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(declined, ScreenCaptureAccess.NoGrantReason.Declined)
        assertEquals(0, declinedPreparationCount)
        var rejectedPreparationCount = 0
        val rejected = request(prepare = {
            rejectedPreparationCount++
            false
        })
        val rejectedKey = key()
        completeConsent()
        assertReason(rejected, ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        assertEquals(1, rejectedPreparationCount)
        var missingPreparationCount = 0
        val missing = request(prepare = {
            missingPreparationCount++
            true
        })
        val missingKey = key()
        access.submit(missingKey, host, false)
        access.deliver(missingKey, ActivityResult(Activity.RESULT_OK, null))
        scheduler.runCurrent()
        assertFailure<IllegalStateException>(missing)
        assertEquals(0, missingPreparationCount)
        var prematurePreparationCount = 0
        val premature = request(prepare = {
            prematurePreparationCount++
            true
        })
        val prematureKey = key()
        access.deliver(prematureKey, success())
        scheduler.runCurrent()
        assertFailure<IllegalStateException>(premature)
        assertEquals(0, prematurePreparationCount)

        var successorPreparationCount = 0
        val successor = request(prepare = {
            successorPreparationCount++
            true
        })
        val successorKey = key()
        val settledResults = listOf(
            declinedKey to ActivityResult(Activity.RESULT_CANCELED, null),
            rejectedKey to success(),
            missingKey to ActivityResult(Activity.RESULT_OK, null),
            prematureKey to success(),
        )
        for ((settledKey, settledResult) in settledResults) {
            access.deliver(settledKey, settledResult)
            access.deliver(settledKey, success())
        }
        scheduler.runCurrent()
        assertEquals(successorKey, key())
        assertTrue(access.canSubmit(successorKey, host))
        assertFalse(successor.result.isCompleted)
        assertEquals(0, declinedPreparationCount)
        assertEquals(1, rejectedPreparationCount)
        assertEquals(0, missingPreparationCount)
        assertEquals(0, prematurePreparationCount)
        assertEquals(0, successorPreparationCount)
    }

    // Cases: CORE-CAP-05
    @Test
    fun launcherFailureRequiresMatchingSubmittedKeyAndPreservesCause() {
        access.onHostResumed(host)
        val pending = request()
        val key = key()
        val cause = IllegalArgumentException("launch failed")
        assertFalse(access.failLaunch(key, cause))
        access.submit(key, host, false)
        assertFalse(access.failLaunch("stale", cause))
        assertTrue(access.failLaunch(key, cause))
        access.abandonSubmitted(key)
        scheduler.runCurrent()
        val failure = assertFailure<ConsentLaunchException>(pending)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === cause })
        assertFalse(access.failLaunch(key, cause))
        assertNull(access.currentRequest.value)

        val successor = request()
        completeConsent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(successor.result.getCompleted())
    }

    // Cases: CORE-CAP-05, CORE-CAP-07
    @Test
    fun foregroundFailurePropagatesAndCancelledAttemptCannotAcquireDeliveredGrant() {
        access.onHostResumed(host)
        val cause = IllegalArgumentException("foreground failed")
        val failed = request(prepare = { throw cause })
        completeConsent()
        val failure = assertFailure<IllegalArgumentException>(failed)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === cause })
        val pending = request()
        completeConsent()
        val grant = grant(pending)
        assertFalse(pending.result.isActive)
        assertTrue(pending.job.isActive)
        pending.job.cancel()
        assertFailsWith<CancellationException> { createProjectionOnWorker(grant) }
        assertEquals(0, platform.calls)
    }

    // Cases: CORE-CAP-02, CORE-CAP-07
    @Test
    fun grantsAreCoordinatorBoundSingleUseAndGuardBlocksUntilMatchingFinish() {
        access.onHostResumed(host)
        val first = request()
        completeConsent()
        val firstGrant = grant(first)
        val foreign = coordinator()
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(firstGrant, coordinator = foreign) }
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(object : ScreenCaptureAccess.Grant {}) }
        val projection = createProjectionOnWorker(firstGrant)
        assertSame(platform.projection, projection)
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(firstGrant) }
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(attempt())
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(first.attempt)
        access.finishProjectionCreation(first.attempt)
        assertFalse(request().result.isCompleted)
    }

    // Cases: CORE-CAP-07
    @Test
    fun platformFailureConsumesGrantAndRetainsGuardUntilExplicitFinish() {
        access.onHostResumed(host)
        val first = request()
        completeConsent("first")
        val second = request()
        completeConsent("second")
        val firstGrant = grant(first)
        val secondGrant = grant(second)
        val failure = SecurityException("platform")
        platform.acquire = { throw failure }
        assertSame(failure, assertFailsWith<SecurityException> { createProjectionOnWorker(firstGrant) })
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(secondGrant) }
        assertEquals(1, platform.calls)
        assertEquals(listOf("first"), platform.consentMarkers)

        access.finishProjectionCreation(first.attempt)
        platform.acquire = { platform.projection }
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(firstGrant) }
        assertEquals(1, platform.calls)
        assertSame(platform.projection, createProjectionOnWorker(secondGrant))
        assertEquals(2, platform.calls)
        assertEquals(listOf("first", "second"), platform.consentMarkers)
        access.finishProjectionCreation(second.attempt)
        assertFalse(request().result.isCompleted)
    }

    // Cases: CORE-CAP-07
    @Test
    fun nullProjectionConsumesGrantAndRetainsGuardUntilExplicitFinish() {
        access.onHostResumed(host)
        val pending = request()
        completeConsent("null projection")
        val grant = grant(pending)
        platform.acquire = { null }

        assertFailsWith<IllegalStateException> { createProjectionOnWorker(grant) }
        assertEquals(1, platform.calls)
        assertEquals(listOf("null projection"), platform.consentMarkers)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(attempt())
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(pending.attempt)
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(grant) }
        assertEquals(1, platform.calls)
        assertFalse(request().result.isCompleted)
    }

    // Cases: CORE-CAP-07
    @Test
    fun cancelledAttemptRetainsSuccessfulInFlightProjectionAndGuardUntilMatchingFinish() {
        access.onHostResumed(host)
        val pending = request()
        completeConsent()
        val grant = grant(pending)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        platform.acquire = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Platform call was not released" }
            platform.projection
        }
        try {
            val result = submitProjection { access.createProjection(grant) }
            assertTrue(entered.await(5, TimeUnit.SECONDS), "Acquisition did not enter")
            pending.job.cancel()
            assertTrue(pending.job.isCancelled)
            access.finishProjectionCreation(attempt())
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            release.countDown()
            assertSame(platform.projection, awaitProjection(result))
            assertEquals(1, platform.calls)
            access.finishProjectionCreation(attempt())
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            assertFalse(request().result.isCompleted)
        } finally {
            release.countDown()
        }
    }

    // Cases: CORE-CAP-09
    @Test
    @Config(sdk = [24, 33])
    fun legacyReuseConsumesSavedConsentWithoutHostAndSaveWorksOnceAfterJobCancellation() {
        access.onHostResumed(host)
        val original = request()
        completeConsent("legacy")
        val oldGrant = grant(original)
        createProjectionOnWorker(oldGrant)
        access.finishProjectionCreation(original.attempt)
        original.job.cancel()
        access.saveConsentForReuse(oldGrant)
        access.onHostInactive(host)
        val reused = request()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(reused.result.getCompleted())
        assertNull(access.currentRequest.value)
        access.saveConsentForReuse(oldGrant)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        createProjectionOnWorker(grant(reused))
        access.finishProjectionCreation(reused.attempt)
        assertEquals(2, platform.calls)
        assertEquals(listOf("legacy", "legacy"), platform.consentMarkers)
    }

    // Cases: CORE-CAP-09
    @Test
    @Config(sdk = [33])
    fun legacyReuseRequestedFromWorkerPreparesForegroundOnMain() {
        access.onHostResumed(host)
        val original = request()
        completeConsent()
        val originalGrant = grant(original)
        createProjectionOnWorker(originalGrant)
        access.finishProjectionCreation(original.attempt)
        access.saveConsentForReuse(originalGrant)
        access.onHostInactive(host)
        val attempt = attempt()
        val job = Job(scope.coroutineContext[Job]).also { attempts.add(it) }
        var preparationThread: Thread? = null
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<ScreenCaptureAccess.ConsentResult> {
                runBlocking(job) {
                    access.requestConsent(attempt, job) {
                        preparationThread = Thread.currentThread()
                        true
                    }
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!result.isDone && System.nanoTime() < deadline) {
                scheduler.runCurrent()
                Thread.yield()
            }
            assertTrue(result.isDone, "Saved consent did not finish after Main tasks ran")
            assertIs<ScreenCaptureAccess.ConsentResult.Granted>(result.get(0, TimeUnit.SECONDS))
            assertSame(Looper.getMainLooper().thread, preparationThread)
            assertNull(access.currentRequest.value)
        } finally {
            job.cancel()
            scheduler.runCurrent()
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    // Cases: CORE-CAP-09, CORE-CAP-10
    @Test
    @Config(sdk = [33, 34])
    fun unconsumedAndOlderGrantsCannotSaveConsentAndModernSaveRequiresFreshHost() {
        access.onHostResumed(host)
        val original = request()
        completeConsent()
        val oldGrant = grant(original)
        access.saveConsentForReuse(oldGrant)
        access.onHostInactive(host)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        access.onHostResumed(host)
        val newer = request()
        completeConsent()
        createProjectionOnWorker(oldGrant)
        access.finishProjectionCreation(original.attempt)
        access.saveConsentForReuse(oldGrant)
        access.onHostInactive(host)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        createProjectionOnWorker(grant(newer))
        access.finishProjectionCreation(newer.attempt)
        access.saveConsentForReuse(grant(newer))
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
            access.onHostResumed(host)
            val fresh = request()
            val freshKey = key()
            assertFalse(fresh.result.isCompleted)
            assertTrue(access.canSubmit(freshKey, host))
            assertNotNull(access.submit(freshKey, host, false))
            access.deliver(freshKey, ActivityResult(Activity.RESULT_CANCELED, null))
            scheduler.runCurrent()
            assertReason(fresh, ScreenCaptureAccess.NoGrantReason.Declined)
        } else {
            assertIs<ScreenCaptureAccess.ConsentResult.Granted>(request().result.getCompleted())
        }
    }

    // Cases: CORE-CAP-08
    @Test
    @Config(sdk = [33])
    fun optedInLegacyRetryIncludes1500msBoundaryAndWaits100msOnlyOnce() {
        access.onHostResumed(host)
        val pending = request()
        completeConsent("retry consent")
        ShadowSystemClock.advanceBy(Duration.ofMillis(1500))
        val before = SystemClock.uptimeMillis()
        platform.acquire = { if (platform.calls == 1) throw SecurityException("race") else platform.projection }
        assertSame(platform.projection, createProjectionOnWorker(grant(pending), true))
        assertEquals(2, platform.calls)
        assertEquals(listOf("retry consent", "retry consent"), platform.consentMarkers)
        assertEquals(100L, SystemClock.uptimeMillis() - before)
        access.finishProjectionCreation(pending.attempt)
    }

    // Cases: CORE-CAP-08
    @Test
    @Config(sdk = [33])
    fun legacyAcquisitionDoesNotRetryWithoutOptInOrAfterTheWindow() {
        access.onHostResumed(host)
        for (retry in listOf(false, true)) {
            val pending = request()
            completeConsent()
            if (retry) ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(1501))
            val before = platform.calls
            val failure = SecurityException("no retry")
            platform.acquire = { throw failure }
            assertSame(failure, assertFailsWith<SecurityException> {
                createProjectionOnWorker(grant(pending), retryAfterRecentForegroundStart = retry)
            })
            assertEquals(before + 1, platform.calls)
            access.finishProjectionCreation(pending.attempt)
        }
    }

    // Cases: CORE-CAP-02, CORE-CAP-06
    @Test
    fun inactiveAttemptCannotOpenConsentAndCancellationAfterPromotionPreventsGrantDelivery() {
        access.onHostResumed(host)
        // Defensive input: an active caller supplies an unrelated, already-cancelled attempt Job.
        val inactive = Job().also { it.cancel() }
        val rejected = scope.async { access.requestConsent(attempt(), inactive) { error("Must not prepare") } }
        scheduler.runCurrent()
        assertIs<CancellationException>(rejected.getCompletionExceptionOrNull())
        assertNull(access.currentRequest.value)
        lateinit var pending: Pending
        var promoted = false
        var overlappingRequest: Pending? = null
        pending = request(prepare = {
            promoted = true
            pending.job.cancel()
            overlappingRequest = request()
            true
        })
        completeConsent()
        assertTrue(promoted)
        assertTrue(pending.result.isCancelled)
        assertReason(checkNotNull(overlappingRequest), ScreenCaptureAccess.NoGrantReason.Busy)
        assertNull(access.currentRequest.value)
        assertFalse(request().result.isCompleted)
    }

    // Cases: CORE-CAP-03, CORE-CAP-06
    @Test
    fun cancellingBeforeSubmissionInvalidatesLateSubmitAndAdmitsNextAttempt() {
        access.onHostResumed(host)
        val pending = request()
        val stale = key()
        pending.job.cancel()
        scheduler.runCurrent()
        assertTrue(pending.result.isCancelled)
        assertNull(access.submit(stale, host, false))
        val next = request()
        access.cancelBeforeSubmission(stale, host)
        assertFalse(next.result.isCompleted)
        val key = key()
        access.submit(key, host, false)
        access.cancelBeforeSubmission(key, host)
        access.deliver(key, success())
        scheduler.runCurrent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(next.result.getCompleted())
    }

    // Cases: CORE-CAP-05
    @Test
    fun cancellationLauncherCauseRemainsCancellation() {
        access.onHostResumed(host)
        val pending = request()
        val key = key()
        access.submit(key, host, false)
        assertTrue(access.failLaunch(key, CancellationException("launcher cancelled")))
        scheduler.runCurrent()
        assertTrue(pending.result.isCancelled)
        assertNull(access.currentRequest.value)
    }

    // Cases: CORE-CAP-08
    @Test
    @Config(sdk = [34])
    fun modernOptedInAcquisitionDoesNotRetryInsideLegacyWindow() {
        access.onHostResumed(host)
        val pending = request()
        completeConsent()
        platform.acquire = { throw SecurityException("modern") }
        assertFailsWith<SecurityException> { createProjectionOnWorker(grant(pending), true) }
        assertEquals(1, platform.calls)
        access.finishProjectionCreation(pending.attempt)
    }

    // Cases: CORE-CAP-08
    @Test
    @Config(sdk = [33])
    fun cancellingAttemptOnFirstLegacyFailurePreventsRetry() {
        access.onHostResumed(host)
        val pending = request()
        completeConsent()
        platform.acquire = {
            pending.job.cancel()
            throw SecurityException("cancel")
        }
        assertFailsWith<CancellationException> { createProjectionOnWorker(grant(pending), true) }
        assertEquals(1, platform.calls)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(pending.attempt)
    }

    // Cases: CORE-CAP-09
    @Test
    @Config(sdk = [33])
    fun rejectedSavedForegroundStillConsumesConsentAndNewCoordinatorStartsFresh() {
        access.onHostResumed(host)
        val original = request()
        completeConsent()
        val grant = grant(original)
        createProjectionOnWorker(grant)
        access.finishProjectionCreation(original.attempt)
        access.saveConsentForReuse(grant)
        val replacement = coordinator()
        assertReason(request(coordinator = replacement), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        access.onHostInactive(host)
        assertReason(request(prepare = { false }), ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
    }

    // Cases: CORE-CAP-07
    @Test
    fun overlappingAcquisitionDoesNotConsumeSecondValidUnusedGrant() {
        access.onHostResumed(host)
        val first = request()
        completeConsent("first")
        val second = request()
        completeConsent("second")
        val firstGrant = grant(first)
        val secondGrant = grant(second)
        assertSame(platform.projection, createProjectionOnWorker(firstGrant))
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(secondGrant) }
        assertEquals(1, platform.calls)
        assertEquals(listOf("first"), platform.consentMarkers)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(first.attempt)
        assertSame(platform.projection, createProjectionOnWorker(secondGrant))
        assertEquals(2, platform.calls)
        assertEquals(listOf("first", "second"), platform.consentMarkers)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(second.attempt)
        assertFalse(request().result.isCompleted)
    }

    // Cases: CORE-CAP-08
    @Test
    @Config(sdk = [33], shadows = [RetryClockShadow::class])
    fun secondLegacyRetryFailurePropagatesAfterExactlyTwoCallsAndRetainsGuard() {
        access.onHostResumed(host)
        val pending = request()
        completeConsent("retry consent")
        val grant = grant(pending)
        val first = SecurityException("first acquisition")
        val second = SecurityException("retry acquisition")
        platform.acquire = { throw if (platform.calls == 1) first else second }
        val sleepEntered = CountDownLatch(1)
        val releaseSleep = CountDownLatch(1)
        val before = SystemClock.uptimeMillis()
        try {
            val result = submitProjection {
                RetryClockShadow.beforeSleep.set {
                    sleepEntered.countDown()
                    check(releaseSleep.await(5, TimeUnit.SECONDS)) { "Retry sleep was not released" }
                }
                try {
                    access.createProjection(grant, retryAfterRecentForegroundStart = true)
                } finally {
                    RetryClockShadow.beforeSleep.remove()
                }
            }
            assertTrue(sleepEntered.await(5, TimeUnit.SECONDS), "Acquisition did not enter the retry delay")
            assertEquals(1, platform.calls)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)

            releaseSleep.countDown()
            assertSame(second, assertFailsWith<SecurityException> { awaitProjection(result) })
            assertEquals(2, platform.calls)
            assertEquals(listOf("retry consent", "retry consent"), platform.consentMarkers)
            assertEquals(100L, SystemClock.uptimeMillis() - before)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            access.finishProjectionCreation(pending.attempt)
            assertFalse(request().result.isCompleted)
        } finally {
            releaseSleep.countDown()
        }
    }

    // Cases: CORE-CAP-05
    @Test
    fun consentIntentFailureLeavesNoPendingRequestAndNextRequestCanSubmit() {
        access.onHostResumed(host)
        val failure = IllegalStateException("intent unavailable")
        platform.intentFailure = failure
        val failed = request()
        val observed = assertFailure<IllegalStateException>(failed)
        assertTrue(generateSequence<Throwable>(observed) { it.cause }.any { it === failure })
        assertNull(access.currentRequest.value)
        platform.intentFailure = null
        val next = request()
        completeConsent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(next.result.getCompleted())
    }

    // Cases: CORE-CAP-05, CORE-CAP-09
    @Test
    @Config(sdk = [33])
    fun failedFreshIntentDoesNotSupersedeTheLastAdmittedAttemptForReuse() {
        access.onHostResumed(host)
        val original = request()
        completeConsent("original")
        val originalGrant = grant(original)
        createProjectionOnWorker(originalGrant)
        access.finishProjectionCreation(original.attempt)

        val failure = IllegalStateException("intent unavailable")
        platform.intentFailure = failure
        val observed = assertFailure<IllegalStateException>(request())
        assertTrue(generateSequence<Throwable>(observed) { it.cause }.any { it === failure })
        assertNull(access.currentRequest.value)

        access.saveConsentForReuse(originalGrant)
        val reused = requestWithoutHost()
        assertSame(platform.projection, createProjectionOnWorker(grant(reused)))
        access.finishProjectionCreation(reused.attempt)
        assertEquals(listOf("original", "original"), platform.consentMarkers)
    }

    // Cases: CORE-CAP-07
    @Test
    fun pendingConsentRejectsAcquisitionWithoutConsumingTheOutstandingGrant() {
        access.onHostResumed(host)
        val granted = request()
        completeConsent()
        val originalGrant = grant(granted)
        val pending = request()
        val pendingKey = key()
        assertFailsWith<IllegalStateException> { createProjectionOnWorker(originalGrant) }
        assertEquals(0, platform.calls)
        assertEquals(pendingKey, key())
        assertTrue(access.canSubmit(pendingKey, host))
        assertFalse(pending.result.isCompleted)
        pending.job.cancel()
        scheduler.runCurrent()
        assertSame(platform.projection, createProjectionOnWorker(originalGrant))
        access.finishProjectionCreation(granted.attempt)
    }

    // Cases: CORE-CAP-02, CORE-CAP-07
    @Test
    fun freshForegroundPreparationBlocksConsentAndAcquisitionWithoutConsumingTheOlderGrant() {
        access.onHostResumed(host)
        val older = request()
        completeConsent("older")
        val olderGrant = grant(older)
        val preparing = request {
            assertNull(access.currentRequest.value)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            assertFailsWith<IllegalStateException> { createProjectionOnWorker(olderGrant) }
            assertEquals(0, platform.calls)
            true
        }

        completeConsent("fresh")
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(preparing.result.getCompleted())
        assertSame(platform.projection, createProjectionOnWorker(olderGrant))
        access.finishProjectionCreation(older.attempt)
        assertEquals(listOf("older"), platform.consentMarkers)
    }

    // Cases: CORE-CAP-02, CORE-CAP-07, CORE-CAP-09
    @Test
    @Config(sdk = [33])
    fun savedForegroundPreparationBlocksConsentAndAcquisitionWithoutConsumingTheOlderGrant() {
        var observerRequest: Pending? = null
        access = coordinator(object : ConsentRequestObserver {
            override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) = Unit

            override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) {
                observerRequest = request()
            }
        })
        access.onHostResumed(host)
        val older = request()
        completeConsent("older")
        val olderGrant = grant(older)
        val savedSource = request()
        completeConsent("saved source")
        val savedGrant = grant(savedSource)
        createProjectionOnWorker(savedGrant)
        access.finishProjectionCreation(savedSource.attempt)
        access.saveConsentForReuse(savedGrant)

        val preparing = request {
            assertNull(access.currentRequest.value)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            assertFailsWith<IllegalStateException> { createProjectionOnWorker(olderGrant) }
            assertEquals(1, platform.calls)
            false
        }

        assertReason(checkNotNull(observerRequest), ScreenCaptureAccess.NoGrantReason.Busy)
        assertReason(preparing, ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        assertSame(platform.projection, createProjectionOnWorker(olderGrant))
        access.finishProjectionCreation(older.attempt)
        assertEquals(listOf("saved source", "older"), platform.consentMarkers)
        assertFalse(request().result.isCompleted)
    }

    // Cases: CORE-CAP-13
    @Test
    @Config(sdk = [33])
    fun observerFailuresIncludingCancellationDoNotAbortCommittedConsent() {
        for (failure in listOf(IllegalStateException("observer"), CancellationException("observer cancellation"))) {
            access = coordinator(object : ConsentRequestObserver {
                override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) {
                    throw failure
                }

                override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) {
                    throw failure
                }
            })
            access.onHostResumed(host)
            val original = request()
            completeConsent()
            val originalGrant = grant(original)
            assertTrue(original.job.isActive)
            createProjectionOnWorker(originalGrant)
            access.finishProjectionCreation(original.attempt)
            access.saveConsentForReuse(originalGrant)
            access.onHostInactive(host)
            val saved = request()
            assertTrue(saved.job.isActive)
            assertIs<ScreenCaptureAccess.ConsentResult.Granted>(saved.result.getCompleted())
            assertNull(access.currentRequest.value)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)

            access.onHostResumed(host)
            val fresh = request()
            completeConsent()
            assertIs<ScreenCaptureAccess.ConsentResult.Granted>(fresh.result.getCompleted())
        }
    }

    // Cases: CORE-CAP-06, CORE-CAP-13
    @Test
    @Config(sdk = [33])
    fun observerReentrantCancellationCannotLaunchOrRetainConsumedSavedConsent() {
        var submitJobToCancel: Job? = null
        var savedJobToCancel: Job? = null
        access = coordinator(object : ConsentRequestObserver {
            override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) {
                submitJobToCancel?.cancel()
            }

            override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) {
                savedJobToCancel?.cancel()
            }
        })
        access.onHostResumed(host)
        var preparations = 0
        val submitJob = Job(scope.coroutineContext[Job])
        submitJobToCancel = submitJob
        val cancelled = request(job = submitJob) {
            preparations++
            true
        }
        assertNull(access.submit(key(), host, true))
        scheduler.runCurrent()
        assertTrue(cancelled.result.isCancelled)
        assertEquals(0, preparations)
        assertNull(access.currentRequest.value)
        submitJobToCancel = null
        val original = request()
        completeConsent()
        val originalGrant = grant(original)
        createProjectionOnWorker(originalGrant)
        access.finishProjectionCreation(original.attempt)
        access.saveConsentForReuse(originalGrant)
        access.onHostInactive(host)
        val savedJob = Job(scope.coroutineContext[Job])
        savedJobToCancel = savedJob
        val cancelledSaved = request(job = savedJob) {
            preparations++
            true
        }
        assertTrue(cancelledSaved.result.isCancelled)
        assertEquals(0, preparations)
        assertNull(access.currentRequest.value)
        savedJobToCancel = null
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)

        access.onHostResumed(host)
        val fresh = request()
        completeConsent()
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(fresh.result.getCompleted())
    }

    private fun createProjectionOnWorker(
        grant: ScreenCaptureAccess.Grant,
        retryAfterRecentForegroundStart: Boolean = false,
        coordinator: ScreenCaptureAccess = access,
    ): MediaProjection = awaitProjection(submitProjection {
        coordinator.createProjection(grant, retryAfterRecentForegroundStart)
    })

    private fun submitProjection(acquire: () -> MediaProjection): Future<MediaProjection> =
        projectionWorker.submit<MediaProjection> {
            assertTrue(Thread.currentThread() !== Looper.getMainLooper().thread, "Projection acquisition ran on Main")
            acquire()
        }

    private fun awaitProjection(result: Future<MediaProjection>): MediaProjection = try {
        result.get(5, TimeUnit.SECONDS)
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    } catch (timeout: TimeoutException) {
        result.cancel(true)
        throw AssertionError("Projection worker did not complete within 5 seconds", timeout)
    }

    private fun coordinator(
        observer: ConsentRequestObserver = object : ConsentRequestObserver {
            override fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId) = Unit
            override fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean) = Unit
        }
    ): ScreenCaptureAccessImpl = ScreenCaptureAccessImpl(context, observer)

    private fun attempt(): StreamingModule.CaptureAttemptId = StreamingModule.CaptureAttemptId(
        StreamingModule.InstanceId(StreamingModule.Id("test")),
    )

    private data class Pending(
        val attempt: StreamingModule.CaptureAttemptId,
        val job: Job,
        val result: Deferred<ScreenCaptureAccess.ConsentResult>,
    )

    private fun request(
        coordinator: ScreenCaptureAccess = access,
        job: Job = Job(scope.coroutineContext[Job]),
        prepare: () -> Boolean = { true },
    ): Pending {
        val attempt = attempt()
        attempts.add(job)
        val result = CoroutineScope(scope.coroutineContext + job).async {
            coordinator.requestConsent(attempt, job, prepare)
        }
        scheduler.runCurrent()
        return Pending(attempt, job, result)
    }

    private fun requestWithoutHost(): Pending {
        access.onHostInactive(host)
        return request()
    }

    private fun key(): String = checkNotNull(access.currentRequest.value).key
    private fun completeConsent(marker: String = "value") {
        val key = key()
        assertNotNull(access.submit(key, host, false))
        access.deliver(key, success(marker))
        scheduler.runCurrent()
    }

    private fun success(marker: String = "value"): ActivityResult = ActivityResult(Activity.RESULT_OK, Intent().putExtra("consent", marker))
    private fun assertReason(pending: Pending, reason: ScreenCaptureAccess.NoGrantReason) {
        assertEquals(ScreenCaptureAccess.ConsentResult.NotGranted(reason), pending.result.getCompleted())
    }

    private fun grant(pending: Pending): ScreenCaptureAccess.Grant =
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(pending.result.getCompleted()).grant

    private inline fun <reified T : Throwable> assertFailure(pending: Pending): T =
        assertIs<T>(pending.result.getCompletionExceptionOrNull())

    @Implements(value = SystemClock::class, isInAndroidSdk = false)
    class RetryClockShadow : ShadowPausedSystemClock() {
        companion object {
            val beforeSleep = ThreadLocal<() -> Unit>()

            @JvmStatic
            @Implementation(methodName = "sleep")
            fun pauseBeforeAdvancing(millis: Long) {
                beforeSleep.get()?.invoke()
                advanceBy(Duration.ofMillis(millis))
            }
        }
    }

    @Implements(MediaProjectionManager::class)
    class ProjectionManagerShadow {
        val projection: MediaProjection = Shadow.newInstanceOf(MediaProjection::class.java)
        var calls = 0
        val consentMarkers = mutableListOf<String>()
        var intentFailure: RuntimeException? = null
        var acquire: () -> MediaProjection? = { projection }

        @Implementation
        fun createScreenCaptureIntent(): Intent {
            intentFailure?.let { throw it }
            return Intent("test.screen.capture")
        }

        @Implementation
        fun getMediaProjection(resultCode: Int, data: Intent): MediaProjection? {
            check(resultCode == Activity.RESULT_OK)
            consentMarkers.add(checkNotNull(data.getStringExtra("consent")))
            calls++
            return acquire()
        }
    }
}
