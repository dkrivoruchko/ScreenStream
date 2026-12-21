# MJPEG controller

[Maintainer guide](README.md) · [Architecture](../docs/architecture.md) · [Listeners](listeners.md) · [Settings](settings.md) · [Capture](capture.md) · [HTTP server](http.md) · [Testing](testing.md)

[Commands](#capture-availability-and-command-admission) · [Status](#statistics-and-native-state-projection) · [Shutdown](#module-shutdown) · [Verification](#verify-a-change)

[MjpegStreamingModuleController](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt)
coordinates one open instance. When a tap appears to do nothing, compare the action on screen,
the state the loop has processed and the latest state of the attempt or listener.

## Open an instance

[Koin](../src/main/kotlin/io/screenstream/mjpeg/MjpegKoinModule.kt) shares the settings store and
[mode descriptor](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModule.kt) across openings.
Keep the `MJPEG` ID stable. Check priority and notification slot against the other modes when
[registering a mode](../../core/internal/app-integration.md#register-a-mode).

The [Service](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleService.kt) supplies itself
and its exact `ManagerHandle` to a fresh controller with its own HTTP delivery. Keep those references
for reports, foreground changes, notifications and shutdown. Looking up the current Service during
cleanup could stop a replacement.

Check the [manifest](../src/main/AndroidManifest.xml) for the private Service, waiting foreground
(`specialUse`), capture (`mediaProjection` without microphone), network and wake permissions.
Core manages [foreground ownership](../../core/internal/foreground-service.md) and
[notification actions](../../core/internal/notifications.md#notification-actions).
The app supplies [Activity hosts](../../core/internal/app-integration.md#mount-the-activity-hosts)
and analytics. [Session analytics](../src/main/kotlin/io/screenstream/mjpeg/MjpegSessionAnalytics.kt)
observes consent, startup, consumer presence and media stop. Keep admission and cleanup independent of it.

### Serialized work

Construction reads the local network grant. `startModule()` starts the loop only if still admitted.
One unbounded queue carries commands, save notifications, settings and discovery snapshots,
screen-off events, capture and HTTP changes, statistics refreshes and subscription failures.

1. When a heartbeat is due, report status and refresh permission. Check the [loss deadline](listeners.md#network-loss-deadline)
   on every turn.
2. Read HTTP state, evaluate slow viewers, publish UI state and report any status change.
3. Wait for one event, the next heartbeat or the loss deadline. Check admission again before handling the event.

Only the loop [reports progress](../../core/internal/module-lifecycle.md#report-progress-and-failure),
about once per second of uptime even while idle. A separate timer could hide a stall.
HTTP wakes the loop for server changes, consumer presence changes or a new fatal cause. Traffic
samples alone do not wake it. Capture and JPEG statistics enqueue `Refresh` separately.

Keep [JPEG copies and publication decisions](capture.md#publication-generations) off this queue.
The session calls HTTP directly so a blocked turn cannot delay revoking publication.

## Capture availability and command admission

The controller becomes idle once it has applied settings and processed successful cleanup of any
previous attempt, provided shutdown has not begun.
Setup edits are then possible even without a listener. Recheck commands when handling them and
discard rejected commands without replay.

| Action | Controller behavior |
| --- | --- |
| Start | Refresh permission. Require idle state, [settled access saves](#effective-settings-and-saves) and a [ready listener](listeners.md#check-listener-readiness). Register for screen-off events if enabled. |
| Stop from the app or notification | Match the active attempt ID, even during consent or cleanup. Request User Stop, remove the screen-off registration and reconcile immediately. Ignore a stale ID. |
| Retry a listener | Refresh permission and verify the selected address against the latest monitor state. Pass the displayed server UUID to [HTTP delivery](listeners.md#listener-states-and-retries), which rechecks that the server is current and Failed. |

For Start, share the admission gate with shutdown. Recheck admission, create the
[attempt](capture.md#attempt-admission-and-ownership) and register its ID and initial generation
with HTTP. Retain the attempt before launching it, all under that gate, so shutdown cannot miss it.
If the admission check fails or HTTP rejects registration, remove the screen-off registration
and launch nothing.

Treat `CaptureChanged` as a wakeup for the named attempt. Observe the final cleanup result before
ending collection. In `reconcileCapture`, forward the wake preference, read the latest session state
and update the notification unless cleanup has failed. Process startup, Stop and failures before
saving that state as processed. A cleanup failure is terminal as soon as observed, even while a
JPEG callback is still running. Successful cleanup permits deferred settings and a new Start.

## Effective settings and saves

The editors write directly to the store. The controller remembers both the latest observed snapshot
and the values it applied. Enforce the [edit policy](settings.md#edit-policy-and-effective-settings)
independently of the screen. Reapply the latest observation after successful capture cleanup.

1. **Opening.** Before collecting settings, [prepare the PIN](settings.md#pin-generation-and-edits)
   once per opening, even with protection off. Failure closes the instance. Cleanup waits for a write
   that has already started.
2. **First snapshot.** Create one Core address monitor under the admission gate, read the logo on IO
   and [activate HTTP](http.md#activation-and-capture-registration) before handling queued address events.
3. **Later changes.** Update the existing monitor’s filter and the server plan as needed. Apply access,
   web appearance and the inactive image to HTTP. Rejected configuration fails the instance.
   Forward [image changes](capture.md#image-parameters) and refresh automation. PIN visibility affects
   only the UI. Capture can precede the repaint that hides the PIN.

### When a PIN edit blocks Start

Check `accessSaveBlocked` both in `enqueue` and at Start admission. Keep Start blocked until the
[last PIN, policy or protection save](settings.md#save-and-acknowledge) has settled and the controller
has applied a fresh snapshot, including any HTTP update. Listeners can still serve the previous
access settings until then. Drop a tap during the final HTTP update. If queued, it could start
capture after the block clears.

## Screen-off handling

The controller owns the receiver through consent, startup, streaming and suspension.
The attempt owns the [wake lock](capture.md#keep-screen-awake).
With **Stop when the device sleeps** enabled, [AndroidScreenOffObserver](../src/main/kotlin/io/screenstream/mjpeg/screenoff/AndroidScreenOffObserver.kt)
checks `PowerManager.isInteractive` before and after registration. The display can briefly go blank
while the device remains interactive.

| Event | Controller behavior |
| --- | --- |
| Device non-interactive at either check during Start | Reject Start. |
| Registration throws during Start | Reject Start and record a generic error. |
| Option enabled during an attempt | Register now. If already asleep, request System Stop. On registration failure, record a generic error and request Error Stop. |
| Screen-off broadcast | Request System Stop only if the queued attempt ID and registration ID still match and the option remains enabled. Waking does not restart capture. |
| Stop accepted, option disabled or cleanup processed | Remove the registration. |

If registration throws, roll back. Ignore `IllegalArgumentException` from unregistering only if
registration never returned normally. A failed unregister records a generic error, prevents later
registrations and makes final module cleanup fail. During shutdown, `closeAdmission()` rejects new
registrations without waiting for an Android call in progress. Only the platform cleanup branch
calls `close()` under the observer’s lock.

## Statistics and native state projection

[MjpegContent](../src/main/kotlin/io/screenstream/mjpeg/ui/MjpegContent.kt) displays
[controller state](../src/main/kotlin/io/screenstream/mjpeg/ui/UiController.kt) and observes saved
settings separately. Keep section IDs stable across search and pane changes so drafts follow their
section. Use the host’s pane bounds for folded settings and QR dialogs.

| Processed state | Capture button |
| --- | --- |
| Idle | Start, enabled when access saves have settled and a listener is ready |
| Confirmed capture before Stop, or Suspended even before confirmation | Stop for that attempt |
| Busy during discovery with no address rows, including before settings arrive | Disabled Start |
| Other unconfirmed startup, consent or cleanup | Busy |

[Engine startup](../../../capture/engine/docs/usage.md#startup-and-cancellation) can still be pending
when the UI offers Stop for a suspended attempt. Notification Stop and the manager’s streaming flag
require confirmation. A stale heartbeat disables Start and offers **Restart mode** while preserving
a current Stop or busy indicator. Key each press to the action. The countdown changes only the visible
Stop label, rounding seconds up. Keep the spoken label and attempt ID stable.

[Address rows](../src/main/kotlin/io/screenstream/mjpeg/ui/AddressServers.kt) use the effective port.
Read the applied token separately from the server list. A [protected link](../docs/server.md#links-the-app-shares)
requires a permitted Listening row, a portable URL and that token. IPv6 link-local never reaches a row.
Site-local IPv6 cannot produce a portable link. Mark clipboard copies sensitive. Opening a listening
address directly uses its plain URL.

### Rates and history

1. Each [attempt](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureSession.kt) computes FPS from
   the JPEG publication delta over elapsed time between JPEG samples. The first sample, a decreasing
   count or a nonpositive interval gives no rate. An unchanged count gives zero. Engine-only updates
   preserve the baseline. Show FPS only while Active. Sampling failure and cleanup clear it.
2. Use saturating sums for Engine input drops, stale JPEG frames and encoding failures. One input can
   contribute two reasons if discard also fails. Use `callbackFailureCount` for delivery errors.
   Subtracting callbacks from publications cannot measure skipped delivery.
3. [MjpegStatistics](../src/main/kotlin/io/screenstream/mjpeg/MjpegStatistics.kt) compares
   [completed payload totals](http.md#client-history-and-statistics) for aggregate traffic and each
   client ID. Ignore repeated or nonpositive timestamps without advancing the baseline. Missing prior
   samples, falling counts and nonpositive intervals give no rate.
4. Replace the current second’s point when FPS or traffic changes. Keep up to 60 points younger than
   60 seconds and leave gaps for missed seconds. Stop preserves HTTP totals, baseline and history.

### Slow-viewer warnings

Require enabled warnings, confirmed streaming and Active status. At the start of each eligible period
or capture generation, record elapsed realtime. Accept only HTTP samples newer than that time and the
last accepted sample. This excludes stale [slow-reader flags](jpeg-delivery.md#slow-reader-observations).

All slow clients share one episode. A fresh sample without a slow client ends it. Warn at most once
per episode. A new episode can outlast the 30-second cooldown since the previous attempt in this
instance. On Main, recheck shutdown, streaming, Active and generation. Suppression consumes nothing.
Attempting the Toast consumes the episode and starts the cooldown from just before the call, even if
display fails.

### Error recovery

- **Capture failure.** Show specific guidance only when idle with a usable listener.
  `ScreenCaptureProblem.InvalidRequest` during startup points to **Capture area**, **Crop** and
  **Image size**. Otherwise suggest another Start. A second consecutive generic startup failure
  offers **Restart mode** once idle. A receiver failure offers restart with a generic error.
- **New attempt.** Hide the failure present at admission while keeping its
  [notification episode](../../core/internal/notifications.md#error-presentation) active.
  Denied or cancelled consent restores that failure after successful cleanup without advancing the
  streak. Confirmed startup clears only the earlier failure, even if Stop precedes the first streaming
  report. Preserve a newer failure from the same turn.
- **Delayed Stop.** Keep the first accepted Stop timestamp across repeated requests. At the first
  check at least three elapsed seconds later, pending cleanup replaces ordinary errors with
  “Still stopping the stream…” and offers **Restart mode**. The capture button stays busy. Read
  the latest session state so completion suppresses the warning even before reconciliation.
  Successful cleanup restores any retained failure. A required cleanup failure is terminal.

### Reports to the manager

Report `isStreaming` from confirmed, processed capture state, `hasConsumer` from [active rows](http.md#client-rows)
including grace, and the attempt ID until successful cleanup is processed. A retained failure or
delayed Stop produces `Status.Error`. The app presents unresponsive and unavailable states.
Core handles generic error notifications.

Failed capture cleanup, fatal HTTP, unexpected monitor closure, failed input subscriptions and loop
exceptions end the instance. Release locks needed by shutdown before reporting terminal failure.
Core can synchronously request shutdown on that thread. Loss of admission alone needs no failure
report. Every loop exit requests shutdown. The UI keeps its last published state.

## Module shutdown

Call `requestModuleShutdown()` before `awaitCleanup()`. Awaiting the lazy result also starts cleanup
and could otherwise leave admission open. Shutdown works before startup and during a blocked turn.

1. Every call closes consent reuse and rejects new screen-off registrations. The first caller marks
   shutdown and closes the event queue. Later callers return.
2. Close foreground admission on the original Service. Read the retained attempt under the admission
   gate, then request Shutdown Stop outside the gate.
3. Close HTTP admission and request cancellation. Cancel the controller scope and start independent
   cleanup. Attempt each shutdown action even if an earlier one throws.

Guard [consent reuse](capture.md#stop-and-capture-cleanup) separately. A component failure closes reuse
before its event enters the queue. Before saving an eligible grant, check the reuse gate, manager
admission, HTTP health and that discovery is still open.

### Cleanup ordering

Run the following branches concurrently and join the controller job, including the loop,
subscriptions, capture coroutine and any opening PIN write already in progress.

1. **HTTP.** Await [terminal cleanup](http.md#terminal-cleanup) of listeners, requests and runtime.
2. **Discovery.** Read the monitor under the admission gate and await its closure if created,
   including during a race with shutdown.
3. **Platform.** Close the screen-off observer and unregister any remaining receiver. Await the last
   admitted attempt’s cleanup, even if its result is already known. If no attempt was admitted,
   treat capture cleanup as successful.
   Then call `stopAndAwaitDestruction()` on the original Service even after a failed capture cleanup.

A stuck attempt delays the Service stop and the shared result. HTTP and discovery can still finish.
All branches must succeed. A cancelled waiter leaves cleanup running.
[Core’s wait](../../core/internal/module-lifecycle.md#close-and-replace-an-instance) can expire while
cleanup continues.

On [Service destruction](../../core/internal/foreground-service.md#handle-service-destruction), Core
clears foreground ownership before the optional `onServiceDestroyed()` hook. It then reports terminal failure
and requests shutdown of the hosted controller. Unexpected destruction can fail a live instance.
The manager ignores the report once shutdown has begun.

## Verify a change

Choose [local tests](testing.md#run-local-tests) by the class declared in each file. Check
[the packaged app](testing.md#check-the-packaged-app-in-a-browser) separately for Android integration.

| Check | Expected result |
| --- | --- |
| [Open two controllers](../src/test/kotlin/io/screenstream/mjpeg/MjpegKoinModuleTest.kt) | They share settings, use separate HTTP deliveries and stop only their own Services. |
| [Hold a PIN update in HTTP](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerSettingsTest.kt) | A stale Start opens no consent prompt and never replays. |
| [Withdraw an address before Retry](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt) | A queued command cannot retry a withdrawn address or a replacement server. See [listener checks](listeners.md#verify-a-change). |
| [Change Stop during a press](../src/test/kotlin/io/screenstream/mjpeg/ui/MjpegContentTest.kt) | A countdown tick keeps the press. A replacement attempt cancels it. |
| [Fail to unregister](../src/test/kotlin/io/screenstream/mjpeg/screenoff/AndroidScreenOffObserverTest.kt) | The observer refuses further registrations and reports failed cleanup. |
| [Delay Stop or fail media cleanup](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerCaptureTest.kt) | The warning appears at three seconds. A known cleanup failure closes admission without waiting for JPEG cleanup. |
| [Hold an admitted operation across shutdown](../src/test/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleControllerTest.kt) | Cleanup waits for an entered PIN write and original Service destruction even when another branch finishes first. |
