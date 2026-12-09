# Metrics observation and readiness

[Internal guide](README.md)

Control uses `MetricsSnapshot.isReady` to decide whether it has usable metrics to [configure capture](02-configuration.md). Readiness requires positive metrics, adoption of the subscription handle and an attachment that has neither failed nor retired. Normal completion freezes the last value, so a completed source can support capture even after its handle closes.

## Attachment and readiness

[`MetricsAttachment`](../src/main/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachment.kt) subscribes at most once per session. It installs its observer before entering source code because callbacks can arrive inline, reentrantly or concurrently. The attachment processes callbacks in admission order under its gate. Control reads the immutable snapshot through a volatile reference under the session gate alone.

A changed value replaces the latest metrics, including a change to `null` for unavailability. An equal value, including a repeated `null`, leaves the snapshot intact and requests no Control notification. Notifications for distinct changes can coalesce. [MetricsAttachmentTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachmentTest.kt) checks repeated values and outages.

The attachment must adopt the exact returned handle before positive metrics become ready. A null handle or subscription `Exception` fails an unretired attachment. If subscription throws, the source owns cleanup. Completion, failure and retirement block later callbacks and request at most one close of the adopted handle. Retirement drops pending notifications but still adopts a late handle for cleanup.

If Control adopts a temporary `null` before the first `Active` reservation, startup waits under its original deadline. After reservation, adopting unavailable metrics [suspends capture](02-configuration.md#suspension-and-recovery) until usable metrics return.

### Completion and failure

Completion changes the attachment lifecycle and replaces the snapshot even when geometry stays equal. An `Active` reservation or settlement based on the previous snapshot fails its identity check. The worker prioritizes notifying Control over closing the handle. Control can observe completion before, during or after close.

1. **Positive metrics** remain ready once the handle is adopted. They can support the first `Active` while close is pending. Successful close clears the handle without replacing the snapshot or requesting a Control turn. This preserves [readiness during publication](01-session.md#publication-and-readiness).
2. **Completion with unavailable metrics** can fail startup with `CaptureUnavailable` only after handle adoption and before the first `Active` reservation, even while close is pending. After reservation, Control suspends as for an outage. A retry cannot restore frozen availability, so a pending start can remain unresolved until stop.

Source failure revokes readiness. The attachment retains the first cause, even an `Error` supplied as data to `onFailure`. A close `Exception` before retirement also fails the attachment and retains the handle without retry. Control can offer `InternalFailure` while the [session](01-session.md) accepts failures. If unavailable completion competes with close failure, the first one Control observes determines which failure it offers. [SessionMetricsStartupFailureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionMetricsStartupFailureTest.kt) checks both orders.

## Worker turns

The attachment uses one [serial slot](../src/main/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlot.kt) to keep source callbacks from building an unbounded work queue. Each [worker turn](01-session.md#worker-slots) performs at most one action outside the gate. Priority goes to notifying Control, then closing, attaching and refreshing.

Default display registration, the initial read and later refreshes use this slot. Explicit sources use public `subscribe`, including `fromDisplay`, which dispatches its own refreshes.

Inspect `requestOwnerTurn` and `onSlotReleased` together. If a turn releases the slot before submission returns, the submitting loop handles pending changes after settling the outcome. Otherwise release requests the successor. This prevents a lost notification or recursive submission.

On rejection or submission `Exception`, an unretired attachment fails without retry and attempts one direct Control notification. An exception thrown by the slot then escapes. Rejected submission leaves a requested close pending and provides no evidence of release.

If an ordinary call to `notifyControl` encounters an `Exception`, the unretired attachment fails without retrying the notification. The exact adopted handle still needs closing.

A non-`Exception` escapes unchanged without recording failure. At submission it clears only submission bookkeeping, allowing a later distinct change through. Once the turn has entered, it leaves the slot occupied without a successor. [MetricsAttachmentDispatchTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachmentDispatchTest.kt) distinguishes these cases.

## Display observation

[`DisplayMetricsSource`](../src/main/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsSource.kt) uses application-context display services. The default source follows `Display.DEFAULT_DISPLAY` across replacement objects. `fromDisplay` samples the exact supplied object. It rejects a missing application context or display service, an invalid target, or a missing, invalid or wrong-ID association with `IllegalArgumentException`. A [same-ID reconnection](https://developer.android.com/reference/android/view/Display#isValid()) can restore validity.

Each [observation](../src/main/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsObservation.kt) registers its own display listener for delivery on the main Looper before sampling. Display events trigger refreshes, so frame production needs no display queries. Retiring one observation leaves others live. A refresh `Exception` on the default display revokes readiness, reaches Control with the original cause and triggers cleanup.

A display epoch groups the selected display object and its window resources. The worker can reuse them across refreshes while the epoch remains valid.

| API | Worker reads |
| --- | --- |
| 24–30 | Width, height and density together via [`getRealMetrics`](https://developer.android.com/reference/android/view/Display#getRealMetrics(android.util.DisplayMetrics)). |
| 31+ | [Maximum bounds](https://developer.android.com/reference/android/view/WindowManager#getMaximumWindowMetrics()) from a cached `TYPE_APPLICATION` window context after registering its configuration callback. Density comes separately from a fresh [display context](https://developer.android.com/reference/android/content/Context#createDisplayContext(android.view.Display)) because cached resources can go stale. Reads can reflect different updates. |

Maximum bounds include insets but can be smaller than the display. On API 31–33 a mismatch with mirrored content can leave padding.

### Sample validity

A matching display change or a configuration change on the current window context requests a refresh. Callbacks from replaced or closed contexts have no effect. Discard a returning sample if its display epoch is no longer current. A change admitted during any read, including the first, suppresses the sample, even `null` from nonpositive geometry. The next eligible refresh samples again.

Display loss needs special handling so a new association cannot hide an outage. Matching additions and removals invalidate the epoch. If the validity check immediately before or after sampling detects loss, discard any sample and request another refresh even without a new event.

While the observation is open, invalidation or loss must produce `null` before recovery despite pending changes. Consecutive unavailable reports coalesce. [DisplayMetricsSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsSelectionTest.kt) checks both loss and recovery.

A platform change can precede notification. The attachment can coalesce loss and recovery before Control adopts either value. A transient outage can therefore change snapshot identity without producing a visible `Suspended` state.

## Dispatch and close races

A public display subscription registers its listener before dispatching the first refresh. An accepted worker can enter before `subscribe` returns.

| Failure | Public subscription behavior |
| --- | --- |
| Listener registration `Exception` | Report through `onFailure` and attempt cleanup. |
| Initial rejection, reentry or dispatch `Exception` | Close admission, attempt cleanup and throw from `subscribe`. |
| Refresh `Exception`, later rejection or later dispatch `Exception` while open | Block updates, report the failure through `onFailure` and attempt cleanup. |
| Later reentrant dispatch | The contract violation escapes the triggering call. |
| Submission throws a non-`Exception` | Close admission, skip automatic cleanup and rethrow unchanged. A returned handle remains closable. |

**Initial dispatch failure.** For rejection, reentry or a thrown `Exception`, `handleDispatchFailure` holds the scheduling claim through the cleanup attempt. A display event during this failure produces no observer call.

If cleanup returns, reentry on the submitting thread takes precedence over rejection or a thrown `Exception`. Both reentry and rejection make `subscribe` throw `IllegalStateException`. Otherwise it rethrows the original dispatch exception. Any distinct cleanup `Exception` is suppressed on the escaping exception.

### Close and resource release

Close blocks new display notifications and observer calls without waiting for admitted calls. Those calls can start or finish afterward. Automatic cleanup and repeated or concurrent closes share one result. Concurrent closes can wait for listener removal.

Unregister each exact registration at most once. A window callback cleanup `Exception` still allows display listener cleanup. In `registerCallback`, a closed epoch skips registration. If registration is already in progress, the registering worker must finish it and attempt its own unregister.

A worker can finish removing a window callback after close returns. A late `Exception` goes unreported. Any other throwable escapes on that worker. Neither changes the [recorded close result](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsObservationCloseTest.kt).

[CaptureMetricsSourceDeviceTest](../src/androidTest/kotlin/io/screenstream/capture/CaptureMetricsSourceDeviceTest.kt) compares a stable default display with framework reads. Both private-display methods require API 31+. They check density change, removal and closing during a held callback while another subscription stays live. Removal requires a `null` callback entering after the sequence sampled immediately before release, including during release. An earlier queued value cannot qualify. Record the API and methods actually exercised.
