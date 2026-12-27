# Observe capture metrics

[Maintainer guide](README.md) · [Choose capture metrics](../docs/settings.md#choose-capture-metrics)

If capture waits despite a positive sample, check whether the attachment
adopted the subscription handle. If a display outage never reaches Control,
compare the [samples the observer received](#sample-validity) with the
snapshots Control actually read.

## Attachment and readiness

[MetricsAttachment](../src/main/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachment.kt)
subscribes at most once per session. It installs the observer before calling
the source. Callbacks can arrive inline, reentrantly or concurrently. The
attachment processes them in admission order under its gate.
[SessionCoordinator](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt)
reads an immutable snapshot through a volatile reference under the session
gate alone.

Check `MetricsSnapshot.isReady()`. Before the first `Active` reservation,
waiting for metrics never extends the [startup deadline](session.md#startup-deadline).
The reservation changes how Control handles an outage, even while `start()` waits.

| Snapshot | Ready? | Control response |
| --- | --- | --- |
| Attaching or completed before handle adoption | No | Wait for the exact subscription handle. |
| Live or completed with positive metrics and an adopted handle | Yes | Use the metrics to [configure capture](configuration.md#geometry-authority). |
| Live with `null` | No | Wait before the first reservation. Afterward, [suspend until metrics return](configuration.md#suspension-and-recovery). |
| Completed with `null` and an adopted handle | No | Offer `CaptureUnavailable` before the first reservation. Afterward, suspend without a path to recovery. |
| Failed | No | Offer `InternalFailure` while the session accepts failures. |
| Retired | No | Ignore further updates. |

Value changes replace the snapshot and can share a notification. Equal values,
including repeated `null`, preserve identity and request no notification. See
[MetricsAttachmentTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachmentTest.kt).

### Completion and failure

Adopt the exact handle returned by [subscribe](../src/main/kotlin/io/screenstream/capture/CaptureMetrics.kt),
even after retirement. A null handle or subscription `Exception` fails an
unretired attachment. If subscription throws, the source owns cleanup.

Completion, failure and retirement block later callbacks and request close.
The attachment attempts close at most once. Retirement drops pending
notifications but cannot recall one already selected.

Completion freezes availability and replaces the snapshot even with equal
geometry. This invalidates [reservation and settlement checks](session.md#publication-and-readiness)
using the old snapshot. Control can observe completion before, during or
after close. Frozen positive metrics can support the first `Active` while
close is pending. Successful close clears the handle but preserves
`hasAdoptedHandle` and snapshot identity without waking Control. Frozen
unavailability after reservation can leave startup pending until stop.

Source failure revokes readiness. Keep the first cause until retirement,
including an `Error` passed as data to `onFailure`. A close `Exception`
retains the handle without retry. Before retirement it fails the attachment,
revoking even frozen readiness. When completion with `null` can still fail startup,
Control offers `CaptureUnavailable` if it sees completion first and
`InternalFailure` if it sees close failure first.
[SessionMetricsStartupFailureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionMetricsStartupFailureTest.kt)
checks both orders.

## Worker turns

One [serial slot](#worker-slots) per attachment keeps callbacks from
building an unbounded queue. Each turn selects at most one action under
the gate and runs it outside. Priority goes to notifying Control, then
closing the handle, attaching the source and refreshing.

The default display uses this slot for registration, the initial read and
refreshes. Explicit sources use public `subscribe`. An explicit
`fromDisplay` source dispatches its own refreshes.

Trace `requestOwnerTurn` and `onSlotReleased` together. Under `ownerGate`,
the release hook checks `submissionInFlight`. If set, it records the
release. The submitting loop then checks for pending work when settling
`Accepted` or `Occupied`. If the flag is clear, the hook requests the next
turn itself. This avoids lost notifications and recursive submission. See
`releaseBeforeSubmitReturnsPreservesSuccessiveControlNotifications` in
[MetricsAttachmentDispatchTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachmentDispatchTest.kt).

Rejection or a submission `Exception` fails an unretired attachment and
triggers one direct attempt to notify Control. An `Exception` thrown by
the slot then escapes. If ordinary notification throws an `Exception`,
the attachment records failure before retirement without retrying that
notification. The handle still needs closing.

If rejection leaves close pending, retirement can request one more turn.
`rejectedNotificationLeavesTheAdoptedHandleForRetirement` covers successful
resubmission. The code implies a second rejection could leave close
pending, a case the test does not cover.

### Worker slots

[SerialTaskSlot](../src/main/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlot.kt)
returns `Occupied` to competing submissions from dispatch through body
execution. An early worker waits for the dispatch result. On acceptance
the body can enter before `trySubmit` returns `Accepted`. Normal return
frees the slot before invoking the release hook once.

A dispatcher returning `false` or throwing an `Exception` yields `Rejected`
with the cause if present. Same-thread reentry overrides either outcome
or acceptance with `IllegalStateException`. A non-`Exception` escapes unchanged
even after reentry. All three paths free the slot and release waiting
workers without running the body or hook.

Once the task enters, any throwable escaping its body leaves the slot
occupied and skips the hook. The same holds if the body never returns.
`MetricsAttachment.runTurn` catches `Exception` and can return normally.
An escaping non-`Exception` leaves the slot occupied. See
[SerialTaskSlotTest](../src/test/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlotTest.kt).

A non-`Exception` from attachment submission clears submission bookkeeping
without recording failure. A distinct later update from a custom source
can still reach Control. For built-in displays, the code suggests two
untested paths where `SCHEDULED` stays set and later display events cannot
schedule another refresh.

1. During default display refresh dispatch, the throwable escapes
   `dispatchOwnerDrain`, which clears the flag only for an `Exception`.
2. Inside an accepted `fromDisplay` refresh, `onMetricsChanged` submits an
   attachment turn. The throwable escapes through the observer before
   the refresh releases its scheduling claim.

## Display observation

[DisplayMetricsSource](../src/main/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsSource.kt)
uses the application context. The default source follows `Display.DEFAULT_DISPLAY`
across replacement objects. `fromDisplay` samples the exact supplied object.
It throws `IllegalArgumentException` for a missing application context or
display service, an invalid target or no valid same-ID association with the
service. A [same-ID reconnection](https://developer.android.com/reference/android/view/Display#isValid())
can restore validity.

Each [observation](../src/main/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsObservation.kt)
registers a listener for delivery on the main Looper before sampling.
Events drive refreshes, so frame production needs no display queries.
Closing one observation leaves others live. A default display refresh
`Exception` revokes readiness, reports the original cause to Control and
triggers cleanup. See
[DisplayMetricsAttachmentTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsAttachmentTest.kt).

A display epoch groups the selected object and reusable window resources.

| API | Dimensions | Density |
| --- | --- | --- |
| 24–30 | [`getRealMetrics`](https://developer.android.com/reference/android/view/Display#getRealMetrics(android.util.DisplayMetrics)) | Same read as dimensions. |
| 31+ | [Maximum bounds](https://developer.android.com/reference/android/view/WindowManager#getMaximumWindowMetrics()) from a cached `TYPE_APPLICATION` window context after registering its configuration callback. | A fresh [display context](https://developer.android.com/reference/android/content/Context#createDisplayContext(android.view.Display)) avoids stale cached resources. |

Separate reads can reflect different updates. Maximum bounds include
insets and can be smaller than the display. On API 31–33 a mismatch with
mirrored content can leave padding. On API 34+ [projection resize](configuration.md#geometry-authority)
determines capture dimensions. Metrics still supply availability and density.

### Sample validity

A matching display change or configuration change on the current window
context requests a refresh. Ignore callbacks from replaced or closed
contexts. Discard samples from obsolete epochs. A change admitted during
a read, even the first, suppresses the sample, including `null` from
nonpositive dimensions or density.

While open, report display loss as `null` before recovery even with a
pending change. Coalesce consecutive unavailable reports.

1. **Selection.** If no valid display is available, retire the epoch and
   report `null`. This alone requests no refresh. A pending change can still run.
2. **Addition or removal.** A matching event invalidates the epoch. The
   turn that consumes the invalidation reports loss and requests a refresh.
3. **Loss immediately before or after sampling.** Skip or discard the read.
   Request a refresh even without another event. See
   `legacyReadDiscardsInvalidDisplayAndRecoversWithoutAnotherEvent` in
   [DisplayMetricsSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsSelectionTest.kt).

A platform change can precede notification. If the attachment coalesces
loss and recovery, snapshot identity changes but Control can miss the
outage entirely. A `null` callback alone cannot prove visible suspension.

## Dispatch and close races

For public `fromDisplay` subscriptions, listener registration precedes
initial dispatch. An accepted worker can enter before `subscribe` returns.

| Failure | Observer notification | Cleanup and caller outcome |
| --- | --- | --- |
| Listener registration `Exception` | Call `onFailure` inline. | Attempt cleanup. `subscribe` can still return a handle. |
| Initial rejection, reentry or dispatch `Exception` | None. | Block updates, attempt cleanup and throw from `subscribe`. |
| Later rejection or `Exception` from dispatch, refresh or `onMetricsChanged` | Call `onFailure` unless close prevents admission. | Stop updates and attempt cleanup. |
| Same-thread dispatch reentry outside `subscribe` | No `onFailure`. | `IllegalStateException` escapes the triggering call without automatic cleanup. |
| Public dispatcher throws a non-`Exception` | None for this failure. | Stop scheduling without cleanup and rethrow unchanged even after reentry. Initial dispatch leaves a registered listener and no handle. A returned handle remains closable. |

On initial rejection, reentry or dispatch `Exception`, `handleDispatchFailure`
holds the scheduling claim through cleanup. Display events cannot trigger
observer calls during that interval. If cleanup returns, reentry takes
precedence over rejection or a dispatch `Exception`. Reentry and rejection
throw `IllegalStateException`. Otherwise the original dispatch exception
escapes. A distinct cleanup `Exception` is suppressed on the escaping exception.

After initial dispatch, `subscribe` calls `scheduleDrain` to check for more
work. The code implies that if this call itself dispatches reentrantly,
`subscribe` attempts cleanup before throwing, without calling `onFailure`.
Compare
[initial dispatch](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsSubscriptionTest.kt)
with [later refresh failures](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsRefreshFailureTest.kt).

### Close and resource release

Close stops admitting display notifications and observer calls without
waiting for admitted calls. They can start or finish afterward. Automatic
cleanup and repeated or concurrent closes share one recorded outcome.
Callers can wait for listener removal. Each exact registration gets at
most one removal attempt.

During close, a window callback removal `Exception` still permits display
listener removal. A non-`Exception` skips listener removal and escapes
again on later closes. On API 31+, `registerCallback` skips a closed epoch.
If close races with registration in progress, the registering worker
finishes registration and attempts removal, possibly after close returns.
A late `Exception` goes unreported. Any other throwable escapes on the
worker. Neither changes the [recorded close result](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsObservationCloseTest.kt).

## Verify a change

Use the [local checks](testing.md#local-checks). Trace
`pendingChangeSuppressesInvalidGeometryButPreservesObservedDisplayLoss` in
[DisplayMetricsSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsSelectionTest.kt)
on simulated API 31.

1. Start at 640 × 480. Trigger a refresh. Signal another change while
   reading empty bounds. Expect no new callback. An early `null` means a
   superseded sample escaped.
2. Signal another change while reading 700 × 500. Make the first validity
   check after the read fail. Expect `null` and removal of the old window
   callback. A missing `null` suggests the pending change hid the outage.
3. Return 800 × 600 on the next read. Expect the observer history
   640 × 480 → `null` → 800 × 600.

This controlled sequence does not establish Android callback timing.
[CaptureMetricsSourceDeviceTest](../src/androidTest/kotlin/io/screenstream/capture/CaptureMetricsSourceDeviceTest.kt)
compares a stable default display with framework reads. Its two API 31+
private-display tests cover density changes, removal and closing during a
held callback while another subscription stays live. For removal, count
only a `null` callback that enters after the sequence recorded immediately
before release. Entry during release counts. An earlier queued value does
not. Record the API and [device checks](testing.md#instrumented-tests)
actually exercised.
