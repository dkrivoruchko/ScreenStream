package io.screenstream.core.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.result.ActivityResult
import androidx.annotation.MainThread
import io.screenstream.core.module.StreamingModule
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

/** Matches consent results to pending requests and guards projection creation through handoff or rollback. */
@Singleton(binds = [ScreenCaptureAccess::class])
internal class ScreenCaptureAccessImpl(
    context: Context,
    private val requestObserver: ConsentRequestObserver,
) : ScreenCaptureAccess, KoinComponent {
    private val log: Logger by inject { parametersOf(this) }

    /**
     * Submission clears [launchIntent] but retains [key] so a restored host can receive the result
     * without relaunching.
     */
    internal class ConsentRequestState(val key: String, val launchIntent: Intent?) {
        val submitted: Boolean get() = launchIntent == null
    }

    private class ConsentGrant(
        val owner: Any,
        val attempt: StreamingModule.CaptureAttemptId,
        val attemptJob: Job,
        val consentResultIntent: Intent,
    ) : ScreenCaptureAccess.Grant {
        var consumed: Boolean = false
        var foregroundPreparedAtElapsedMillis: Long? = null
    }

    private class PendingConsent(
        val attempt: StreamingModule.CaptureAttemptId,
        val attemptJob: Job,
        val waiter: CancellableContinuation<ScreenCaptureAccess.ConsentResult>,
        var request: ConsentRequestState,
        val prepareForeground: () -> Boolean,
    )

    private class ProjectionCreationGuard(val attempt: StreamingModule.CaptureAttemptId) {
        var isCreatingProjection: Boolean = true
    }

    private val projectionManager = checkNotNull(context.applicationContext.getSystemService(MediaProjectionManager::class.java))
    private val gate = Any()
    private val mutableRequest = MutableStateFlow<ConsentRequestState?>(null)
    internal val currentRequest: StateFlow<ConsentRequestState?> = mutableRequest.asStateFlow()

    // Under gate, track hosts by identity. The last token belongs to the most recently resumed active host.
    private val resumedHostTokens = mutableListOf<Any>()
    private val selectedHostToken: Any? get() = resumedHostTokens.lastOrNull()
    private var pendingConsent: PendingConsent? = null

    // Keep admission closed while reporting saved consent or preparing capture foreground.
    // Only this waiter can clear the reservation.
    private var grantPreparationWaiter: CancellableContinuation<ScreenCaptureAccess.ConsentResult>? = null
    private var creationGuard: ProjectionCreationGuard? = null
    private val isBusy: Boolean get() = pendingConsent != null || grantPreparationWaiter != null || creationGuard != null
    private val supportsConsentReuse: Boolean get() = Build.VERSION.SDK_INT in Build.VERSION_CODES.N..Build.VERSION_CODES.TIRAMISU
    private var savedConsentIntent: Intent? = null

    // A new consent request supersedes the previous save opportunity on admission, even if no grant follows.
    private var latestAdmittedAttemptId: StreamingModule.CaptureAttemptId? = null

    override suspend fun requestConsent(
        attempt: StreamingModule.CaptureAttemptId,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult = withContext(Dispatchers.Main.immediate) {
        attemptJob.ensureActive()
        awaitConsent(attempt, attemptJob, prepareForeground)
    }

    @MainThread
    private suspend fun awaitConsent(
        attempt: StreamingModule.CaptureAttemptId,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult = suspendCancellableCoroutine { waiter ->
        waiter.invokeOnCancellation {
            val cancelledAfterSubmission = synchronized(gate) {
                if (pendingConsent?.waiter !== waiter) return@synchronized false
                removePending()?.request?.submitted == true
            }
            if (cancelledAfterSubmission) {
                log.i(
                    "ScreenCaptureAccess",
                    "Screen capture consent cancelled after submission: attemptId=${attempt.uuid}",
                    Throwable("Screen capture consent cancelled after submission"),
                )
            }
        }
        var grantFromSavedConsent: ConsentGrant? = null
        val immediate: Result<ScreenCaptureAccess.ConsentResult>? = synchronized(gate) {
            if (!waiter.isActive || !attemptJob.isActive) {
                return@synchronized Result.failure(CancellationException("Capture attempt is no longer active"))
            }
            if (isBusy) {
                return@synchronized Result.success(ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.Busy))
            }

            val saved = savedConsentIntent?.takeIf { supportsConsentReuse }
            if (saved != null) {
                grantFromSavedConsent = ConsentGrant(gate, attempt, attemptJob, saved)
                savedConsentIntent = null
                latestAdmittedAttemptId = attempt
                grantPreparationWaiter = waiter
                return@synchronized null
            }
            if (selectedHostToken == null) {
                return@synchronized Result.success(ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.HostUnavailable))
            }

            try {
                val request = ConsentRequestState(Uuid.random().toString(), projectionManager.createScreenCaptureIntent())
                if (!waiter.isActive || !attemptJob.isActive) {
                    return@synchronized Result.failure(CancellationException("Capture attempt is no longer active"))
                }
                pendingConsent = PendingConsent(attempt, attemptJob, waiter, request, prepareForeground)
                latestAdmittedAttemptId = attempt
                mutableRequest.value = request
                null
            } catch (cause: Throwable) {
                Result.failure(cause)
            }
        }
        val grant = grantFromSavedConsent
        if (grant != null) {
            completeConsent(waiter) {
                // Notify the observer before checking cancellation so every use of saved consent is reported.
                notifyObserver { requestObserver.savedConsentTaken(attempt) }
                runCatching { prepareGrant(grant, waiter, prepareForeground) }
            }
        } else if (immediate != null) {
            waiter.resumeWith(immediate)
        }
    }

    override fun createProjection(grant: ScreenCaptureAccess.Grant, retryAfterRecentForegroundPreparation: Boolean): MediaProjection {
        val consentGrant = grant as? ConsentGrant ?: error("Invalid screen capture consent")
        val guard = synchronized(gate) {
            check(consentGrant.owner === gate) { "Consent belongs to another coordinator" }
            consentGrant.attemptJob.ensureActive()
            check(!consentGrant.consumed) { "Consent has already been consumed" }
            check(!isBusy) { "Another capture acquisition is still pending" }
            consentGrant.consumed = true
            ProjectionCreationGuard(consentGrant.attempt).also { creationGuard = it }
        }
        val millisSinceForegroundPreparation = consentGrant.foregroundPreparedAtElapsedMillis?.let { SystemClock.elapsedRealtime() - it }
        return try {
            val projection = try {
                projectionManager.getMediaProjection(Activity.RESULT_OK, consentGrant.consentResultIntent)
            } catch (cause: SecurityException) {
                if (!retryAfterRecentForegroundPreparation || Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                    millisSinceForegroundPreparation == null ||
                    millisSinceForegroundPreparation !in 0L..PROJECTION_ACQUIRE_RETRY_WINDOW_MILLIS
                ) {
                    log.w(
                        "ScreenCaptureAccess",
                        "Projection acquisition denied: attemptId=${consentGrant.attempt.uuid}, foregroundToAcquireMs=${millisSinceForegroundPreparation ?: "none"}",
                    )
                    throw cause
                }
                consentGrant.attemptJob.ensureActive()
                SystemClock.sleep(PROJECTION_ACQUIRE_RETRY_DELAY_MILLIS)
                consentGrant.attemptJob.ensureActive()
                projectionManager.getMediaProjection(Activity.RESULT_OK, consentGrant.consentResultIntent)
            }
            // Return the projection even after cancellation so the caller can release it.
            checkNotNull(projection)
        } finally {
            synchronized(gate) { guard.isCreatingProjection = false }
        }
    }

    override fun finishProjectionCreation(attempt: StreamingModule.CaptureAttemptId) {
        synchronized(gate) {
            val guard = creationGuard ?: return
            if (guard.attempt == attempt && !guard.isCreatingProjection) creationGuard = null
        }
    }

    override fun saveConsentForReuse(grant: ScreenCaptureAccess.Grant) {
        val consentGrant = grant as? ConsentGrant ?: return
        synchronized(gate) {
            if (consentGrant.owner !== gate) return
            if (latestAdmittedAttemptId != consentGrant.attempt || !consentGrant.consumed) return
            latestAdmittedAttemptId = null
            if (supportsConsentReuse) {
                savedConsentIntent = consentGrant.consentResultIntent
            }
        }
    }

    @MainThread
    internal fun onHostResumed(hostToken: Any) {
        updateHost(hostToken, resumed = true)
    }

    @MainThread
    internal fun onHostInactive(hostToken: Any) {
        updateHost(hostToken, resumed = false)
    }

    /** A change of selected host ends only a request still awaiting submission. */
    private fun updateHost(hostToken: Any, resumed: Boolean) {
        val abandoned = synchronized(gate) {
            val previous = selectedHostToken
            resumedHostTokens.removeAll { it === hostToken }
            if (resumed) resumedHostTokens.add(hostToken)
            if (previous !== selectedHostToken && pendingConsent?.request?.submitted == false) removePending() else null
        }
        abandoned?.let { completeWithoutGrant(it, ScreenCaptureAccess.NoGrantReason.HostUnavailable) }
    }

    @MainThread
    internal fun canSubmit(requestKey: String, hostToken: Any): Boolean = synchronized(gate) {
        if (selectedHostToken !== hostToken) return@synchronized false
        val pending = pendingConsent ?: return@synchronized false
        pending.request.key == requestKey && !pending.request.submitted && pending.waiter.isActive && pending.attemptJob.isActive
    }

    @MainThread
    internal fun declineEducation(requestKey: String, hostToken: Any) {
        val declined = synchronized(gate) {
            if (!canSubmit(requestKey, hostToken)) return
            removePending()
        }
        declined?.let { completeWithoutGrant(it, ScreenCaptureAccess.NoGrantReason.EducationDeclined) }
    }

    @MainThread
    internal fun handleEducationReadFailure(requestKey: String, hostToken: Any, cause: Exception) {
        val failed = synchronized(gate) {
            if (!canSubmit(requestKey, hostToken)) return
            removePending()
        } ?: return
        failed.waiter.resumeWith(
            runCatching {
                failed.attemptJob.ensureActive()
                throw cause
            },
        )
    }

    /**
     * Mark the pending request submitted before notifying the observer to prevent a second submission. The
     * observer can cancel the request and start another one. Recheck the original request before publishing
     * its submitted state to [currentRequest]. Launch only the returned intent, if any.
     */
    @MainThread
    internal fun submit(requestKey: String, hostToken: Any, educationAccepted: Boolean): Intent? {
        val pending: PendingConsent
        val intent: Intent
        synchronized(gate) {
            if (!canSubmit(requestKey, hostToken)) return null
            pending = checkNotNull(pendingConsent)
            intent = checkNotNull(pending.request.launchIntent)
            pending.request = ConsentRequestState(requestKey, null)
        }
        notifyObserver { requestObserver.systemConsentSubmitted(pending.attempt, educationAccepted) }
        return try {
            pending.attemptJob.ensureActive()
            synchronized(gate) {
                if (pendingConsent !== pending || !pending.waiter.isActive) return@synchronized null
                mutableRequest.value = pending.request
                intent
            }
        } catch (cause: Throwable) {
            synchronized(gate) {
                if (pendingConsent !== pending) return null
                removePending()
            }
            pending.waiter.resumeWith(Result.failure(cause))
            null
        }
    }

    /** Ends the matching submitted request when a finishing Activity disposes its original or restored launcher. */
    @MainThread
    internal fun abandonSubmittedRequest(requestKey: String) {
        val abandoned = removeSubmittedRequest(requestKey) ?: return
        completeWithoutGrant(abandoned, ScreenCaptureAccess.NoGrantReason.HostUnavailable)
        log.w("ScreenCaptureAccess", "Submitted consent abandoned because its Activity is finishing")
    }

    /**
     * Ignores stale keys. A matching result must follow submission. For a successful result with data on an
     * active request, prepare capture foreground even while the Activity is paused.
     */
    @MainThread
    internal fun deliverActivityResult(requestKey: String, result: ActivityResult) {
        val consentIntent = result.data
        val pending = synchronized(gate) {
            val matched = pendingConsent ?: return
            if (matched.request.key != requestKey) return
            if (matched.request.submitted && result.resultCode == Activity.RESULT_OK && consentIntent != null) {
                grantPreparationWaiter = matched.waiter
            }
            removePending()
            matched
        }
        completeConsent(pending.waiter) {
            runCatching {
                pending.attemptJob.ensureActive()
                if (!pending.waiter.isActive) throw CancellationException("Consent request is no longer active")
                check(pending.request.submitted) { "Consent result arrived before submission" }
                if (result.resultCode != Activity.RESULT_OK) {
                    ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.Declined)
                } else {
                    val copiedConsentIntent = Intent(checkNotNull(consentIntent) { "Screen consent returned no result data" })
                    val grant = ConsentGrant(gate, pending.attempt, pending.attemptJob, copiedConsentIntent)
                    prepareGrant(grant, pending.waiter, pending.prepareForeground)
                }
            }
        }
    }

    private inline fun completeConsent(
        waiter: CancellableContinuation<ScreenCaptureAccess.ConsentResult>,
        outcome: () -> Result<ScreenCaptureAccess.ConsentResult>,
    ) {
        val result = try {
            outcome()
        } finally {
            synchronized(gate) {
                if (grantPreparationWaiter === waiter) grantPreparationWaiter = null
            }
        }
        waiter.resumeWith(result)
    }

    /**
     * Returns true if Core claimed the matching submitted request for this failure.
     * Otherwise the host handles [cause].
     */
    @MainThread
    internal fun handleLaunchFailure(requestKey: String, cause: Throwable): Boolean {
        val failed = removeSubmittedRequest(requestKey) ?: return false
        val outcome = runCatching<ScreenCaptureAccess.ConsentResult> {
            failed.attemptJob.ensureActive()
            if (!failed.waiter.isActive) throw CancellationException("Consent request is no longer active")
            if (cause is CancellationException) throw cause
            val failure = ConsentLaunchException(cause)
            log.w("ScreenCaptureAccess", "Screen capture consent launcher failed: attempt=${failed.attempt}, request=$requestKey", failure)
            throw failure
        }
        failed.waiter.resumeWith(outcome)
        return true
    }

    private fun prepareGrant(
        grant: ConsentGrant,
        waiter: CancellableContinuation<ScreenCaptureAccess.ConsentResult>,
        prepareForeground: () -> Boolean,
    ): ScreenCaptureAccess.ConsentResult {
        grant.attemptJob.ensureActive()
        if (!waiter.isActive) throw CancellationException("Consent request is no longer active")
        if (!prepareForeground()) return ScreenCaptureAccess.ConsentResult.NotGranted(ScreenCaptureAccess.NoGrantReason.ForegroundRejected)
        grant.foregroundPreparedAtElapsedMillis = SystemClock.elapsedRealtime()
        return ScreenCaptureAccess.ConsentResult.Granted(grant)
    }

    private fun completeWithoutGrant(pending: PendingConsent, reason: ScreenCaptureAccess.NoGrantReason) {
        pending.waiter.resumeWith(
            runCatching {
                pending.attemptJob.ensureActive()
                if (!pending.waiter.isActive) throw CancellationException("Consent request is no longer active")
                ScreenCaptureAccess.ConsentResult.NotGranted(reason)
            },
        )
    }

    private inline fun notifyObserver(callback: () -> Unit) {
        try {
            callback()
        } catch (cause: Throwable) {
            log.e("ScreenCaptureAccess", "Consent observer failed", cause)
        }
    }

    private fun removeSubmittedRequest(requestKey: String): PendingConsent? = synchronized(gate) {
        val pending = pendingConsent ?: return@synchronized null
        if (pending.request.key != requestKey || !pending.request.submitted) return@synchronized null
        removePending()
    }

    /** Call under [gate] to detach the request before resuming its caller or accepting another request. */
    private fun removePending(): PendingConsent? = pendingConsent.also {
        pendingConsent = null
        mutableRequest.value = null
    }

    private companion object {
        const val PROJECTION_ACQUIRE_RETRY_DELAY_MILLIS = 100L
        const val PROJECTION_ACQUIRE_RETRY_WINDOW_MILLIS = 1500L
    }
}
