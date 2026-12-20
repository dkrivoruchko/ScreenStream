# Frame production and loan return

[Internal guide](README.md)

The session keeps at most one pending opportunity to read the latest source image. Further signals
coalesce. Only one frame can be in flight, from the decision to borrow through any deferred completion.

The sink lends the engine exclusive access to an RGBA buffer and owns the storage throughout.
The engine calls `submit` or `discard` to return the loan. This handback and any physical
reconfiguration must wait until Capture has finished using the buffer. Control can still adopt
settings or publish terminal state while a read is in progress.

## When a frame can start

[`SessionCoordinator`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt)
requires open admission, startup success and a settled `Active` publication. The accepted and adopted
revisions must agree. Capture must match the definitive plan and the sink must be ready for its exact
layout, even at unchanged dimensions. An obsolete operation can finish without authorizing new frames.
See [configuration and recovery](02-configuration.md) for how the session restores readiness.

Control announces the applied `CaptureRevision` to the sink before submitting frames. The sink can
receive several `Paused` notifications before the next `Active`. On each adoption, Control compares
image settings (`hasSameImageSettingsAs`) and `frameRate` independently with the previous adoption,
even if that request never became active. Geometry changes, suspension or lost readiness can break
image continuity alone. A plain pause sets neither flag.

After publishing a paused state for an adoption, Control sends the corresponding notification if
ordinary work can continue, even if another update arrived during publication. Once admission closes,
Control selects no new input notifications. A call it already selected can still enter.

## Pacing and backpressure

A grant gives Control a provisional timestamp for a fresh read. Only installing the read commits
that timestamp to the pacing history. Control can check the rate before asking the sink for storage
without delaying a retry if the sink is busy.

1. Under the session gate, `startFreshProduction` looks for a source opportunity, no tracked frame,
   a free sink slot and a ready plan. Only then does it sample elapsed realtime outside the gate.
   It rechecks admission, readiness and availability under the gate before calculating a grant.
2. If the read is too early, Control schedules a wake. Otherwise a valid grant lets Control reserve
   the slot and call the lender outside the gate. If the lender returns `Busy`, the ready preparation's
   `inputAvailable()` can prompt another attempt. Other Control activity can also trigger a recheck.
   The engine never polls the lender. Both pacing deferral and `Busy` preserve the opportunity and
   pacing history.
3. On receiving a loan, Control rechecks readiness and validates the buffer against the layout.
   It binds the exact loan and frame record in a `CaptureReadBridge`. Before installing the read,
   Control rechecks admission, readiness, source availability and the grant's owner and generation.
   Installation consumes the opportunity and commits the original grant before dispatch. Even a
   rejected dispatch leaves that grant in the history.

### Calculating the next grant

[`PacingCalculator`](../src/main/kotlin/io/screenstream/capture/internal/session/frame/PacingCalculator.kt)
grants `Auto` and the first timed read immediately. `SamplingInterval` adds the interval to the last
grant. For `MaxFps`, divide one billion nanoseconds by `fps` into quotient `q` and remainder `r`.
Starting at phase zero, add `r` on each committed grant and reduce modulo `fps`. The next required
gap is `q + 1` nanoseconds if the phase wrapped (new phase below `r`), otherwise `q`. Carrying the
remainder ensures that `fps` consecutive required gaps total exactly one second.

A late grant advances one phase and starts the next gap at its actual time. There is no catch-up.
Only adopting a different rate resets history. Image changes, equal adoptions and retries preserve it.
Control offers `InternalFailure` before borrowing if the clock throws an `Exception`, a sample is
negative, time regresses under a timed policy, the phase or gap is inconsistent, or the deadline
overflows.

### Scheduling a pacing wake

[`FrameProduction`](../src/main/kotlin/io/screenstream/capture/internal/session/frame/FrameProduction.kt)
keeps one pending wake. Only an earlier deadline replaces it. Read installation, reconfiguration
or terminal freeze clears it. Control rounds the nonnegative remaining delay up to whole milliseconds.
[Elapsed realtime](https://developer.android.com/reference/kotlin/android/os/SystemClock) includes deep
sleep. The [Handler](https://developer.android.com/reference/android/os/Handler) uses uptime, so deep
sleep delays the wake. Early or late, the callback only asks Control to recheck eligibility if the
revision is still current and admission remains open.

Control tracks the reservation to post separately from the wake itself. Scheduling fails if the
clock or `postDelayed` throws an `Exception`, the delay overflows or `postDelayed` returns `false`.
Control clears the wake and offers `InternalFailure` only if both identities still match. This
protects a replacement wake. A pending update alone leaves both identities intact.
[SessionFramePacingTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFramePacingTest.kt)
controls both clock samples and wake entry.

## Returning the loan

If the loan is malformed or the plan changes before installation, Control discards directly without
advancing cadence. An eligible discard failure takes priority over a construction failure. After
installation, [`CaptureLink`](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt)
permits one handback attempt on the matching return or definite rejection before entry.

### Dispatch rejection and retirement cutoff

A posting `Exception` proves rejection only if [Capture](05-capture.md) revokes that exact command
before entry. A queued read can still return after an escaping `Error`. While admission is open,
Control offers `InternalFailure` for definite Open, Apply or Read rejection even for obsolete work.
It preserves the cause or supplies an operation-specific `IllegalStateException`. Control acknowledges
Read rejection after attempting discard, even if discard throws an `Exception`. An identity mismatch
withholds acknowledgment. Rejection never restores the consumed opportunity.

An accepted read reaching the retirement cutoff returns `CutoffInert` once through its own port,
without acquisition, readback or changes to buffer bytes, position or limit. The receiver can discard
the loan once. Capture rejects new reads after cutoff.
[CaptureOwnerReadDispatchTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerReadDispatchTest.kt)
checks the difference between rejection and an accepted read that returns unused.

### Choosing submit or discard

Under the session gate, [`selectReturnedReadLocked`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt)
matches the returned bridge, frame record and loan. If they disagree, Control quarantines the
evidence through terminal freeze, preventing handback and close.

**A successful fill can still require discard.** Control reserves `submit` only for a current fill
while production is allowed. It discards all other matched results. Accepting a changed request
immediately blocks new submission reservations for the old revision. A
[resize](02-configuration.md#geometry-authority) has that effect when Control adopts it.
If admission has closed at selection, Control discards even a current fill without
[counting it as stale](#capture-accounting).
[SessionReadCurrentnessTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionReadCurrentnessTest.kt)
checks both request changes and resize adoption.

Control calls `submit` outside the gate. A reserved call can still enter after admission closes
or the revision changes. The submission keeps the applied revision's immutable `outputInfo`
and the `readGrantTimeNs` sampled before borrowing.
The [sink checks the revision's live status](../docs/encoder-plugin.md#return-a-loan) when reserving work.

If the configuration number no longer matches both accepted and adopted revisions, status stays
`Obsolete` even after stop. While admission is open, only the exact revision object with production
still permitted is `Active`. Preparing the same configuration again replaces that object. The old
object is then `Obsolete`, but both report `Closed` when admission closes with that configuration
still current.

A local read failure can restore the opportunity only if Capture confirms availability for the
same installed plan and source while admission remains open. Whether the read could have consumed
an image is a separate question. A new opportunity survives a local failure. Owner invalidation
or source replacement clears it.

## Deferred completion and shutdown

The sink regains access to the buffer when `submit` or `discard` begins.
[`SinkFrameSlot`](../src/main/kotlin/io/screenstream/capture/internal/session/SinkFrameSlot.kt)
holds the loan separately from the submission the sink can retain. Only a matching normal return
clears the engine's loan, even on `InputFailure` or `Handback.Deferred`. The sink decides when it
can lend the storage again.

For deferred work, ordinary borrowing and physical reconfiguration wait until Control consumes
the exact completion. Parameter adoption can proceed meanwhile.
[SessionFrameBackpressureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFrameBackpressureTest.kt)
checks that deferred work blocks both new loans and target replacement.

An early report counts only after `submit` returns `Deferred`. A report paired with an immediate
return can fail the run even for obsolete work. Duplicate or foreign reports can also fail the run.
If `submit` throws, Control ignores all provisional reports.

### Which failures can end the run

After handback, Control rechecks eligibility because the call itself can trigger an update.
An `InputFailure` from borrowing, handback or deferred processing can end the run with its reported
problem and cause only for current work. A lender exception follows this rule as `InternalFailure`.
An obsolete frame can still invalidate its own preparation through
`completeAndInvalidateReadiness()`. If the active plan loses readiness, Control pauses production,
suppresses pacing and publishes `Reconfiguring`. Borrowing requires fresh preparation. An obsolete
revision can also report session-wide failure.

A `submit` or `discard` exception leaves the loan unresolved and prevents close. While admission is
open, Control can offer `InternalFailure` with the original exception even for obsolete work.
A local read failure can end the run only for current work. Owner invalidation can end the run
across revisions. An eligible read failure or selected Read rejection takes priority over a handback
failure.

### Outstanding work at shutdown

During [terminal claim](01-session.md#claim-and-publication), Control processes matching returned reads
before freezing the outcome and statistics. An outstanding read keeps its loan. A matching late
return triggers one discard attempt on the reporting thread without waking Control. A definite late
rejection also permits one discard. Neither changes terminal state or frozen statistics.
[SessionLateCompletionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLateCompletionTest.kt)
checks the exact late discard and the stability of both published values.

A deferred submission has already returned the loan. The engine can call `requestClose()` before
the completion report arrives. The sink remains responsible for settling the work.

## Capture accounting

Control accounts for each read when it selects the result for handback. Whether the sink later
processes or delivers the pixels has no bearing on the readback measurement.

| Evidence selected before freeze | Change to statistics |
| --- | --- |
| Successful fill | Count the frame and readback duration even if handback fails. Add one stale drop if obsolete at selection. |
| Failed read | Add one failed drop even if discard also fails. |
| `CutoffInert` | The cutoff itself adds nothing. |
| Immediate handback failure | Add one failed drop unless the read already did. |

Immediate handback failures include a returned `InputFailure`, a caught `Exception` or an early
completion report already recorded when Control processes an immediate return. A report that
arrives after Control clears the slot can fail the run without adding a drop. A stale fill
followed by a failed discard adds both reasons to `inputDropReasonCount`.

Coalescing, deferral, `Busy`, borrowing or construction failure, discard before installation, definite
dispatch rejection and deferred outcomes add no samples or drops. Even duplicate reports before a
`Deferred` return add no drop.

[SessionTerminalFrameAccountingTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTerminalFrameAccountingTest.kt)
checks that a superseded fill counts as stale and that stopping alone leaves the stale count unchanged.

`CaptureStatsAccumulator` updates the nanosecond mean with `mean + (sample - mean) / count` in
`Double`, keeping the old mean if the result is negative or nonfinite. Zero is a measurement.
The mean is absent until the first fill and freezes when the count saturates. All counts and the
sum of drop reasons saturate at `Long.MAX_VALUE`.

### Publishing statistics

`publishStatsIfDue` samples elapsed time before checking settled `Active` admission. Changed snapshots
need one second since creation or the last committed sample. A clock exception, negative candidate
sample or deadline overflow offers `InternalFailure`. Control rechecks admission and generation,
then commits the sample and clears pending changes before unlocked assignment. Suspension leaves
changes pending. There is no statistics timer. Final publication bypasses cadence and attempts frozen
statistics before terminal state. Assignment and independent collection have no spacing guarantee.
