[Usage](usage.md) · Architecture · [Encoder plugin](encoder-plugin.md)

# Architecture

Screen Capture Engine owns the path from an Android `MediaProjection` to transformed RGBA8888 frames. It resolves image settings against changing capture geometry, coordinates GPU processing and readback, and bounds outstanding capture work.

The central design separates two questions: **is this work still useful to the current run?** and **has the component using its resources actually finished?** A new request can make an image obsolete immediately, but it cannot make an Android call or sink operation return. This distinction shapes configuration, frame submission and shutdown.

[Usage](usage.md) covers Android setup and the capture session API. [Implement a capture encoder](encoder-plugin.md) defines the plugin contract. The [internal guide](../internal/README.md) explains the underlying algorithms, failure handling, and verification.

## Contents

- [Capture run model](#capture-run-model)
- [Component and ownership model](#component-and-ownership-model)
- [Execution and coordination](#execution-and-coordination)
- [Requested and applied output](#requested-and-applied-output)
- [Capture and RGBA readback](#capture-and-rgba-readback)
- [Engine and encoder integration](#engine-and-encoder-integration)
- [Session lifecycle](#session-lifecycle)
- [Observation model](#observation-model)
- [Performance and memory design](#performance-and-memory-design)

## Capture run model

### Host and engine boundaries

The application obtains Android capture authority and a [`MediaProjection`](https://developer.android.com/media/grow/media-projection) for the selected display or, where supported, app window. It maintains the required [`mediaProjection` foreground-service context](https://developer.android.com/develop/background-work/services/fgs/service-types#media-projection) and decides when capture should run. Transport, analysis, storage, access control, retention, and deletion of frames retained by the application belong to the application.

The engine owns the projection, capture metrics and image processing. The host supplies a `CaptureEncoder`
for processing filled RGBA loans. Its session owns its prepared input layout and the RGBA storage it lends. The engine combines
desired `ScreenCaptureParameters` with capture dimensions and density to resolve an applied
`CaptureOutputInfo`. Preparing a new request may take time, so desired and applied settings are separate.

```mermaid
flowchart LR
    Host["App host"] -->|"projection and desired parameters"| Engine["Capture Engine"]
    Sink["EncoderSession"] -->|"RGBA loan"| Engine
    Engine -->|"filled RGBA and applied metadata, or discard"| Sink
```

### One session, one run

A `ScreenCaptureSession` owns one capture run; another run needs a new session and new host-provided projection authority. The host follows Android’s [consent requirements](https://developer.android.com/media/grow/media-projection#user_consent); the engine does not interpret consent or the projection’s origin. A successful `createSession()` transfers projection ownership to the session; a throwing factory leaves it with the application. The application stops every created session, including one that never starts; see [run a capture session](usage.md#run-a-capture-session).

## Component and ownership model

The engine separates **session decisions** from **resource ownership**. Session decisions describe the newest request, usable output, production timing, and final outcome. Resource owners know which Android objects, buffers, subscriptions, or callbacks remain in use and what must happen before they can be released. [`SessionCoordinator`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) matches requests with their results and coordinates changes across owners without merging their state or taking over their cleanup.

The core session owners divide the decisions:

- [`SessionLifecycle`](../src/main/kotlin/io/screenstream/capture/internal/session/lifecycle/SessionLifecycle.kt) decides whether start and production are allowed, whether first `Active` is still eligible, and which terminal outcome wins.
- [`SessionTopology`](../src/main/kotlin/io/screenstream/capture/internal/session/topology/SessionTopology.kt) combines the newest request, a revision identifying which request work belongs to, capture geometry, and resource readiness into an applied plan. It also retains the last applied output description and captured-content visibility.
- [`SessionProduction`](../src/main/kotlin/io/screenstream/capture/internal/session/production/SessionProduction.kt) manages one materialized capture operation, fresh capture pacing, exact read correlation, and capture statistics.

The physical owners manage work and its resources:

- [`SessionMetricsOwner`](../src/main/kotlin/io/screenstream/capture/internal/metrics/SessionMetricsOwner.kt) attaches the metrics subscription and owns its close attempt.
- [`SessionCaptureOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/SessionCaptureOwner.kt) owns the projection, virtual display, target surface, EGL and OpenGL ES (GLES) resources, and readback. EGL manages the graphics context and surfaces; GLES performs the GPU drawing and readback.

- [`EncoderSessionOwner`](../src/main/kotlin/io/screenstream/capture/internal/encoding/EncoderSessionOwner.kt) holds one fixed encoder session, correlates its preparation and tracks the exact outstanding loan. The plugin owns layout replacement, storage, downstream processing and physical retirement.

Until a successful first Control entry transfers them to their long-lived owners, [`BootstrapOwnership`](../src/main/kotlin/io/screenstream/capture/internal/session/BootstrapOwnership.kt) holds the accepted projection and any created Control and Capture lanes; see [startup and first Active](#startup-and-first-active).

The diagram shows coordination relationships. The resource owners can finish late cleanup after ordinary work is closed.

```mermaid
flowchart TB
    API["ScreenCaptureSession"] --> Coordinator["SessionCoordinator"]
    Coordinator --> Decisions["Lifecycle · Topology · Production"]
    Coordinator --> Links["Typed links"]
    Coordinator --> Metrics["Metrics owner"]
    Links --> Capture["Capture owner"]
    Links --> SinkOwner["Encoder session owner"]
    SinkOwner --> Sink["EncoderSession"]
    Capture --> Runtime["Control and Capture lanes · worker dispatch · clocks"]
    Metrics --> Runtime
    SinkOwner --> Runtime
```

Runtime mechanisms schedule and serialize work without deciding session policy. Owners retain resources
until their own evidence establishes that those resources can be released.

## Execution and coordination

### Lanes and queue-less work

The Control `Handler` lane drives Coordinator reconciliation and frame production. Public calls and owner callbacks enter through the session gates (locks protecting shared session decisions), so coordinated state can also change on their calling threads. The scheduled startup-expiry task runs on a separate scheduler, so startup can expire while Bootstrap is still building the lanes on shared worker execution.

The Capture `Handler` lane serializes projection operations, capture-side graphics target management, EGL, GLES, readback, and physical retirement, providing the thread-affine access required by graphics resources. Android projection notifications arrive through an explicit Handler on the application's [main Looper](https://developer.android.com/reference/android/os/Looper#getMainLooper()), which the session neither creates nor retires. Those short callbacks only forward identity-checked Capture facts and request owner work; graphics work and Capture cleanup execute on Capture.

Metrics uses a [`SerialTaskSlot`](../src/main/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlot.kt) over shared non-inline worker execution. The slot permits one accepted or entered operation. A slot is neither a dedicated thread nor a queue of work waiting behind a busy owner.

Acceptance, entry, a recorded result, and slot release are separate boundaries. Definite rejection proves non-entry and clears only that attempt. Acceptance promises neither entry nor return. After the dispatcher returns acceptance, entry and release can occur before the slot’s `trySubmit()` returns. A result can be recorded while the task body is still running. Only a normal return of an accepted task body releases the slot, so a throwing or nonreturning task keeps it occupied, and neither a recorded result nor shutdown can authorize a successor. [Dispatch and completion evidence](../internal/01-session/02-coordination.md#dispatch-and-completion-evidence) defines each boundary.

### Gates, currentness, and typed links

When a decision needs both session gates, Coordinator takes them in the fixed `publicationGate → sessionGate` order. Android calls, dispatch, waiting, plugin and application callbacks, cleanup, clocks, and Flow assignments run with both gates released. Coordinator reserves ordinary State and Stats publication under the gates, assigns the value outside them, then settles the reservation before dependent work continues; see [ordinary publication](../internal/01-session/02-coordination.md#ordinary-publication).

A result must identify the operation and resources that produced it. The typed links preserve that connection:

- [`SessionCaptureLink`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCaptureLink.kt) matches Open, Apply, and Read requests and projection, Target, resize, visibility, source, and read-return facts.
- [`SessionEncodingLink`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionEncodingLink.kt) matches input preparation, buffer loans and asynchronous encoder results to the operations that produced them.

Coordinator then decides whether a result is still useful. A result from a superseded revision cannot become current output, but it still belongs to the operation that must return its resources. Some results also report owner-wide health and can change current readiness even when the triggering image is obsolete. Neither old pixels nor late health information can revive a run whose terminal outcome has been fixed.

[`SessionReadBridge`](../src/main/kotlin/io/screenstream/capture/internal/session/production/SessionReadBridge.kt)
binds one Capture read to one exact plugin-owned RGBA loan. Once the bridge is installed, its matching
Capture return or definite rejection before entry lets the engine settle the loan. On definite rejection, the
engine discards the loan.
A new revision or stop request supplies no settlement evidence. A result from a superseded revision can
still carry owner-wide health evidence such as capture-owner invalidation. It cannot authorize old pixels
or revive a terminal run. [Coordination](../internal/01-session/02-coordination.md) owns the exact rules.

## Requested and applied output

### Why output is resolved

Image settings are meaningful only in combination with the captured content's geometry. A source region, crop, rotation, or target size can resolve differently after an app-window resize or display change. `ScreenCaptureParameters` therefore describes the desired value; `CaptureOutputInfo` describes the applied settings and resolved geometry.

Running and terminal states report the request they represent as `requestedParameters`. If the current request cannot be applied, it remains visible there, and a resulting `Suspended` or `Failed` state reports the problem; the engine does not silently replace it with a different request. A superseded request may never appear in a running snapshot.

Applying a configuration establishes a usable image and prepared RGBA input. `Active.outputInfo` describes this
configuration, and production opens only after the engine confirms that the `Active` publication is still current.
Historical `lastOutputInfo` records the last applied configuration. An applied configuration can precede the
first submitted frame.

`updateParameters()` records the newest request without waiting for preparation. Work keeps the configuration
it started with. `EncoderInputResult.Borrowed.submit(revision, presentationTimeNs, onComplete)` supplies the exact applied revision and capture-grant timestamp for those pixels. The engine tracks the
adopted revision separately from the physical target. A compatible target can remain usable across revisions,
and an exact read always remains bound to the loan it was granted. [Change capture parameters](usage.md#change-capture-parameters)
owns update admission and retry.

### Capture size and density

The approved projection supplies the content. `CaptureMetricsSource` supplies dimensions, density, and availability used to configure its capture. Metrics readiness also requires the session to adopt the handle returned by `subscribe()`, and the metrics owner owns that handle's single close attempt, even when it arrives after the subscription is no longer needed.

On API 24–33, the selected metrics source supplies width, height, and density. On API 34+, positive metrics allow provisional preparation while the engine waits for a valid [`onCapturedContentResize()`](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback#onCapturedContentResize(int,%20int)). Provisional preparation uses a full-source capture target and neutral output plan. It can prepare resources, but does not validate the requested final geometry or make the run `Active`.

After authoritative resize dimensions arrive, [`SessionPlanResolution`](../src/main/kotlin/io/screenstream/capture/internal/session/topology/SessionPlanResolution.kt) resolves the requested selection, crop, rotation, mirror, sizing, and checked RGBA layout. Adopted resize dimensions remain authoritative for the run; metrics continue to supply density and availability. [Select capture metrics](usage.md#select-capture-metrics) explains the source choices and their caller obligations.

Captured-content visibility is a separate observation. A hidden-content report does not change geometry or itself pause or stop capture.

### Reconfiguration and target replacement

An unequal parameter update records a new pending revision and immediately makes older production ineligible for a new submission decision. Control adopts that revision before reconciliation. Metrics, adopted resize, and active sink readiness changes can also require a new plan. Coordinator pauses affected production. When changing an applied path, it publishes the applicable paused state, resolves the newest request, and then dispatches Capture Apply or sink reconciliation as needed. Production resumes only when the same revision and plan are current across the required owners and the resulting `Active` publication passes its currentness check.

A resize notification is recorded first and becomes a new revision only when Control adopts it. Until then, a completed old-plan read can still be accepted only if its revision matches both the pending request and the applied plan and admission remains open. [Geometry adoption](../internal/01-session/01-session.md#configuration-and-geometry-adoption) defines the exact rule.

Reconfiguration keeps the run’s sole virtual display and reuses a compatible Target when possible. After candidate setup fails before attachment, reuse of the old graph requires proved rollback and healthy EGL. Capture retains uncertain resources for retirement. [Target replacement](../internal/02-capture/01-capture.md#target-replacement) defines when the candidate becomes current, when the plan is installed, and which resources remain owned if a platform call fails or never returns. Brief visual transients can occur while Android applies new geometry, as described under [Change capture parameters](usage.md#change-capture-parameters).

## Capture and RGBA readback

Android sends projected content through [`MediaProjection.createVirtualDisplay()`](https://developer.android.com/reference/kotlin/android/media/projection/MediaProjection#createvirtualdisplay) into an engine-provided [`Surface`](https://developer.android.com/reference/kotlin/android/view/Surface). Its [`SurfaceTexture`](https://developer.android.com/reference/kotlin/android/graphics/SurfaceTexture) exposes the newest captured image as an external OpenGL ES texture. The surface is the Android capture input. The encoder session lends an RGBA buffer, and the engine writes the transformed pixels into it.

```mermaid
flowchart LR
    Android["MediaProjection · VirtualDisplay"] --> SurfaceTexture["Input SurfaceTexture · external OES"]
    SurfaceTexture --> Draw["Final-size draw"]
    Draw --> Read["Read into exact RGBA loan"]
    Read --> Decision["Check revision and admission"]
    Decision -->|"current filled read"| Submit["submit"]
    Decision -->|"obsolete, failed, or rejected"| Discard["discard"]
```

The plugin retains ownership of the buffer throughout the loan. Control establishes the fresh grant and decides
whether to submit or discard. The exact read return or definite rejection before entry permits handback.
A late return permits handback of that read's loan, even after terminal state is assigned.

### One final-size processing path

[`GLRenderer`](../src/main/kotlin/io/screenstream/capture/internal/capture/GLRenderer.kt) combines selection, crop, rotation, mirroring, sizing, and color processing in one final-size draw. At cut edges it clamps sampling to the retained edge-pixel centers, while uncut edges keep whole-image bounds; it then applies the `SurfaceTexture` transform and reads back tight, top-down, opaque RGBA. Color processing assumes SDR and nominal sRGB. See [image processing rules](../internal/02-capture/03-image-pipeline.md) and [color assumptions and limits](usage.md#color-assumptions-and-limits).

Eligible full-source downscales on API 32+ can request a smaller, aspect-matched target. The virtual display uses the selected target's extent, including a larger compatible target retained on reuse. Logical source geometry still defines image coordinates and metadata. Android controls actual producer-buffer allocation and may resample content upstream; the renderer cannot undo that resampling. See [target selection and reuse](../internal/02-capture/03-image-pipeline.md#target-selection-and-reuse).

### Graphics validity and cleanup

GLES work requires the binding thread and the exact current EGL display, context, and read and draw surfaces. [`EglOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/EglOwner.kt) verifies that tuple when it binds. Each later GLES group checks the recorded binding and graphics health on the owning thread. After a normal command return or a contained `Exception`, each group checks for GL errors; a failure established at that boundary makes the whole GL graph unusable: its names are neither reused nor individually deleted, and only retirement of that exact EGL namespace can settle them. Capture retains uncertain resources until it has evidence to release them. See [GLES validity and failure scope](../internal/02-capture/01-capture.md#gles-validity-and-failure-scope) and [EGL retirement proofs](../internal/02-capture/01-capture.md#egl-retirement-proofs).

### Source pacing and bounded work

Source availability is latest-value. A newer source image can replace one not yet selected without adding a
production drop. Control applies the source cadence before authorizing an exact read. There is one materialized
fresh production and at most one outstanding read. A busy sink can trigger reconsideration of retained work
with its scoped availability event. Configuration changes and source opportunities are coalesced, and missed
cadence grants do not cause a catch-up burst. [Production](../internal/01-session/03-production.md) defines the
rational cadence, wake and accounting rules.

## Engine and encoder integration

The engine checks readiness for the exact definitive plan's layout. Matching dimensions can let the plugin
reuse its resources during preparation. The engine hands the exact filled loan back to the fixed
`EncoderSession` with applied capture metadata, capture-grant time, and live revision status. The plugin
owns what happens to the pixels after handback.

When `submit` returns `Transferred`, the engine's loan ends and the plugin takes responsibility for deferred work.
Ordinary capture production still waits until the engine consumes the exact result. Terminal freeze can discard
that result's session effects while the plugin continues to own unsettled work. See
[Implement a capture encoder](encoder-plugin.md) for the public contract.

## Session lifecycle

### Public phases

`NotStarted` is the initial state. `Starting` covers setup of the first usable path. `Active` reports an applied configuration; production opens once that publication is confirmed current, and the first frame may still be pending. `Reconfiguring` describes preparation of a changed path; `Suspended` records a recoverable current problem after the run has first become active. `Stopped` and `Failed` are permanent outcomes.

This diagram summarizes lifecycle paths. StateFlow collectors can skip intermediate assignments, including `Reconfiguring` before `Suspended`. Every nonterminal phase, including `NotStarted`, can also end.

```mermaid
stateDiagram-v2
    [*] --> NotStarted
    NotStarted --> Starting
    Starting --> Active
    Active --> Reconfiguring
    Reconfiguring --> Active
    Active --> Suspended
    Reconfiguring --> Suspended
    Suspended --> Reconfiguring
    Suspended --> Active
    state "Stopped or Failed" as Terminal
    NotStarted --> Terminal
    Starting --> Terminal
    Active --> Terminal
    Reconfiguring --> Terminal
    Suspended --> Terminal
```

### Startup and first Active

First `Active` requires the metrics subscription and observations, resolved topology, Capture readiness, encoder input readiness, and bootstrap facts to agree. It does not wait for a source frame or submission. [`BootstrapOwnership`](../src/main/kotlin/io/screenstream/capture/internal/session/BootstrapOwnership.kt) owns the accepted projection and every created lane until first Control entry transfers them to their long-lived owners; if stop or failure wins first, bootstrap keeps the cleanup responsibility.

First-`Active` eligibility lasts ten seconds of elapsed realtime, including deep sleep, from a sample taken in `start()` before admission. An entered current check can fail startup with `CaptureUnavailable` at expiry. Reserving the first `Active` publication consumes the deadline; state assignment and the post-assignment currentness check can occur later. If that check is invalidated, an uncancelled `start()` stays pending until a later usable `Active` or a terminal outcome, without a new deadline. [Startup details](usage.md#startup-details) define the caller-visible timing and cancellation rules; [Session](../internal/01-session/01-session.md#first-active-and-start-settlement) owns the internal checks.

### Recoverable pauses and final outcomes

A changed request, metrics or resize information, or an eligible explicit retry can resume preparation from a recoverable pause. There is no retry timer or separate recovery controller; the same coordinator resolves the newest request against current resource readiness.

`Stopped` records a requested stop or an Android projection stop; `Failed` carries a stable problem category. The first stop or failure offer immediately closes ordinary admission and pauses production. Until the terminal claim, a higher-priority contender can still replace it: projection stop wins over requested stop, which wins over the first failure. Once claimed, the outcome cannot be changed by late work; see [terminal contenders and claim](../internal/01-session/01-session.md#terminal-contenders-priority-and-claim).

### Run outcome and resource release

The first terminal contender closes ordinary admission. Before the terminal claim, the engine attempts the
plugin cutoff and accounts for eligible returned work. A caught cutoff exception permits the claim but blocks
normal plugin close dispatch. Returned reads still need exact settlement, and an entered plugin operation can
continue. The claim fixes the outcome and freezes statistics. The engine assigns final statistics before
terminal state. The two flows expose independent snapshots, and outstanding work can miss the freeze.

Session completion also requires startup to be settled and the session’s projection-stop call to return normally. `stop()` requests shutdown and awaits that boundary; `requestStop()` closes ordinary admission before returning and does not await shutdown completion. A shutdown failure is separate from the run outcome and can be reported before that outcome is published.

Resource lifetime remains with each owner. Graphics cleanup, unresolved reads and encoder layout or session retirement can outlive session completion. Late returns settle only the resources they actually used. A new run can proceed with independent projection authority and its own encoder session. [Usage](usage.md#stop-a-capture-run) covers caller cleanup and cancellation; [Session retirement](../internal/01-session/01-session.md#retirement-and-later-sessions) defines the internal completion and ownership protocol.

## Observation model

The observation API separates decisions from measurements and supplementary context: `session.state` describes lifecycle, applied output, recoverable problems, and the final outcome; `session.stats` measures capture input work; `session.diagnosticEvents` supplies best-effort context without replay, and its events can be lost or arrive out of sequence. Semantic owners choose State and Stats values. Coordinator orders their assignment, and the publisher assigns the prepared values.

The signals remain available after the run ends. State and statistics each expose a consistent latest value, but they are independent flows, not an atomic combined snapshot or a history of every transition. Doing work, incorporating its result into statistics, and publishing statistics are different events: a successful returned read can contribute to readback duration even if it became obsolete, results processed after final statistics freeze cannot, and ordinary statistics publication is activity-driven rather than periodic.

Flow assignment runs outside the session gates, but a collector that executes inline can still delay the publishing call. Collectors must remain nonblocking and must not synchronously reenter session work that waits for publication. [Monitor capture](usage.md#monitor-capture) defines the fields, cadence, and interpretation.

## Performance and memory design

The design avoids building queues of expensive work. It coalesces source and configuration changes, applies fresh-image pacing before readback, renders transforms in one final-size draw, and discards obsolete reads. Compatible targets, graphics objects and RGBA buffers can be reused while the required validity checks hold.

The readback uses the sink's exact direct RGBA range and does not allocate a separate full-frame CPU
intermediary inside the engine. Geometry still determines the size of a frame and the live target. Bounded
concurrency does not impose a fixed byte budget or guarantee prompt cleanup after an unreturned call or
uncertain platform release. The engine preserves ownership until it can establish what has finished.
