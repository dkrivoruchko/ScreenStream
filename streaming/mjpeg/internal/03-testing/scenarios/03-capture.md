# Capture adapter and independent cleanup

[Scenario index](../02-verification-contracts.md) · [Testing](../01-testing.md)

`MjpegCaptureSession` runs one capture attempt: it obtains consent and a projection through Core, hands the projection to a Capture Engine session, copies borrowed JPEGs into HTTP delivery and cleans up everything it acquired. These scenarios exercise that attempt from admission to its cleanup receipt. [Capture lifecycle](../../01-module/02-module-lifecycle.md) owns the rules, extending the public [startup flow](../../../docs/architecture.md#starting-capture) and [Stop behavior](../../../docs/architecture.md#stop).

## Test boundary

Use L1 with a real session. A test controls these inputs:

- **Consent and projection.** A `ScreenCaptureAccess` that controls consent results, the projection, finishing projection creation, and saving consent for reuse.
- **Capture and encoding adapter.** A factory that returns a controllable `MjpegEngineSession`. This interface forwards Engine state, capture parameters, statistics, start and stop, and separately forwards JPEG quality, statistics and subscription startup.
- **HTTP.** A fake or real `HttpDelivery`.
- **Foreground.** The two foreground callbacks.
- **Scope.** The scope that hosts the attempt.

The [device sources](09-integration.md#mjpeg-cfg-04) exercise real projection and lifecycle behavior. Local fixtures verify MJPEG's handoff and responses at the [Engine session](../../../../../capture/engine/docs/usage.md#run-a-capture-session) and [JPEG consumer](../../../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) boundaries. Android admission and revocation require platform evidence.

The session keeps its first capture failure and its first cleanup failure as diagnostic stages, which tests assert at the session boundary. The manager only sees a generic error.

| Stage | Recorded when |
| --- | --- |
| `Startup.consent` | Core's consent request fails before foreground preparation starts |
| `Startup.foreground` | The consent request fails after foreground preparation has started |
| `Startup.projection` | Projection acquisition fails |
| `Engine.creation` | The engine factory throws. The raw projection is still MJPEG's. |
| `Startup.projectionHandoff` | Finishing Core's projection creation fails after handoff |
| `Engine.registration` | Starting the JPEG subscription fails |
| `Engine.start` | Engine startup fails |
| `Engine.state` | The Engine reports Failed |
| `Engine.stateObservation` | Collecting Engine state throws |
| `Output.frame` | Reading, offering or copying a borrowed JPEG fails |
| `Cleanup.media`, `Cleanup.projectionCreation`, `Cleanup.consentReuse`, `Cleanup.foreground` | The matching cleanup step fails |
| `Cleanup.capture` | Cleanup throws unexpectedly, or the capture coroutine ends without a cleanup outcome |

## Startup

<a id="mjpeg-cap-01"></a>

### MJPEG-CAP-01: Inert, single-use attempt

**History.**

1. Construct a session and collect its state.
2. Call `start()` and refuse consent.
3. Call `start()` again.

**Expected.**

- **Inert until started.** Construction and collection start no work. The initial status is WaitingForPermission, with the initial capture generation.
- **Start proves nothing yet.** `start()` launches the attempt and returns. That return proves neither consent, startup nor an image.
- **Refusal.**
  - Refusal records reason User and no failure, and acquires no projection or engine.
  - Cleanup still settles: it finishes Core's projection creation and attempts foreground rollback, which tolerates a Service that was never promoted.
  - The final status is Stopped, with successful cleanup.
- **Single use.** The second `start()` throws `IllegalStateException` and creates nothing.

<a id="mjpeg-cap-02"></a>

### MJPEG-CAP-02: Early Stop and cancellation

**History.**

- Request Stop before the capture coroutine body runs.
- Request Stop while consent is held.
- Request Stop again with a different reason.
- Cancel one `awaitCleanup()` waiter.

**Expected.**

- **Stop before entry.** No Core call is made and nothing is acquired, and cleanup completes successfully without resources.
- **Stop during consent.** The consent request is cancelled, and cleanup continues without cancellation. It attempts foreground rollback.
- **Publication stops at once.** Stop revokes publication immediately: HTTP receives Stopping with no generation.
- **First reason wins.** The first accepted Stop reason is kept.
- **Waiters are passive.** `awaitCleanup()` neither starts nor stops capture. Cancelling one waiter leaves cleanup running and its result unchanged.

<a id="mjpeg-cap-03"></a>

### MJPEG-CAP-03: Foreground before projection

**History.** Grant consent in three variants: foreground preparation succeeds, Core reports that it failed, or it throws. Separately, cancel the attempt after promotion and before the grant arrives.

**Expected.**

- **Order.** MJPEG asks Core for the projection only after Core delivers the grant, which follows completed foreground preparation.
- **Failure after preparation began.** If the consent request throws after preparation started, the attempt records `Startup.foreground`.
- **Refusal result.** If Core returns a not-granted result, the attempt follows the refusal path without an error, whatever stage ended it.
- **Rollback.** Foreground rollback is attempted during cleanup.
- **Cancellation after promotion.** The attempt still owns foreground rollback.

<a id="mjpeg-cap-04"></a>

### MJPEG-CAP-04: Creation and handoff failures

**History.** Fail each step independently:

- projection acquisition
- the engine factory
- finishing projection creation at handoff
- subscription startup
- Engine start

Then race Stop against each of them.

**Expected.**

| Failing step | Recorded stage | Who stops the projection |
| --- | --- | --- |
| Projection acquisition | `Startup.projection` | Nothing reached MJPEG; cleanup still finishes Core's projection creation |
| Engine factory | `Engine.creation` | MJPEG stops the raw projection |
| Finishing creation at handoff | `Startup.projectionHandoff` | The Engine session (MJPEG stops it) |
| Subscription startup | `Engine.registration` | The Engine session and the failed subscription job |
| Engine start, genuine failure | `Engine.start` | The Engine session |

- **Normal stop during startup.** A `Stopped` result or cancellation before readiness ends the attempt without confirming startup. A closed encoder can return normally from `consumeFrames` and refuse the initial quality. In either case, check that media cleanup runs and no consent is saved.
- **Projection returned after Stop.** A projection that Core returns after Stop is still handed off and then stopped through the Engine session. Every owner that was acquired is settled.

**Evidence boundary.** A supplied subscription failure does not prove Android revocation.

## Parameters and state

<a id="mjpeg-cap-05"></a>

### MJPEG-CAP-05: Initial image mapping

**History.** Supply independently chosen image settings and compare the initial Engine parameters, JPEG quality and session configuration.

**Expected.**

- **Crop.** Enabled crop forwards all four insets. Disabled crop submits `CropInsetsPx.ZERO` and keeps the saved insets.
- **Scale mode.** A scale of 37.5% becomes `ScaleFactor(0.375)`.
- **Target mode.** Target mode submits the saved width, height and content mode, and keeps the dormant scale.
- **Unchanged values.** Region, rotation, mirror, color and frame rate go to Engine unchanged. JPEG quality goes directly to the encoder before Engine starts.
- **Session configuration.** MJPEG constructs one JPEG encoder with the selected backend for the whole attempt and passes it to Engine. The factory leaves Engine configuration and capture metrics at their defaults, following the default display. The adapter tests check the forwarded backend. The real composition and defaults are established by [reading the factory](../../../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureEngineAdapter.kt).
- **Engine ownership.** Geometry resolution and the resulting pixels belong to the Engine.

<a id="mjpeg-cap-06"></a>

### MJPEG-CAP-06: Latest parameters through startup

**History.**

- Change image settings during consent and the early startup steps, and propose an encoder change.
- Hold Engine `start()` and change settings while it is held.
- Change settings during reconfiguration and suspension.
- Hold a parameter submission while the Engine publishes a terminal state.
- Make `tryUpdate` return false.

**Expected.**

- **Initial settings.** After launching the subscription and before launching observers, the session reads the latest image settings and sends quality directly to JPEG. Engine `start()` receives the capture fields. Both receive edits saved during consent and earlier startup steps.
- **Edits while start is held.** A JPEG quality edit reaches JPEG even in Starting. Changed capture fields remain desired until the status is Active, Reconfiguring or Suspended. Engine may reach a running phase before `start()` returns.
- **Submission rules.** Each destination receives only changed values. A quality-only change issues no Engine update and leaves the capture phase unchanged.
- **No equal resubmission.** Already accepted values are skipped. MJPEG does not call `tryRetrySuspended`. The encoder stays fixed.
- **Stop is final.** After Stop is accepted, updates are ignored and can't revive capture.
- **Independent state collection.** A held submission doesn't block the separate state collector, which still accepts the terminal state and begins cleanup.
- **Closed admission.** A submission rejected because Engine admission has closed is logged. It leaves the attempt unchanged, the value stays unsubmitted, and MJPEG adds no retry loop.

<a id="mjpeg-cap-07"></a>

### MJPEG-CAP-07: Confirmed startup and state

**History.** Publish each Engine phase before and after Engine start returns. Combine them with a retained failure, an accepted Stop, and successful or failed cleanup.

**Expected.** The status follows this order of precedence:

| Condition | Status |
| --- | --- |
| A capture or cleanup failure is retained, cleanup failed, or the Engine is Failed | Failed |
| Cleanup succeeded | Stopped |
| Stop accepted, cleanup pending | Stopping |
| No Engine observation yet | WaitingForPermission |
| Engine NotStarted or Starting | Starting |
| Engine Active, Reconfiguring or Suspended | The matching status |
| Engine Stopped, cleanup pending | Stopping |

- **Suspended problems.** Suspended reports `InvalidRequest`, `CaptureUnavailable` and `ResourceExhausted` as separate problems.
- **Engine failure.** An Engine Failed records `Engine.state`. Later successful cleanup keeps the status Failed.
- **Confirmed startup.** Streaming requires a `Ready` result from Engine start and no accepted Stop. An Active state seen before start returned isn't enough, and a confirmed session stays streaming while Suspended.
- **First image is separate.** Confirmed startup can come before the first JPEG, so check image availability separately.

## Borrowed output

<a id="mjpeg-cap-08"></a>

### MJPEG-CAP-08: Borrowed output and generation fencing

**History.**

1. Deliver borrowed JPEGs that HTTP accepts, ignores or fails.
2. Reuse the source storage after the callback returns.
3. Change phase or generation while an offer is held.
4. Use a recognizable six-byte payload for the local copy check.

**Expected for generations.**

- **When generations change.** Active keeps the current generation or creates one. WaitingForPermission, Starting and Reconfiguring keep whatever generation exists, possibly none. Suspended, Stopping, Stopped and Failed revoke it.
- **HTTP sees every change.** HTTP receives every change of status or generation, in commit order, while the session's state gate is held.
- **Fresh sampling in the callback.** Each callback reads fresh Engine state before it samples the generation, so a fresh Active can reopen publication before the controller catches up.

**Expected for copying.**

- **Exact bytes.** Copied bytes are exactly six bytes with the fixture's payload, and any spare capacity in a reused buffer stays outside that prefix. The local fixture checks copying. The [device pipeline](09-integration.md#mjpeg-cfg-04) checks decoded JPEG content.
- **Pairing.** The copied JPEG stays paired with the generation that admitted it.
- **Stale offers.** No offer is made without a generation. A stale offer never invokes the copier and can't revive output.
- **Callback lifetime.** All access to the borrowed frame happens on the callback's thread, within that callback.
- **Copy failure.** Inject an exception after the copier is entered with sufficient destination capacity. No owned output is published. The session retains the exact cause at `Output.frame`, requests an Error Stop and still cleans up successfully. The capture failure remains observable. HTTP owns destination storage and checks publication admission. The [JPEG copy contract](../../../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) defines destination validation.

**Defensive inputs.** A conforming JPEG encoder and HTTP store never produce these, so label them as defensive:

- **Wrong copy count.** Make a copier that advertises six bytes return five or seven. The session records `IllegalStateException("Incomplete JPEG copy")` at `Output.frame`.
- **Unreadable metadata.** When reading the byte count or metadata fails, the session records that original cause rather than inventing a frame.

## Cleanup

Cleanup cancels the subscription and requests media stop before joining the subscription job. It then:

1. reads the current Engine statistics, samples JPEG with `snapshotStats()`, clears current FPS and refreshes Engine state. Later JPEG work can still change the [counters](../../../../../capture/encoder-jpeg/docs/usage.md#read-jpeg-statistics).
2. finishes Core's projection creation
3. waits for the consumer to complete
4. offers consent for reuse if eligible
5. releases the capture foreground, if media stopped and no cleanup step failed

Cleanup runs without cancellation once it has started. In these scenarios, **foreground release** means `leaveCaptureForeground`. It starts only for the owning attempt while instance and foreground admission are open. A successful release restores waiting foreground. During shutdown, destruction clears any remaining ownership ([CAP-13](#mjpeg-cap-13)).

<a id="mjpeg-cap-09"></a>

### MJPEG-CAP-09: Capture failure versus cleanup failure

**History.** Record a capture failure. Then fail media stop, foreground release or finishing projection creation, each independently.

**Expected.**

- **Pending startup.** A shutdown failure can arrive before the state observer sees a terminal state. The passive wait must end the attempt and record a media cleanup failure.
- **Both kept.** The first capture failure and the first cleanup failure both stay observable, and successful cleanup doesn't erase a capture failure.
- **Any required failure counts.** A failed required cleanup step makes cleanup unsuccessful.
- **Module consequence.** The controller turns unsuccessful cleanup into terminal module shutdown ([CTL-05](02-controller.md#mjpeg-ctl-05)).

<a id="mjpeg-cap-10"></a>

### MJPEG-CAP-10: Independent media and consumer receipts

**History.** Hold consumer completion and media stop. Release them in either order, and cancel one cleanup waiter.

**Expected.**

- **Both receipts.** Cleanup waits independently for [Engine `awaitStopped()`](../../../../../capture/engine/docs/usage.md#check-shutdown) and the exact [JPEG subscription job](../../../../../capture/encoder-jpeg/docs/usage.md#replace-a-subscriber). Foreground release waits for the consumer and depends on the media result.
- **No substitutes.** A cancelled waiter or a terminal Engine state can't stand in for consumer completion.
- **Callback wait.** Cancellation can precede the start of a selected callback. The subscription job must wait for that callback to finish.
- **Evidence boundary.** Supplied Engine stop and subscription receipts establish the adapter's cleanup ordering. Physical resource release requires separate evidence.

<a id="mjpeg-cap-11"></a>

### MJPEG-CAP-11: Rollback and remaining obligations

**History.** Fail the raw projection stop, foreground release or finishing projection creation, both before and after Engine handoff. Hold another cleanup step at the same time.

**Expected.**

- **Remaining steps continue.** The remaining applicable steps are still attempted, and the first cleanup failure is kept.
- **Media failure blocks release.** A failed media or raw projection stop suppresses foreground release.
- **Guard failure blocks release.** A failure to finish projection creation suppresses both consent reuse and foreground release.
- **Exact attempt.** Finishing projection creation always targets this attempt and never another one.

<a id="mjpeg-cap-12"></a>

### MJPEG-CAP-12: Consent reuse eligibility

**History.** Contrast a fully successful User or Shutdown stop with these cases:

- a System stop, such as screen-off, address loss or Android ending sharing
- an Error stop
- a startup failure
- refused consent
- a cleanup step that fails before reuse

**Expected.**

- **When consent is offered.** MJPEG offers consent back to Core only if all of these hold: startup succeeded, there is no capture or cleanup failure, the Stop reason is User or Shutdown, and the Engine ended in `Stopped(Requested)`. Android ending the projection gives `ProjectionStopped` and isn't eligible.
- **Failed offer.** A failed offer records `Cleanup.consentReuse` and makes cleanup unsuccessful.
- **Foreground after the offer.** Foreground release comes after the offer, so a later foreground failure can fail cleanup after consent was already saved.
- **Evidence boundary.** Supplied capture-access fixtures establish when MJPEG offers consent for reuse, not whether Android later reuses it.

## Service host and defensive inputs

<a id="mjpeg-cap-13"></a>

### MJPEG-CAP-13: Real MJPEG Service adapter

**History.** The [Service adapter suite](../../../src/test/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleServiceTest.kt) checks descriptor metadata and runs a real controller through `MjpegStreamingModuleService` with supplied HTTP and address-monitor owners:

1. Capture foreground promotion throws.
2. Waiting-foreground restoration throws.
3. The Service is destroyed unexpectedly.

**Expected.** Both foreground faults preserve their supplied cause and start cleanup of the original HTTP delivery and address monitor. Unexpected destruction reports module failure, starts those same cleanup owners and makes the module cleanup receipt false. Descriptor assertions retain the MJPEG ID, priority, Service class, notification slot and title resource.

**Evidence boundary.** These local histories establish MJPEG controller cleanup through its real Service adapter. They do not establish capture-session cleanup stages, physical release, Android admission or notification visibility.

<a id="mjpeg-cap-14"></a>

### MJPEG-CAP-14: Defensive observation failures

**History.** Where a faithful stimulus exists, fail Engine state observation and statistics observation separately. Also supply a Suspended state with a problem that the Engine contract doesn't allow.

**Expected.**

- **State observation failure.** It records `Engine.stateObservation`, ends capture with an Error stop and cleans up.
- **Statistics observation failure.** It is only logged. No values are invented, and capture success is unchanged.
- **Undocumented Suspended problem.** The Engine allows only three Suspended problems. Any other value makes the session's suspension problem throw when the controller reads it, which fails the module rather than one attempt.

**Evidence boundary.** These are defensive inputs ([evidence rule 6](../01-testing.md#evidence-rules)). The [session tests](../../../src/test/kotlin/io/screenstream/mjpeg/MjpegCaptureSessionContractsTest.kt) check how supplied flow failures affect capture and statistics. The suspension test checks the state accessor's exception. The log and controller outcomes follow from reading the production handlers.
