[Usage](usage.md) · Architecture

# Architecture

Screen Capture Engine owns the path from an Android `MediaProjection` to complete JPEG frames delivered to an application. It resolves image settings against changing capture geometry, coordinates GPU processing and JPEG encoding, and bounds production and delivery work.

The central design separates two questions: **is this work still useful to the current run?** and **has the component using its resources actually finished?** A new request can make an image obsolete immediately, but it cannot make an Android call, codec operation, or application callback return. This distinction shapes configuration, frame delivery, and shutdown.

[Usage](usage.md) owns integration and the complete caller contract. The [internal guide](../internal/README.md) extends this model with exact algorithms, failure handling, ABI rules, and verification methods.

## Contents

- [Capture run model](#capture-run-model)
- [Component and ownership model](#component-and-ownership-model)
- [Execution and coordination](#execution-and-coordination)
- [Requested and applied output](#requested-and-applied-output)
- [Android capture and JPEG pipeline](#android-capture-and-jpeg-pipeline)
- [Frame ownership and bounded delivery](#frame-ownership-and-bounded-delivery)
- [Session lifecycle](#session-lifecycle)
- [Observation model](#observation-model)
- [Performance and memory design](#performance-and-memory-design)

## Capture run model

### Host and engine boundaries

The application obtains Android capture authority and a [`MediaProjection`](https://developer.android.com/media/grow/media-projection) for the selected display or, where supported, app window. It maintains the required [`mediaProjection` foreground-service context](https://developer.android.com/develop/background-work/services/fgs/service-types#media-projection) and decides when capture should run. Transport, analysis, storage, access control, retention, and deletion of copied JPEGs belong to the application.

The engine owns capture, image processing, JPEG encoding, and delivery. The application supplies desired `ScreenCaptureParameters`; the engine combines them with capture dimensions and density to resolve an applied `CaptureOutputInfo`. Because a change can require preparation before it becomes usable, the newest request and the applied configuration are deliberately separate.

```mermaid
flowchart LR
    Host["App<br/>consent · service · lifetime"] -->|projection<br/>desired parameters| Engine["Capture Engine"]
    Engine -->|borrowed complete JPEG<br/>and output metadata| Callback["App callback"]
    Callback -->|copy during callback| Owned["App-owned bytes<br/>analyze · store · transport"]
```

### One session, one run

A `ScreenCaptureSession` owns one capture run; another run needs a new session and new host-provided projection authority. The host follows Android’s [consent requirements](https://developer.android.com/media/grow/media-projection#user_consent); the engine does not interpret consent or the projection’s origin. A successful `createSession()` transfers projection ownership to the session; a throwing factory leaves it with the application. The application stops every created session, including one that never starts; see [run a capture session](usage.md#run-a-capture-session).

## Component and ownership model

The engine separates **session decisions** from **resource ownership**. Session decisions describe the newest request, usable output, production timing, and final outcome. Resource owners know which Android objects, buffers, subscriptions, or callbacks remain in use and what must happen before they can be released. [`SessionCoordinator`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) matches requests with their results and coordinates changes across owners without merging their state or taking over their cleanup.

Four session owners divide the decisions:

- [`SessionLifecycle`](../src/main/kotlin/io/screenstream/capture/internal/session/lifecycle/SessionLifecycle.kt) decides whether start and production are allowed, whether first `Active` is still eligible, and which terminal outcome wins.
- [`SessionTopology`](../src/main/kotlin/io/screenstream/capture/internal/session/topology/SessionTopology.kt) combines the newest request, a revision identifying which request work belongs to, capture geometry, and resource readiness into an applied plan. It also retains the last applied output description and captured-content visibility.
- [`SessionProduction`](../src/main/kotlin/io/screenstream/capture/internal/session/production/SessionProduction.kt) manages fresh capture and output pacing, the latest reusable frame, production identity, and statistics accumulation.
- [`SessionDelivery`](../src/main/kotlin/io/screenstream/capture/internal/session/delivery/SessionDelivery.kt) tracks consumer registration, frame handoff, and when a registration can finish unregistering.

Four physical owners manage work and its resources:

- [`SessionMetricsOwner`](../src/main/kotlin/io/screenstream/capture/internal/metrics/SessionMetricsOwner.kt) attaches the metrics subscription and owns its close attempt.
- [`SessionCaptureOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/SessionCaptureOwner.kt) owns the projection, virtual display, target surface, EGL and OpenGL ES (GLES) resources, and readback. EGL manages the graphics context and surfaces; GLES performs the GPU drawing and readback.
- [`EncodingOwner`](../src/main/kotlin/io/screenstream/capture/internal/encoding/EncodingOwner.kt) owns the RGBA buffer, its temporary loan to Capture, backend state, and tentative encoded bytes.
- [`DeliveryOwner`](../src/main/kotlin/io/screenstream/capture/internal/delivery/DeliveryOwner.kt) owns callback scheduling and entry, the temporary frame borrow, and callback return.

Until a successful first Control entry transfers them to their long-lived owners, [`BootstrapOwnership`](../src/main/kotlin/io/screenstream/capture/internal/session/BootstrapOwnership.kt) holds the accepted projection and any created Control and Capture lanes; see [startup and first Active](#startup-and-first-active).

The following diagram shows coordination relationships, not physical threads or a frame's route:

```mermaid
flowchart TB
    API["Public session API"] --> Coordinator["SessionCoordinator"]
    Coordinator --> Storage
    Coordinator --> Decisions["Session owners<br/>Lifecycle · Topology · Production · SessionDelivery"]
    Coordinator --> Links["Typed links<br/>match operations and returned results"]
    Coordinator --> Metrics["Metrics owner"]
    Coordinator --> Runtime
    Links --> EncodingDelivery["Encoding · Delivery owners"]
    Links --> CaptureOwner["Capture owner"]
    Decisions -->|Production · SessionDelivery| Storage
    EncodingDelivery --> Storage["Encoded storage"]
    EncodingDelivery --> Runtime
    CaptureOwner --> Runtime["Runtime<br/>lanes · dispatch · clocks · serial slots"]
    Metrics --> Runtime
```

Runtime mechanisms schedule and serialize work without deciding session policy. Storage types hold immutable payloads and frame identity without deciding which output is current. These boundaries allow a late operation to finish its own cleanup even after the session has stopped accepting useful work.

## Execution and coordination

### Lanes and queue-less work

The Control `Handler` lane drives Coordinator reconciliation and frame production. Public calls and owner callbacks enter through the session gates (locks protecting shared session decisions), so coordinated state can also change on their calling threads. The scheduled startup-expiry task runs on a separate scheduler, so startup can expire while Bootstrap is still building the lanes on shared worker execution.

The Capture `Handler` lane serializes projection operations, target management, EGL, GLES, readback, and physical retirement, providing the thread-affine access required by graphics resources. Android projection notifications arrive through an explicit Handler on the application's [main Looper](https://developer.android.com/reference/android/os/Looper#getMainLooper()), which the session neither creates nor retires. Those short callbacks only forward identity-checked Capture facts and request owner work; graphics work and Capture cleanup execute on Capture.

Metrics, Encoding, and Delivery each use a [`SerialTaskSlot`](../src/main/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlot.kt) over shared non-inline worker execution. Each slot permits one accepted or entered operation. A slot is neither a dedicated thread nor a queue of work waiting behind a busy owner.

Acceptance, entry, a recorded result, and slot release are separate boundaries. Definite rejection proves non-entry and clears only that attempt. Acceptance promises neither entry nor return. After the dispatcher returns acceptance, entry and release can occur before the slot’s `trySubmit()` returns. A result can be recorded while the task body is still running. Only a normal return of an accepted task body releases the slot, so a throwing or nonreturning task keeps it occupied, and neither a recorded result nor shutdown can authorize a successor. Encoding reports accepted task results after slot release. Delivery can report a callback failure before slot release and stage closure afterward. [Dispatch and completion evidence](../internal/01-session/coordination.md#dispatch-and-completion-evidence) defines each boundary.

### Gates, currentness, and typed links

When a decision needs both session gates, Coordinator takes them in the fixed `publicationGate → sessionGate` order. Android calls, codec work, dispatch, waiting, application callbacks, payload copies, cleanup, clocks, and Flow assignments run with both gates released. Coordinator reserves ordinary State and Stats publication under the gates, assigns the value outside them, then settles the reservation before dependent work continues; see [ordinary publication](../internal/01-session/coordination.md#ordinary-publication).

A result must identify the operation and resources that produced it. The typed links preserve that connection:

- [`SessionCaptureLink`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCaptureLink.kt) matches Open, Apply, and Read requests and projection, Target, resize, visibility, source, and read-return facts.
- [`SessionEncodingLink`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionEncodingLink.kt) matches backend reconciliation, buffer loans, and encoding results.
- [`SessionDeliveryLink`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionDeliveryLink.kt) matches frame offers, callback handoffs, failures, and physical close.

Coordinator then decides whether a result is still useful. A result from a superseded revision cannot become current output, but it still belongs to the operation that must return its resources. Some results also report the health of a shared owner or backend, such as a capture-owner invalidation or a Native backend rejection, and can change current readiness even when the triggering image is obsolete. Neither old pixels nor late health information can revive a run whose terminal outcome has been fixed.

Capture and Encoding do not call each other. [`SessionReadBridge`](../src/main/kotlin/io/screenstream/capture/internal/session/production/SessionReadBridge.kt) binds one Capture read to one exact Encoding-owned RGBA loan. Once the bridge is installed, settlement requires a matching Capture return or definite rejection before entry. Definite rejection permits only discard. A new revision or stop request supplies no settlement evidence. [Coordination](../internal/01-session/coordination.md) owns the detailed lock, wake, and progress rules.

## Requested and applied output

### Why output is resolved

Image settings are meaningful only in combination with the captured content's geometry. A source region, crop, rotation, or target size can resolve differently after an app-window resize or display change. `ScreenCaptureParameters` therefore describes the desired value; `CaptureOutputInfo` describes the applied settings and resolved geometry.

Running and terminal states report the request they represent as `requestedParameters`. If the current request cannot be applied, it remains visible there, and a resulting `Suspended` or `Failed` state reports the problem; the engine does not silently replace it with a different request. A superseded request may never appear in a running snapshot.

Three decisions must remain distinct:

- **Applying a configuration** establishes a usable image and encoding path, which `Active.outputInfo` describes; production opens only after the engine confirms that this `Active` publication is still current. It does not prove that a JPEG has been produced. Historical `lastOutputInfo` records the last applied configuration.
- **Committing encoded bytes** turns a complete tentative JPEG into an immutable payload. The image may already be obsolete by then.
- **Committing output** accepts a still-current payload for output and assigns its sequence, timestamp, and `CaptureOutputInfo`. Delivery is a later opportunity, not part of that commitment.

`updateParameters()` records the newest request without waiting for preparation. Work keeps the configuration it started with: each `EncodedFrame.outputInfo` describes that frame, so an already admitted callback, or a cached frame kept by a pacing-only update, can carry older metadata than `Active.outputInfo`. See [change capture parameters](usage.md#change-capture-parameters) for update and retry rules.

### Capture size and density

The approved projection supplies the content. `CaptureMetricsSource` supplies dimensions, density, and availability used to configure its capture. Metrics readiness also requires the session to adopt the handle returned by `subscribe()`, and the metrics owner owns that handle's single close attempt, even when it arrives after the subscription is no longer needed.

On API 24–33, the selected metrics source supplies width, height, and density. On API 34+, positive metrics allow provisional preparation while the engine waits for a valid [`onCapturedContentResize()`](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback#onCapturedContentResize(int,%20int)). Provisional preparation uses a full-source capture target and neutral output plan. It can prepare resources, but does not validate the requested final geometry or make the run `Active`.

After authoritative resize dimensions arrive, [`SessionPlanResolution`](../src/main/kotlin/io/screenstream/capture/internal/session/topology/SessionPlanResolution.kt) resolves the requested selection, crop, rotation, mirror, sizing, and checked RGBA layout. Adopted resize dimensions remain authoritative for the run; metrics continue to supply density and availability. [Select capture metrics](usage.md#select-capture-metrics) explains the source choices and their caller obligations.

Captured-content visibility is a separate observation. A hidden-content report does not change geometry or itself pause or stop capture.

### Reconfiguration and target replacement

An unequal parameter update records a new pending revision and immediately makes older production ineligible for output. Control adopts that revision before reconciliation. Metrics, adopted resize, and backend readiness changes can also require a new plan. Coordinator pauses affected production. When changing an applied path, it publishes the applicable paused state, resolves the newest request, and then dispatches Capture Apply or Encoding reconciliation as needed. Production resumes only when the same revision and plan are current across the required owners and the resulting `Active` publication passes its currentness check.

A resize notification is recorded first and becomes a new revision only when Control adopts it. Until then, a completed old-plan result can still commit only if its revision matches both the pending request and the applied plan and all other output checks pass; [geometry adoption](../internal/01-session/session.md#configuration-and-geometry-adoption) defines the exact rule.

Reconfiguration keeps the run’s sole virtual display and reuses a compatible Target when possible. After candidate setup fails before attachment, reuse of the old graph requires proved rollback and healthy EGL. Capture retains uncertain resources for retirement. [Target replacement](../internal/02-capture/capture.md#target-replacement) defines when the candidate becomes current, when the plan is installed, and which resources remain owned if a platform call fails or never returns. Brief visual transients can occur while Android applies new geometry, as described under [Change capture parameters](usage.md#change-capture-parameters).

## Android capture and JPEG pipeline

### From MediaProjection to complete JPEG

Android sends projected content through [`MediaProjection.createVirtualDisplay()`](https://developer.android.com/reference/kotlin/android/media/projection/MediaProjection#createvirtualdisplay) into an engine-provided [`Surface`](https://developer.android.com/reference/kotlin/android/view/Surface). Its [`SurfaceTexture`](https://developer.android.com/reference/kotlin/android/graphics/SurfaceTexture) exposes the newest captured image as an external OpenGL ES texture.

The diagram follows the data from one fresh image to application-owned bytes. Its arrows show the image path, not direct calls between owners; Coordinator arranges each handoff.

```mermaid
flowchart TB
    Android["Android capture<br/>Surface → SurfaceTexture"] --> Capture["Capture<br/>GPU transform and RGBA readback"]
    Capture --> Encoding["Encoding<br/>complete immutable JPEG payload"]
    Encoding --> Commit["Session output commit<br/>currentness · identity · metadata"]
    Commit --> Delivery["Delivery<br/>borrowed EncodedFrame callback"]
    Delivery --> App["App-owned bytes<br/>copied during the callback"]
```

The ownership transitions explain what can safely happen at each step:

1. Before readback, Encoding loans its RGBA carrier to Capture through Coordinator and `SessionReadBridge`. Capture does not acquire ownership of that buffer.
2. After a matching read return, Coordinator asks Encoding to settle the exact loan by accepting current, admitted input from a successful read for encoding, or by discarding the loan. The read return itself does not make the carrier reusable.
3. Encoding returns a complete immutable payload. Coordinator checks currentness before assigning output identity; an obsolete payload cannot become output.
4. Delivery offers the published frame through a callback. The application can copy bytes before returning; return revokes the borrow. Callback-result recording and release of the worker slot remain separate events.

Every asynchronous result is checked before useful work continues. Application copying is optional; output commitment does not guarantee callback delivery.

### One final-size processing path

[`GLRenderer`](../src/main/kotlin/io/screenstream/capture/internal/capture/GLRenderer.kt) combines selection, crop, rotation, mirroring, sizing, and color processing in one final-size draw. At cut edges it clamps sampling to the retained edge-pixel centers, while uncut edges keep whole-image bounds; it then applies the `SurfaceTexture` transform and reads back tight, top-down, opaque RGBA. Color processing assumes SDR and nominal sRGB. See [image processing rules](../internal/02-capture/image-pipeline.md) and [color assumptions and limits](usage.md#color-assumptions-and-limits).

Eligible full-source downscales on API 32+ can request a smaller, aspect-matched target. The virtual display uses the selected target's extent, including a larger compatible target retained on reuse. Logical source geometry still defines image coordinates and metadata. Android controls actual producer-buffer allocation and may resample content upstream; the renderer cannot undo that resampling. See [target selection and reuse](../internal/02-capture/image-pipeline.md#target-selection-and-reuse).

### Graphics validity and cleanup

GLES work requires the binding thread and the exact current EGL display, context, and read and draw surfaces. [`EglOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/EglOwner.kt) verifies that tuple when it binds. Each later GLES group checks the recorded binding and graphics health on the owning thread. After a normal command return or a contained `Exception`, each group checks for GL errors; a failure established at that boundary makes the whole GL graph unusable: its names are neither reused nor individually deleted, and only retirement of that exact EGL namespace can settle them. Capture retains uncertain resources until it has evidence to release them. See [GLES validity and failure scope](../internal/02-capture/capture.md#gles-validity-and-failure-scope) and [EGL retirement proofs](../internal/02-capture/capture.md#egl-retirement-proofs).

### JPEG backend seam

The Framework backend copies RGBA into a reusable Android bitmap, converting rows where needed, then writes JPEG bytes through [`Bitmap.compress()`](https://developer.android.com/reference/kotlin/android/graphics/Bitmap#compress) into managed segments. The Native backend uses a native RGBA carrier and NDK [`AndroidBitmap_compress()`](https://developer.android.com/ndk/reference/group/bitmap#androidbitmap_compress), available from API 30.

Native JPEG segments cross JNI through a synchronous borrowed view and are copied into managed arrays before the native segment is freed. Counts and completion checks distinguish bytes the native writer accepted from bytes successfully copied, and only a complete successful transaction can become an immutable payload. This is a controlled copy boundary, not end-to-end zero-copy; the [native ABI contract](../internal/03-output/native-abi.md) specifies the checks.

`JpegBackendPolicy.Auto` separates native availability from session health. Sessions that share the SDK’s defining class loader share the first classified library-load result. When loading succeeds, a session probes platform compressor support when it first needs to establish Native health. Clean library-load unavailability or a normal unsupported-compressor result selects Framework. A safely classified Native compression rejection drops that frame without retry and disables Native for the rest of the session; later reconciliation selects Framework, which can reuse a compatible retained native carrier. Other failures keep their normal meaning. `FrameworkOnly` makes no optional Native calls. Both backends preserve the same public geometry, ownership, observation, and delivery contracts.

## Frame ownership and bounded delivery

### Immutable storage and frame identity

Encoding builds tentative bytes inside [`ManagedEncodedTransaction`](../src/main/kotlin/io/screenstream/capture/internal/encoding/ManagedEncodedTransaction.kt). Closing the producer ends writes; it does not commit the result. Successful commitment validates the payload, normalizes a partial tail where necessary, and transfers exclusive ownership of the segment arrays into [`ImmutableEncodedPayload`](../src/main/kotlin/io/screenstream/capture/internal/storage/ImmutableEncodedPayload.kt). The payload is immutable through ownership, without flattening the segments into a second full JPEG array.

[`PublishedFrame`](../src/main/kotlin/io/screenstream/capture/internal/storage/PublishedFrame.kt) adds sequence, output-commit timestamp, and `CaptureOutputInfo` to a payload accepted for output. A fresh output commit pairs newly encoded bytes with new identity; cached-first delivery to a new consumer reuses an existing published frame, including its identity, without re-encoding.

### Borrowed frames and app-owned bytes

Delivery exposes a borrowed `EncodedFrame` only inside the exact callback and on its callback thread; return revokes access. Immutable metadata values and copied bytes can outlive that boundary. Because the application never owns engine storage, encoded payloads can be reused safely for cached-first delivery without imposing an application retention policy.

Callbacks for one registration are serialized on shared worker execution, without a promise that successive callbacks use the same physical thread. A callback already admitted when reconfiguration or shutdown begins keeps its original frame identity and metadata. See [frame handling](usage.md#handle-jpeg-frames).

### Backpressure and reusable JPEGs

Source availability is latest-value: a newer image can replace one not yet selected, without a public drop-counter entry. The engine allows one materialized production across the input loan, read, encode, and unpublished result. Delivery permits one physical callback handoff. If it is occupied, a later delivery opportunity is dropped and counted instead of queued. Slow consumers therefore do not create an internal backlog of JPEGs waiting for callbacks.

Fresh-image pacing and the cap on output commits use separate histories and avoid catch-up bursts; [frame timing](usage.md#frame-timing) defines their controls and resets. A cached-first offer can reuse the latest compatible frame, but it does not guarantee that a consumer and delivery slot will accept it.

## Session lifecycle

### Public phases

`NotStarted` is the initial state. `Starting` covers setup of the first usable path. `Active` reports an applied configuration; production opens once that publication is confirmed current, and `Active` does not mean that a first JPEG has been produced or delivered. `Reconfiguring` describes preparation of a changed path; `Suspended` records a recoverable current problem after the run has first become active. `Stopped` and `Failed` are permanent outcomes.

This diagram summarizes lifecycle paths. StateFlow collectors can skip intermediate assignments, including `Reconfiguring` before `Suspended`. Every nonterminal phase, including `NotStarted`, can also end; even a session that has not started can fail, for example if it cannot allocate a consumer registration identity and that failure wins terminal selection.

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

First `Active` requires the metrics subscription and observations, resolved topology, Capture readiness, Encoding readiness, and bootstrap facts to agree. It does not wait for a frame or callback. [`BootstrapOwnership`](../src/main/kotlin/io/screenstream/capture/internal/session/BootstrapOwnership.kt) owns the accepted projection and every created lane until first Control entry transfers them to their long-lived owners; if stop or failure wins first, bootstrap keeps the cleanup responsibility.

First-`Active` eligibility lasts ten seconds of elapsed realtime, including deep sleep, from a sample taken in `start()` before admission. An entered current check can fail startup with `CaptureUnavailable` at expiry. Reserving the first `Active` publication consumes the deadline; state assignment and the post-assignment currentness check can occur later. If that check is invalidated, an uncancelled `start()` stays pending until a later usable `Active` or a terminal outcome, without a new deadline. [Startup details](usage.md#startup-details) define the caller-visible timing and cancellation rules; [Session](../internal/01-session/session.md#first-active-and-start-settlement) owns the internal checks.

### Recoverable pauses and final outcomes

A changed request, metrics or resize information, or an eligible explicit retry can resume preparation from a recoverable pause. There is no retry timer or separate recovery controller; the same coordinator resolves the newest request against current resource readiness.

`Stopped` records a requested stop or an Android projection stop; `Failed` carries a stable problem category. The first stop or failure offer immediately closes ordinary admission and pauses production. Until the terminal claim, a higher-priority contender can still replace it: projection stop wins over requested stop, which wins over the first failure. Once claimed, the outcome cannot be changed by late work; see [terminal contenders and claim](../internal/01-session/session.md#terminal-contenders-priority-and-claim).

### Run outcome and resource release

Before the claim, Delivery fences queued callback entry and finalization accounts for eligible returned work. A callback that already entered may continue. The claim fixes the outcome and freezes statistics. The engine assigns final statistics before terminal state. The two flows expose independent snapshots, and outstanding work can miss the freeze.

Session completion also requires startup to be settled and the session’s projection-stop call to return normally. `stop()` requests shutdown and awaits that boundary; `requestStop()` closes ordinary admission before returning and does not await shutdown completion. A shutdown failure is separate from the run outcome and can be reported before that outcome is published.

Resource lifetime remains with each owner. An entered consumer callback, a retained encoding operation, or graphics cleanup can outlive session completion. Successful `unregister()` proves that no callback from that registration can newly enter and every entered callback has exited. It completes independently of session shutdown. The physical handoff can remain occupied afterward. Late returns settle only the resources they actually used. This permits a new session with independent projection authority while the app continues to protect shared callback resources. [Usage](usage.md#stop-a-capture-run) covers caller cleanup and cancellation; [Session retirement](../internal/01-session/session.md#retirement-and-later-sessions) defines the internal completion and ownership protocol.

## Observation model

The observation API separates decisions from measurements and supplementary context: `session.state` describes lifecycle, applied output, recoverable problems, and the final outcome; `session.stats` describes work and output; `session.diagnosticEvents` supplies best-effort context without replay, and its events can be lost or arrive out of sequence. Semantic owners choose State and Stats values. Coordinator orders their assignment, and the publisher assigns the prepared values.

The signals remain available after the run ends. State and statistics each expose a consistent latest value, but they are independent flows, not an atomic combined snapshot or a history of every transition. Doing work, incorporating its result into statistics, and publishing statistics are different events: a successfully encoded image can count even if it became obsolete, results processed after final statistics freeze cannot, and ordinary statistics publication is activity-driven rather than periodic.

Flow assignment runs outside the session gates, but a collector that executes inline can still delay the publishing call. Collectors must remain nonblocking and must not synchronously reenter session work that waits for publication. [Monitor capture](usage.md#monitor-capture) defines the fields, cadence, and interpretation.

## Performance and memory design

The design avoids building queues of expensive work. It coalesces source and configuration changes, applies fresh-image pacing before readback and compression, renders transforms in one final-size draw, and discards obsolete results before output commitment. Compatible targets, graphics objects, RGBA carriers, bitmap storage, and backend state can be reused while the required validity checks hold.

Segmented JPEG storage avoids an engine-side flattening copy, and cached delivery reuses a committed payload. Deliberate copies remain at bitmap, codec-output, JNI, and application ownership boundaries: `toByteArray()` allocates a contiguous application copy; `copyTo()` writes into storage the application already supplied.

Bounded concurrency is not a fixed byte budget. Geometry and compressed size determine buffer sizes, cached and borrowed frames can retain different payloads, and the application controls its own copies and queues. Nor do the work bounds guarantee prompt cleanup after an unreturned call or uncertain platform release. The engine bounds ordinary production and delivery while preserving ownership until it can establish what has actually finished.
