# VNC capture

[Maintainer guide](README.md) · [Architecture](../docs/architecture.md) · [Controller](controller.md) · [Settings](settings.md) · [VNC server](rfb.md) · [Core capture](../../core/internal/screen-capture.md) · [Testing](testing.md)

[Ownership](#transfer-ownership-once) · [Startup](#startup) · [Live changes](#live-changes-and-power) · [Viewer updates](#viewer-updates) · [Stop](#stop-and-release) · [Verification](#verify-a-change)

Trace one [VncCaptureAttempt](../src/main/kotlin/io/screenstream/vnc/VncCaptureAttempt.kt) from
encoder reservation through cleanup, even if consent never arrives. Check `failure` for the
capture outcome and `awaitCleanup()` for release. A failed capture can leave the mode ready to
retry. A failed release ends the mode.

## Transfer ownership once

After [Start admission](controller.md#from-start-through-cleanup), the
[controller](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleController.kt) allocates an
attempt ID and reserves a fresh `CaptureRun` under `admissionGate`. Publish the ID and lock setup
before launching the worker. Saved consent can let it proceed immediately.

| Resource | Owner | Release |
| --- | --- | --- |
| Server, encoder and viewer connections | The open mode. A viewer can span several attempts. | [Mode shutdown](controller.md#close-an-instance) closes the server and encoder. |
| Encoder run | The controller until it installs the attempt, then the attempt. | If construction throws, the controller stops the run and registers pending writes. Otherwise the first Stop does both. |
| Capture foreground | The original Service reserves it for the attempt ID. | Roll back even if cancellation prevents grant delivery. Keep foreground ownership for Service destruction if required media cleanup fails. |
| Raw projection | The worker’s `pendingProjection` until the session factory succeeds. | On failed handoff, stop it before releasing Core’s creation guard. |
| Engine session | The attempt owns the session. The session owns the transferred projection. | Request engine stop and await shutdown. Never stop the projection directly after transfer. |

Match app and notification Stop commands to the attempt ID. Match the cleanup event to the attempt
object. A queued refresh prompts the controller to read current state. It cannot restore an earlier
attempt’s suspension or counters.

## Startup

1. **Enter the worker.** A Stop can win before the lazy IO worker starts. Install the attempt job
   under the Stop gate only if still running. Check job activity, Stop and manager admission before
   consent, foreground entry and projection acquisition. Start screen-off observation before consent.
2. **Request consent.** Core takes a saved result or prompts the user. Its callback runs on Main.
   Enter [capture foreground](../../core/internal/foreground-service.md#reserve-and-release-capture-foreground)
   without microphone on the original Service. A decline or cancelled consent still releases the
   run. A technical failure can fail capture, and a failed promotion can also close the instance.
3. **Acquire the projection.** Call [createProjection](../../core/internal/screen-capture.md#projection-creation-and-handoff)
   on the worker with retry disabled. Put the result in the pending slot immediately, even if Stop
   arrived during the blocking call. Recheck admission before creating a session.
4. **Attach the run.** In [ScreenCaptureSession.create](../../../capture/engine/docs/usage.md#run-a-capture-session),
   check Stop and call `captureRun.attach` under the same gate as Stop. An exception leaves the
   projection with the worker. On success, clear the slot, publish the session under the gate and
   call `finishProjectionCreation(id)`. If Stop raced the factory return, skip startup and still
   await that session in cleanup.
5. **Observe and start.** Read the latest desired parameters after consent. Launch state, shutdown,
   FPS and settings observers before calling `start` once. Terminal state can precede shutdown.
   Call `awaitStopped()` independently because shutdown can fail without a terminal emission or
   a settled start. Diagnostic events can be lost. Base failure decisions on operations and outcomes.
6. **Confirm startup.** On [Ready](../../../capture/engine/docs/usage.md#startup-and-cancellation),
   recheck admission and commit confirmation under the gate only if Stop has not won. A late Ready
   cannot enable consent reuse. Retain the grant, launch the wake lock worker and add the notification
   Stop action. Readiness can precede the first picture.

## Live changes and power

### Image parameters

[VncCaptureImage](../src/main/kotlin/io/screenstream/vnc/VncCaptureImage.kt) supplies engine
parameters and estimates the size for the editor and ServerInit. Select the source half before
cropping. The right half gets the odd column. Subtract insets in wide arithmetic, swap axes for
quarter turns and preserve half-up rounding when fitting. The captured app can differ from the
display. If the estimate fails, the [listener coordinator](../src/main/kotlin/io/screenstream/vnc/VncListenerCoordinator.kt)
uses half the untransformed display dimensions, rounded up, for the standby fallback.

Combine desired parameters with engine state. Submit changed values only while Active, Reconfiguring
or Suspended and before Stop. Advance the comparison baseline only when `tryUpdate` accepts the
request. A changed request or improved conditions can [resume the same session](../../../capture/engine/docs/settings.md#resume-a-suspended-session).
VNC never forces a retry of an unchanged request.

A suspension can arrive while `start` is pending. Keep the attempt, update the problem and offer
Stop on screen even then. Streaming requires confirmed startup and no accepted Stop. Once confirmed,
it continues through suspension. Clear the problem when suspension ends.

### Frame rate

Sample changes in the engine’s cumulative frame count against elapsed realtime. Keep the count
and time baseline across suspension and reconfiguration. Ignore replayed statistics on resume.
Show FPS only while streaming and Active. Start each active interval with no reading. After two
seconds without a fresh sample, show zero. [VncStatistics](../src/main/kotlin/io/screenstream/vnc/VncStatistics.kt)
samples encoder totals separately because viewer requests can arrive without a new frame.

### Screen off and keep screen awake

The attempt owns the screen-off receiver. When enabled, check interactivity before and after
registration to close the missed-broadcast window. Request Stop if the screen is already off.
Check the live setting in the receiver so a late broadcast after disable cannot stop capture.
Undo even a partially failed registration. If Android never retained the receiver, tolerate
`IllegalArgumentException` during that rollback. The registration error still fails capture even
if rollback succeeds. A failed unregister can leave the receiver active and must count against
cleanup. If it fails on disable, stop the attempt.

After startup confirmation, a separate worker follows the live keep-awake setting while streaming.
Acquire a non-reference-counted wake lock lazily. Capture can continue if acquisition fails.
Release on disable and retry a failed release on exit. Repeated release failure fails cleanup.
Keep the worker outside the cancellable attempt job so cleanup can request release before waiting
for the engine and join the worker afterward.

## Viewer updates

The attached [encoder run](../../../capture/encoder-vnc/docs/usage.md#run-capture) can publish an
image without viewers. Each viewer requests regions independently. One frame can produce several
updates or none. A size change can require a separate [resize](../docs/server.md#handle-a-size-change)
before the viewer requests pixels again.

During a [pause that preserves the picture](../../../capture/encoder-vnc/docs/architecture.md#when-viewers-receive-the-standby-logo),
new requests wait for compatible capture to resume or the old image to disappear. A compatible
resume can publish an earlier pending frame. Losing continuity discards it. Before the first image,
after continuity loss or after Stop, the encoder can serve the standby logo. A viewer can keep
displaying the previous picture until another update arrives.

### Session analytics

[VncSessionAnalytics](../src/main/kotlin/io/screenstream/vnc/VncSessionAnalytics.kt) uses the
module, instance and attempt IDs as a [process-local key](../../../analytics/src/main/kotlin/io/screenstream/analytics/StreamingSessionAnalytics.kt).
Begin observation just before requesting consent. Always finish the consent call in `finally`.
Isolate analytics errors while propagating consent and foreground failures.

At startup confirmation, sample connected viewers, including those already in standby. Observe
count changes only until the first Stop. Under the attempt gate, record the reason and viewer
count before stopping the run. A user Stop takes precedence. Otherwise use an error already known
at Stop or classify the stop as system-initiated. Report the end after the media stop attempt, even if later
foreground cleanup fails. An unconfirmed attempt can report a failed or aborted start instead.

## Stop and release

The first `requestStop` fixes the cause and elapsed timestamp. A later tap cannot convert an
automatic stop into a user stop. The [network-loss deadline](listeners.md#network-loss-deadline)
can stop the attempt during consent. Never wait for cleanup under the attempt gate. Cancelling
a waiter leaves the shared cleanup running.

1. **Close admission.** If the installed session is still `NotStarted`, cancel the attempt job
   first so racing startup sees cancellation. Request engine stop before stopping the encoder run.
   Reversing that order can turn rejection of a pending encoder preparation into capture failure.
2. **Track pending writes.** Pass `captureRun.stop()` and the original timestamp to
   [VncServer.trackStop](../src/main/kotlin/io/screenstream/vnc/server/VncServer.kt). The three-second
   deadline includes time spent stopping the run. Keep older deadlines across attempts. A
   [committed update](rfb.md#finish-each-claim-once) must finish or the viewer must disconnect.
   Cancel remaining attempt work outside the gate.
3. **Release media.** In `NonCancellable`, cancel the wake worker and remove the notification Stop
   action if startup was confirmed. Stop an untransferred projection or request engine stop again
   and [await shutdown](../../../capture/engine/docs/usage.md#check-shutdown). Even after failed
   shutdown the engine retains ownership. [Core’s wait limit](../../core/internal/module-lifecycle.md#how-the-manager-waits)
   only bounds Core’s wait.
4. **Finish rollback.** Finish the matching projection guard even if creation threw or an earlier
   finish succeeded. Join the wake worker. Continue these steps after earlier errors. Leave capture
   foreground only if required releases succeeded.
5. **Consider reuse.** Require first Stop by the user after confirmed startup, engine outcome
   `Stopped(Requested)`, no capture failure and successful release. The controller rechecks admission,
   Service lifetime, discovery, server and cleanup health. A failed save also fails cleanup.
   [Core](../../core/internal/screen-capture.md#reuse-and-invalidation) can retain one result in memory
   on API 24–33. API 34 and later always require fresh consent. Every attempt needs a new projection.

On a normal shutdown result of `Failed(InvalidRequest)` before confirmation, select the image
settings error even if the start exception arrived first. Keep capture failure separate from a
shutdown exception. On successful cleanup, freeze totals, clear the matching attempt and apply
[deferred setup](settings.md#edit-policy-and-effective-settings). The controller owns
[retry and delayed Stop warnings](controller.md#error-recovery). The warning cannot release resources
or extend a write deadline.

## Verify a change

Use the [local tests](testing.md#run-local-tests) to hold one operation across another.
The [controller fixture](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerFixture.kt)
mocks analytics. No local VNC test checks the events from `VncSessionAnalytics`. When changing it,
check that a viewer spanning two attempts contributes to both starting counts. A disconnect after
Stop must leave the recorded ending count unchanged.

| Check | Expected result |
| --- | --- |
| [Stop before launch or during creation](../src/test/kotlin/io/screenstream/vnc/VncCaptureAttemptTest.kt) | The run is released even without consent. A late raw projection is stopped before the guard clears. Failed attachment leaves rollback with the attempt. |
| [Race Ready, terminal state and shutdown](../src/test/kotlin/io/screenstream/vnc/VncCaptureSessionTest.kt) | Late Ready cannot confirm startup. Shutdown failure breaks a pending start even without a state update. Invalid startup still selects the image error. |
| [Resume a suspended capture](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerCaptureTest.kt) | The problem can change and clear while the attempt ID stays fixed. A delayed Stop warning clears after release. |
| [Crop, rotate and fit](../src/test/kotlin/io/screenstream/vnc/VncCaptureImageTest.kt) | Preserve the odd column and half-pixel ties. An empty selection has no estimate even with Stretch. |
| [Fail receiver registration or wake lock operations](../src/test/kotlin/io/screenstream/vnc/VncCapturePowerTest.kt) | A registration error ends capture even after successful rollback. Capture survives wake lock acquisition failure. Repeated release failure keeps foreground ownership. |
| [Post write deadlines out of order](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) | Expiry uses the first Stop time even for a late post. An unfinished write expires at three seconds. |
| [Fail shutdown after Stop](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerFailureTest.kt) and [check that consent is discarded](../src/test/kotlin/io/screenstream/vnc/VncCaptureSessionTest.kt) | The Service retains foreground ownership and cleanup fails. The grant is discarded. |
| [Have the user stop first after confirmed startup](../src/test/kotlin/io/screenstream/vnc/VncCaptureSessionTest.kt) | With `Stopped(Requested)` and no capture or cleanup failure, the attempt offers the grant once, after foreground release. |

A mock projection cannot establish Android grant behavior. In the [packaged app](testing.md#check-the-packaged-app),
approve real capture, rotate, Stop and request a full refresh. Expect the standby logo. On the
next Start, expect another consent prompt on API 34 and later. When capture resumes, show different
content and verify the new picture. With a stable network, endpoint and access settings, a viewer that
advertises [DesktopSize](../docs/server.md#handle-a-size-change) and requests a full refresh after
each resize should stay connected throughout.
