# MJPEG capture

[Maintainer guide](README.md) · [Architecture](../docs/architecture.md) · [Controller](controller.md) · [Settings](settings.md) · [HTTP server](http.md) · [JPEG delivery](jpeg-delivery.md) · [Core capture](../../core/internal/screen-capture.md) · [Testing](testing.md)

[Ownership](#transfer-ownership-once) · [Startup](#startup) · [Live changes](#live-changes-and-power) · [Publication](#publication-generations) · [Stop](#stop-and-release) · [Verification](#verify-a-change)

[MjpegCaptureSession](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureSession.kt) owns one capture
attempt from admission through cleanup. Use the **attempt ID** to match commands and the
**capture generation** to decide whether a JPEG can still be published. Resuming after an observed
suspension changes the generation within the same attempt.

## Transfer ownership once

| Resource | Owner | Release |
| --- | --- | --- |
| Consent grant | Core delivers it to the attempt’s Job after foreground preparation. | Use it at most once for projection creation. Keep it for a possible [reuse offer](#consent-reuse). |
| Capture foreground | The original Service reserves the attempt before building the notification. | The attempt must arrange rollback even if cancellation prevents grant delivery. |
| Raw projection | The attempt holds it immediately on return from Core. | Stop it directly if Engine creation throws or startup ends before handoff. |
| Engine session | Successful creation transfers the projection to the Engine. | Request session stop and await shutdown, even if the Engine never started. |
| JPEG subscription and wake worker | The attempt owns both jobs. | Join both before leaving capture foreground. |

### Attempt admission and ownership

Under the [controller’s admission gate](controller.md#capture-availability-and-command-admission),
create an inert session. [Register](http.md#activation-and-capture-registration) its ID and fresh
generation as `Starting` before launch. Registration preserves the last real picture and existing
readers. If registration fails, launch nothing. Otherwise retain the attempt and call `start()` once
before allowing `requestStop`.

Launch alone confirms neither consent nor Engine readiness. Cancellation before coroutine entry
acquires nothing and settles cleanup successfully with System Stop unless another cause already won.
Unexpected completion without a cleanup result fails cleanup.

## Startup

1. On entry, publish `WaitingForPermission` unless already stopped. Pass the attempt Job to
   [Core consent](../../core/internal/screen-capture.md#request-consent). Recheck job activity and
   Stop before requesting consent, preparing foreground and advancing through startup.
2. For saved consent or a prompt, Core calls [foreground preparation](../../core/internal/foreground-service.md#reserve-and-release-capture-foreground)
   synchronously on Main, without microphone. A `NotGranted` result requests User Stop without a
   capture failure. A technical consent error fails capture. A failed promotion can also close the
   instance through Core.
3. On the worker, call `createProjection` with `retryAfterRecentForegroundPreparation = false`.
   Store the returned projection before checking cancellation or Stop again. If either won while
   the call blocked, stop the raw projection during cleanup.
4. The [Engine adapter](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureEngineAdapter.kt)
   creates a fresh JPEG encoder with the admitted backend and a session using default-display
   metrics. On success, clear the raw projection reference and keep the session for cleanup
   even if Stop raced the factory call. Call `finishProjectionCreation(id)` immediately after
   [handoff](../../core/internal/screen-capture.md#projection-creation-and-handoff).
5. Launch `consumeFrames` undispatched before Engine startup. Start the wake worker, observe
   diagnostics and read the latest desired settings. Submit initial JPEG quality, launch the
   [observers](#observers) and call the Engine’s `start`.

[Engine readiness](../../../capture/engine/docs/usage.md#startup-and-cancellation), observing
`Active` and receiving a JPEG are separate events. An early `Active` can give way to suspension
while startup is pending. Confirm startup under the session gate only if `Ready` beats Stop.
A late `Ready` cannot enable consent reuse. A `Stopped` result requests System Stop.
Cancellation alone is normal. Check for Engine failure both on cancellation and during cleanup.
Preserve an `InvalidRequest` startup diagnosis for [image-specific guidance](controller.md#error-recovery)
whether the state observer or the startup exception reports it first.

### Canonical capture state

Commit Engine facts, startup confirmation, the first Stop cause and timestamp, the first capture
and cleanup failures, generation and nullable cleanup result under `stateGate`. Apply the first
matching row.

| Condition | Status |
| --- | --- |
| Retained capture or cleanup failure, failed cleanup or Engine `Failed` | Failed |
| Cleanup succeeded | Stopped |
| Stop accepted | Stopping |
| No Engine observation yet | WaitingForPermission |
| Engine `NotStarted` or `Starting` | Starting |
| Engine `Active`, `Reconfiguring` or `Suspended` | Matching status |
| Engine `Stopped` with cleanup pending | Stopping |

`isStreaming` requires confirmed startup and no accepted Stop. A confirmed stream stays streaming
through suspension. The [controller](controller.md#statistics-and-native-state-projection) can offer
Stop on a suspended attempt even before confirmation.

## Live changes and power

### Image parameters

Keep the latest [desired settings](settings.md#edit-policy-and-effective-settings) through consent
and creation. Fix the JPEG backend at admission. Pass zero insets for disabled crop and only the
selected size variant. Divide the saved percentage by 100 for scale.

1. Submit changed [JPEG quality](../../../capture/encoder-jpeg/docs/usage.md#change-settings) even
   during startup. Initial refusal prevents Engine start. Later refusal means encoder admission closed.
2. Submit [capture parameters](../../../capture/engine/docs/settings.md#change-settings-and-recover)
   only in Active, Reconfiguring or Suspended. Skip equal submissions. Advance each baseline only
   on acceptance. A call past the Stop check still needs receiver admission. Refusal keeps the
   previous request. A thrown update failure ends the attempt.
3. Check the output separately. The updates can land on different frames. Quality can re-encode
   old pixels without changing capture revision. A capture change cannot force a new source frame.

For [suspension](../../../capture/engine/docs/settings.md#respond-to-a-capture-problem), correct
invalid geometry, reduce resource requirements or wait for available capture metrics.
MJPEG issues no explicit retry. Recovery needs a changed capture request or improved conditions.
Quality alone cannot resume capture.

### Observers

Treat state notifications as wakeups. Under the same gate as frame callbacks, reread current Engine
state so a delayed emission cannot undo recovery. Observe it separately from parameter submission.
A slow update must not delay terminal state handling. State observation failure ends capture.
Wait for child submissions to finish before cleanup.

Watch `awaitStopped()` alongside startup. Shutdown dispatch can fail without a terminal notification
or settled startup. Count this against cleanup. A failed outcome on `ScreenCaptureShutdownException`
can also establish capture failure. Coordinator diagnostics are lossy. Keep their terminal cause
only as context for failure established by state or an operation result.

Combine Engine updates with JPEG snapshots taken about once per second, even on a static screen.
A sampling failure stops periodic updates and clears [FPS](controller.md#rates-and-history) while
retaining prior counters.

[MjpegSessionAnalytics](../src/main/kotlin/io/screenstream/mjpeg/MjpegSessionAnalytics.kt) observes
consent and foreground outcomes without changing them. At confirmation, sample active HTTP clients,
then observe count changes. If startup ends unconfirmed, report it as failed or aborted before
cleanup. At first Stop, freeze the reason and count before updating HTTP.
Report the end when the media stop attempt finishes, even on failure. Callback and foreground
cleanup can still be pending.

### Keep screen awake

The [controller owns screen-off monitoring](controller.md#screen-off-handling) from admission.
After confirmation, the attempt accepts the latest wake preference from the controller through
a conflated channel, including during suspension and reconfiguration.

On the IO worker, lazily create one non-reference-counted `SCREEN_DIM_WAKE_LOCK`. Check job activity
and streaming before acquiring. Release if held on disable. Stop closes the channel. An Android
call already in progress can overlap shutdown. On exit check and release if held. If that throws,
repeat the check and conditional release once. Failure leaves physical release uncertain without
changing the cleanup result.

## Publication generations

Under the session gate, send each changed status and generation pair directly to HTTP.
HTTP applies the pair atomically for the registered attempt. Follow the [lock order](README.md#lock-order)
from the session gate to HTTP control to the JPEG store. Never reenter the session from HTTP or storage.

| State | Publication |
| --- | --- |
| WaitingForPermission, Starting, Reconfiguring | Preserve the current generation, including null. |
| Active | Keep the current generation or create a fresh one if revoked. |
| Suspended, Stopping, Stopped, Failed | Revoke publication by setting the generation to null. |

Starting permits an early JPEG. Reconfiguration from Active can keep a live picture.
Reconfiguration from Suspended stays revoked. A callback can observe Active and reopen publication
before the controller catches up. Serve the [inactive picture](jpeg-delivery.md#the-selection-rule)
until a JPEG arrives for the new generation. A suspension skipped by observation leaves the
generation unchanged. Once Stop wins, even a late Active cannot reopen publication.

### Frame callbacks

1. Under the gate, refresh Engine state and read the generation. Skip a revoked frame.
2. Outside the gate, offer the generation, byte count and synchronous copier to
   [HTTP storage](jpeg-delivery.md#copying-and-publication-authority). Keep the
   [borrowed JPEG](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) and copier on the
   callback thread until return. Copy outside all three locks.
3. [JpegStore](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegStore.kt) checks generation
   identity before and after the copy. Reject a stale result. A valid JPEG can still carry earlier
   image settings.

An exception or a copied length different from `byteCount` fails capture. Preserve any earlier
failure and the first Stop cause. If Stop has been accepted, cancel the capture coroutine.

## Stop and release

`requestStop(reason)` accepts the first cause and records elapsed realtime for the
[delayed Stop warning](controller.md#error-recovery). The same commit revokes
publication and closes the wake channel. Then cancel the capture coroutine without waiting for
callbacks or cleanup. Ignore later image edits. Cancelling an `awaitCleanup()` waiter leaves cleanup
running.

| Cause | Sources |
| --- | --- |
| User | App or notification Stop for this attempt, or consent returning no grant |
| System | Screen off, [listener loss deadline](listeners.md#network-loss-deadline), an independent Engine stop including projection revocation, or the attempt ending without another cause |
| Error | Capture or cleanup failure, Engine `Failed`, or a receiver registration error while enabling screen-off Stop during an attempt |
| Shutdown | Module shutdown |

### Stop and capture cleanup

After coroutine entry, run cleanup in `NonCancellable`. Retain the first cleanup failure separately
from the first capture failure.

1. Cancel the JPEG subscription. Request Engine stop and await shutdown, or stop the raw projection
   if ownership never transferred. Never reclaim an Engine-owned projection, even on failure.
2. Refresh Engine state and counters when possible. Clear FPS even if the final read fails.
   [Engine shutdown](../../../capture/engine/docs/usage.md#check-shutdown) can finish while graphics
   cleanup and encoding continue. Later JPEG snapshots can still change.
3. Even after a failed stop, call `finishProjectionCreation(id)` to settle Core’s guard after
   rollback. A repeated finish after successful handoff is harmless.
4. Join the subscription, then the wake worker. The subscription runs outside the Engine
   observer scope so media stop can proceed while a [selected callback](../../../capture/encoder-jpeg/docs/usage.md#replace-a-subscriber)
   finishes or even starts after cancellation. There is no join deadline. A hung callback holds
   cleanup open.
5. [Leave capture foreground](../../core/internal/foreground-service.md#stop-or-roll-back-an-attempt)
   only if required cleanup has succeeded so far. Service destruction clears any remaining ownership.
6. Check [consent reuse](#consent-reuse), then publish the cleanup result. Successful cleanup after a
   capture failure leaves status Failed but allows another attempt once the controller processes it.
   A cleanup failure triggers [module shutdown](controller.md#module-shutdown) even if a callback
   is still pending.

### Consent reuse

Require confirmed startup, User as the first Stop cause, Engine `Stopped(Requested)`, successful
release and no capture or cleanup failure. The [controller](controller.md#module-shutdown) rechecks
admission, shutdown, component failure, HTTP health and discovery. A failed save itself fails cleanup.

[Core](../../core/internal/screen-capture.md#reuse-and-invalidation) can keep one consent result
in memory on API 24–33. The next attempt still needs foreground preparation and a new projection.
API 34 and later require fresh consent.

## Verify a change

Choose the declared class for [local tests](testing.md#run-local-tests).
The [session test file](../src/test/kotlin/io/screenstream/mjpeg/MjpegCaptureSessionTest.kt)
contains several classes.

| Check | Expected result |
| --- | --- |
| `MjpegCaptureStartupTest` · Race Stop with foreground, projection, factory return or Ready | Roll back even without a grant. Release the raw projection or stop the unstarted Engine, never both. Late Ready cannot confirm startup. |
| `MjpegCaptureCleanupTest` · Fail shutdown without a terminal emission | Cleanup fails. Preserve any separate capture failure and skip foreground release and reuse. |
| `MjpegCaptureCleanupTest` · Publish `ProjectionStopped` and request User Stop before the observer runs | User remains the first Stop cause. Cleanup succeeds without offering the grant for reuse. |
| `MjpegCaptureStateTest` · Change quality and geometry during startup | Quality can change before Active. Geometry waits for an eligible state. |
| `MjpegCaptureFramesTest` · Stop during a copy | Stop returns. The late copy cannot publish. Cleanup waits for the callback. |
| `MjpegCaptureStatisticsTest` · Fail periodic and final reads | Keep the last counters without FPS. Cleanup still settles. |
| [Delay wake acquisition or fail release](../src/test/kotlin/io/screenstream/mjpeg/MjpegCaptureWakeLockTest.kt) | Release a late lock before leaving foreground. Two failed release attempts can leave it held even after successful cleanup. |
| [Change consumers after Stop](../src/test/kotlin/io/screenstream/mjpeg/MjpegSessionAnalyticsTest.kt) | The end observation uses the first Stop reason and active count. |
| [Fail media stop during callback cleanup](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerCaptureTest.kt) | Admission closes before callback cleanup finishes. Service shutdown waits. |

Mocks cannot establish Android consent or viewer freshness. On a device,
[invalidate and restore the crop](../src/androidTest/kotlin/io/screenstream/mjpeg/MjpegCaptureSessionTest.kt).
Expect a fresh 320 × 192 picture of the changed target on the same connection and attempt without
another consent request.
Check the [packaged viewer](testing.md#live-picture) separately.
