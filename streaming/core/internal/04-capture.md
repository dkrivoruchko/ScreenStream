# Consent and projection ownership

[Maintainer guide](README.md) · [Capture contract](../docs/screen-capture.md) · [Foreground preparation](02-service.md#reserve-and-release-capture-foreground)

[ScreenCaptureAccessImpl](../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccessImpl.kt) serializes admission across the process. When a caller gets `Busy`, look for a pending request, a waiter reserved for grant preparation or a projection creation guard. An outstanding unused grant alone leaves admission open.

## Select a host

The most recently resumed host owns an unsubmitted request by reference. Changing the selected host ends that request. Submission keeps the request key and removes the launch intent before notifying the observer. Only the submitting launcher or its restored successor with the Activity’s own registry can abandon it on finishing. Other loss can leave it pending until cancellation.

Trace an [unsubmitted request](../docs/screen-capture.md#host-and-request-ownership) across two hosts. Resume A, then B. If B pauses, the current request ends with `HostUnavailable`. A can submit the next request. Removing A while B is selected leaves B’s request intact. Compare tokens by reference even when they compare equal.

The [Activity host](../src/main/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHost.kt) reads the saved education flag only while eligible to submit. Check the request key, selected host, submission state and whether both the waiter and attempt are still active after a suspended read. An eligible read failure reaches the caller before launch. A late failure cannot settle a successor.

Accepting education starts a [separate settings edit](01-manager.md#save-the-choice-and-education). Consent can still be declined. An admitted [education save](../src/test/kotlin/io/screenstream/core/compose/ScreenCaptureConsentHostTest.kt) survives disposal, while a pending or failed save or a read returning defaults can show education again.

## Submit once

The coordinator commits submission under its lock. It invokes the [observer](../src/main/kotlin/io/screenstream/core/capture/ConsentRequestObserver.kt) synchronously on Main outside the lock, then checks cancellation and request identity before returning the launch intent. Observer exceptions, including a thrown cancellation exception, are isolated. Cancelling the actual attempt can still prevent launch. The observer’s `educationAccepted` flag is true only for an acceptance during this request.

Core’s request key scopes the launcher composition and identifies results for the coordinator. Compose saves its own registry key, and the host saves whether this launcher submitted the request. After recreation the restored launcher can receive a pending result without another education read or launch. A finishing Activity with a different result registry cannot settle the request by disposal. Losing the Activity before the launcher mounts can leave the request pending. There is no timeout.

1. Ignore stale keys. A matching result before submission or a success without data fails the request. A non-success after submission declines consent.
2. On success with data, reserve the waiter before removing the pending request. Copy the result intent and prepare foreground synchronously on Main, even while the Activity is paused. This reservation prevents a reentrant request or acquisition. Clear only that waiter’s reservation before resuming it.
3. A matching launch failure can produce `ConsentLaunchException`. Cancellation propagates separately. A synchronous result or cancellation can settle first, leaving a later ordinary launcher exception unable to change the outcome.

Cancellation can also win after successful foreground preparation. The attempt still owns [rollback](../docs/module-contract-and-manager.md#stop-or-roll-back-an-attempt) even if the caller never receives a grant.

## Guard projection creation

Follow a [grant](../src/main/kotlin/io/screenstream/core/capture/ScreenCaptureAccess.kt) past completion of the child that requested consent. Its lifetime depends on the attempt’s Job. A later request can change which attempt may save consent while the earlier unused grant remains usable.

On the worker, check the issuing coordinator, active attempt, single use and admission before consuming the grant. A busy rejection leaves the grant unused. Successful admission consumes it and installs the creation guard before entering the platform call.

A projection can return after cancellation. The caller must retain it immediately and remains responsible until [media handoff](../docs/screen-capture.md#projection-creation-and-handoff). If handoff fails, stop the projection before finishing rollback. A null result or thrown acquisition also leaves the guard held.

The creation call’s `finally` marks acquisition complete. Until then, even a matching `finishProjectionCreation` has no effect. After that point a matching call releases the guard. The caller must delay that call until handoff or rollback is complete.

## Reuse and retry

On API 24–33 the current implementation can retain a saved consent result across a mode change or Exit while the process survives. Callers must be prepared for a fresh prompt and must not rely on future versions retaining the result across either transition.

Taking saved consent clears the process slot and reserves preparation before notifying the observer. Installing a fresh pending request also replaces the latest eligible attempt. Failed intent construction leaves the previous eligibility intact. Only the latest attempt’s consumed grant can refill the slot once. An eligible retry keeps the same input and creation guard.

On API 24–33 the saved result bypasses host selection. The reservation spans the observer and preparation. Rejection or cancellation after taking the result leaves the slot empty. Cancellation of the attempt’s Job alone does not prevent saving. Core depends on the caller to check [cleanup and invalidation](../docs/screen-capture.md#reuse-and-invalidation), including during [Service destruction](02-service.md#handle-service-destruction). On API 34+ the slot stays empty.

The opt-in retry applies to a `SecurityException` below API 34. Sample elapsed realtime at the start of creation. The inclusive window is 0–1500 ms after successful preparation. Check the attempt before and after waiting 100 ms of uptime. The second call uses the original consent input. Its failure propagates without another retry or an automatic prompt.
