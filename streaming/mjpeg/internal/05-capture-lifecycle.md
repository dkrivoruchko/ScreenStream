# Capture lifecycle

[Internals](README.md) · [Module integration](01-module-integration.md) · [Coordination](02-coordination.md)

This guide follows one capture attempt through admission, consent and startup, JPEG publication, and Stop and cleanup, then the controller shutdown that retires the whole module instance. It continues [Starting capture](../docs/architecture.md#starting-capture) and [Stopping, closing and recovery](../docs/architecture.md#stopping-closing-and-recovery) in the public architecture guide. Core's [Screen Capture Access](../../core/docs/screen-capture.md) owns the consent and projection rules, and the [Capture Engine usage guide](../../../capture/engine/docs/usage.md) owns the session and stop contracts. The [JPEG usage guide](../../../capture/encoder-jpeg/docs/usage.md) owns borrowed frames and subscriptions. This page records MJPEG's obligations on top of them.

## Participants

| Participant | Responsibility in the attempt |
| --- | --- |
| Controller ([MjpegStreamingModuleController](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt)) | Admits the attempt, retains it through cleanup, processes its state changes and routes Stop. [Coordination](02-coordination.md) describes those decisions. |
| Capture session ([MjpegCaptureSession](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureSession.kt)) | Owns one attempt: its state, its JPEG publication authority, every acquired resource and the cleanup outcome. |
| Engine adapter ([MjpegCaptureEngineAdapter](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureEngineAdapter.kt)) | Forwards the Engine lifecycle and separate capture and JPEG statistics. It forwards the borrowed-frame subscription to the concrete JPEG encoder. Its factory interface also lets tests substitute the engine. |
| HTTP delivery ([HttpDelivery](../src/main/kotlin/io/screenstream/mjpeg/http/HttpDelivery.kt)) | Applies the session's status and publication decisions and stores copied JPEGs. [JPEG delivery](08-jpeg-delivery.md) owns storage and readers. |
| Core | `ScreenCaptureAccess` coordinates consent and projection acquisition. The original Service changes foreground type. |

- A **capture attempt** is one accepted Start, identified by a `CaptureAttemptId`. It lasts until its cleanup outcome is known, and the controller keeps the latest attempt even after that.
- A **capture generation** identifies a period during which the attempt may publish JPEGs. The controller creates the initial generation. The session revokes the current generation when it observes suspension and creates a fresh one on recovery. HTTP compares identities to reject late copies. Generation identities are never reused, even across attempts.
- The **cleanup outcome** is the session's final Boolean. It is true when every required release step succeeded, and it is independent of whether capture itself failed.

## Attempt admission and ownership

The controller admits Start under the same gate that shutdown uses to find the latest attempt. The new session starts with the accepted image settings and keeps its JPEG backend for the entire attempt.

1. Construct the session and its attempt record with a fresh initial generation.
2. Register that generation with HTTP, which sets the capture status to Starting and keeps its last real image.
3. Record the attempt as the controller’s current capture.
4. Call `start()`.

HTTP rejects the registration when it is not active or is already closing. In that case admission ends before anything launches. Shutdown reads the retained attempt under the same gate, so it always sees and stops any attempt that was admitted.

`start()` launches the attempt's capture coroutine in the controller's scope and returns at once. Its return confirms none of consent, engine startup or a first JPEG. When the coroutine body begins, it reports WaitingForPermission to HTTP, unless a Stop has already been accepted. A coroutine cancelled before its body begins has acquired nothing. It settles as a successful cleanup, with stop cause System unless a cause was already accepted. Once the body has begun, it owns its own cleanup, even if it is cancelled. The session also records a `Cleanup.capture` failure if its coroutine ever completes without a cleanup outcome for any other reason.

Ownership moves only at the handoffs below.

| Item | Owner and transfer |
| --- | --- |
| Consent grant | Core delivers it to the attempt's Job after foreground preparation. The attempt keeps it for possible reuse at cleanup. |
| Capture foreground | The original Service reserves the admitted attempt before building the notification. The attempt owns rollback even if cancellation prevents grant delivery. |
| Raw projection | The attempt holds it from the moment Core returns it and stops it during rollback if Engine creation never transferred ownership. |
| Engine session | Successful creation transfers the projection to the engine. From then on, cleanup stops the engine session instead. |
| JPEG subscription | The attempt owns the job that runs `consumeFrames` and joins it during cleanup. |

Core's [projection creation and handoff](../../core/docs/screen-capture.md#projection-creation-and-handoff) model describes the shared rule. MJPEG calls `finishProjectionCreation(attempt)` right after the engine handoff. It calls it again during cleanup, after any rollback has settled, so Core's coordination ends whether startup succeeded or not.

After `createProjection` returns, the attempt checks for Stop and cancellation again. If either has taken effect, cleanup stops the raw projection. If Stop races with Engine creation and the factory returns a session, the Engine owns the projection and cleanup stops that session. If creation throws, the attempt still owns the raw projection.

## Startup

The arrows show the successful handoff. Each startup check can end the sequence early and send the attempt to [cleanup](#stop-and-capture-cleanup).

```mermaid
sequenceDiagram
    participant S as Capture session
    participant A as ScreenCaptureAccess
    participant V as Original Service
    participant E as Engine session
    participant J as Retained JPEG encoder
    S->>A: requestConsent(attempt, Job)
    A->>S: Prepare foreground
    S->>V: enterCaptureForeground
    A-->>S: Grant
    S->>A: createProjection
    A-->>S: MediaProjection
    S->>E: Create (takes projection)
    S->>A: finishProjectionCreation
    S->>J: Launch consumeFrames
    S->>J: Submit initial JPEG quality
    Note over S,E: Launch observers and awaitStopped in parallel with startup
    S->>E: start(initial parameters)
    E-->>S: Ready or Stopped
```

A failure log identifies the stage the attempt had reached.

| Step | Detail | Stage tag |
| --- | --- | --- |
| Consent | Core decides between saved consent and a fresh Android prompt. A `NotGranted` result, such as a declined prompt, ends the attempt with stop cause User and no capture failure. A technical consent failure is a capture failure. | `Startup.consent` |
| Foreground | Core's preparation callback runs the Service's `enterCaptureForeground(attempt, requiresMicrophoneType = false)` synchronously on the main thread, before the grant is delivered. | `Startup.foreground` |
| Projection | `createProjection(grant, retryAfterRecentForegroundPreparation = false)`. | `Startup.projection` |
| Engine session | MJPEG creates one `JpegEncoder(backendMode = backendMode)` for the attempt and passes it to `ScreenCaptureSession.create()`. Capture metrics follow the default display. | `Engine.creation` |
| Handoff settled | `finishProjectionCreation(attempt)`. | `Startup.projectionHandoff` |
| Consumer | MJPEG launches one `consumeFrames` subscription on that encoder before startup. A launch failure ends the attempt. | `Engine.registration` |
| Engine start | MJPEG reads the latest desired image settings, submits the initial JPEG quality, launches the observers and calls `start(initialParameters)`. | `Engine.start` |

These tags identify diagnostic stages and can change independently of the API. The tag stays at `Engine.start` after startup, so an unexpected failure from a later parameter submission is also logged under it.

The Engine can settle startup after assigning `Active`, then return `Ready` to a caller that has already accepted Stop. MJPEG records **startup confirmation** under the session gate only if no Stop has been accepted when it handles `Ready`. An early `Active` can become unusable before success settles, leaving startup pending. Confirmation can precede the first JPEG. The JPEG encoder can also deliver frames before the code after `start()` resumes, so MJPEG installs the initial generation at admission and can publish those JPEGs. On Android 14 (API 34) and later, the Engine waits for the first valid captured-content size before reaching `Active`. The [Engine startup contract](../../../capture/engine/docs/usage.md#startup-and-cancellation) defines readiness and when startup settles.

Once the Engine admits `start()`, a normal stop before readiness can return `ScreenCaptureStart.Stopped`. It ends the attempt without confirming startup. The Engine startup contract describes the separate results before admission and after startup success settles. MJPEG treats cancellation as a normal end and records a capture failure if the Engine reports `Failed` in the cancellation handler or during the state refresh at cleanup. Other startup exceptions become capture failures. If the attempt then cleans up successfully and the instance is still admitting ordinary work, the module stays open and Start can become available under the same readiness rules. A terminal failure of another owner, or a shutdown that has already begun, closes the instance even when capture cleanup succeeds. A platform failure while the original Service enters capture foreground is one such terminal failure. Core's Service closes foreground admission, reports module failure and requests the controller's shutdown. The attempt still cleans up, and the instance closes.

## Canonical capture state

The session commits these fields together in one snapshot.

- the latest engine facts
- startup confirmation
- the first Stop cause
- the first capture failure and the first cleanup failure
- the current generation
- the nullable cleanup outcome.

Every transition is committed under the session's **state gate**, the lock that serializes its state commits. The first matching condition sets the effective status.

| Condition | Status |
| --- | --- |
| A capture or cleanup failure is retained, cleanup failed, or the engine is `Failed` | Failed |
| Cleanup finished successfully and no failure is retained | Stopped |
| A Stop cause is accepted and cleanup is pending | Stopping |
| No engine observation yet | WaitingForPermission |
| Engine `NotStarted` or `Starting` | Starting |
| Engine `Active`, `Reconfiguring` or `Suspended` | The matching status |
| Engine `Stopped`, cleanup pending | Stopping |

`isStreaming` means that startup was confirmed and no Stop cause has been accepted. A suspended capture that started successfully still counts as streaming. An `Active` observation that arrives before `start()` returns is an engine fact, not confirmation.

The first accepted Stop cause stays with the attempt.

| Cause | Sources |
| --- | --- |
| User | App or notification Stop (both arrive as exact-attempt commands), or a consent request that returned no grant |
| System | Screen-off Stop, the address-loss deadline, the engine reaching `Stopped` on its own (for example, when Android ends the projection), or an attempt body that ends without an earlier cause |
| Error | A capture failure, a cleanup failure, an engine `Failed` observation, or a screen-off receiver failure while that option is being enabled during an attempt |
| Shutdown | Module shutdown |

Engine terminal observations and failures accept their Stop cause in the same commit. Capture and cleanup failures are kept separately, so one never hides the other. Successful cleanup keeps any capture failure, so the session stays Failed while a controller that is still admitting ordinary work becomes eligible for another Start. Failed cleanup makes the whole module terminal: the controller reports failure and starts shutdown.

The session publishes its snapshot through a [`StateFlow`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.flow/-state-flow/), which can skip intermediate values. Engine state emissions therefore act only as wakeups: the session rereads the engine's current state under the state gate that frame callbacks also use, so a delayed emission can never undo a newer observation. The controller likewise reads the session's current snapshot whenever it processes a change.

Locks nest in one order: **session state gate → HTTP control monitor → JPEG store monitor**.

- Status and generation commits call into HTTP while holding the state gate.
- HTTP never calls back into the session.
- The JPEG copy body runs while none of the three locks is held, so status commits and readers can proceed during a copy. Buffer reservation, copy commit, and reader acquisition and release each take the store monitor briefly and can wait behind a status commit.

Keep any new session entry outside the HTTP and store monitors.

## Desired parameters and publication generations

### Image parameters

The session retains the latest **image settings** until it accepts Stop. Just before startup it reads the
latest value after launching the subscription and applies the initial JPEG quality before launching the settings
observer. Engine `start()` receives the corresponding capture parameters. Edits made during consent and
creation are included.

The settings collector combines the desired settings and session state. It forwards
[JPEG quality](../../../capture/encoder-jpeg/docs/usage.md#change-settings-and-check-progress) to the existing
`JpegEncoder` when it differs from its last submission, including while capture is starting. It forwards
[capture parameters](../../../capture/engine/docs/settings.md#change-settings-and-recover) to the Engine
when they differ from the last successful capture-parameter submission and status is Active,
Reconfiguring or Suspended. A change to quality alone leaves the Engine's capture revision unchanged.
A change that includes both can take effect across different frames.

The collector checks for Stop before forwarding quality and again before forwarding capture parameters.
A submission that has already passed its check can race with Stop and remains subject to the receiving
owner's admission. The Stop commit revokes JPEG publication. Only the selected crop and output-size
choices are sent. [Settings](03-settings.md#saved-model-and-defaults) owns the dormant values and their
validation.

Disabled cropping sends zero insets and preserves the saved crop. Scale mode divides the saved percentage by 100. Target mode sends the saved dimensions and content mode. Region, rotation, mirror, color mode and frame rate pass through unchanged. JPEG quality goes directly to the encoder.

A `false` result from `tryUpdate` is logged and leaves the previous submission in place. A `false`
result from `tryUpdateQuality` means the encoder has closed admission. It ends startup if received
for the initial quality. Later refusals leave the previous quality in place. Exceptions end the attempt.
MJPEG skips equal submissions and does not request an explicit [retry](../../../capture/engine/docs/settings.md#resume-a-suspended-session). A paused capture
can resume when engine conditions change or when a changed capture setting reaches the engine. The JPEG
backend cannot change within an attempt.

### Observers

After launching the subscription and submitting the initial JPEG quality, the attempt launches independent observers.

- **Shutdown.** A passive `awaitStopped()` runs alongside `start()`. Shutdown dispatch can fail before any terminal state is published, leaving startup pending. A shutdown failure ends the attempt and is recorded as `Cleanup.media`. A failed capture outcome, if present, is recorded separately.
- **Terminal state.** Each observed Engine notification triggers a fresh read under the state gate. A terminal state records the first Stop cause if needed and cancels the Engine observer scope. If observation itself fails, the failure is kept as `Engine.stateObservation` and the attempt ends.
- **Parameter submission.** A separate child submits parameters so the state observer can accept Stop during a slow submission. The observer scope still waits for its children before cleanup starts.
- **Statistics.** The attempt collects Engine statistics and reads `snapshotJpegStats()` on the adapter initially and about once a second, including when no frames arrive. It computes current FPS from changes in `publishedFrameCount` over the elapsed time between JPEG samples. Capture-only receipts refresh the capture values without advancing the FPS baseline. An observation failure is logged and ends periodic sampling. The attempt clears current FPS and keeps the last published counters.
- **Diagnostics.** A separate collector logs the Engine's `TerminalFailure` diagnostic. Session state and operation results determine the outcome.

### Publication generations

The session commits the effective status and the generation together, and sends that pair straight to HTTP. HTTP stores the pair atomically and never decides it.

| Status | Generation |
| --- | --- |
| Active | Keeps the current generation, or creates a new one if publication was revoked |
| WaitingForPermission, Starting, Reconfiguring | Unchanged, including null |
| Suspended, Stopping, Stopped, Failed | Revoked (null) |

Image selection depends on the transition.

- **Active → Reconfiguring** keeps the current generation, so the last live frame stays live.
- **Suspended → Reconfiguring** stays revoked.
- **Recovery to Active** opens a new generation. HTTP serves the inactive image until the first fresh JPEG of that generation arrives.
- **Starting** keeps the initial generation open, so a JPEG delivered before `start()` returns is published.
- **A frame callback that sees a fresh `Active`** can open the recovered generation before the controller has processed the change.

### Frame callbacks

The JPEG encoder lends each JPEG only for the duration of its callback, on the callback's thread ([handle JPEG frames](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame)). The callback runs in a fixed order.

1. Read the Engine's current state under the state gate, commit any change and capture the current generation.
2. Skip the frame if publication is revoked.
3. Outside the gate, offer HTTP the generation, the byte count and a synchronous copier.
4. Let HTTP check the generation, run the copier into HTTP-owned storage, and check the generation again before publishing, so a copy that finishes after revocation is dropped.
5. If a Stop cause has been accepted, cancel the attempt's capture coroutine.

An exception or a byte count that differs from the advertised `byteCount` records `Output.frame` unless an earlier capture failure is already recorded. It sets the Stop cause to Error only if no cause has been accepted. Step 5 then ends the attempt. Never retain the copier or the frame, and never use either outside the callback thread. [JPEG delivery](08-jpeg-delivery.md) owns storage, rejection and reader leases.

Callbacks can still deliver an offered JPEG produced under older settings. The [Engine parameter contract](../../../capture/engine/docs/settings.md#change-settings-and-recover) governs capture updates, and the [JPEG frame contract](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) describes the applied settings carried by each frame. Suspension keeps the same Engine session and the same foreground.

## Stop and capture cleanup

`requestStop(reason)` accepts the Stop cause if none is set yet. The same commit revokes publication and closes the channel for [screen wake requests](02-coordination.md#keep-screen-awake). The method then cancels the attempt's capture coroutine. It does not wait for an entered frame callback or for cleanup. Image setting updates are ignored from then on. Cancelling a call to `awaitCleanup()` leaves cleanup running.

Once the body has begun, cleanup runs in [`NonCancellable`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-non-cancellable/). The arrows show which steps must finish before cleanup can proceed.

```mermaid
flowchart TD
    Begin[Capture body ends] --> Consumer[Cancel JPEG subscription]
    Consumer --> Media[Stop engine session or raw projection]
    Media --> Observe[Read statistics and refresh Engine state]
    Observe --> Guard[Finish projection creation with Core]
    Guard --> Join[Await consumer completion]
    Join --> Worker[Await wake lock worker]
    Worker --> Foreground[Leave capture foreground if allowed]
    Foreground --> Reuse[Offer consent if still eligible]
    Reuse --> Outcome[Publish cleanup outcome]
```

- **Independence.** The attempt cancels the subscription before requesting media stop. A failed media stop still leaves the Core handoff and consumer join to settle. The first recorded failure becomes the cleanup failure. An unexpected failure of the cleanup block itself is recorded as `Cleanup.capture`.
- **Steps that can fail.** Media stop, Core settlement, foreground release and consent saving can each fail. After `requestStop()`, the engine's `awaitStopped()` reports shutdown failure as `ScreenCaptureShutdownException`. A raw projection stop is a direct platform call. Technical foreground failures throw. Their failures are recorded as `Cleanup.media`, `Cleanup.projectionCreation`, `Cleanup.foreground` and `Cleanup.consentReuse`.
- **Consumer completion.** The subscription belongs to the attempt, outside the observer scope. This lets media stop proceed even if a selected callback is still copying or begins after cancellation. Cleanup joins the subscription in `NonCancellable`. A callback that never returns keeps cleanup pending.
- **Wake lock worker.** Release can overlap media shutdown. Cleanup waits for the worker, including its [single retry after an exception](02-coordination.md#keep-screen-awake), before leaving capture foreground. Completion confirms that the worker finished. The lock may still be held if release failed.
- **Statistics at cleanup.** After media stop settles, cleanup tries to refresh the Engine and JPEG counters even if periodic sampling failed, then clears current FPS. A failed read preserves the last published counters and does not fail cleanup. In-flight JPEG work can still change later snapshots.
- **Foreground release.** Once the required work above has settled, MJPEG calls `leaveCaptureForeground(attempt)` if cleanup still has no failure. A failed raw-projection stop blocks this call. Core starts release only for the owning attempt while instance and foreground admission remain open. During shutdown, Service destruction clears any remaining foreground ownership.
- **Consent reuse.** MJPEG considers [reuse](../../core/docs/screen-capture.md#reuse-and-invalidation) only after foreground release returns successfully. Startup must have been confirmed, the first Stop must be `User` and the Engine must report `Stopped(Requested)`. Any capture or cleanup failure rules out reuse. In particular, a failure to leave capture foreground prevents saving the grant.

  The controller also checks admission when saving. Shutdown and component failure close admission, even if the user requested Stop first. The manager must still admit the instance, HTTP must have no fatal error and discovery must remain open without failure. On API 24–33 Core can save the latest eligible attempt's consumed grant once. A later Start can still require a prompt.
- **Outcome.** The cleanup outcome is true when every step that applied succeeded and no cleanup failure is recorded. A capture failure can coexist with a true outcome.
- **Hangs.** No step has a timeout. A required operation that never returns, including a frame callback that never returns, keeps the outcome pending.

A successful [Engine shutdown](../../../capture/engine/docs/usage.md#check-shutdown) confirms the final Engine state and capture statistics and a normally returned projection-stop call. [JPEG subscription completion](../../../capture/encoder-jpeg/docs/usage.md#replace-a-subscriber) confirms callback completion separately. Graphics cleanup and encoding may continue.

[Shutdown can begin before the cleanup result is available.](02-coordination.md#capture-availability-and-command-admission)

## Controller shutdown and complete module cleanup

[Module shutdown](README.md#requests-completion-and-release) retires the entire instance. `requestModuleShutdown()` runs outside the event queue, even before the event loop starts or while a turn is blocked.

1. Every call closes consent reuse and rejects new screen-off registrations. It can return from `closeAdmission()` while Android is still registering a receiver.
2. The first caller marks shutdown and closes the event queue. Subsequent callers return.
3. The controller closes Core foreground admission on the original Service.
4. It reads the retained attempt under the admission gate and requests a Shutdown Stop.
5. It closes HTTP admission and starts cancellation.
6. It cancels its own scope and starts independent cleanup.

The controller attempts steps 3 through 6 even if an earlier one throws. Cleanup runs three branches concurrently, so HTTP and discovery can finish while capture cleanup is still pending.

1. **HTTP.** Stops listeners, admitted requests and the HTTP runtime.
2. **Discovery.** Closes address discovery and awaits its cleanup.
3. **Platform.** Calls `close()` on the screen-off observer to unregister any remaining receiver. It then awaits the retained attempt's cleanup outcome (true when no attempt exists). It then calls the original Service's `stopAndAwaitDestruction()`, even when capture cleanup failed.

Cleanup also joins the controller's job. That job includes the event loop, the input subscriptions, the capture coroutine and an entered open-time PIN save. The outcome is true only when every branch succeeded. The platform branch awaits capture before stopping the Service, so a hung capture cleanup keeps the Service alive and the whole outcome pending. The controller keeps the latest attempt after its cleanup, whatever the outcome, so this branch always has an owner to await.

Core owns the manager's [bounded wait](../../core/docs/module-contract-and-manager.md#close-and-replace-an-instance). MJPEG's outcome still requires every obligation after that wait has ended, and Service destruction settles its own part. [Module integration](01-module-integration.md#cleanup-obligations) lists everything the outcome covers.

## Check ownership

Observe the owner at each handoff and wait for its cleanup result. A stop request can precede both media shutdown and completion of the last JPEG callback. See [Testing MJPEG](10-testing.md#control-clocks-and-callbacks).
