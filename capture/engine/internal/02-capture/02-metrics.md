# Metrics

Metrics reports the latest width, height, and density. Session resolves capture geometry and interprets readiness, currentness, and failures. Public behavior is in [Capture size and density](../../docs/architecture.md#capture-size-and-density), [Select capture metrics](../../docs/usage.md#select-capture-metrics), and [Custom capture metrics](../../docs/usage.md#custom-capture-metrics).

## Contents

- [Responsibility boundary](#responsibility-boundary)
- [Source attachment and identity](#source-attachment-and-identity)
- [Latest-value ingress and snapshots](#latest-value-ingress-and-snapshots)
- [Owner turns and built-in entry](#owner-turns-and-built-in-entry)
- [Built-in display observation](#built-in-display-observation)
- [Readiness and cross-component flow](#readiness-and-cross-component-flow)
- [Failure and completion mapping](#failure-and-completion-mapping)
- [Close and retirement](#close-and-retirement)
- [Implementation and verification](#implementation-and-verification)

## Responsibility boundary

One `SessionMetricsOwner` belongs to one session. It owns:

- the selected `CaptureMetricsSource` identity and its single attachment;
- callback ingress, attachment lifecycle, and the current immutable `MetricsSnapshot`;
- the exact close handle returned by the attachment;
- one queue-less, coalesced worker permit; and
- for the default selection, the built-in observation with its display listener, handler association, display-read epoch, and API 31+ cached WindowContext configuration callback. An explicit `fromDisplay` subscription owns those resources behind its returned handle.

Metrics does not own the startup deadline, parameter revision, projection content, resolved `CapturePlan`, lifecycle transition, publication, or retry policy; those decisions remain with Session. Metrics never reads geometry per frame; display notifications request a coalesced refresh.

The session reads a snapshot while already holding its own gate. Metrics may briefly take its private gate for that read, but it never takes a session lock or calls outward while holding the Metrics gate. Keep this lock direction one-way. The complete gate and dispatch rules are in [Coordination](../01-session/02-coordination.md#session-gates).

## Source attachment and identity

Source selection is fixed when the session is created:

- With `captureMetricsSource = null`, the factory obtains display services from the application context and creates a private built-in source that follows logical display ID [`Display.DEFAULT_DISPLAY`](https://developer.android.com/reference/android/view/Display#DEFAULT_DISPLAY). An unavailable application context or display service fails the factory with `IllegalArgumentException`.
- The factory retains an explicit source by exact identity and leaves its `context` argument unused. The session subscribes at most once and may stop before attachment.
- `CaptureMetricsSource.fromDisplay(context, display)` retains the normalized application context and the exact supplied `Display` as its read target.

The default source may follow a replacement [`Display`](https://developer.android.com/reference/android/view/Display) object with the default ID. A fixed-display source never substitutes the same-ID object returned by [`DisplayManager`](https://developer.android.com/reference/android/hardware/display/DisplayManager); that object is only evidence that the retained target is still associated and valid. This preserves the selected object identity, not proof of uninterrupted physical-display identity: Android documents that an invalid [`Display`](https://developer.android.com/reference/android/view/Display#isValid()) can become valid again on same-ID reconnection.

Every subscription is independent. A source callback may be inline with `subscribe`, reentrant, concurrent, or on a source-owned thread, so the owner roots the observer and attachment state before entering source code. A normally returned handle is adopted by exact identity before later fallible work and is closed at most once. A Java null return fails attachment. If an explicit `subscribe` throws before returning a handle, the source owns cleanup for the resources it allocated.

## Latest-value ingress and snapshots

Metrics ingress is latest-value, not event-stream storage. `onMetricsChanged` replaces the current value, including replacing positive metrics with unavailable (`null`). Completion freezes the then-current availability; failure fences later callbacks and retains the first exact `Throwable` only as diagnostic data.

The component stores no callback queue, sample history, source sequence, or sticky first-positive value. Ingress records immutable state immediately under the Metrics gate; outward notification and other work coalesce onto serial owner turns. A pending or entered turn absorbs further writes, and a write racing with drain release leaves one successor request. This keeps arbitrary source callback rates from becoming an unbounded work queue.

`MetricsSnapshot` contains the current nullable metrics, attachment lifecycle, handle-adoption state, and the exact optional failure reference. Meaningful lifecycle or availability changes install a new snapshot identity. Structurally duplicate metric values may retain the current identity. Session revision, readiness deadline, and combined projection geometry never enter this snapshot.

## Owner turns and built-in entry

`SessionMetricsOwner` selects at most one action per entered owner turn, in this order:

1. Notify Control of changed facts, while the owner is not retired.
2. Enter a requested close when the exact handle is available.
3. Enter the one requested source attachment, while not retired.
4. Run a pending built-in refresh, while not retired.

The action is reserved under the private gate, but source calls, close, refresh, and Control notification run outside it. A pending Control notification takes priority over the owner’s exact-handle close action. That notification does not supply a cleanup receipt. Built-in observation failure can attempt its own unregister inside an entered attachment or refresh. A contained action `Exception` records failure while the owner is unretired.

Submission and slot release are separate. `submissionInFlight` covers the dispatch call itself. If its release callback runs before dispatch returns, the owner records that release and requests any successor after it has processed the submission outcome. Otherwise release requests pending work directly. Accepted or occupied submission does not prove the selected action entered. This bookkeeping prevents a write racing with release from being stranded or creating a second overlapping worker turn.

On submission rejection or a thrown `Exception`, the owner clears pending attachment and refresh work. If the owner is not retired, it records the failure and attempts one direct Control notification outside the Metrics gate, since that submission supplied no owner turn. A requested exact close remains pending if its turn cannot enter. Dispatch failure supplies no close receipt. A non-`Exception` thrown by submission clears only the submission bookkeeping, records no failure, and escapes unchanged; pending work waits for a later request.

The `DefaultDisplay` selection lets `SessionMetricsOwner` construct and retain a `BuiltInCaptureMetricsObservation` in its attach turn, call `startOnMetricsOwner()`, and route subsequent refresh work through its own turns. The `Explicit` selection calls the source's public `subscribe(observer)`, including for a source returned by `fromDisplay`. The built-in public observation uses its guarded worker dispatcher. The owner-created default observation is closed through `closeOnMetricsOwner()`. Explicitly adopted handles use `close()`.

## Built-in display observation

A built-in observation registers one [`DisplayManager.DisplayListener`](https://developer.android.com/reference/android/hardware/display/DisplayManager.DisplayListener) on the main-looper handler before its initial geometry read. The public subscription registers before dispatching its first refresh; the owner-created default registers and performs its first refresh inside the entered Metrics turn. Matching add and remove callbacks invalidate the display epoch; a matching change only marks the observation dirty and keeps the cached epoch while the selected Display object and its validity are unchanged. Callbacks never read geometry. The coalesced owner or worker turn reads geometry and publishes metrics. A removal publishes unavailable and allows a later valid association to recover.

For the built-in public `subscribe` route, the caller-visible failure split is exact:

- An ordinary listener-registration `Exception` is reported through `Observer.onFailure`. The returned observation has fenced ingress and attempted automatic cleanup.
- Initial refresh dispatch rejection, a thrown `Exception`, or reentrant entry fences observer admission and attempts listener cleanup before releasing the scheduling claim; reentrant entry takes precedence over rejection or a thrown `Exception`. If cleanup returns, `subscribe` throws an `IllegalStateException` on rejection or reentry and otherwise rethrows the dispatch `Exception`, with a distinct cleanup `Exception` suppressed on the escaping exception.
- A worker may arrive while dispatch is pending and waits for acceptance before starting refresh. Reentrant entry on the submitting thread is a dispatcher contract violation. Once accepted, a worker can enter before `subscribe` returns. While the observation is open, a refresh `Exception`, including during the first refresh, or a rejection or ordinary `Exception` from a later dispatch is reported through `Observer.onFailure`. The observation fences ingress before reporting and attempts cleanup afterward.
- A non-`Exception` thrown by the dispatcher's submission call closes admission, skips cleanup, and escapes unchanged. A returned handle can still be closed.

These paths share the at-most-once unregister attempt described under [Close and retirement](#close-and-retirement).

The SDK band is selected once for the observation:

- API 24–30 reads width, height, and density from one [`Display.getRealMetrics(DisplayMetrics)`](https://developer.android.com/reference/android/view/Display#getRealMetrics(android.util.DisplayMetrics)) call on the selected Display without creating a WindowContext.
- API 31+: create a `TYPE_APPLICATION` window context for the selected Display directly through [`Context.createWindowContext(display, type, options)`](https://developer.android.com/reference/android/content/Context#createWindowContext(android.view.Display,%20int,%20android.os.Bundle)) and read its WindowManager's [`getMaximumWindowMetrics()`](https://developer.android.com/reference/android/view/WindowManager#getMaximumWindowMetrics()). These bounds are the display area available to an application window, including insets. They can be smaller than the logical display and do not depend on the host Activity window. On API 31–33 they are the capture dimensions. On API 31–33, an aspect-ratio mismatch between the built-in bounds and the mirrored display can cause Android to scale and pad the whole display.

On API 31+, dimensions and density are sequential reads of the same validated display identity, not an atomic Android snapshot. Density reads `resources.configuration.densityDpi` from a newly created display context on every refresh because resources from an earlier display context can be stale. Before publishing a sample, the refresh rechecks its epoch and selected-display validity. Callback admission for ordinary samples, including unavailable geometry from nonpositive values, also checks for pending `DIRTY` or `EPOCH_INVALIDATED`. An ordinary display change or WindowContext configuration change can therefore suppress the sample and cause a successor refresh even when the Display object and epoch stay the same.

On API 31+, each cached WindowContext epoch registers its exact [`ComponentCallbacks`](https://developer.android.com/reference/android/content/ComponentCallbacks) before the first bounds read. An `onConfigurationChanged` checks that the observation is open and its exact epoch is current as part of the same admission step that marks the coalesced refresh dirty. A WindowContext update can therefore refresh bounds without another Display event. API 24–30 have no WindowContext or callback. Replaced and closed epochs have no callback authority. Epoch invalidation, replacement, and close request one exact callback-unregister settlement; a callback registration that returns late after close still performs that settlement. An epoch already closed at its registration claim skips registration. A refresh skips epoch creation if its pre-creation check observes closed admission; installation rechecks admission. Ordinary callback cleanup failure does not skip Display-listener cleanup. These effects run outside semantic admission gates and add no polling, lane, or per-refresh WindowContext recreation.

A display epoch contains the exact selected Display, cached WindowContext/WindowManager when applicable, and its exact callback registration. Claimed epoch invalidation and selected-display loss detected by a refresh retire the affected epoch, then report unavailable before a later refresh checks for a valid association. Pending refresh signals do not suppress this transition while observer admission remains open. Refresh validates the selected display before epoch creation, after callback setup, and after reading dimensions/density. A changed epoch identity, pending invalidation, or invalid display discards the read. The turn that claims a pending invalidation reports the transition. Display loss detected immediately before or after a read requests a successor, even without a pending notification. These checks fence known invalidations and pending refresh signals. A platform change can precede its notification, so a published sample can already be stale.

On API 34+, positive Metrics dimensions serve provisional capture setup. The latest size accepted by Session from the adopted projection supplies the authoritative dimensions. Metrics continue to supply density and availability. Projection consent determines the captured content. [Session geometry adoption](../01-session/01-session.md#configuration-and-geometry-adoption)

## Readiness and cross-component flow

A snapshot contributes to first-Active readiness when it has positive metrics, its exact handle has been adopted, and the attachment is neither failed nor retired. Normal completion fixes the geometry value, so a positive frozen snapshot remains usable while its completion-driven close is pending, both before and after first Active. Close failure is a separate rule: it fails an unretired attachment, retains the handle, and is never retried. A successful close clears the handle without replacing the snapshot or requesting Control; snapshot handle adoption remains true. Session separately checks failure, retirement, and readiness of Capture and the input layout.

The session applies that predicate at its readiness, publication-reservation, and post-publication settlement boundaries. Metrics stores none of those stages. A newer unavailable snapshot defeats an older positive snapshot; object identity is part of the correlation.

Session plan resolution uses the Metrics snapshot to configure [Capture](01-capture.md).

## Failure and completion mapping

The physical owner records facts. Session offers the corresponding problem while ordinary admission remains open. A higher-priority terminal contender may supersede an offer before claim. After the fence, new evidence is cleanup-only. [Session](../01-session/01-session.md#stable-problem-mapping) owns that arbitration and its shared exception and cancellation boundary.

| Evidence | Session interpretation |
| --- | --- |
| Contained `Exception` from subscription, attachment/worker dispatch, refresh, exact-handle close or unregister, or outward notification; null returned handle | Offer `InternalFailure`. |
| `Observer.onFailure(cause)` | Retain the exact cause as opaque error-as-data, including an `Error`, and offer `InternalFailure`; do not rethrow merely because of the cause's runtime type. |
| Normal completion with no current positive metrics and the exact handle adopted, while Session awaits its first `Active` reservation | Offer `CaptureUnavailable` without waiting for completion-driven close. |
| Normal completion with positive frozen metrics | Preserve readiness if the handle is adopted and the attachment is neither Failed nor Retired, even while close is pending. |
| Normal completion with no current positive metrics after the first `Active` reservation | Session handles unavailable geometry under its ordinary topology rules. |
| Completion-driven close fails | Classify that failure separately as `InternalFailure`; it is not erased by prior positive readiness or normal completion. |

An actually thrown non-`Exception` follows the [shared Session boundary](../01-session/01-session.md#exception-and-cancellation-boundaries). A stopped or retired owner treats late attachment, notification, refresh, and close results as cleanup evidence only.

## Close and retirement

Completion, failure, or retirement closes ingress and requests the exact handle close. Close runs outside semantic state gates. For a built-in observation, caller close and automatic failure cleanup share one recorded close outcome. The private `closeGate` serializes that cleanup, including the display-listener unregister attempt. A concurrent close can wait for that cleanup; concurrent and repeated closes share the recorded outcome and never retry it. Close fences observer-call admission and queued listener callbacks, so an already admitted observer call can start or finish after close returns. A WindowContext registration or unregister left to in-flight work can also finish later, and an unregister failure that arrives after close returns is not reported. Normal close return supplies no completion proof for that outstanding work.

Retirement clears semantic notification work immediately. An attachment or close that entered and never returns keeps its owner and dependencies rooted. A handle returned after retirement is still adopted and its close is requested; the late return cannot publish geometry or request session work. Terminal state is therefore a logical fence, not a physical cleanup receipt.

## Implementation and verification

[SessionMetricsOwner](../../src/main/kotlin/io/screenstream/capture/internal/metrics/SessionMetricsOwner.kt) owns attachment, snapshots, action order, dispatch-release bookkeeping, and exact close. [BuiltInCaptureMetricsSource](../../src/main/kotlin/io/screenstream/capture/internal/metrics/BuiltInCaptureMetricsSource.kt) selects default or fixed display behavior. [BuiltInCaptureMetricsObservation](../../src/main/kotlin/io/screenstream/capture/internal/metrics/BuiltInCaptureMetricsObservation.kt) owns listener setup, public dispatch, display epochs, refresh, and callback/listener retirement. [Session](../01-session/01-session.md) owns how these facts affect startup or Active output.

[Verification contracts](../03-testing/02-verification-contracts.md#metrics) own the Metrics obligations and their evidence. Follow the [contract-test rules](../03-testing/01-testing.md#contract-test-rules) when changing the implementation.
