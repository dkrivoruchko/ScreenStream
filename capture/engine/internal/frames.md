# Produce frames and return loans

[Maintainer guide](README.md) · [Return a loan](../docs/encoder-plugin.md#return-a-loan)

The engine tracks one frame at a time from borrow reservation through
any deferred completion. The sink owns the RGBA storage and lends the
engine exclusive access. If production stalls, check [pacing](#pacing-and-backpressure),
outstanding reads and [deferred work](#deferred-completion-and-shutdown).

## When a frame can start

[SessionCoordinator](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt)
requires open admission and a [settled `Active` publication](session.md#publication-and-readiness).
Startup must have succeeded, even if the caller of `start()` has yet to
resume. The accepted and adopted revisions must match. Capture must match
the definitive plan and the sink must be ready for its exact layout,
even at unchanged dimensions. See [physical convergence](configuration.md#physical-convergence).

The session keeps at most one [source opportunity](capture.md#source-opportunities-and-readback).
Signals coalesce. A newer image can replace the one that prompted the read.
Control can adopt settings or publish terminal state during a read, but
handback and physical reconfiguration must wait until Capture finishes
using the buffer.

## Pacing and backpressure

A grant is a provisional timestamp. **Read installation commits it before
dispatch.** Follow `startFreshProduction`.

1. Under the session gate, require a source opportunity, a free sink slot,
   no tracked frame and a ready plan. Sample elapsed realtime outside the
   gate. Recheck admission, readiness and availability under the gate.
2. Calculate the grant. If too early, schedule a wake. On a valid grant,
   reserve the slot and call the lender outside the gate.
3. After borrowing, recheck readiness. Require a writable direct buffer
   at position zero with limit and capacity equal to the layout byte count.
   Bind the exact loan and frame record in a
   [CaptureReadBridge](../src/main/kotlin/io/screenstream/capture/internal/session/frame/CaptureReadBridge.kt).
4. Before installation, recheck admission, readiness, source availability
   and the grant's owner and generation.

| Event | Source opportunity | Pacing history |
| --- | --- | --- |
| Pacing deferral or `Busy` | Keep it. | Unchanged. |
| Loan discarded before installation | No read consumes it. | Unchanged. |
| Read installed | Consume it. | Commit the time sampled before borrowing. |
| Dispatch rejected | No restoration. | Keep the committed grant. |
| Source replaced | Clear the old opportunity. | Replacement alone leaves it unchanged. |

After `Busy`, the installed preparation's `inputAvailable()` or other
Control activity can prompt a retry. Signals from displaced preparations
have no effect. The engine never polls the lender. See
`busyRetainsTheGrantOpportunityUntilTheCurrentPreparationSignals` in
[SessionFrameBackpressureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFrameBackpressureTest.kt).

### Calculating the next grant

[PacingCalculator](../src/main/kotlin/io/screenstream/capture/internal/session/frame/PacingCalculator.kt)
grants `Auto` and the first timed read immediately. `SamplingInterval` adds
the interval to the last grant. For `MaxFps`, divide 1,000,000,000 ns by
`fps` into quotient `q` and remainder `r`.

1. Start at phase zero. On each committed grant add `r` modulo `fps`.
2. If the new phase is below `r`, the phase wrapped. Require `q + 1` ns
   before the next grant. Otherwise require `q` ns.

At a fixed rate, `fps` consecutive required gaps total one second. A late
grant advances one phase. The next gap starts at the actual grant time.
During capture, only adopting a different rate resets history. Equal
adoptions, image changes and retries preserve it. See
[PacingCalculatorTest](../src/test/kotlin/io/screenstream/capture/internal/session/frame/PacingCalculatorTest.kt).

Control offers `InternalFailure` before borrowing on a clock `Exception`,
negative time, time before the last timed grant, inconsistent phase or gap,
or deadline overflow.

### Scheduling a pacing wake

[FrameProduction](../src/main/kotlin/io/screenstream/capture/internal/session/frame/FrameProduction.kt)
keeps one logical wake. Only an earlier deadline replaces it. Read
installation, reconfiguration or terminal freeze clears it. Control rounds
the remaining nonnegative delay up to whole milliseconds.
[Elapsed realtime](https://developer.android.com/reference/kotlin/android/os/SystemClock)
includes deep sleep. The [Handler](https://developer.android.com/reference/android/os/Handler)
uses uptime, so deep sleep delays the wake.

Track the post reservation separately from the logical wake. If the clock
or `postDelayed` throws an `Exception`, delay calculation overflows or posting
returns `false`, clear the wake and offer `InternalFailure` only if both
identities still match. A pending update alone leaves them intact. A wake
only requests another eligibility check while admission is open and the
revision is current. See
[SessionFramePacingTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFramePacingTest.kt).

## Returning the loan

Before installation, discard a malformed or superseded loan directly.
An eligible discard failure takes priority over a construction failure.
After installation, [CaptureLink](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt)
permits one handback attempt on the matching return or definite rejection
before entry.

### Dispatch rejection and retirement cutoff

A posting `Exception` proves rejection only if [Capture revokes the command](capture.md#command-admission)
before entry. A queued read can still return after an escaping `Error`.
While admission is open, definite Open, Apply or Read rejection offers
`InternalFailure` even for obsolete work. Preserve the cause or supply an
operation-specific `IllegalStateException`. Acknowledge Read rejection
after attempting discard, even on a caught `Exception`. Withhold acknowledgment
on an identity mismatch.

Capture rejects new reads after its [retirement cutoff](capture.md#physical-retirement).
A previously accepted read entering after cutoff returns `CutoffInert`
once through its own port. It skips acquisition and readback, leaving
buffer bytes, position and limit intact. Discard the loan once. See
[CaptureOwnerReadDispatchTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerReadDispatchTest.kt).

### Choosing submit or discard

Check identity twice in `SessionCoordinator`.

1. **Callback.** Ignore a foreign link. A mismatched or duplicate return
   on the installed link can offer `InternalFailure` while admission is
   open, without quarantining the read.
2. **Selection.** Under the gate, `selectReturnedReadLocked` matches the
   returned bridge, frame record and loan. On mismatch it offers
   `InternalFailure` and quarantines the evidence through terminal freeze.
   The code implies that quarantine skips accounting for this read and
   blocks handback and sink close.

Reserve `submit` only for a current fill while production is allowed.
Discard every other matched result. Accepting a changed request immediately
blocks new submission reservations for the old revision. A
[resize](configuration.md#geometry-authority) does so when Control commits
the resize revision. Stop alone forces discard at selection without
[making the fill stale](#capture-accounting).

Control calls the hook outside the gate. A reserved `submit` can enter
after an update or stop. Keep the immutable `revision.outputInfo` and the
original `readGrantTimeNs` with the pixels. The sink checks
[live status](../docs/encoder-plugin.md#return-a-loan) when reserving work.

1. A configuration number that no longer matches both accepted and adopted
   revisions stays `Obsolete` even after stop.
2. While open, only the exact revision object with production allowed is
   `Active`. Fresh preparation for the same configuration replaces that
   object. The old one becomes `Obsolete`.
3. If admission closes with that configuration still current, both objects
   report `Closed`.

For a matching operation-local failure, restore the opportunity only with
open admission, explicit `sourceOpportunityAvailable` and the exact installed
plan and source. Check [possible image consumption](capture.md#acquiring-and-validating-a-frame)
separately. An eligible failure can still end capture before any retry.
A fresh signal survives local failure. Owner invalidation or source
replacement clears the opportunity.

## Deferred completion and shutdown

The sink regains access when `submit` or `discard` begins.
[SinkFrameSlot](../src/main/kotlin/io/screenstream/capture/internal/session/SinkFrameSlot.kt)
clears the engine's loan only on a matching normal return, including
`InputFailure` or `Handback.Deferred`.

1. **Immediate return.** Never report completion. After `Done`, the sink
   can retain pixels, withhold their storage and return `Busy` later.
2. **Deferred submission.** The sink must [report exactly once](../docs/encoder-plugin.md#settle-deferred-work),
   even after cutoff or close. Ordinary borrowing and physical
   reconfiguration wait for Control to consume the matching completion.
   Parameter adoption can continue.

A report admitted under the gate before Control processes the return is
provisional. It counts only if `submit` returns `Deferred` normally. A throw
voids provisional reports. A report paired with an immediate return can
fail the run even for obsolete work while admission is open. Duplicate
or foreign reports can also fail the run. See
[SessionFrameCompletionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFrameCompletionTest.kt).

### Which failures can end the run

Recheck eligibility after handback because the hook can trigger an update.
These outcomes assume open admission and remain subject to
[terminal selection](session.md#terminal-selection). The last column
describes whether the failure itself blocks `requestClose()`.

| Failure | Current work | Obsolete work | Blocks close? |
| --- | --- | --- | --- |
| Lender `Exception` or malformed loan | Offer `InternalFailure`. | Ignore the operation failure. | No, if any loan returns normally. |
| Returned `InputFailure` or deferred failure | Offer the reported problem and cause. | Ignore the operation failure. | No. |
| Operation-local read failure | Offer the read failure. | Ignore the read failure. | No. |
| Owner invalidation or session-wide report | Can end capture. | Can end capture. | No. |
| `submit` or `discard` throws an `Exception` | Offer `InternalFailure` with the cause. | Same. | Yes. |

An eligible read failure or selected Read rejection takes priority over
a handback failure. Any throwable escaping either handback hook leaves
the loan unresolved and blocks close. Only a caught `Exception` can
trigger a failure offer. See
`failedStaleDiscardAllowsRecoveryButThrowingSubmitPreventsClose` in
[SessionReadCurrentnessTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionReadCurrentnessTest.kt).

While ordinary work continues, `completeAndInvalidateReadiness()` can
signal [lost image continuity](configuration.md#sink-notifications) even
for an obsolete frame. It invalidates only its own preparation. If the
active plan loses readiness, Control pauses production, suppresses pacing
and publishes `Reconfiguring`. Borrowing requires fresh preparation.

### Discarding a Display P3 read

An exact [Display P3 rejection](image-pipeline.md#display-p3-rejection)
follows latching and cannot restore that opportunity. Discard the matching
loan without submitting. Selection counts one failed drop, even for an
obsolete read or a failed discard.

An eligible rejection can end capture with `UnsupportedColorSpace`
despite a discard failure. After an obsolete operation-local rejection
and successful discard, Control can submit a later eligible sRGB frame.
The code suggests recovery is also possible if discard returns
`InputFailure` and nothing else fails. A thrown discard blocks close.

[SessionFrameFailureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFrameFailureTest.kt)
and [SessionLoanFailureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLoanFailureTest.kt)
inject metadata. Device evidence requires confirming exact Display P3 on
the acquired image.

### Outstanding work at shutdown

During [terminal claim](session.md#claim-and-publication), Control processes
matching returned reads before freezing the outcome and statistics.
Freeze detaches [sink callbacks](../src/main/kotlin/io/screenstream/capture/internal/session/SinkCallbacks.kt)
from the session and preserves the loan for an outstanding read.

A matching late return triggers one discard attempt on the reporting
thread without waking Control. Leave the [EGL context and binding](../docs/encoder-plugin.md#return-a-loan)
untouched. Definite late rejection also permits one discard. Recheck
[close eligibility](session.md#shutdown-and-retirement) after normal return.
Deferred work already belongs to the sink, so close can precede completion.
Late results cannot change terminal state or frozen statistics. See
[SessionLateCompletionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLateCompletionTest.kt).

## Capture accounting

Control counts the read at selection and any immediate handback failure
after the hook. [Capture statistics](../docs/settings.md#monitor-capture)
measure input independently of encoding and delivery.

| Evidence before freeze | Fills | Stale | Failed |
| --- | --- | --- | --- |
| Successful fill | +1 with readback duration | +1 if already obsolete at selection | 0 |
| Failed read | 0 | 0 | +1 |
| `CutoffInert` | 0 | 0 | 0 |
| Immediate handback failure on a selected result | 0 | 0 | +1 unless the read already failed |

Immediate failures include a returned `InputFailure`, a caught `Exception`
or a provisional report paired with an immediate return. A failed discard
after `CutoffInert` adds one failed drop. A stale fill followed by a failed
discard adds two reasons to `inputDropReasonCount`.

Coalescing, pacing deferral, `Busy`, borrow or construction failure,
discard before installation and definite dispatch rejection add no samples
or drops. Deferred outcomes add no drops. Neither do duplicate reports
before a `Deferred` return or reports after the slot clears.

[CaptureStatsAccumulator](../src/main/kotlin/io/screenstream/capture/internal/session/frame/CaptureStatsAccumulator.kt)
updates the mean in nanoseconds using `mean + (sample - mean) / count`
in `Double`. Keep the old mean for a negative or nonfinite result. Zero
counts. The mean is absent until the first fill and freezes when the fill
count saturates.
Counts and the sum of drop reasons saturate at `Long.MAX_VALUE`.

### Publishing `stats`

`publishStatsIfDue` samples elapsed time before checking settled `Active`
admission. The code therefore allows a clock `Exception` to fail even a
paused run. During active production, a negative candidate sample or
deadline overflow also offers `InternalFailure`.

Changed snapshots need one second since creation or the last committed
ordinary sample. Recheck admission and generation, then commit the sample
and clear pending changes before assignment outside the gate. Suspension
leaves changes pending. There is no timer. Final publication bypasses
cadence and attempts frozen statistics before terminal state. Assignment
and independent collection have no spacing guarantee. See
[SessionStatsPublicationTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionStatsPublicationTest.kt).

## Verify a change

Use the [local checks](testing.md#local-checks) for
[SessionTerminalFrameAccountingTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTerminalFrameAccountingTest.kt).
In each case, let Capture return a 5 ms fill. Hold the Control turn that
would select it until you request stop. Then drain shutdown.

1. In `stopDiscardsTheReturnedFillWithoutCountingItAsStale`, request stop.
   Expect zero stale drops. One suggests closure was mistaken for obsolescence.
2. In `updateBeforeStopMakesTheReturnedFillStale`, accept `MaxFps(10)` before
   requesting stop. Expect one stale drop. Zero suggests selection ignored
   the accepted update while adoption was pending.

Both cases must discard the exact loan once, submit nothing and request
close once. Expect one fill, a 5 ms mean and zero failed drops. The test
uses a scripted clock on simulated API 30. It cannot establish device
timing or physical release.
