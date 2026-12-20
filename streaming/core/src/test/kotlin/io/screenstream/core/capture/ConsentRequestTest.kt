package io.screenstream.core.capture

import android.app.Activity
import android.content.Intent
import android.os.Looper
import androidx.activity.result.ActivityResult
import io.screenstream.core.CoreKoinTestRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ProjectionManagerShadow::class])
internal class ConsentRequestTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val fixture = CaptureTestFixture()

    @Test
    fun busyPreservesTheRequestBeforeAndAfterSubmission(): Unit = with(fixture) {
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertEquals(0, platform.intentRequests)
        access.onHostResumed(host)
        val first = request()
        val originalKey = key()
        for (submitted in listOf(false, true)) {
            if (submitted) assertNotNull(access.submit(originalKey, host, educationAccepted = false))
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
            assertEquals(1, platform.intentRequests)
            assertEquals(originalKey, key())
            assertEquals(!submitted, access.canSubmit(originalKey, host))
            assertEquals(submitted, checkNotNull(access.currentRequest.value).submitted)
            assertTrue(first.result.isActive)
        }
        first.result.cancel()
        assertCancelled(first)
        assertTrue(first.job.isActive)
        assertNull(access.currentRequest.value)
        assertReason(requestWithoutHost(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
    }

    @Test
    fun latestResumedHostOwnsUnsubmittedConsentByIdentity(): Unit = with(fixture) {
        val firstHost = String(charArrayOf('h'))
        val equalHost = String(charArrayOf('h'))
        access.onHostResumed(firstHost)
        access.onHostResumed(equalHost)
        val pending = request()
        val pendingKey = key()
        access.onHostResumed(equalHost)
        assertFalse(access.canSubmit(pendingKey, firstHost))
        assertNull(access.submit(pendingKey, firstHost, false))
        assertEquals(pendingKey, key())
        assertTrue(access.canSubmit(pendingKey, equalHost))
        access.declineEducation(pendingKey, firstHost)
        scheduler.runCurrent()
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
        access.deliverActivityResult(successorKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun staleEducationCancellationAndWrongHostCannotSettleRequest(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        access.declineEducation("stale", host)
        access.declineEducation(key(), Any())
        assertNull(access.submit("stale", host, true))
        scheduler.runCurrent()
        assertTrue(access.canSubmit(key(), host))
        assertFalse(pending.result.isCompleted)
        val declinedKey = key()
        access.declineEducation(declinedKey, host)
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
        assertNull(access.currentRequest.value)
        val next = request()
        access.deliverActivityResult(declinedKey, success())
        submitAndDeliverOkResult()
        grant(next)
    }

    @Test
    fun ineligibleEducationReadFailuresPreserveLiveConsent(): Unit = with(fixture) {
        val unselectedHost = String(charArrayOf('h'))
        val selectedHost = String(charArrayOf('h'))
        access.onHostResumed(unselectedHost)
        access.onHostResumed(selectedHost)
        val cancelled = request()
        val cancelledKey = key()
        cancelled.job.cancel()
        assertCancelled(cancelled)
        assertNull(access.currentRequest.value)

        val successor = request()
        val successorKey = key()
        val failure = IllegalStateException("supplied education read failure")

        fun assertSuccessorPending(submitted: Boolean) {
            val current = assertNotNull(access.currentRequest.value)
            assertEquals(successorKey, current.key)
            assertEquals(submitted, current.submitted)
            assertFalse(successor.result.isCompleted)
            assertEquals(0, successor.preparationThreads.size)
        }

        access.handleEducationReadFailure(cancelledKey, selectedHost, failure)
        scheduler.runCurrent()
        assertSuccessorPending(submitted = false)

        access.handleEducationReadFailure(successorKey, unselectedHost, failure)
        scheduler.runCurrent()
        assertSuccessorPending(submitted = false)

        assertNotNull(access.submit(successorKey, selectedHost, false))
        access.handleEducationReadFailure(successorKey, selectedHost, failure)
        scheduler.runCurrent()
        assertSuccessorPending(submitted = true)

        access.deliverActivityResult(successorKey, success())
        scheduler.runCurrent()
        grant(successor)
        assertEquals(1, successor.preparationThreads.size)
        assertNull(access.currentRequest.value)

        val next = request()
        assertFalse(next.result.isCompleted)
        assertTrue(access.canSubmit(key(), selectedHost))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun educationReadFailureAfterAttemptCancellationLeavesIndependentCallerPending(): Unit = with(fixture) {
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

        access.handleEducationReadFailure(pendingKey, host, IllegalStateException("supplied education read failure"))
        scheduler.runCurrent()
        val current = assertNotNull(access.currentRequest.value)
        assertEquals(pendingKey, current.key)
        assertFalse(current.submitted)
        assertFalse(caller.isCompleted)
        assertEquals(0, preparations)

        caller.cancel()
        scheduler.runCurrent()
        assertIs<CancellationException>(caller.getCompletionExceptionOrNull())
        assertNull(access.currentRequest.value)

        val successor = request()
        submitAndDeliverOkResult()
        grant(successor)
    }

    @Test
    fun submittedRequestSurvivesHostChangesAndPreparesForegroundWithoutAResumedHost(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val key = key()
        assertNotNull(access.submit(key, host, false))
        assertNull(access.submit(key, host, false))
        assertTrue(checkNotNull(access.currentRequest.value).submitted)
        access.onHostInactive(host)
        val replacementHost = Any()
        access.onHostResumed(replacementHost)
        assertNull(access.submit(key, replacementHost, false))
        access.onHostInactive(replacementHost)
        access.deliverActivityResult("stale", ActivityResult(Activity.RESULT_CANCELED, null))
        assertEquals(0, pending.preparationThreads.size)
        assertFalse(pending.result.isCompleted)
        access.deliverActivityResult(key, success())
        assertEquals(1, pending.preparationThreads.size)
        assertSame(Looper.getMainLooper().thread, pending.preparationThreads.single())
        scheduler.runCurrent()
        grant(pending)
        assertNull(access.currentRequest.value)
        access.deliverActivityResult(key, success())
        scheduler.runCurrent()
        assertEquals(1, pending.preparationThreads.size)

        access.onHostResumed(replacementHost)
        val successor = request { error("A stale result must not prepare the successor") }
        val successorKey = key()
        assertNotNull(access.submit(successorKey, replacementHost, false))
        access.deliverActivityResult(key, success())
        scheduler.runCurrent()
        assertFalse(successor.result.isCompleted)
        access.deliverActivityResult(successorKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun submittedAbandonmentSettlesWithoutPreparingForegroundAndAllowsFreshConsent(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val submittedKey = key()
        assertNotNull(access.submit(submittedKey, host, false))
        access.onHostInactive(host)
        val replacementHost = Any()
        access.onHostResumed(replacementHost)

        access.abandonSubmittedRequest(submittedKey)
        access.abandonSubmittedRequest(submittedKey)
        access.deliverActivityResult(submittedKey, success())
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertTrue(pending.job.isActive)
        assertNull(access.currentRequest.value)

        val next = request()
        val nextKey = key()
        assertNotNull(access.submit(nextKey, replacementHost, false))
        access.abandonSubmittedRequest(submittedKey)
        access.deliverActivityResult(submittedKey, success())
        assertFalse(access.handleLaunchFailure(submittedKey, IllegalStateException("late launcher failure")))
        scheduler.runCurrent()
        assertEquals(0, pending.preparationThreads.size)
        assertFalse(next.result.isCompleted)
        assertEquals(0, next.preparationThreads.size)
        assertEquals(nextKey, key())

        access.deliverActivityResult(nextKey, success())
        scheduler.runCurrent()
        grant(next)
        assertEquals(1, next.preparationThreads.size)
    }

    @Test
    fun unknownAndUnsubmittedAbandonmentLeaveConsentAvailable(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val pendingKey = key()
        access.abandonSubmittedRequest("unknown")
        access.abandonSubmittedRequest(pendingKey)
        scheduler.runCurrent()
        assertFalse(pending.result.isCompleted)
        assertTrue(access.canSubmit(pendingKey, host))
        assertNotNull(access.submit(pendingKey, host, false))
        access.abandonSubmittedRequest("unknown")
        access.deliverActivityResult(pendingKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun successfulResultBeforeAbandonmentPreservesGrantAndForegroundPreparation(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val submittedKey = key()
        assertNotNull(access.submit(submittedKey, host, false))
        access.deliverActivityResult(submittedKey, success())
        access.abandonSubmittedRequest(submittedKey)
        scheduler.runCurrent()
        assertEquals(1, pending.preparationThreads.size)
        assertTrue(pending.job.isActive)
        assertNull(access.currentRequest.value)
        assertSame(platform.projection, createProjectionOnWorker(grant(pending)))
        access.finishProjectionCreation(pending.attempt)
    }

    @Test
    fun attemptCancellationAroundAbandonmentCannotLeavePendingConsent(): Unit = with(fixture) {
        access.onHostResumed(host)
        for (abandonFirst in listOf(false, true)) {
            val pending = request()
            val submittedKey = key()
            assertNotNull(access.submit(submittedKey, host, false))
            if (abandonFirst) access.abandonSubmittedRequest(submittedKey)
            pending.job.cancel()
            if (!abandonFirst) access.abandonSubmittedRequest(submittedKey)
            access.deliverActivityResult(submittedKey, success())
            assertCancelled(pending)
            assertNull(access.currentRequest.value)
            assertTrue(pending.preparationThreads.isEmpty())
        }
        val next = request()
        val nextKey = key()
        assertNotNull(access.submit(nextKey, host, false))
        access.deliverActivityResult(nextKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(next, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun cancelledChildClearsCorrelationAndLateResultCannotAffectSuccessor(): Unit = with(fixture) {
        access.onHostResumed(host)
        val cancelled = request()
        val oldKey = key()
        assertNotNull(access.submit(oldKey, host, false))
        cancelled.result.cancel()
        assertCancelled(cancelled)
        assertTrue(cancelled.job.isActive)
        assertNull(access.currentRequest.value)
        val successor = request()
        val newKey = key()
        access.deliverActivityResult(oldKey, success())
        assertFalse(access.handleLaunchFailure(oldKey, IllegalStateException("late")))
        assertEquals(newKey, key())
        assertFalse(successor.result.isCompleted)
        assertNotNull(access.submit(newKey, host, false))
        access.deliverActivityResult(newKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(successor, ScreenCaptureAccess.NoGrantReason.Declined)
    }

    @Test
    fun cancellingAttemptAfterSubmissionIgnoresLateSuccessAndAdmitsNextAttempt(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val submittedKey = key()
        assertNotNull(access.submit(submittedKey, host, false))
        pending.job.cancel()
        assertCancelled(pending)
        assertNull(access.currentRequest.value)

        val successor = request()
        val successorKey = key()
        access.deliverActivityResult(submittedKey, success())
        scheduler.runCurrent()
        assertEquals(0, pending.preparationThreads.size)
        assertEquals(successorKey, key())
        assertFalse(successor.result.isCompleted)
        submitAndDeliverOkResult()
        grant(successor)
    }

    @Test
    fun replayedFailuresCannotPrepareOrSettleAnotherRequest(): Unit = with(fixture) {
        access.onHostResumed(host)
        val declined = request()
        val declinedKey = key()
        assertNotNull(access.submit(declinedKey, host, false))
        access.deliverActivityResult(declinedKey, ActivityResult(Activity.RESULT_CANCELED, null))
        scheduler.runCurrent()
        assertReason(declined, ScreenCaptureAccess.NoGrantReason.Declined)
        val rejected = request { false }
        val rejectedKey = key()
        submitAndDeliverOkResult()
        assertReason(rejected, ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        val missing = request()
        val missingKey = key()
        assertNotNull(access.submit(missingKey, host, false))
        access.deliverActivityResult(missingKey, ActivityResult(Activity.RESULT_OK, null))
        scheduler.runCurrent()
        assertFalse(assertFailure<IllegalStateException>(missing) is CancellationException)
        assertEquals(0, missing.preparationThreads.size)
        val premature = request()
        val prematureKey = key()
        access.deliverActivityResult(prematureKey, success())
        scheduler.runCurrent()
        assertFalse(assertFailure<IllegalStateException>(premature) is CancellationException)
        assertEquals(0, premature.preparationThreads.size)

        val successor = request()
        val successorKey = key()
        val settledResults = listOf(
            declinedKey to ActivityResult(Activity.RESULT_CANCELED, null),
            rejectedKey to success(),
            missingKey to ActivityResult(Activity.RESULT_OK, null),
            prematureKey to success(),
        )
        for ((settledKey, settledResult) in settledResults) {
            access.deliverActivityResult(settledKey, settledResult)
            access.deliverActivityResult(settledKey, success())
        }
        scheduler.runCurrent()
        assertEquals(successorKey, key())
        assertTrue(access.canSubmit(successorKey, host))
        assertFalse(successor.result.isCompleted)
        assertEquals(0, declined.preparationThreads.size)
        assertEquals(1, rejected.preparationThreads.size)
        assertEquals(0, missing.preparationThreads.size)
        assertEquals(0, premature.preparationThreads.size)
        assertEquals(0, successor.preparationThreads.size)
        submitAndDeliverOkResult()
        grant(successor)
        assertEquals(1, successor.preparationThreads.size)
    }

    @Test
    fun launcherFailureRequiresMatchingSubmittedKeyAndPreservesCause(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val key = key()
        val cause = IllegalArgumentException("launch failed")
        assertFalse(access.handleLaunchFailure(key, cause))
        assertNotNull(access.submit(key, host, false))
        assertFalse(access.handleLaunchFailure("stale", cause))
        assertTrue(access.handleLaunchFailure(key, cause))
        access.abandonSubmittedRequest(key)
        scheduler.runCurrent()
        val failure = assertFailure<ConsentLaunchException>(pending)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === cause })
        assertFalse(access.handleLaunchFailure(key, cause))
        assertNull(access.currentRequest.value)

        val successor = request()
        access.deliverActivityResult(key, success())
        assertTrue(pending.preparationThreads.isEmpty())
        submitAndDeliverOkResult()
        grant(successor)
    }

    @Test
    fun foregroundFailureReleasesAdmissionAndPreservesCause(): Unit = with(fixture) {
        access.onHostResumed(host)
        val cause = IllegalArgumentException("foreground failed")
        val failed = request { throw cause }
        val failedKey = key()
        submitAndDeliverOkResult()
        val failure = assertFailure<IllegalArgumentException>(failed)
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === cause })
        assertEquals(1, failed.preparationThreads.size)
        assertNull(access.currentRequest.value)
        val next = request()
        access.deliverActivityResult(failedKey, success())
        submitAndDeliverOkResult()
        grant(next)
        assertEquals(1, failed.preparationThreads.size)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun inactiveAttemptCannotOpenConsentAndCancellationDuringPreparationPreventsGrant(): Unit = with(fixture) {
        access.onHostResumed(host)
        // Defensive input: an active caller supplies an unrelated, already-cancelled attempt Job.
        val inactive = Job().also { it.cancel() }
        val rejected = scope.async { access.requestConsent(attempt(), inactive) { error("Must not prepare") } }
        scheduler.runCurrent()
        assertIs<CancellationException>(rejected.getCompletionExceptionOrNull())
        assertNull(access.currentRequest.value)
        lateinit var pending: ConsentAttemptHandle
        var preparationStarted = false
        var overlappingRequest: ConsentAttemptHandle? = null
        pending = request {
            preparationStarted = true
            pending.job.cancel()
            overlappingRequest = request()
            true
        }
        submitAndDeliverOkResult()
        assertTrue(preparationStarted)
        assertCancelled(pending)
        assertReason(checkNotNull(overlappingRequest), ScreenCaptureAccess.NoGrantReason.Busy)
        assertNull(access.currentRequest.value)
        requestGrantedAttempt()
    }

    @Test
    fun cancellingBeforeSubmissionInvalidatesLateSubmitAndAdmitsNextAttempt(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val stale = key()
        pending.job.cancel()
        assertCancelled(pending)
        assertNull(access.submit(stale, host, false))
        val next = request()
        access.declineEducation(stale, host)
        assertFalse(next.result.isCompleted)
        val key = key()
        assertNotNull(access.submit(key, host, false))
        access.declineEducation(key, host)
        access.deliverActivityResult(key, success())
        scheduler.runCurrent()
        grant(next)
    }

    @Test
    fun launcherCancellationCancelsTheRequest(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val key = key()
        assertNotNull(access.submit(key, host, false))
        assertTrue(access.handleLaunchFailure(key, CancellationException("launcher cancelled")))
        assertCancelled(pending)
        assertNull(access.currentRequest.value)
        assertTrue(pending.preparationThreads.isEmpty())
        requestGrantedAttempt()
    }

    @Test
    fun consentIntentFailureLeavesNoPendingRequestAndNextRequestCanSubmit(): Unit = with(fixture) {
        access.onHostResumed(host)
        val failure = IllegalStateException("intent unavailable")
        platform.intentFailure = failure
        val failed = request()
        val observed = assertFailure<IllegalStateException>(failed)
        assertTrue(generateSequence<Throwable>(observed) { it.cause }.any { it === failure })
        assertTrue(failed.preparationThreads.isEmpty())
        assertNull(access.currentRequest.value)
        platform.intentFailure = null
        val next = request()
        submitAndDeliverOkResult()
        grant(next)
    }

    @Test
    fun aSinglePauseRemovesARepeatedlyResumedHost(): Unit = with(fixture) {
        access.onHostResumed(host)
        val first = request()
        val originalKey = key()
        access.onHostResumed(host)
        assertEquals(originalKey, key())
        access.onHostInactive(host)
        scheduler.runCurrent()
        assertReason(first, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
    }

    @Test
    fun selectedHostReadFailureIsTerminalOnlyForItsRequest(): Unit = with(fixture) {
        access.onHostResumed(host)
        val first = request()
        val oldKey = key()
        val failure = IllegalArgumentException("education")
        access.handleEducationReadFailure(oldKey, host, failure)
        scheduler.runCurrent()
        val cause = assertFailure<IllegalArgumentException>(first)
        assertTrue(generateSequence<Throwable>(cause) { it.cause }.any { it === failure })
        assertTrue(first.preparationThreads.isEmpty())
        assertNull(access.currentRequest.value)

        val next = request()
        access.deliverActivityResult(oldKey, success())
        submitAndDeliverOkResult()
        grant(next)
    }

    @Test
    fun dataOnACancelledResultCannotGrantConsent(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val requestKey = key()
        assertNotNull(access.submit(requestKey, host, false))
        access.deliverActivityResult(requestKey, ActivityResult(Activity.RESULT_CANCELED, Intent()))
        scheduler.runCurrent()
        assertReason(pending, ScreenCaptureAccess.NoGrantReason.Declined)
        assertNull(access.currentRequest.value)
        requestGrantedAttempt()
    }

    @Test
    fun cancellingTheWaitingChildBeforeSubmissionKeepsTheAttemptAlive(): Unit = with(fixture) {
        access.onHostResumed(host)
        val pending = request()
        val staleKey = key()
        pending.result.cancel()
        assertCancelled(pending)
        assertTrue(pending.job.isActive)
        assertNull(access.currentRequest.value)
        assertNull(access.submit(staleKey, host, false))
        requestGrantedAttempt()
    }

    @Test
    fun cancellationAfterPreparationWinsBeforeTheWaiterResumes(): Unit = with(fixture) {
        access.onHostResumed(host)
        // A cancelled Deferred can hide a normal return to the child.
        var firstReturned = false
        val first = request(onReturn = { firstReturned = true })
        val firstKey = key()
        assertNotNull(access.submit(firstKey, host, false))
        access.deliverActivityResult(firstKey, success())
        assertEquals(1, first.preparationThreads.size)
        assertTrue(first.result.isActive)
        first.job.cancel()
        assertCancelled(first)
        assertFalse(firstReturned)
        assertNull(access.currentRequest.value)
        var successorReturned = false
        val successor = request(onReturn = { successorReturned = true })
        access.deliverActivityResult(firstKey, success())
        assertNull(access.submit(firstKey, host, false))
        assertTrue(successor.preparationThreads.isEmpty())
        submitAndDeliverOkResult()
        grant(successor)
        assertTrue(successorReturned)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun foregroundReservationIsReleasedBeforeAnInlineCallerRequestsConsentAgain(): Unit = with(fixture) {
        // The fixture resets Main after cancelling its scope, including on assertion failure.
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        access.onHostResumed(host)
        val caller = scope.async(Dispatchers.Main.immediate) {
            val first = coroutineScope { access.requestConsent(attempt(), coroutineContext.job) { true } }
            assertIs<ScreenCaptureAccess.ConsentResult.Granted>(first)
            coroutineScope { access.requestConsent(attempt(), coroutineContext.job) { true } }
        }
        val firstKey = key()
        assertNotNull(access.submit(firstKey, host, false))
        // Deliver outside the coroutine event loop and inspect the successor without advancing the scheduler.
        access.deliverActivityResult(firstKey, success())
        val secondKey = key()
        assertNotEquals(firstKey, secondKey)
        assertTrue(access.canSubmit(secondKey, host))
        assertTrue(caller.isActive)
        assertNotNull(access.submit(secondKey, host, false))
        access.deliverActivityResult(secondKey, success())
        assertIs<ScreenCaptureAccess.ConsentResult.Granted>(caller.getCompleted())
        assertNull(access.currentRequest.value)
    }
}
