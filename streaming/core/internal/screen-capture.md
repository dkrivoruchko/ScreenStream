# Screen capture consent and projection ownership

[Maintainer guide](README.md) · [Foreground preparation](foreground-service.md#reserve-and-release-capture-foreground) · [Packaged checks](testing.md#interactive-checks-in-the-packaged-app)

[ScreenCaptureAccess](../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt) coordinates consent and projection creation across the process. The [controller](module-lifecycle.md#route-stream-commands) owns each capture attempt. The mode’s media component takes over the projection only when it accepts the handoff.

## Request consent

1. Allocate a fresh `CaptureAttemptId` for the accepted Start and a `Job` that owns the attempt. Check [runtime permissions](runtime-permissions.md#check-before-acting) separately.
2. From a coroutine under that job, call `requestConsent(attempt, attemptJob, prepareForeground)`. Core switches to Main. It can take [saved consent](#reuse-and-invalidation) without UI. Fresh consent needs the [Activity host](#host-and-request-ownership).
3. Both paths run the same foreground preparation before issuing a one-use grant. Keep rollback available from the start. Cancellation can prevent grant delivery even after successful promotion.

Core admits one consent request or projection creation at a time. An unused grant can survive completion of the requesting child while the owning job is active. Holding a grant alone does not reserve the coordinator. A later request can change which attempt may save consent while the earlier unused grant remains usable.

## Host and request ownership

[Mount ScreenCaptureConsentHost](app-integration.md#mount-the-activity-hosts) once at each Activity root. The most recently resumed host handles fresh consent. If it leaves, another resumed host can handle the next request.

1. **Before submission**, changing the selected host ends the request. If education is required, accepting it starts a save independently of Android’s decision. A pending or failed save, or settings restored to defaults, can cause education to appear again. An ordinary read exception for a still-eligible request reaches the caller before launch.
2. **At submission**, Core records the request before attempting launch. The launcher or its restored successor can receive the matching result across pause and recreation in the same process. A restored submission needs no new education read or launch.
3. **After submission**, losing the Activity can leave the request pending indefinitely. With the Activity’s own result registry, disposing the submitting launcher or its restored successor while that Activity is finishing ends the request. A different registry disables this check.

For example, if the Activity is recreated after launch and finishes before its new host mounts, no launcher may observe the finish. Core has no timeout and never relaunches that dialog. Cancelling the attempt ends the wait. The Android dialog can remain visible and a late result is ignored.

### Trace host selection

The [coordinator](../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccessImpl.kt) compares host tokens by reference even when they compare equal.
Resume A, then B. If B pauses before submission, the request ends with `HostUnavailable`. A can submit the next request. Removing A while B is selected leaves B’s request intact.

The [host](../src/main/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHost.kt) reads the education flag only while eligible to submit. After a suspended read, it rechecks the request key, selected host, submission state and whether the waiter and attempt are active.
A late read failure cannot settle a successor. An admitted [education save](module-lifecycle.md#save-the-choice-and-education) [survives host disposal](../src/test/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHostTest.kt).

### Submit once

1. Under the coordinator lock, commit submission, retain the request key and remove the launch intent from the pending state. Notify the [observer](#consent-observations) synchronously on Main outside the lock. Check cancellation and identity again before returning the intent.
2. The request key scopes the launcher composition and identifies results. Compose saves its own registry key. The host saves whether this launcher submitted. [Test restored results](../src/test/kotlin/io/screenstream/core/compose/ScreenCaptureConsentLauncherTest.kt) through the registry and ignore stale request keys.
3. On success with data, reserve the waiter before removing the pending request. Copy the intent and prepare foreground. The reservation blocks reentrant requests and acquisition. Clear only that waiter’s reservation before resuming it.

## Handle the result

After consent, `prepareForeground` runs synchronously on Main even if the Activity is paused. Recheck the attempt, instance admission and permissions. Return `true` only after the Service [enters capture foreground](foreground-service.md#reserve-and-release-capture-foreground). A `Granted` result supplies the grant for projection creation.

For `NotGranted`, use the reason to choose the next action.

| Reason | What happened |
| --- | --- |
| `Busy` | Another request, saved-consent observation, foreground preparation or creation guard blocks admission. Try later. |
| `HostUnavailable` | No resumed host was available, selection changed before submission or the finishing check ended the request. |
| `EducationDeclined` | The user cancelled or dismissed education. |
| `Declined` | Android returned a non-success result. |
| `ForegroundRejected` | The callback returned false after consent. |

Let cancellation propagate and handle technical failures separately. An ordinary launch failure for a matching active submission becomes `ConsentLaunchException` with the original cause. A late ordinary launcher failure leaves an earlier result or cancellation in effect. A matching result before submission or success without data raises `IllegalStateException`. Intent creation and foreground preparation can also throw. [Roll back](foreground-service.md#stop-or-roll-back-an-attempt) any reserved foreground ownership.

## Projection creation and handoff

Call `createProjection(grant)` on a worker thread. It blocks. A foreign grant raises `IllegalStateException`. Core then checks the attempt and throws `CancellationException` if it is inactive. A consumed grant or a busy coordinator raises `IllegalStateException`. A busy rejection leaves an unused grant intact. Admission consumes the grant and holds a creation guard, even if Android throws or returns null. A null result raises `IllegalStateException`.

1. **Store the returned projection for cleanup on the worker immediately**, before suspending or doing anything else that could fail. Cancellation can discard a [`withContext` result](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/with-context.html) during dispatch back to the caller.
2. Pass the projection to the media owner. If startup fails or is cancelled before acceptance, stop it yourself. Once accepted, only the media owner controls its operation and release.
3. After creation returns or throws and handoff or rollback is complete, call `finishProjectionCreation(attempt)` even on failure. A call during acquisition or for a different attempt leaves the guard held. Repeating the matching finish is harmless. The guard covers the transfer, and capture can continue after it ends.

The media owner registers a [projection callback](https://developer.android.com/media/grow/media-projection) before creating the virtual display, handles system stop and releases display, surface and other capture resources. If a library takes ownership, follow its handoff and shutdown contract. Avoid acquiring a second projection from a standalone setup example.

### Guard projection creation

The coordinator installs the guard before the platform call. Its `finally` block marks acquisition complete but leaves the guard in place.
A projection can return after cancellation. In the [creation tests](../src/test/kotlin/io/screenstream/core/capture/ProjectionCreationTest.kt), hold the platform call, cancel the attempt and try an early finish.
Check that the caller still receives the projection for cleanup and a successor remains blocked until the matching finish.

## Reuse and invalidation

To reduce repeated prompts, Core can keep one consent result in process memory on API 24–33. In the current implementation, a saved result can survive a mode change or Exit if the process stays alive. Be prepared for a fresh consent prompt. Do not rely on future versions retaining the result across either event.

Offer the latest admitted attempt’s consumed grant once, only after successful startup, a requested stop and confirmed media cleanup. Failure, timeout, revocation or an unconfirmed stop rules out reuse. The caller verifies eligibility. The next admitted attempt takes the result without a host and consumes it even if startup fails. It still needs foreground preparation and its own projection. API 34+ always requires fresh consent.

Call `saveConsentForReuse(grant)` only when eligible. The attempt job may already be cancelled. A newer attempt supersedes the previous save opportunity when Core installs a fresh pending request or takes a saved result. Failure before admission leaves that opportunity intact.

Taking a saved result clears the slot and reserves preparation before notifying the observer. The reservation covers both observation and preparation. Rejection or cancellation after taking the result leaves the slot empty. Check [reuse across modes](../src/test/kotlin/io/screenstream/core/capture/ConsentReuseTest.kt) without a resumed host.

RTSP must invalidate reuse in the [Service destruction hook](foreground-service.md#handle-service-destruction) before shutdown can save consent from the interrupted attempt.

### Retry after foreground preparation

On API 24–33 RTSP and WebRTC may enable `retryAfterRecentForegroundPreparation` for one retry with the same input after `SecurityException` if creation began 0–1500 ms inclusive after successful foreground preparation in elapsed realtime. Core checks the attempt before and after waiting 100 ms of uptime. It never automatically launches a fresh prompt on failure.

The retry is disabled by default. It repeats acquisition inside the same creation guard. A second failure propagates.

[Android’s guidance](https://developer.android.com/media/grow/media-projection#user_consent) calls for consent per session. [Android 14 enforcement for apps targeting API 34+](https://developer.android.com/about/versions/14/behavior-changes-14#media-projection-consent) covers repeated use of the result and repeated display creation on a projection. Core’s legacy policy offers no guarantee that Android will accept a saved result.

## Consent observations

Supply a [ConsentRequestObserver](../src/main/kotlin/io/screenstream/core/capture/ConsentRequestObserver.kt) that returns promptly on Main.

1. `savedConsentTaken` reports consumption before foreground preparation.
2. `systemConsentSubmitted` reports the decision to launch. Its `educationAccepted` flag refers only to acceptance during this request. Skipping previously completed education leaves it false.

Core ignores observer failures, including cancellation exceptions. Cancellation of the attempt itself can still prevent launch or preparation. Neither observation confirms a grant or capture startup.
