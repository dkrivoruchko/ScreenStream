# Implement a streaming module

A [StreamingModule](../src/main/kotlin/io/screenstream/core/module/StreamingModule.kt) describes a mode. Its Service hosts a controller for one opening. The controller owns the mode’s work, UI, resources and cleanup. The [app](../README.md#integrate-core-into-the-app) selects modes and places their UI.

## Register a mode

Give every registered mode a distinct priority. The manager lists higher values first and uses the first mode as its fallback. Equal priorities make registration fail, so the default never depends on registration order.

The manager validates the catalog at construction and exposes an unmodifiable snapshot through `modules`. Register at least one mode. Keep every descriptor property constant after registration.

1. Provide a nonblank unique `Id` and a `Description` with the mode icon and localized chooser and detail resources.
2. Supply a concrete [StreamingModuleService](../src/main/kotlin/io/screenstream/core/module/StreamingModuleService.kt) class. In the merged app manifest declare it in the manager’s process with `android:exported="false"`. Declare `specialUse` and `mediaProjection`, adding `microphone` when used. Include the Service’s `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property, `FOREGROUND_SERVICE` and the [applicable type permissions](https://developer.android.com/develop/background-work/services/fgs/service-types).
3. Choose a stable `ForegroundSlot(id)` with a positive ID distinct from the manager’s 1000. Modes sharing a Service component must share its slot ID. Different components require different IDs. [Reserve error IDs](notifications.md#reserve-channels-and-ids) separately.

## Identities and lifetimes

| Identity | Allocate it for |
| --- | --- |
| `StreamingModule.Id` | A registered mode across openings |
| `InstanceId` | One opening, including a restart of the same mode |
| `CaptureAttemptId` | One accepted Start in an instance |

The manager creates the instance identity before Service delivery. Its `Controller.ManagerHandle` stays bound to that instance and its validated foreground slot through cleanup. Instance equality includes the mode ID and launch UUID. Attempt equality includes the instance ID and a fresh attempt UUID.

Only one instance can accept new work at a time. Older instances may still need to release resources. Use each instance’s original handle and Service for its entire lifetime.

## Start the controller

Core uses `Context.startService`. An admitted Service requests waiting foreground before calling `createController` on Main. Return an inert controller with the handle’s instance ID. Start work only in `startModule` and recheck admission before acquiring resources. Shutdown can arrive first.

The Service is unbound and returns `START_NOT_STICKY`. Stale and duplicate deliveries cannot install another controller. An unowned Service requests a conditional stop so a newer pending start can still reach it. A new instance delivered to a component still hosting the previous controller fails. The previous controller keeps its Service.

Preserve reference equality on the controller. The manager installs it before calling `startModule` on Main. Return promptly. A controller returned after shutdown can receive a shutdown request without ever starting.

A null or throwing Service dispatch fails startup without waiting for status. Waiting foreground, controller creation, identity validation and startup can also fail. The app can lose launch eligibility between a UI action and Service delivery. The manager uses generic text if no status has been applied when Main processes the failure or if the message resource is null. See [host retry](../README.md#switch-or-restart-a-module).

## Report progress and failure

Each `isAdmitted()` check describes only that instant. Once it returns `false`, admission never reopens for this instance. The first status must pass the manager’s Main check within three seconds inclusive of the elapsed-realtime sample before Service dispatch. Queueing alone is insufficient. Call `reportStatus` with nondecreasing uptime after completed control work. Aim for one heartbeat per second while progressing, even when idle. A heartbeat older than three seconds of uptime yields `Unresponsive` at the next check, even on the first status. Fresh progress can restore `Running`.

Give each accepted Start a fresh attempt ID and retain it through cleanup, even after streaming stops. Consumer presence is independent. Before combining reports the manager drops streaming without an attempt and any report carrying another instance’s attempt. Neither refreshes the heartbeat. This protects pending valid progress without ending a stream for one bad report. A stale Stop can remain visible until recovery.

Use [Android clocks](https://developer.android.com/reference/android/os/SystemClock) consistently. Elapsed realtime includes deep sleep. Uptime pauses during deep sleep.

| Check | Sample and boundary |
| --- | --- |
| First status | Main checks elapsed realtime at or before dispatch sample + 3 s. |
| Heartbeat | Stale when the reported uptime is more than 3 s behind current uptime. |
| [Cleanup wait](#close-and-replace-an-instance) | Ends at the observed outcome or when elapsed realtime reaches the shutdown sample + 3 s. |

Among pending reports the greatest heartbeat timestamp wins, with the last report winning ties. The manager ignores reports older than the last applied heartbeat. Send each complete `Status` from the control loop. A separate timer that keeps reporting while the loop stalls would mask unresponsiveness.

Use `Status.Error` for a current operation error that leaves the mode usable. Even a null message indicates an error. Call `reportTerminalFailure` for a terminal failure. **Release locks needed by shutdown before reporting.** The call can synchronously reenter `requestModuleShutdown` on the reporting thread.

A pending status can still apply before a terminal failure and make its message resource eligible. It cannot restore admission. New reports after closure are ignored. Queued reports from an instance displaced by Exit or replacement cannot change the published state.

## Route stream commands

Start streaming from the module’s own controls. The manager has no external Start command. It forwards Stop and recovery only to the current admitted instance in Running or Unresponsive outside a transition. Stop is forwarded synchronously on Main and can precede the matching status. Recovery is checked when dispatched asynchronously on Main. Recheck admission and validate the attempt or current error token in the controller so delayed commands cannot affect later work.

The manager’s `requestStreamStop` returns without waiting for processing or release. `fromNotification` identifies a [notification Stop](notifications.md#notification-actions). Call `requestRecovery` from any thread with the instance ID and error token. The default controller ignores recovery. An implementation that supports it should recover in place.

Controller command handlers must accept calls from any thread and return promptly. The manager catches an `Exception` from a handler. That exception by itself leaves manager state and subsequent routing intact.

## Manage capture foreground

The Service keeps one [foreground notification](notifications.md#foreground-presentation) in the component’s slot. The controller serializes foreground work for the attempt.

1. **Waiting.** The initial request includes Exit. Through API 33 the Service requests untyped foreground and proceeds on normal return, which alone cannot confirm foreground status. From API 34 it verifies exactly `specialUse` before controller creation.
2. **After consent.** In [foreground preparation](screen-capture.md#handle-the-result), recheck the attempt, admission and permissions on Main. Call `enterCaptureForeground(attempt, requiresMicrophoneType)` before projection acquisition. Capture uses untyped foreground through API 28, `mediaProjection` from API 29 and adds `microphone` from API 30 when required. A successful call verifies the exact mask from API 29. A runtime grant alone cannot ensure promotion. Android also applies [while-in-use restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) to microphone access.
3. **After confirmation.** Call `updateCaptureNotification(attempt, showStopAction = true)`. To restore Exit during attempt cleanup, pass `false`. The Service skips posting if either instance or foreground admission has closed. Either update changes content only. Keep the capture types until [release](#stop-or-roll-back-an-attempt).

Entry returns `false` for a missing handle, wrong instance or closed admission. After those checks, any existing owner makes even a repeated entry throw. The Service reserves the attempt before building Exit. Loss of ownership or admission during construction prevents promotion. Construction can throw with ownership still reserved. Arrange rollback even if the attempt receives no grant.

Content updates check the owner, admission and requested change before building and again before posting. A build already in progress can still fail after closure. A failed update build propagates and can be retried while eligible. A failed promotion, type verification or content post closes foreground admission, reports terminal failure and requests shutdown of any attached controller. The manager catches initial waiting promotion failures during controller setup. Capture entry, content update and waiting restoration propagate failures to their callers. A Service timeout closes admission and requests the Service’s own stop before reporting failure and requesting shutdown.

## Stop or roll back an attempt

To keep the instance open, call `leaveCaptureForeground` only after successful media cleanup or rollback and before another Start. If required cleanup fails, capture termination is unconfirmed. Block consent reuse and another attempt, report terminal failure, skip release to waiting foreground and continue independent cleanup. During shutdown call `closeForegroundAdmission`, then `stopAndAwaitDestruction` on the original Service after capture cleanup. Destruction clears any remaining presentation ownership.

An ordinary stream Stop leaves the instance open and starts no manager cleanup deadline. An [eligible consent save](screen-capture.md#reuse-and-invalidation) requires independent confirmation from the media owner.

Release runs on Main even if the caller is cancelled. It starts only for the owning attempt with both instance and foreground admission open. After building Exit, the Service rechecks eligibility and restores waiting foreground. It verifies `NONE` on API 29–33 and `specialUse` on API 34+. Android can also report `NONE` outside foreground.

Once release starts, it clears that attempt’s ownership even if restoration fails. An Exit build failure propagates and triggers terminal failure if the same owner is still admitted. A new owner installed during the build keeps its presentation. Closing foreground admission permanently blocks further promotions and posts while leaving the current Android foreground state unchanged.

## Close and replace an instance

To keep a stalled controller from blocking replacement or Exit indefinitely, the manager sets one cleanup deadline per instance. It starts when the first accepted shutdown request or failure revokes admission and lasts three seconds of elapsed realtime. The manager preserves an earlier failure and ignores failure reports once shutdown begins. Later transitions reuse the original deadline. The wait ends on any observed cleanup outcome or expiry. Expiry alone leaves resource release unconfirmed. Scheduling can delay detection of expiry. Cleanup can continue after Closed or alongside the next instance.

Implement `requestModuleShutdown` as a prompt, idempotent operation that can start cleanup independently of a stalled control loop. The manager and Service can both call it, even before startup. Keep cleanup alive after Service destruction or replacement.

A thrown shutdown request alone leaves the wait active. The manager can finish waiting when `awaitCleanup()` returns either value or throws. Cancelling a waiter abandons only its wait. Return `true` only when every required step is confirmed, including the [Service stop](#handle-service-destruction). Each resource owner defines what its confirmation establishes.

## Handle Service destruction

Destruction ends foreground ownership before the optional `onServiceDestroyed` hook. Core then reports terminal failure and requests shutdown of the original controller even if the hook throws. The manager ignores the failure once instance shutdown has begun. Stopping the Service alone can still fail a live instance, even with a positive stop receipt. The controller still owns cleanup.

The hook runs on Main and must return promptly. See the [RTSP consent rule](screen-capture.md#reuse-and-invalidation). Even inside the hook, attempts to promote again, update content or release foreground have no effect.

Call `stopAndAwaitDestruction()` once on the original Service after capture cleanup settles. It closes foreground admission synchronously. Core attempts the stop on Main even if the caller is cancelled. It skips that attempt only when destruction has already completed. Waiting for destruction is cancellable and has no timeout. Cancellation propagates even when the result is available.

A `true` receipt requires a normal `stopSelf()` return and destruction that observed the cleanup stop request without a Service timeout. The hook has finished by then, even if it threw. If `stopSelf()` throws, the call still waits for destruction and returns `false` unless cancelled. The receipt establishes neither why the Service was destroyed nor whether media cleanup succeeded.
