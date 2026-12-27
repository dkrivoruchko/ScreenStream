package io.screenstream.core.capture

import android.media.projection.MediaProjection
import androidx.annotation.WorkerThread
import io.screenstream.core.module.StreamingModule
import kotlinx.coroutines.Job

/**
 * Coordinates screen capture consent and [MediaProjection] creation across the process. All state, including
 * saved consent, is process-local.
 *
 * Core admits one consent request or projection creation at a time. [requestConsent] can issue a one-use
 * [Grant]. [createProjection] consumes it on admission and holds a guard through media handoff or rollback.
 *
 * You own the returned projection until the media owner accepts responsibility for its lifetime and release.
 * Call [finishProjectionCreation] after handoff or rollback. After a normal stop, you may call
 * [saveConsentForReuse] if its conditions are met.
 */
public interface ScreenCaptureAccess {
    /**
     * Requests consent for [attempt]. Core switches to Main and runs [prepareForeground] before issuing a grant.
     *
     * Call from a coroutine under [attemptJob], the [Job] that owns the attempt. An unused grant survives
     * completion of the requesting child and remains valid while [attemptJob] is active.
     *
     * On API 24–33, Core takes consent saved by [saveConsentForReuse] without a host. This consumes the saved
     * consent even if startup later fails. Fresh consent requires a selected, resumed
     * [ScreenCaptureConsentHost][io.screenstream.core.compose.ScreenCaptureConsentHost] to handle any education
     * and launch Android's dialog. Once submitted, the request keeps its result association across host changes
     * and Activity recreation within the same process. If the host disappears without a result, the request can
     * remain pending until cancellation.
     *
     * After consent, [prepareForeground] runs synchronously on Main even if the Activity is paused. Recheck the
     * attempt, module admission and permissions. Return true only after the capture foreground call succeeds.
     * Cancellation can still prevent grant delivery. The attempt must clean up any foreground preparation even
     * if it receives no grant.
     *
     * Returns a [ConsentResult] for normal outcomes. Cancellation and technical failures throw. Cancelling ends
     * the wait. An open Android dialog can still return a late result, which Core ignores.
     *
     * If reading the saved education flag throws an ordinary exception while the fresh request is eligible, the
     * request fails with that exception before launch. See [ConsentLaunchException] for launcher failures. A
     * matching result before submission or a successful result without data causes [IllegalStateException].
     */
    public suspend fun requestConsent(
        attempt: StreamingModule.CaptureAttemptId,
        attemptJob: Job,
        prepareForeground: () -> Boolean,
    ): ConsentResult

    /** Normal outcome of [ScreenCaptureAccess.requestConsent]. Cancellation and technical failures throw. */
    public sealed interface ConsentResult {
        /** Consent and foreground preparation succeeded. Pass [grant] to [ScreenCaptureAccess.createProjection]. */
        public data class Granted(public val grant: Grant) : ConsentResult

        /** [reason] explains why the request ended without a grant, including after Android approval. */
        public data class NotGranted(public val reason: NoGrantReason) : ConsentResult
    }

    public enum class NoGrantReason {
        /**
         * Another request is pending, Core is notifying the saved-consent observer or preparing capture
         * foreground, or a projection creation guard is still held. Retry with a later request.
         */
        Busy,

        /**
         * Fresh consent had no resumed host, the selected host changed before submission, or the
         * [consent host][io.screenstream.core.compose.ScreenCaptureConsentHost] ended the submitted request
         * as its Activity finished.
         */
        HostUnavailable,

        /** Capture education was dismissed or cancelled before Android submission. */
        EducationDeclined,

        /** Android returned a non-success consent result. */
        Declined,

        /** `prepareForeground` returned false. */
        ForegroundRejected,
    }

    /**
     * Creates a projection from [grant] and blocks the calling worker thread.
     *
     * Core rejects a foreign grant with [IllegalStateException]. It then checks that the attempt is active,
     * throwing `CancellationException` otherwise. A consumed grant, pending consent, saved-consent
     * notification, foreground preparation or an existing creation guard causes [IllegalStateException].
     *
     * On admission, Core consumes the grant and holds the guard until [finishProjectionCreation], even if
     * Android throws or returns null. A null result causes [IllegalStateException].
     *
     * Store the projection for cleanup on the worker before switching dispatchers, suspending or doing work
     * that can fail. You own it even if cancellation occurred during the platform call. If startup fails or
     * is cancelled before the media owner accepts it, stop the projection before calling [finishProjectionCreation].
     *
     * Below API 34, [retryAfterRecentForegroundPreparation] allows one retry after a [SecurityException].
     * Creation must begin 0–1500 ms inclusive after `prepareForeground` succeeds, measured in elapsed realtime.
     * Core checks that the attempt is active before and after waiting 100 ms of uptime.
     */
    @WorkerThread
    public fun createProjection(grant: Grant, retryAfterRecentForegroundPreparation: Boolean = false): MediaProjection

    /**
     * Releases the creation guard for [attempt]. Wait for [createProjection] to return or throw. Call this
     * after handoff or after the rollback attempt ends, even if stopping the projection failed. Releasing the
     * guard does not confirm media cleanup.
     *
     * Repeated calls are harmless. Core ignores calls for other attempts and calls made while creation is
     * still running.
     */
    public fun finishProjectionCreation(attempt: StreamingModule.CaptureAttemptId)

    /**
     * On API 24–33, Core can keep one consent result from [grant] in memory for the next admitted attempt.
     * It can currently survive a mode switch or Exit in the same process. Callers must be ready for a fresh
     * prompt. Core always requires fresh consent on API 34+.
     *
     * Call only after successful startup, a requested stop and confirmed media cleanup. Failure, timeout,
     * revocation or an unconfirmed stop rules out reuse. Core relies on the caller to verify these conditions.
     * The attempt's Job may already be cancelled.
     *
     * Core accepts each consumed grant at most once and only if it issued the grant for the most recently
     * admitted attempt. Admission occurs when Core installs a fresh pending request or takes saved consent.
     */
    public fun saveConsentForReuse(grant: Grant)

    /** Opaque, one-use consent for one attempt, valid only with the coordinator that issued it. */
    public interface Grant
}

/**
 * [ScreenCaptureAccess.requestConsent] reports this exception when the host fails to launch Android's
 * screen capture dialog.
 *
 * Core wraps the launcher's failure as [cause] only for a matching, submitted request that is still active.
 * Cancellation propagates separately. Callers can distinguish launch failures from
 * [ScreenCaptureAccess.ConsentResult.NotGranted] and other startup failures.
 */
public class ConsentLaunchException(cause: Throwable) : RuntimeException("Could not launch screen capture consent", cause)
