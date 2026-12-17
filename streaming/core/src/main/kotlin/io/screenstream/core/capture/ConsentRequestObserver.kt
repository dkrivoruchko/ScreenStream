package io.screenstream.core.capture

import androidx.annotation.MainThread
import io.screenstream.core.module.StreamingModule

/**
 * Core calls this app-supplied observer when it takes saved consent or commits to requesting consent from Android.
 *
 * Return promptly. Calls run synchronously on Main outside coordinator locks, before further cancellation
 * checks. Core logs and ignores callback failures, including cancellation. Neither event guarantees a dialog
 * launch, a grant, or capture startup.
 */
public interface ConsentRequestObserver {
    /** Saved consent was taken for [attempt], before foreground preparation or grant delivery. */
    @MainThread
    public fun savedConsentTaken(attempt: StreamingModule.CaptureAttemptId)

    /**
     * Core has committed [attempt]'s request to Android's consent flow. Cancellation can still prevent launch.
     * [educationAccepted] is true only when the user accepted the education prompt during this request.
     * Skipping a previously completed prompt leaves it false.
     */
    @MainThread
    public fun systemConsentSubmitted(attempt: StreamingModule.CaptureAttemptId, educationAccepted: Boolean)
}
