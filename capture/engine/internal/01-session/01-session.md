# Session lifecycle and configuration

[Architecture](../../docs/architecture.md#session-lifecycle) explains the run model, and [Usage](../../docs/usage.md#run-a-capture-session) defines caller operations, cancellation, and recovery. [Coordination](02-coordination.md) covers locking, result correlation, and publication. [Production](03-production.md) covers frame progression and accounting.

## Contents

- [Session responsibilities](#session-responsibilities)
- [Factory and start admission](#factory-and-start-admission)
- [Bootstrap and first Control entry](#bootstrap-and-first-control-entry)
- [First Active and start settlement](#first-active-and-start-settlement)
- [Configuration and geometry adoption](#configuration-and-geometry-adoption)
- [Recovery](#recovery)
- [Control-turn order](#control-turn-order)
- [Stable problem mapping](#stable-problem-mapping)
- [Stale results and owner health](#stale-results-and-owner-health)
- [Exception and cancellation boundaries](#exception-and-cancellation-boundaries)
- [Terminal contenders, priority, and claim](#terminal-contenders-priority-and-claim)
- [Retirement and later sessions](#retirement-and-later-sessions)
- [Implementation and verification](#implementation-and-verification)

## Session responsibilities

`SessionLifecycle` owns start admission, first-Active eligibility, running/paused production admission, terminal contenders, and start settlement. `SessionTopology` owns the newest accepted parameters, the reconciled desired parameters, revisions, Metrics and captured geometry, Capture/Encoding convergence, applied and historical output information, suspension, and visibility.

Coordinator joins those owners with [Production](03-production.md). It authorizes physical effects through Links and reserves public values. Capture, the encoder plugin, and Metrics retain their resource obligations through physical settlement.

## Factory and start admission

`ScreenCaptureEngine.createSession()` selects the Metrics source, attaches one idle `EncoderSession`, constructs Coordinator and the public session, and finally adopts the accepted projection into `BootstrapOwnership`. Fallible construction precedes that adoption, so a throwing factory leaves the projection with the caller. An explicit Metrics source is retained by identity and leaves the supplied context unused. Otherwise, the factory constructs the built-in default-display source. See [Metrics selection](../../docs/usage.md#select-capture-metrics).

The encoder factory receives a live, initially open admission check backed by the Lifecycle and session gate that Coordinator will use. If plugin attachment or later construction throws, Engine fences that same check. A throwing plugin factory settles its own partial state. If the plugin factory returned an idle encoder session before construction failed, Engine calls its `requestClose()` directly. An ordinary close exception is suppressed on the original failure when distinct. A close throwable outside `Exception` escapes with the distinct original failure retained as suppressed context. See the [plugin contract](../../docs/encoder-plugin.md).

Successful return establishes continuous session ownership without starting capture. `start()` selects initial parameters and transfers no projection. Stop before start or before first Control entry must still arrange retirement of that owned projection.

The start path checks the caller's coroutine cancellation under the admission locks twice: before clock sampling and again at acceptance. Before acceptance, observed cancellation requests stop only if this session is still eligible for a fresh start. A losing or otherwise unaccepted start invocation must not stop another invocation's accepted run. A valid second start fails its one-start admission check.

The caller path samples elapsed realtime and computes the ten-second deadline with checked addition. Under `publicationGate → sessionGate`, Lifecycle accepts start, Topology installs revision 1 and the initial parameters, and Coordinator reserves `Starting`. Flow assignment occurs unlocked. If its settlement still permits ordinary work, Coordinator arms the startup check and dispatches Bootstrap, then awaits the start outcome. Clock/checked-deadline failure before acceptance is an operation failure; it is not evidence that capture began or that projection ownership returned to the caller.

Parameter update admission checks Lifecycle's `Running` phase and absence of a terminal contender under the session gates. First-Active reservation enters that phase before its public assignment, so an update can be admitted while the latest Flow value is still `Starting`. An unequal update or eligible [equal resubmission](#recovery) stores pending intent, pauses production, and makes the previous active capture revision obsolete synchronously, before Control adopts the update or notifies the plugin. An ordinary equal update is inert. The call returns without awaiting reconciliation or publication.

## Bootstrap and first Control entry

`SessionBootstrap` builds the fixed graph on the shared non-inline worker. `BootstrapOwnership` retains the projection and every constructed, untransferred Control/Capture lane throughout these steps:

1. Construct the Control thread, record it, claim its start through Bootstrap ownership, start it, and obtain its Looper and Handler.
2. Do the corresponding construction for Capture, checking cutoff between potentially blocking steps.
3. Construct the executor, Capture owner and Link, Metrics owner, and Encoding Link.
4. Under the session gate, reserve the exact first Control runnable and its graph before posting it.
5. On that runnable's real entry, claim entry and check cutoff before sampling the startup clock off the gates. Then revalidate the deadline, bind Capture to the projection, commit the ownership transfer, and install the prepared graph under the session gates.

A winning cutoff leaves untransferred resources with Bootstrap for retirement. A first Control task that enters after cutoff can help finish terminal handling and Bootstrap retirement. Cutoff prevents it from transferring ownership. A late lane-start return still belongs to its exact retained ownership record, and a Handler that returns after cutoff is not recorded. Bootstrap clears a lane's thread and Handler references once its quit attempt and any in-flight Bootstrap call that can update that lane have settled.

Normally returned `true` from both shared-worker dispatch and first Control posting are separate readiness facts. Neither implies task entry or plan readiness; actual first entry can race the submission-return reports. First Active waits for both reports.

Definite worker rejection, first Control post rejection, or a contained Bootstrap failure offers `InternalFailure`. Before transfer, the offer uses pre-Control arbitration. After transfer, the installed Control executor carries terminal progress. Capture command posts use the [Capture entry and revocation rule](../02-capture/01-capture.md#commands-plans-and-identity). The first Control task claims entry before reading the startup clock. A false post or an ordinary post exception that wins before entry revokes the exact task and releases its graph. A revoked runnable is inert. If entry wins, the entered task retains its settlement obligations. An ordinary submission failure offers `InternalFailure` through the owner in effect. First `Active` still requires both normal acceptance returns. If an accepted post is still awaiting entry, entry or a cutoff Control quit attempt that returns `false` releases the retained task references. Cutoff can revoke unentered work after an interrupted submission. Until then, a later entry of that work is refused. These outcomes authorize neither Bootstrap retry, inline Control execution, nor a replacement lane. See [progress limits](02-coordination.md#progress-limits).

## First Active and start settlement

After graph transfer, Coordinator attaches Metrics and opens Capture once. Before the first authoritative API 34+ captured-content resize, positive Metrics dimensions and density support neutral provisional capture setup with a full source, no requested crop, rotation or mirror, and bounded `1 × 1` renderer output. Requested geometry-dependent validation and plugin input preparation wait for authoritative dimensions. Provisional setup can fail at its own physical allocation or Open boundary. Effective output and frames require a definitive plan. See [Capture resources](../02-capture/01-capture.md#projection-and-virtualdisplay-lifecycle) and [image resolution](../02-capture/03-image-pipeline.md#output-sizing-and-addressability).

The first `Active` candidate requires agreement between the exact immutable Metrics snapshot, the definitive topology, Capture and plugin input readiness, and both Bootstrap acceptance facts. Use the [Metrics readiness predicate](../02-capture/02-metrics.md#readiness-and-cross-component-flow) for handle adoption and frozen positive Metrics, and its [failure and completion mapping](../02-capture/02-metrics.md#failure-and-completion-mapping) for unavailable completion.

The deadline window starts at the pre-admission elapsed-realtime sample. A shared timer hands the delayed check to the shared worker; a throwable escaping the handoff or the worker check stays in that task's Future. Current checks run when the delayed check enters, at first Control entry, during startup Control work, and immediately before first-Active reservation. The reservation uses the eligibility sample taken before acquiring the publication and session gates. A sample before the accepted-start sample is `InternalFailure`; a current sample at or beyond the deadline is `CaptureUnavailable`. The delayed check may rearm if it enters before expiry. Its delay runs on the timer's monotonic clock, which on Android excludes deep sleep, so after sleep the delayed check can enter later than the elapsed-realtime deadline; any other current check that runs first can report expiry. A check already obsolete at admission skips the clock read. A read admitted while current can finish after cutoff, and its result is discarded if the deadline is then obsolete. Delayed startup work checks the exact deadline before sampling the clock or submitting delayed work. A call authorized while the deadline is current can return after it becomes obsolete. The Coordinator revalidates the deadline under the same gates as first-`Active` reservation before offering a delayed clock failure, expiry, or scheduling failure. A current scheduling rejection offers `InternalFailure` and provides no evidence of task entry. A worker handoff rejection or `Exception` is recorded only for the exact current delayed check. A check at first Control entry, during startup Control work, or before first-`Active` reservation can offer that record as `InternalFailure` before classifying a returned clock sample. Without another check or terminal outcome, startup can stay pending. First-`Active` reservation and a terminal offer that closes ordinary admission drop the Coordinator reference of a delayed check that stays queued.

First-Active reservation consumes the deadline and changes Lifecycle to `Running`, with start success still pending. It commits the applied topology and reserves `Active`. After unlocked Flow assignment, Coordinator rechecks ordinary admission, pending Control work, and the committed topology against a fresh read of the Metrics snapshot, including its exact identity. This settlement check applies whenever Coordinator reserves `Active` to open or reopen production. Visibility-only updates to an already active state use the ordinary State publication protocol. Only a successful settlement opens production and issues the one success entitlement for `start()`.

Startup can settle before a source frame arrives or the plugin processes pixels. If Active settlement is invalidated, the assigned value may already have been observed. Production stays paused and `start()` remains pending for a later usable Active or a terminal outcome. The deadline remains consumed, and recoverable pauses are now possible. An issued startup success remains settled even if the session stops before the caller resumes.

## Configuration and geometry adoption

Topology distinguishes three descriptions:

- **Pending:** the newest parameters/revision accepted by an update.
- **Desired:** the parameters/revision adopted by Control for reconciliation.
- **Applied/historical:** the currently public effective plan and the last applied output information retained after it becomes unavailable.

An unequal update allocates a checked revision and durably replaces pending intent before requesting Control. Intermediate updates may conflate. Control adopts the exact pending candidate, invalidates the old applied topology, suppresses obsolete wakes, and reserves the appropriate paused state before physical convergence. See the [input continuity flags](03-production.md#input-coordination) and [capture pacing resets](03-production.md#history-changes).

Metrics availability, density, or authoritative geometry changes can require a revision without a parameter update. On API 24–33, Metrics supplies dimensions and density. On API 34+, accepted captured-content resize supplies dimensions, while Metrics still supplies density and availability. Once resize is authoritative, a change only to Metrics width/height does not replace those dimensions. Metrics and resize revision adoption defer behind pending parameter ingress rather than overwriting it.

Adopting a resize updates the retained dimensions. If Metrics remain unavailable and the current revision is suspended for `CaptureUnavailable`, carry that suspension into the new revision. When Metrics become usable, reconciliation uses the latest retained dimensions. Visibility changes preserve the current pause reason.

The Capture Link retains the latest projection-correlated resize with positive dimensions and releases it to Topology only after Control commits the matching Open success; failed or cut-off Open discards it. A report with the same dimensions as the last accepted resize adds no revision. Multiple reports can coalesce before revision commitment.

Resize callback arrival, Link storage, and Topology recording precede the revision fence. Control consumes selected Capture and input returns before adopting a pending resize revision. Before adoption, Control may reserve submission of the exact old-plan read while it is current and admitted. Admission can change before the unlocked submission enters. The plugin checks the live revision status when reserving its own work. Adoption makes the recorded dimensions current for reconciliation, pauses production, and obsoletes the old revision in one transaction. Previously admitted work keeps its original metadata and settlement obligation. A resize report gives no timestamp for the pixels.

Resolve the newest settled desired revision against ready geometry. Control authorizes at most one physical convergence step per turn, and none while parameter ingress is pending, the desired revision is suspended, or fresh production is materialized. Physical submission follows outside the session gates. An unresolved read or transferred input can therefore delay convergence under the [progress limits](02-coordination.md#progress-limits).

Dispatch the one-shot Capture Open first. After Open succeeds and the plan is definitive, wait for any Apply to settle and dispatch an Apply if the installed Capture configuration is incompatible. Once Capture matches, wait for any input preparation to settle and reconcile if the exact planned RGBA layout is unready. A matching successful return records the configuration or layout that actually became ready, even if its request is obsolete. A newly resolved definitive plan must establish readiness for its exact layout object even at equal dimensions. Applied output information comes from the newest revision's resolved plan.

Visibility is informational. It is correlated to the adopted projection and published with the appropriate Active or paused state; it neither grants geometry authority nor itself pauses production. The public [requested/applied model](../../docs/architecture.md#requested-and-applied-output) explains how these internal distinctions appear to callers.

## Recovery

Before the first `Active` reservation, offer current readiness-blocking failures, including plan rejection and a `ResourceDenied` Apply, through terminal arbitration. Temporary Metrics unavailability and a pending first authoritative resize leave startup waiting under the [startup checks](#first-active-and-start-settlement). Normal Metrics completion follows the [Metrics completion rule](../02-capture/02-metrics.md#failure-and-completion-mapping). After the first `Active` reservation, the following evidence can suspend the current desired revision. A current plan rejection with `InternalFailure` offers terminal failure with its original cause on either side of that reservation.

| Problem | Recoverable evidence |
| --- | --- |
| `InvalidRequest` | Plan resolution rejects the current desired parameters against authoritative geometry. |
| `CaptureUnavailable` | The adopted current Metrics snapshot reports unavailable geometry, including availability frozen by normal completion. |
| `ResourceExhausted` | Plan resolution rejects checked RGBA addressability, or the current Capture Apply returns `ResourceDenied`. The [Capture classifier](../02-capture/01-capture.md#gles-validity-and-failure-scope) defines the capacity and rollback evidence that preserves the prior healthy graph. |

Having no waiting source image is normal capture behavior; it does not establish unavailability or a timeout. Unsafe/ambiguous rollback, invalidated Capture ownership, a current unsupported-color-space read, ownership inconsistency, and other required unsafe allocation/capacity failures are terminal. A problem name alone does not establish recoverability; the responsible owner's settlement evidence is required.

Suspension gates both resolution and convergence dispatch for its desired revision. A settled `ResourceDenied` Apply does not immediately retry the same demand. An unequal request, relevant geometry/availability revision, or eligible explicit equal resubmission reopens the normal convergence path. An equal resubmission allocates one new revision only when the settled current desired revision is suspended and no newer pending revision exists; it reuses the exact stored parameter object. Further equal calls while that reevaluation is pending are inert. After the first `Active` reservation, if Control adopts a parameter request while the last adopted Metrics snapshot reports unavailable geometry, the new revision is suspended for `CaptureUnavailable` even if the separate suspension publication has not committed. Convergence waits until Control adopts usable Metrics.

There is no separate recovery controller, retry timer, or loop. Persistent failure can suspend the new revision again. A retained healthy old Target establishes physical reuse/rollback capability, not permission to output for a suspended request. Current Capture and Encoding readiness must converge before a new Active settlement reopens production. [Usage](../../docs/usage.md#retry-suspended-capture) owns the caller retry procedure.

## Control-turn order

`runControlTurn` first checks startup expiry and any pending terminal outcome. Ordinary work then follows this order, with terminal checks between the major stages:

1. Attach Metrics if needed, adopt pending parameters and Metrics, and refresh the plugin input notification.
2. Consume exact returned Capture and Encoding Link facts.
3. Consume eligible resize and visibility facts from the Capture Link, then adopt a pending resize revision.
4. Resolve and converge plans. Publish Active or visibility updates when eligible.
5. Refresh the plugin input notification again and try fresh capture production.
6. Publish due changed statistics, handle terminal progress, and synchronize the pacing callback.

Link-fact selection prioritizes a returned Read, Open, Apply, input preparation, and transferred-input evidence in that order. The Coordinator correlates each bounded slot before applying policy. Reconciliation can also report pauses as it adopts changes or invalidates readiness. Terminal handling follows the narrower [fact selection rule](#terminal-contenders-priority-and-claim).

## Stable problem mapping

`ScreenCaptureProblem` is the stable semantic result. Throwable details and diagnostic delivery are context, not another classifier.

| Problem | Internal semantic boundary |
| --- | --- |
| `InvalidRequest` | Current geometry and requested parameters cannot resolve a valid output plan. |
| `CaptureUnavailable` | Required Metrics are unavailable at the applicable lifecycle boundary, Capture reports unavailable projection authority or capture ownership, the graphics backend lacks a required capture capability, or an entered current startup check reaches expiry. See [Recovery](#recovery) for the suspension boundary. |
| `ResourceExhausted` | A named capacity, creation, or allocation boundary reports exhaustion. Owner settlement establishes whether the graph remains usable and whether the run can [suspend](#recovery). |
| `InternalFailure` | Platform, rendering, plugin input, dispatch, ownership, identity, arithmetic, or cleanup evidence is unsafe or inconsistent. |
| `UnsupportedColorSpace` | An API 33+ read reports exact Display P3 dataspace under the supported-input policy. Currentness determines its session consequence; the classification does not prove general SDR/sRGB conversion for other inputs. |

The physical owner supplies the typed outcome it can justify. Coordinator applies currentness and lifecycle policy after correlation. Runtime adds no generic catch-and-relay classifier. See the [Capture classifiers](../02-capture/01-capture.md#gles-validity-and-failure-scope), [Metrics mapping](../02-capture/02-metrics.md#failure-and-completion-mapping), and [plugin contract](../../docs/encoder-plugin.md).

## Stale results and owner health

An obsolete operation-local failure settles its exact resources and may contribute [capture accounting](03-production.md#capture-accounting). Suspension and run failure require current evidence at that boundary.

Owner-wide evidence has different scope. A settled Capture Open failure or Apply/Read failure marked `OwnerInvalidated` can offer terminal failure despite an obsolete request revision. Terminal priority and claim still govern whether that offer can affect the result. Healthy ownership cannot be inferred from revision currentness or a problem category. A definite Capture Open, Apply, or Read dispatch rejection while ordinary admission is open offers owner-level `InternalFailure` regardless of revision. It preserves the receipt’s cause when present and supplies an operation-specific `IllegalStateException` otherwise. The exact Read loan still requires handback.

A matching `TargetReadinessInvalidated` result from a transferred input can clear input readiness while ordinary admission is open, even if its pixels are obsolete. If it invalidates the effective plan, Control pauses production, suppresses the pacing wake, and publishes `Reconfiguring` before reconciliation. A continuity notification selected while ordinary admission is open can race a later cutoff. The notification grants no work admission and supplies no release evidence.

Preparation results, borrowing failures, and transferred-input failures use the applicable request currentness check. A normally returned typed handback failure can become the primary failure only for current work. An ordinary exception thrown by `submit()` or `discard()` leaves the exact loan unresolved and can offer owner-level `InternalFailure` with the original exception while ordinary admission is open, even for obsolete work. An independently eligible Capture Read failure or a selected definite Read dispatch rejection has priority over its handback failure and retains that failure as secondary evidence. An early completion report is discarded if `submit()` returns without transferring the input or throws. A normal immediate return paired with an early report can offer `InternalFailure` while ordinary admission is open, even for obsolete work. `EncoderInputEvents.failed(cause)` can offer `InternalFailure` for the exact pending or current preparation while ordinary admission is open. `CaptureRevision.reportFailure()` offers a session-wide contender. Terminal admission closure alone does not make otherwise-current successful work stale. Final freeze fixes the capture statistics, input readiness, and public outcome.

## Exception and cancellation boundaries

An owner catches `Exception` only where it can preserve its owned invariants and return an ordinary typed result. Only specifically named safe exhaustion boundaries may translate their exact allocation denial, including a named `OutOfMemoryError`, to `ResourceExhausted`. An arbitrary throwable type, message, identity, or cause graph does not establish one of those boundaries.

Other `Error` and non-`Exception` throwables propagate unchanged through ordinary Kotlin/JVM behavior. Minimal nonthrowing borrow revocation, fencing, or quarantine can protect an acquired resource, but is not full settlement: it cannot invent reporting, accounting, fallback, retry, or successor work. Runtime hosting may deliver an uncaught exception or retain a throwable in a Future; neither creates a session failure or cleanup receipt.

Preserve cancellation control flow at an owning coroutine's boundary and retain cleanup responsibility already acquired. Cancellation observed by an accepted start wait requests stop. Before acceptance, only the still-fresh invocation has that authority, as described under [admission](#factory-and-start-admission).

A winning owner or projection stop settles pending startup with a stopped result. The admitted `start()` translates that result to `CancellationException`, which can reach a caller whose Job is still active. A winning startup failure settles startup with its `ScreenCaptureException`. Cancellation of the caller’s own wait can request owner stop under the admission rules.

A `CancellationException` from an unrelated plugin or Metrics-source callback follows the callback's exception policy. Preserve actual coroutine cancellation at its owning boundary. `Observer.onFailure(cause)` supplies opaque error-as-data, including when `cause` is an `Error`. The session retains its adopted projection and the plugin retains its independent settlement obligations through cancellation.

## Terminal contenders, priority, and claim

Lifecycle retains one upgradeable contender:

```text
ProjectionStopped > Requested > first Failed(problem)
```

Only an identity-matched projection-stop callback can offer `ProjectionStopped`. `Requested` comes from owner stop, including eligible start cancellation. The first failure retains its problem unless a higher-priority stop arrives before claim. A final `Stopped` result therefore does not prove no failure was offered earlier.

The first accepted contender closes ordinary admission, fences plugin preparation and borrowing, and pauses production. `stop()` requests that cutoff before awaiting completion. `requestStop()` returns after the admission fence without awaiting completion. Contenders can still upgrade the outcome before claim.

1. Outside the session gates, finish the sole plugin `requestCutoff()` attempt before claiming terminal publication. A normal return establishes the plugin fence and satisfies a prerequisite for close. A caught `Exception` permits claim and supplies no fence or close evidence. A nonreturning attempt or an escaping non-`Exception` throwable leaves the attempt unfinished.
2. Select only exact queued Capture Read returns during terminal handling. With no ordinary publication in flight, prepare and revalidate Lifecycle, Topology, and Production candidates under `publicationGate → sessionGate`. Prevalidate and freeze both Links, preserve quarantined Read evidence, drop other unselected ordinary facts, and detach an outstanding Read for exact late settlement. Commit the semantic owners, invalidate active topology, and record the sole claim.
3. Outside the gates, assign final Stats, attempt the optional terminal diagnostic, and assign terminal State. After normal publication, settle pending startup and signal terminal publication completion. Request retirement from Bootstrap before transfer or Capture after transfer, remove an installed pacing callback, request remaining owner retirement, and request Control quit. The [terminal publication rules](02-coordination.md#terminal-publication) govern faults in this sequence.

Ordinary fact draining checks for a terminal contender at the start of each iteration. A contender arriving after that check can race one ordinary fact selection. That fact still reaches its ordinary handler, whose admission checks apply. Terminal handling itself selects no preparation or transferred-input fact.

Preparation performs no clock read, Android or plugin call, callback, dispatch, Flow assignment, payload copy, I/O, cleanup, or wait. An uncontained throwable can interrupt the sole [terminal publication suffix](02-coordination.md#terminal-publication) under the [shared exception rule](#exception-and-cancellation-boundaries).

After claim, the outcome, final capture statistics, capture pacing, and session input readiness are fixed. Late physical evidence can settle its retained resources. Before Control transfer, the first accepted contender fences Bootstrap transfer and can drive plugin cutoff, terminal claim and publication inline on its offering thread. An in-flight `Starting` publication defers terminal claim until the `start()` caller releases its reservation through the [ordinary publication protocol](02-coordination.md#ordinary-publication). A cutoff-inert first Control task can also drive terminal handling. All paths share one claim.

## Retirement and later sessions

Session completion combines terminal publication, startup settlement, and projection retirement. `stop()` requests terminal cutoff, checks caller cancellation, then awaits terminal-publication completion, the existing shared startup outcome, and the shared projection-stop result. An `Active` settlement that issues startup success does so under the gates. Control then completes the shared startup result outside them. Terminal claim issues a startup settlement only if Lifecycle has yet to issue one. Normal return establishes assigned terminal values, closed ordinary admission, and normally returned projection stop. A failed run can stop normally. Caller cancellation affects only that waiter.

Before ownership transfer, Bootstrap records the projection-stop return/failure. Bootstrap reports a prefix-cleanup rejection to the shared projection-stop result only if it observes an unclaimed, untransferred stop obligation. After transfer, Capture owns projection-stop completion, and Bootstrap cleanup cannot fail it. If rejection observes an unclaimed stop obligation, the rejection and a retained Bootstrap path's stop result can race to complete the shared result. The first completion determines what callers receive. Capture records its at-most-once stop outcome and notifies before callback unregister and the remaining graphics cleanup. On device API 24–33, Capture first attempts release of a known display, so a display `release()` that never returns also delays the projection stop and the shared stop result. See [Capture retirement](../02-capture/01-capture.md#owner-retirement). Android `onStop` supplies a terminal cause, not this stop-return evidence.

Ordinary required-dispatch or projection-stop failure fails the shared shutdown wait with `InternalFailure`. Run arbitration remains independent of that shared shutdown result. Failure of a required Control wake can end the wait before terminal publication, startup settlement, or a projection-stop attempt. Any later terminal publication follows the existing run-outcome and resource-ownership rules. Late work may settle its retained operations. The projection-stop attempt and the shared shutdown result remain at most once. See [completion signaling](02-coordination.md#logical-stop-completion) and [progress limits](02-coordination.md#progress-limits).

Plugin work, callbacks, graphics cleanup, and thread retirement can outlive successful `stop()`. Each unresolved operation retains its exact resources until real return permits owner-local settlement. Timeout, cancellation, and reference loss supply no release evidence. Bootstrap retains untransferred resources and physical owners retain adopted ones under their own dependency rules.

The retirement suffix permits at most one off-Control `requestClose()` dispatch after normal cutoff return, settlement of pending preparation, and return of any Engine-held loan. A preparation that settles during a throwing cutoff cannot authorize close. A close request gives Engine no physical completion receipt. Close dispatch rejection or a contained close exception supplies no release evidence and authorizes no retry. The plugin retains displaced layouts, late setup resources and transferred work through their exact retirement obligations. See the [plugin contract](../../docs/encoder-plugin.md).

A later session has independent projection, revision, and input loan identities. Old work may overlap the new run and settle only its own retained resources. The host coordinates shared application-owned resources. See [stop a capture run](../../docs/usage.md#stop-a-capture-run) and [resource release](../../docs/architecture.md#run-outcome-and-resource-release).

## Implementation and verification

- [SessionLifecycle](../../src/main/kotlin/io/screenstream/capture/internal/session/lifecycle/SessionLifecycle.kt), [SessionTopology](../../src/main/kotlin/io/screenstream/capture/internal/session/topology/SessionTopology.kt), and [SessionCoordinator](../../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt): admission, readiness, convergence, and terminal decisions.
- [SessionBootstrap](../../src/main/kotlin/io/screenstream/capture/internal/session/SessionBootstrap.kt) and [BootstrapOwnership](../../src/main/kotlin/io/screenstream/capture/internal/session/BootstrapOwnership.kt): retained construction and transfer obligations.
- [Verification contracts](../03-testing/02-verification-contracts.md) records the obligations in `API-01`–`API-04`, `UPD-01`, `SES-01`–`SES-04`, `SES-07`–`SES-11`, `MET-03`, `BSP-01`–`BSP-06`, `P3-02`, `P3-03`, and `TERM-01`.
