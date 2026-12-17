package io.screenstream.core.capture

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Looper
import androidx.activity.result.ActivityResult
import io.screenstream.core.CoreKoinTestRule
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ProjectionManagerShadow::class])
internal class ConsentReuseTest {
    @get:Rule(order = Int.MIN_VALUE)
    val koin = CoreKoinTestRule()

    @get:Rule
    val fixture = CaptureTestFixture()

    @Test
    @Config(sdk = [24, 33])
    fun aDifferentModeTakesSavedConsentOnMainWithoutAHost() {
        fixture.checkCrossModeReuse(keepHost = false)
    }

    @Test
    @Config(sdk = [24, 33])
    fun aDifferentModeTakesSavedConsentOnMainEvenWithAResumedHost() {
        fixture.checkCrossModeReuse(keepHost = true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun CaptureTestFixture.checkCrossModeReuse(keepHost: Boolean) {
        access.onHostResumed(host)
        val original = requestGrantedAttempt("legacy")
        val saved = consumeGrantAndFinishCreation(original)
        original.job.cancel()
        access.saveConsentForReuse(saved)
        access.saveConsentForReuse(saved)
        if (!keepHost) access.onHostInactive(host)

        val next = attempt("other")
        val job = Job(scope.coroutineContext[Job])
        var preparationThread: Thread? = null
        val order = mutableListOf<String>()
        observer.onSavedConsentTaken = { order.add("taken") }
        val worker = projectionWorker.asCoroutineDispatcher()
        val result = CoroutineScope(job + worker).async {
            check(Thread.currentThread() !== Looper.getMainLooper().thread)
            access.requestConsent(next, job) {
                order.add("prepared")
                preparationThread = Thread.currentThread()
                true
            }
        }
        // FIFO on one worker places this checkpoint after the request has switched to Main.
        projectionWorker.submit {}.get(5, TimeUnit.SECONDS)
        scheduler.runCurrent()
        projectionWorker.submit {}.get(5, TimeUnit.SECONDS)
        val reused = assertIs<ScreenCaptureAccess.ConsentResult.Granted>(result.getCompleted())
        assertSame(Looper.getMainLooper().thread, preparationThread)
        assertEquals(listOf("taken", "prepared"), order)
        assertEquals(
            listOf(
                RecordingConsentObserver.Event(original.attempt, educationAccepted = false),
                RecordingConsentObserver.Event(next, educationAccepted = null),
            ),
            observer.events,
        )
        assertEquals(1, platform.intentRequests)
        assertNull(access.currentRequest.value)
        access.saveConsentForReuse(saved)
        if (keepHost) access.onHostInactive(host)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        val nextProjection = Shadow.newInstanceOf(MediaProjection::class.java)
        platform.acquire = { nextProjection }
        assertSame(nextProjection, createProjectionOnWorker(reused.grant))
        access.finishProjectionCreation(next)
        assertEquals(listOf("legacy", "legacy"), platform.consentMarkers)
    }

    @Test
    @Config(sdk = [33, 34])
    fun reuseRequiresAConsumedGrantFromTheLatestAttemptAndApiBelow34(): Unit = with(fixture) {
        access.onHostResumed(host)
        val original = request()
        submitAndDeliverOkResult()
        val originalEvents = listOf(RecordingConsentObserver.Event(original.attempt, false))
        assertEquals(originalEvents, observer.events)
        val oldGrant = grant(original)
        access.saveConsentForReuse(oldGrant)
        access.onHostInactive(host)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertEquals(originalEvents, observer.events)
        access.onHostResumed(host)
        val newer = request()
        submitAndDeliverOkResult()
        val submissionEvents = originalEvents + RecordingConsentObserver.Event(newer.attempt, false)
        assertEquals(submissionEvents, observer.events)
        createProjectionOnWorker(oldGrant)
        access.finishProjectionCreation(original.attempt)
        access.saveConsentForReuse(oldGrant)
        access.onHostInactive(host)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertEquals(submissionEvents, observer.events)
        createProjectionOnWorker(grant(newer))
        access.finishProjectionCreation(newer.attempt)
        access.saveConsentForReuse(grant(newer))
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            assertEquals(submissionEvents, observer.events)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
            assertEquals(submissionEvents, observer.events)
            access.onHostResumed(host)
            val fresh = request()
            assertEquals(submissionEvents, observer.events)
            val freshKey = key()
            assertFalse(fresh.result.isCompleted)
            assertTrue(access.canSubmit(freshKey, host))
            assertNotNull(access.submit(freshKey, host, false))
            val freshSubmissionEvents = submissionEvents + RecordingConsentObserver.Event(fresh.attempt, false)
            assertEquals(freshSubmissionEvents, observer.events)
            access.deliverActivityResult(freshKey, ActivityResult(Activity.RESULT_CANCELED, null))
            scheduler.runCurrent()
            assertReason(fresh, ScreenCaptureAccess.NoGrantReason.Declined)
            assertEquals(freshSubmissionEvents, observer.events)
        } else {
            val saved = request()
            grant(saved)
            assertEquals(submissionEvents + RecordingConsentObserver.Event(saved.attempt, null), observer.events)
        }
    }

    @Test
    @Config(sdk = [33])
    fun foregroundRejectionConsumesSavedConsentAndNewCoordinatorStartsFresh(): Unit = with(fixture) {
        access.onHostResumed(host)
        access.saveConsentForReuse(consumeGrantAndFinishCreation(requestGrantedAttempt()))
        val replacement = coordinator()
        assertReason(request(coordinator = replacement), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        access.onHostInactive(host)
        assertReason(request { false }, ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
    }

    @Test
    @Config(sdk = [33])
    fun reusedConsentCanBeSavedAgainAfterTheNextConfirmedStop(): Unit = with(fixture) {
        access.onHostResumed(host)
        val original = requestGrantedAttempt("original")
        // Each save represents the caller confirming a normal stop and completed cleanup.
        access.saveConsentForReuse(consumeGrantAndFinishCreation(original))
        val firstReuse = requestWithoutHost()
        val firstProjection = Shadow.newInstanceOf(MediaProjection::class.java)
        platform.acquire = { firstProjection }
        access.saveConsentForReuse(consumeGrantAndFinishCreation(firstReuse, firstProjection))
        val secondReuse = request()
        val secondProjection = Shadow.newInstanceOf(MediaProjection::class.java)
        platform.acquire = { secondProjection }
        consumeGrantAndFinishCreation(secondReuse, secondProjection)

        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        assertEquals(1, platform.intentRequests)
        assertEquals(listOf("original", "original", "original"), platform.consentMarkers)
        assertEquals(
            listOf(
                RecordingConsentObserver.Event(original.attempt, false),
                RecordingConsentObserver.Event(firstReuse.attempt, null),
                RecordingConsentObserver.Event(secondReuse.attempt, null),
            ),
            observer.events,
        )
    }

    @Test
    @Config(sdk = [33])
    fun failedFreshIntentDoesNotSupersedeTheLastAdmittedAttemptForReuse(): Unit = with(fixture) {
        access.onHostResumed(host)
        val originalGrant = consumeGrantAndFinishCreation(requestGrantedAttempt("original"))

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

    @Test
    @Config(sdk = [33])
    fun takingSavedConsentAndPreparingForegroundBlockUseOfAnOlderGrant(): Unit = with(fixture) {
        access.onHostResumed(host)
        val older = requestGrantedAttempt("older")
        access.saveConsentForReuse(consumeGrantAndFinishCreation(requestGrantedAttempt("source")))
        val contenders = mutableListOf<ConsentAttemptHandle>()
        val failures = mutableListOf<Throwable?>()
        fun contend() {
            contenders.add(request())
            failures.add(runCatching { createProjectionOnWorker(grant(older)) }.exceptionOrNull())
        }
        observer.onSavedConsentTaken = ::contend
        val preparing = request {
            assertNull(access.currentRequest.value)
            contend()
            false
        }
        assertReason(preparing, ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        assertEquals(2, contenders.size)
        contenders.forEach { assertReason(it, ScreenCaptureAccess.NoGrantReason.Busy) }
        assertEquals(2, failures.size)
        failures.forEach { assertFalse(assertIs<IllegalStateException>(it) is CancellationException) }
        assertEquals(1, platform.projectionRequests)
        assertEquals(2, platform.intentRequests)
        consumeGrantAndFinishCreation(older)
        assertEquals(listOf("source", "older"), platform.consentMarkers)
        requestGrantedAttempt()
    }

    @Test
    @Config(sdk = [33])
    fun observerExceptionsCannotUndoSubmissionOrSavedConsentReuse(): Unit = with(fixture) {
        access.onHostResumed(host)
        for (failure in listOf(IllegalStateException("observer"), CancellationException("observer cancellation"))) {
            observer.events.clear()
            observer.onSubmitted = { throw failure }
            observer.onSavedConsentTaken = { throw failure }
            val original = requestGrantedAttempt()
            assertTrue(original.job.isActive)
            access.saveConsentForReuse(consumeGrantAndFinishCreation(original))
            access.onHostInactive(host)
            val saved = request()
            assertTrue(saved.job.isActive)
            grant(saved)
            assertEquals(1, saved.preparationThreads.size)
            assertNull(access.currentRequest.value)
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
            assertEquals(
                listOf(RecordingConsentObserver.Event(original.attempt, false), RecordingConsentObserver.Event(saved.attempt, null)),
                observer.events,
            )
            access.onHostResumed(host)
            requestGrantedAttempt()
        }
    }

    @Test
    @Config(sdk = [33])
    fun observerReentrantCancellationCannotLaunchOrRetainConsumedSavedConsent(): Unit = with(fixture) {
        access.onHostResumed(host)
        val cancelled = request()
        observer.onSubmitted = { cancelled.job.cancel() }
        assertNull(access.submit(key(), host, true))
        assertCancelled(cancelled)
        assertTrue(cancelled.preparationThreads.isEmpty())
        assertNull(access.currentRequest.value)
        assertEquals(RecordingConsentObserver.Event(cancelled.attempt, true), observer.events.single())

        observer.onSubmitted = {}
        access.saveConsentForReuse(consumeGrantAndFinishCreation(requestGrantedAttempt()))
        access.onHostInactive(host)
        val savedJob = Job(scope.coroutineContext[Job])
        observer.onSavedConsentTaken = { savedJob.cancel() }
        val cancelledSaved = request(job = savedJob)
        assertCancelled(cancelledSaved)
        assertEquals(RecordingConsentObserver.Event(cancelledSaved.attempt, null), observer.events.last())
        assertTrue(cancelledSaved.preparationThreads.isEmpty())
        assertNull(access.currentRequest.value)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        access.onHostResumed(host)
        requestGrantedAttempt()
    }

    @Test
    fun submissionObserverCanCancelAndReplaceTheOriginalRequest() {
        fixture.checkSubmissionReplacement(cancelAttempt = true)
    }

    @Test
    fun submissionObserverCanCancelOnlyTheWaitingChildAndReplaceTheRequest() {
        fixture.checkSubmissionReplacement(cancelAttempt = false)
    }

    private fun CaptureTestFixture.checkSubmissionReplacement(cancelAttempt: Boolean) {
        access.onHostResumed(host)
        val older = requestGrantedAttempt()
        val olderGrant = grant(older)
        observer.events.clear()
        val first = request()
        val firstKey = key()
        var repeated: Intent? = null
        lateinit var contender: ConsentAttemptHandle
        lateinit var next: ConsentAttemptHandle
        lateinit var nextKey: String
        var acquisitionFailure: Throwable? = null
        observer.onSubmitted = {
            // A worker cannot re-enter a lock held by the observer's thread.
            acquisitionFailure = runCatching { createProjectionOnWorker(olderGrant) }.exceptionOrNull()
            repeated = access.submit(firstKey, host, false)
            contender = request()
            if (cancelAttempt) first.job.cancel() else first.result.cancel()
            next = request()
            nextKey = key()
        }
        assertNull(access.submit(firstKey, host, true))
        assertCancelled(first)
        assertEquals(!cancelAttempt, first.job.isActive)
        assertEquals(RecordingConsentObserver.Event(first.attempt, true), observer.events.single())
        assertNull(repeated)
        assertFalse(assertIs<IllegalStateException>(acquisitionFailure) is CancellationException)
        assertEquals(0, platform.projectionRequests)
        assertReason(contender, ScreenCaptureAccess.NoGrantReason.Busy)
        assertTrue(first.preparationThreads.isEmpty())
        assertEquals(nextKey, key())
        assertTrue(access.canSubmit(nextKey, host))
        observer.onSubmitted = {}
        access.deliverActivityResult(firstKey, success())
        submitAndDeliverOkResult()
        grant(next)
        consumeGrantAndFinishCreation(older)
    }

    @Test
    @Config(sdk = [33])
    fun foreignSaveCannotExploitAnEqualAttemptId(): Unit = with(fixture) {
        access.onHostResumed(host)
        val first = requestGrantedAttempt("foreign")
        val foreign = consumeGrantAndFinishCreation(first)
        access = coordinator()
        access.onHostResumed(host)
        val own = request(attempt = first.attempt.copy())
        submitAndDeliverOkResult("own")
        val eligible = consumeGrantAndFinishCreation(own)
        access.onHostInactive(host)
        access.saveConsentForReuse(object : ScreenCaptureAccess.Grant {})
        access.saveConsentForReuse(foreign)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        access.saveConsentForReuse(eligible)
        consumeGrantAndFinishCreation(request())
        assertEquals(listOf("foreign", "own", "own"), platform.consentMarkers)
    }

    @Test
    @Config(sdk = [33])
    fun rejectedCompetitorsPreserveSaveEligibility(): Unit = with(fixture) {
        access.onHostResumed(host)
        val original = requestGrantedAttempt()
        val eligible = grant(original)
        createProjectionOnWorker(eligible)
        assertReason(request(), ScreenCaptureAccess.NoGrantReason.Busy)
        access.finishProjectionCreation(original.attempt)
        assertReason(requestWithoutHost(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        access.saveConsentForReuse(eligible)
        access.onHostResumed(host)
        val reused = request()
        grant(reused)
        assertEquals(1, platform.intentRequests)
        assertEquals(RecordingConsentObserver.Event(reused.attempt, null), observer.events.last())
        requestGrantedAttempt()
    }

    @Test
    @Config(sdk = [33])
    fun admissionAloneSupersedesAnEarlierSaveCandidate(): Unit = with(fixture) {
        for (cancel in listOf(true, false)) {
            access.onHostResumed(host)
            val original = requestGrantedAttempt()
            val previous = consumeGrantAndFinishCreation(original)
            val successor = if (cancel) {
                StreamingModule.CaptureAttemptId(original.attempt.instanceId)
            } else {
                // Defensive input: the same attempt UUID under a different module instance.
                original.attempt.copy(instanceId = attempt().instanceId)
            }
            val admitted = request(attempt = successor)
            if (cancel) {
                admitted.job.cancel()
                assertCancelled(admitted)
            } else {
                access.declineEducation(key(), host)
                scheduler.runCurrent()
                assertReason(admitted, ScreenCaptureAccess.NoGrantReason.EducationDeclined)
            }
            access.saveConsentForReuse(previous)
            assertReason(requestWithoutHost(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        }
    }

    @Test
    @Config(sdk = [33])
    fun failedOrCancelledPreparationStillSpendsSavedConsent(): Unit = with(fixture) {
        for (cancel in listOf(false, true)) {
            access.onHostResumed(host)
            access.saveConsentForReuse(consumeGrantAndFinishCreation(requestGrantedAttempt()))
            access.onHostInactive(host)
            val owner = Job(scope.coroutineContext[Job])
            val failure = IllegalArgumentException("preparation")
            val saved = request(job = owner) {
                if (!cancel) throw failure
                owner.cancel()
                true
            }
            assertEquals(1, saved.preparationThreads.size)
            if (cancel) assertCancelled(saved) else {
                val cause = assertFailure<IllegalArgumentException>(saved)
                assertTrue(generateSequence<Throwable>(cause) { it.cause }.any { it === failure })
            }
            assertReason(request(), ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        }
    }
}
