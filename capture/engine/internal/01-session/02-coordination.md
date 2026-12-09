# Coordination and publication

[Architecture](../../docs/architecture.md#execution-and-coordination) describes the execution and ownership model. [Session](01-session.md) covers lifecycle and outcome policy, [Production](03-production.md) covers capture and statistics policy, and [Usage](../../docs/usage.md#monitor-capture) explains what callers observe.

## Contents

- [Responsibilities and dependency direction](#responsibilities-and-dependency-direction)
- [Identities and currentness](#identities-and-currentness)
- [Execution lanes](#execution-lanes)
- [Session gates](#session-gates)
- [Bounded ingress and Control turns](#bounded-ingress-and-control-turns)
- [Dispatch and completion evidence](#dispatch-and-completion-evidence)
- [Ordinary publication](#ordinary-publication)
- [Observation and diagnostics](#observation-and-diagnostics)
- [Terminal publication](#terminal-publication)
- [Logical stop completion](#logical-stop-completion)
- [Progress limits](#progress-limits)
- [Implementation and verification](#implementation-and-verification)

## Responsibilities and dependency direction

An internal component is an ownership and responsibility boundary; it need not coincide with one class, package, lock, or thread.

`SessionCoordinator` combines decisions from Lifecycle, Topology and Production with facts returned by physical owners. Each semantic owner keeps its own policy state. Coordinator correlates results, revalidates candidates, reserves publication, and authorizes effects; it must not mirror those owners' state in another semantic store.

Two Links correlate physical results for the session:

| Link | Correlation it owns |
| --- | --- |
| `SessionCaptureLink` | Bounded Open, Apply, and Read requests; projection, Target, resize, visibility, source, and read-return facts. |
| `SessionEncodingLink` | Input preparation and production requests, including the exact loan and handback phase. |

A Link uses bounded correlation slots. It does not choose lifecycle, currentness, statistics, terminal outcome, or successor work. Physical owners release their private synchronization before invoking typed return ports.

Public values are dependency roots. Session owners operate on immutable candidates and facts. Links use narrow physical-owner contracts. Runtime supplies execution mechanisms and leaves session and output policy to their owners. Capture fills the requested buffer through its Read command. Coordinator connects that command to the encoder input boundary through the [read bridge](03-production.md#read-bridge-and-production-progression).

Physical resources remain with the owner that can establish when their use has ended. A session decision cannot transfer, release, or forget a resource merely because its output became obsolete. The normal interaction is:

```text
prepare an immutable candidate or record a physical result
→ correlate its exact request and recheck currentness
→ commit the responsible semantic owner's decision
→ publish or perform the physical effect outside the session gates
→ record the typed return and revalidate before further work
```

## Identities and currentness

Use each identity for its own boundary:

- A positive, checked `configRevision` identifies a session-local configuration. An accepted pending revision becomes desired when Control adopts it.
- A `SessionProductionRecord` is an exact object carrying its Production owner and exact applied capture revision.
- Engine correlates requests, return ports, projection and source identities, Metrics snapshots, input loans, publication reservations, and wake identities by object identity.

Configuration revisions cannot wrap or repeat. Exhaustion reports `InternalFailure` without allocating a revision. Internal candidate generations are separate implementation counters with their own arithmetic.

A matching fact identifies its request and supplies evidence from that boundary. Coordinator revalidates the relevant revision, desired and applied plan, owner health, admission, and candidate generation or reservation immediately before commitment. Request and settlement boundaries use object identity. Physical Capture configuration equivalence compares selected plan values.

An obsolete result still applies to settlement of its exact operation. It can contribute [capture accounting](03-production.md#capture-accounting) or owner-wide evidence, including a Capture owner invalidation, an exact transferred-input readiness invalidation, a definite Capture dispatch rejection, or a thrown handback that leaves the exact loan and slot unresolved. The [session failure policy](01-session.md#stale-results-and-owner-health) defines when each has an effect. Pixels always retain their original applied revision.

## Execution lanes

- Caller threads perform bounded validation, admission, and snapshot access. Caller and owner-callback threads can also post reserved wakes. Before Control transfer, plugin cutoff and terminal publication can run inline on an API caller, the shared worker running Bootstrap or a delayed startup check, or a cut-off first Control task. See the [terminal claim](01-session.md#terminal-contenders-priority-and-claim).
- Bootstrap performs potentially blocking lane start and Looper acquisition on the shared non-inline worker.
- The Control `Handler` enters Coordinator turns. `SessionControlExecutor` owns Handler mechanics, not lifecycle, currentness, plans, schedules, statistics, or publication policy.
- `MediaProjection.Callback` uses the explicit `projectionCallbackHandler` on the application's main Looper. Callback entry forwards typed Capture facts through the callback fence and identity-checked ingress; `onStop` also requests Capture retirement. This is a platform-notification destination, not a Coordinator turn or a physical-work lane. The main Looper lasts for the application process; the session does not create or retire it. Rejection of a required shutdown dispatch can notify a shutdown waiter on the callback thread.
- The Capture `Handler` serializes projection, Target, EGL/GLES, readback, and Capture retirement.
- Metrics coalesces its attachment, refresh, close, and notification work into turns on an owner-local `SerialTaskSlot` over Engine's shared non-inline worker.
- Control calls the plugin's input notification, preparation, borrowing, and ordinary handback outside the session gates. A detached Read can return its loan on the lane reporting the read result. Normal `requestClose()` dispatch runs off Control. The [plugin contract](../../docs/encoder-plugin.md) covers its scheduling and retirement obligations.
- The shared timer hands delayed startup checks to the shared non-inline worker. Control checks startup independently. Lifecycle owns the startup deadline, Production owns the logical pacing wake, and Coordinator correlates each scheduled callback with its reservation. The Control Handler delivers pacing callbacks.

## Session gates

Coordinator permits this lock nesting:

```text
publicationGate → sessionGate
                    ├─ Metrics snapshot gate
                    ├─ BootstrapOwnership.gate
                    ├─ SessionCaptureOwner.ownerGate
                    └─ EncoderSessionOwner.gate
```

`publicationGate` orders admission and publication reservations. `sessionGate` protects shared admission, currentness, terminal contenders, coalesced Control requests, and Link correlation. No path holding `sessionGate` may acquire `publicationGate`.

Every `SessionProduction` call, including capture accounting, holds `sessionGate`. Terminal claim reads Production under both gates.

The nested private-gate exceptions are narrow:

- Metrics: a bounded immutable snapshot read.
- Bootstrap: bounded ownership transfer, lane-start admission, and cutoff bookkeeping.
- Capture: projection adoption and identity installation.
- Encoder session owner: closing preparation and borrowing admission, and checking exact preparation identity for a reported failure.

Metrics, Bootstrap, Capture, and encoder session owner gates are acquired separately. While holding any of them, no path may acquire a session gate or perform an outward effect. The encoder session owner makes its own borrow reservation outside the session gates. A plugin may sample the live Engine revision or admission while reserving its own work.

Neither session gate encloses clock reads, Android or plugin calls, callbacks, dispatch or Handler posts, payload copies, Flow assignment, cleanup, blocking, or waiting. Private proof bookkeeping must not introduce fallible reporting under a gate. Monitor release and acquisition make the committed state visible to the unlocked effect phase.

## Bounded ingress and Control turns

Ingress requiring deferred reconciliation first stores its bounded fact or intent and marks Control work pending. The sole immediate wake can be reserved before terminal claim, once a Control executor is installed and while there is no ordinary publication, pending wake, or entered turn. The caller posts a reserved wake outside the gates. A pending wake or an entered turn absorbs further writes. Entry and normal exit transfer responsibility under the session gate, so racing ingress either enters that turn's work or leaves a successor request. A caught turn `Exception` before terminal claim offers `InternalFailure` through terminal arbitration and marks pending work. Exit can reserve a successor for terminal progress. Once the terminal claim has been recorded, the exception propagates. On an uncontained throwable the turn only releases its entry bookkeeping. An `Exception` escaping a terminal claim attempt propagates after the turn releases its entry bookkeeping. That failure reserves no successor.

The bounded stores are:

- latest pending parameters and one current immutable Metrics snapshot;
- latest captured-content resize and visibility facts;
- one source-opportunity bit;
- one pending/fact slot for each bounded Capture or plugin input operation;
- one logical pacing wake; and
- one ordinary publication reservation.

Engine has no general event or frame queue. The Capture Link retains one source opportunity, and Production retains at most one materialized fresh production. Ordinary Engine production waits for the exact completion report before releasing a transferred-input production. Logical stop and final capture statistics are independent of plugin-owned output processing and delivery.

## Dispatch and completion evidence

Distinguish submission acceptance, task entry, an operation's returned result, and physical slot release. A successful Android `Handler.post()` reports queue acceptance. Task entry and progress require their own evidence.

Install the exact runnable and retain its resources before submission can expose entry. [Capture reports rejection](../02-capture/01-capture.md#commands-plans-and-identity) only when it establishes non-entry, including when validation fails before posting. A post exception permits rejection only if Capture revokes the exact command before entry. An entered command retains its settlement obligation. A revoked runnable is inert if invoked later. Accepted work retains its resources through the owner's release condition.

The Metrics `SerialTaskSlot` has one attempt and no queue. Its task body waits for the underlying dispatch call to resolve as accepted. Same-thread reentrant dispatch is a contract violation. A non-`Exception` from dispatch clears that attempt without body entry and escapes unchanged, even after reentrant entry. The built-in public Metrics dispatcher shares this acceptance guard and keeps its own release and failure policy. Once acceptance is published, another thread may enter and release the task before `trySubmit()` returns. A normal task-body return clears the exact slot before invoking its release callback. A throwing or nonreturning body does not release the slot or authorize a successor; a throwing release callback is a later, distinct boundary.

Accepted input preparation and transferred input retain the exact request until both the call return and matching callback fact are recorded. These facts can arrive in either order. Preparation receipt is recorded independently of its nullable failure. Inline readiness followed by a thrown `prepare()` never authorizes borrowing. A rejected preparation or an immediate handback closes its matching request without a deferred report. A normal handback return releases the Engine-held slot, including on a returned failure. A throw leaves the exact loan and slot unresolved and withholds encoder-session close. The plugin determines physical reuse from its own settlement evidence. Terminal freeze drops ordinary callback correlation and preserves the exact loan required by an unresolved detached Capture Read.

See [Bootstrap and first Control entry](01-session.md#bootstrap-and-first-control-entry) for first-post entry evidence, retained task roots, and failure routing.

After Control transfer, `false` or a caught post `Exception` can settle only the exact pending immediate wake. Settling that reservation fences its runnable from later semantic entry. A post return after the wake has already entered has no authority to settle it. While ordinary admission is open, settling the rejected wake offers `InternalFailure` through run-outcome arbitration. That offer can reserve a distinct wake for terminal progress. While a terminal contender is pending, apply the [logical stop completion](#logical-stop-completion) rule. After terminal claim, rejection has no effect on the run outcome or shared shutdown result.

Physical owners apply their own settlement rules and release private synchronization before returning facts. Capture Read return and loan settlement retain exact identity across terminal detach. Queue state, elapsed time, cancellation, terminal state, reference loss, and garbage collection cannot substitute for actual return evidence.

## Ordinary publication

Coordinator commits semantic state and installs one exact State or Stats reservation under `publicationGate → sessionGate`. It assigns the complete Flow value outside both gates, then reacquires the same lock order and settles that reservation. Only one ordinary reservation can be in flight. The admitted `start()` caller reserves `Starting` before Control transfer. Every later ordinary reservation is made inside an entered Control turn. A second reservation violates the publication invariant. Terminal claim and immediate-wake reservation defer while the ordinary reservation is outstanding. Normal settlement drives an already-pending terminal outcome on the publishing thread. After transfer, turn exit can request a wake for remaining deferred work.

If the assignment throws an `Exception`, Coordinator releases the exact reservation under the same gates and skips ordinary settlement. After transfer, the exception reaches the Control turn failure boundary. Before transfer, Coordinator offers `InternalFailure` when releasing the reservation, then drives the pending terminal outcome outside the gates even when an earlier contender retains priority. If terminal publication reaches startup settlement, `start()` can observe the shared startup outcome. A failed assignment may already have stored the Flow value. The `StateFlow` implementation can then stop notifying that flow's collectors of later values, while its `value` stays current. A throwable outside `Exception` releases the exact in-flight reservation and propagates unchanged. That exit issues no new outcome or wake. A later explicit stop before Control transfer can drive a pending unclaimed outcome.

An `Active` reservation follows the same publication protocol. [Session](01-session.md#first-active-and-start-settlement) defines when its settlement opens production and grants startup success.

Unlocked assignment does not mean asynchronous assignment. A collector may execute inline and delay reservation settlement. Collector presence, speed, cancellation, or reentry never supplies currentness or authorizes session work.

## Observation and diagnostics

`SessionObservationPublisher` creates the State, Stats, and diagnostic Flow facades once and preserves their identity for the session. It receives the complete immutable values chosen by Coordinator. [Production](03-production.md#statistics-publication) owns statistics calculation and cadence.

State and Stats are separate equality-conflated `StateFlow`s. Each latest value is coherent. A caller reading both can observe different publication stages. Publication evidence comes from assignment and reservation settlement. `StateFlow` resumes collectors outside its own lock, and an immediate dispatcher can execute collector code on the assigning thread. Blocking there can delay assignment, work admission, and cleanup. Keep collectors from blocking on session work that needs the assignment to finish. The safety of suspending reentry depends on the operation's reservation and continuation path.

Diagnostics use `SharedFlow` with `replay = 0`, 128 extra buffer slots, and `DROP_OLDEST`. A short private gate reserves the next positive session-local sequence. Wall-clock sampling, immutable event construction, and `tryEmit` occur after releasing that gate. Consequently failed emissions can leave sequence gaps, concurrent emission can reorder reserved sequences, and wall-clock timestamps need not increase. The publisher drops diagnostic requests with an empty source, event name, or message, or a message longer than 224 UTF-16 code units. Message text is noncontractual.

No subscribers, overflow, optional absence, silent sequence exhaustion, and caught ordinary `Exception`s are best-effort outcomes. They neither trigger retry nor change session policy. `Error` and other non-`Exception` throwables follow [the shared failure boundary](01-session.md#exception-and-cancellation-boundaries). Diagnostic delivery proves neither semantic commitment nor resource settlement.

## Terminal publication

The irreversible [terminal claim](01-session.md#terminal-contenders-priority-and-claim) ends ordinary publication authority. The publisher then invokes these steps in order.

```text
final Stats → optional best-effort diagnostic → terminal State
```

This is assignment invocation order. The flows are observed independently. An ordinary diagnostic exception permits terminal State assignment. An ordinary exception from final Stats or terminal State assignment supplies no successful publication receipt. Independent retirement requests and Control quit are still attempted, starting with retirement of the owner responsible for projection stop. After those attempts, the first ordinary exception propagates from the publishing path. A throwable outside `Exception` can interrupt the remaining steps.

Flows remain open. Neither the terminal suffix nor stop completion waits for collector acknowledgment. Late physical returns can settle their retained resources without restoring session publication authority.

## Logical stop completion

Coordinator normally completes its parentless terminal-publication deferred after terminal Flow assignment and the terminal-owned startup settlement attempt. If an immediate Control wake required for an unclaimed terminal outcome fails to dispatch, Coordinator reserves the shared shutdown failure under the session gate and completes the deferred exceptionally. A prior terminal claim excludes a new wake failure. A prior wake failure remains the result even if a later turn publishes the terminal outcome before the rejecting thread notifies waiters.

Coordinator also creates one `ProjectionStopCompletion` and passes that identity through Bootstrap, Capture, and ProjectionOwner. The responsible owner records a physical projection-stop return or failure before reporting it. A required retirement-dispatch failure can complete the shared result directly under the [session retirement rules](01-session.md#retirement-and-later-sessions).

Notification runs outside ownership gates and the platform-call exception boundary. An immediate waiter can resume on the notifying thread. These completion signals are independent of individual callers’ cancellation. Late owner results still settle their exact resources through the existing frozen correlation rules. An ordinary notification exception after the shared result is final does not replace that result or interrupt subsequent retirement requests.

## Progress limits

Accepted dispatch or Handler work may enter later or never enter. An entered platform, plugin, callback, or cleanup call may return later or never return. Startup expiry requires an entered, current deadline check. Delayed-scheduling or worker-handoff failure supplies no entry evidence, and a throwable retained by a deadline Future does not settle startup. `HandlerThread.quitSafely()` requests quit without joining the thread or proving cleanup.

There is no watchdog, polling loop, inline Control fallback, replacement lane, emergency publisher, callback interruption, or timeout-generated settlement. If Control or its accepted wake never enters, startup or terminal publication can remain pending. Plugin work keeps its own entry, return, and settlement obligations through session termination. See the [run-outcome model](../../docs/architecture.md#run-outcome-and-resource-release).

## Implementation and verification

- [SessionCoordinator](../../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt): reservations, exact return ingress, gates, and Control scheduling.
- [SessionControlExecutor](../../src/main/kotlin/io/screenstream/capture/internal/session/SessionControlExecutor.kt), [SerialTaskSlot](../../src/main/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlot.kt), and [SessionObservationPublisher](../../src/main/kotlin/io/screenstream/capture/internal/session/SessionObservationPublisher.kt): execution and publication mechanics.
- [Verification contracts](../03-testing/02-verification-contracts.md) covers convergence (`SES-03`), pacing, handback and accounting (`SES-05`–`SES-07`), startup scheduling (`SES-11`), encoder input settlement (`INP-01`), shutdown progress (`SES-08`), late Read settlement (`TERM-01`), and publication faults (`OBS-01`). `BSP-04` covers first Control post rejection and `RUN-01` covers the shared task primitive. Each physical owner requires its own settlement evidence.
