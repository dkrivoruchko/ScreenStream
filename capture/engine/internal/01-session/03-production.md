# Frame production, pacing, and statistics

[Architecture](../../docs/architecture.md#capture-and-rgba-readback) explains the frame path and bounded-work design. Usage defines [frame timing](../../docs/usage.md#frame-timing) and [statistics](../../docs/usage.md#statistics). [Session](01-session.md) covers lifecycle and topology admission, and [Coordination](02-coordination.md) covers exact correlation and publication.

## Contents

- [Responsibilities and materialized work](#responsibilities-and-materialized-work)
- [Read bridge and production progression](#read-bridge-and-production-progression)
- [Pacing calculations](#pacing-calculations)
- [Wake scheduling](#wake-scheduling)
- [Input coordination](#input-coordination)
- [Capture accounting](#capture-accounting)
- [Statistics publication](#statistics-publication)
- [Implementation and verification](#implementation-and-verification)

## Responsibilities and materialized work

`SessionProduction` owns one materialized fresh production, its source cadence, pacing wake, and capture statistics. Its candidates retain their owner, generation, and relevant production record and read bridge identities. Coordinator revalidates them against current Lifecycle and Topology before commitment.

Capture owns physical source candidates and GPU reads. Its Link records one coalesced source opportunity. The production bound starts with the Encoding Link's acquisition reservation and spans read construction, the installed Capture Read, and exact handback or transferred-input completion. A normal `Transferred` return frees the Engine-held loan slot while the production stays bound to its matching completion report. The plugin owns the carrier and transferred work through physical settlement. Clearing a semantic production record supplies no physical settlement evidence.

## Read bridge and production progression

Coordinator follows this sequence for fresh work:

1. Obtain a current Topology readiness candidate and sample elapsed realtime outside the gates. Recheck production admission, source opportunity, the one-production bound, and the Encoding Link slot. Evaluate fresh pacing with that sample before borrowing. A deferral retains the source opportunity and arms the pacing wake, and invalid evidence offers `InternalFailure`; neither borrows input.
2. Allocate one `SessionProductionRecord` containing the exact owner and applied capture revision. Install its Encoding Link request and call `tryBorrow()`. A returned loan gives Engine the exact `EncodingInput` to use. `Busy` leaves the source opportunity and cadence intact. A matching prepared-layout `inputAvailable()` signal can prompt another turn. Wakes coalesce and newer source images can supersede older ones while input is busy. Engine keeps no frame backlog or Busy polling timer.
3. Revalidate the acquisition and currentness. Validate the loan's writable RGBA buffer against the current layout and construct a `SessionReadBridge` with that record and loan. The bridge passes the loan's fixed buffer reference to Capture when the read is dispatched.
4. Re-evaluate the fresh grant with the same sample. Only a still-current grant installs the bridge in the Capture Link and commits the fresh cadence before dispatching Read. A stale or invalid uncommitted grant discards its uninstalled input and advances no cadence.
5. Correlate the real Capture return. Reserve submission of a current, admitted filled input or discard the exact loan. Capture return alone supplies no reuse evidence. Submission carries the applied descriptor and the original grant's elapsed-realtime timestamp. Admission can change before the unlocked submission enters. The plugin checks live revision status when reserving its own work.
6. On normal handback, release the Engine-held loan slot. If input transfers, retain the production until the matching completion fact is consumed or terminal claim freezes production. An early completion report becomes eligible for consumption only after the exact `submit()` returns `Transferred`. See [Session failure policy](01-session.md#stale-results-and-owner-health) for incompatible reports, layout invalidation, and failure scope.

Installing a Read consumes the Link's source-opportunity bit. A matching failed Read return restores it when Capture reports the source unconsumed, ordinary admission is open, and the installed plan and source identities still match. A successful Apply that replaces the source identity clears the old opportunity. Definite pre-entry rejection permits discard of the exact loan and leaves the committed fresh cadence in place. Definite pre-entry dispatch rejection does not restore the source opportunity consumed at installation.

The bridge has a single settlement decision. Before Capture request installation, Coordinator may directly discard the exact unentered loan. After installation, only a matching real return or definite pre-entry submission rejection permits settlement. A normal return is recorded once and claimed once. Terminal freeze can detach an unresolved bridge; its exact late return or exact late rejection can then claim detached settlement once. Acceptance, timeout, cancellation, reference loss, and terminal state are not substitute proofs.

The [capture accounting table](#capture-accounting) defines the samples, drops and settlement decision for each returned read outcome.

An entered Capture Read or handback that never returns keeps its exact loan obligation and resource dependencies. A normally transferred input with no completion report keeps its plugin ownership and can occupy Engine production until terminal freeze. Elapsed time supplies no settlement or successor.

## Pacing calculations

`PacingCalculator` uses elapsed-realtime nanoseconds. It computes provisional decisions without mutating histories. A fresh-read grant advances fresh history only when the matching read is installed; the plugin owns any independent output cadence.

Engine capture has its own history:

| Policy | Fresh-capture eligibility |
| --- | --- |
| `Auto` | Immediate for a nonnegative time sample. |
| `SamplingInterval` | First available fresh grant is immediate; later grants require the configured interval since the previous fresh grant. |
| `MaxFps` | Uses its own rational cadence history; a too-early read retains the opportunity. |

For a sampling interval `I`, later fresh eligibility is the checked sum `lastFreshGrantNanos + I`. A negative current sample, a retained prior time outside `0..now`, or deadline-addition overflow yields invalid evidence. No cadence is advanced for deferral.

### Rational MaxFps cadence

For valid `fps`, let `N = 1,000,000,000`, `q = N / fps`, and `r = N % fps`. Each history retains `(lastGrantNanos, phase, requiredGapNanos)`, with `phase` in `0 until fps`. A new history starts with phase 0 and no previous deadline.

On each eligible grant:

```text
sum = phase + r
carry = 1 if sum >= fps, otherwise 0
nextPhase = sum - carry * fps
nextRequiredGapNanos = q + carry
```

The committed history uses the actual grant's sampled time, `nextPhase`, and `nextRequiredGapNanos`. For an existing history, validate nonnegative ordered time and require the stored gap to equal `q + 1` when `r != 0 && phase < r`, otherwise `q`. Eligibility is the checked sum of last grant and stored gap. A malformed phase/gap or overflow is invalid evidence, not a request to reset history.

At 3 fps, successive required gaps are `333,333,333`, `333,333,333`, and `333,333,334` ns. A grant delayed by deep sleep advances one phase at its actual time. Missed phases produce no catch-up burst. A plugin can enforce independent downstream timing.

### History changes

When Control adopts parameters with a different `frameRate`, it resets `lastFreshGrantNanos`, the capture cadence history, and the logical pacing wake. Admitting an equal retry does not reset the histories. Reconfiguration suppresses an obsolete wake and later recomputes eligibility from the retained or reset history as appropriate.

Invalid pacing evidence is offered as `InternalFailure`. These formulas schedule eligibility for a fresh read. Accepted work still has [ordinary progress limits](02-coordination.md#progress-limits).

## Wake scheduling

Production retains at most one pacing wake with a target time and configuration revision. Coordinator owns one stable Control runnable and separately records its posted identity.

- A pacing wake is replaced only by a strictly earlier target. Coordinator removes the previous Handler callback and posts the new logical identity outside session gates. A fresh-read commit clears its logical pacing wake.
- Entry clears the posted identity, settles only a matching logical wake, and requests Control only if admission and revision still permit it. Obsolete identity cannot authorize current work.
- A current scheduling failure clears that exact wake and offers `InternalFailure`. An obsolete scheduling result cannot clear a successor wake or fail it. Scheduling-failure settlement checks that the exact wake still matches both the logical and posted identities. A newer pending revision alone leaves those identities in place, so the scheduling failure can still offer `InternalFailure` through terminal arbitration.

Posting computes `max(0, targetNanos - sampledNowNanos)` with checked subtraction and posts its ceiling in whole milliseconds on the Control Handler, whose uptime base excludes deep sleep. Entry can therefore come after the elapsed target or, through millisecond rounding, slightly before it. Other Control activity can recheck eligibility before entry. Clock calls, callback removal, and posting occur outside session gates. Entry requests a Control turn. That turn recomputes eligibility and re-arms the wake if pacing still defers a current source opportunity.

## Input coordination

The [encoder plugin contract](../../docs/encoder-plugin.md) defines the preparation events, revision, loan, and settlement seen by the plugin. A newly resolved definitive plan must establish readiness for its exact layout object even at equal dimensions.

Control installs the exact applied `CaptureRevision` when production readiness and Active settlement permit it. It sends `CaptureInputChange.Active` or `CaptureInputChange.Paused` outside the session gates after any reserved State publication settles. The revision can become current before the first pixel is submitted. `Paused` can repeat before the next `Active`.

On each parameter adoption, the image-continuity flag compares `sourceRegion`, `crop`, `outputSize`, `rotation`, `mirror`, and `colorMode` against the previous adopted request. The rate flag independently compares `frameRate`. An adopted request can set either flag, both flags, or neither, and can be superseded before becoming Active. Geometry changes, suspension, and input readiness invalidation can signal image continuity loss alone. A plain pause signals neither change.

`CaptureRevision.status` first checks whether pending and desired revision numbers still match the represented revision. A mismatch yields `Obsolete`, including after stop. A matching revision yields `Closed` when ordinary admission is closed. With admission open, `Active` requires the exact active object and continued permission to produce for that revision. Otherwise, it yields `Obsolete`. The plugin can sample status when reserving work. Status and input notifications supply no entry or release evidence.

## Capture accounting

Selecting a physical result, incorporating a measurement, accepting a frame and assigning statistics are distinct.
After an eligible read has been selected for consumption, a racing terminal contender can close admission without
removing its mechanical sample. Check revision, plan and record obsolescence separately.

| Consumed evidence | Accounting and continuation |
| --- | --- |
| Filled Capture read | Count the captured fill and add its successful readback duration. Current admitted input may be submitted. Obsolete input adds a stale-work drop and is discarded. Terminal admission closure alone discards otherwise-current input without a stale drop. |
| Failed Capture read | Add a production-failure drop and discard the exact input. Currentness and owner-invalidating scope determine the run-outcome consequence. |
| Cutoff-inert Capture read | Discard and clear the production. The cutoff alone adds no readback sample or drop. |
| Immediate handback failure while consuming a selected read | A stale fill followed by a failed discard can contribute both a stale-input drop and a failed-input drop. A failed Read followed by a failed discard contributes one failed-input drop. Add one failed-input drop if the Read itself did not already add one. A completion report paired with an immediate `submit()` return or a contained `submit()` exception counts as an immediate handback failure. The [session failure policy](01-session.md#stale-results-and-owner-health) defines when that failure can affect the run. |

Source coalescing, pacing deferral, `Busy`, acquisition or bridge failure, discard before installation, and definite pre-entry Read dispatch rejection produce no readback sample or drop. Any failure follows its applicable session failure boundary. A matching transferred-input result can affect readiness or run outcome without adding a capture sample or drop. The earlier selected Read determines the capture measurement.

`SessionStatsAccumulator` accumulates the readback mean in binary64 using `currentMean + (sample - currentMean) / newSampleCount`. It keeps the candidate when finite and nonnegative and retains the prior mean otherwise. The stored nanosecond mean is converted to a duration when exposed. The sample count and drop counters saturate at `Long.MAX_VALUE`. A saturated sample count freezes the mean. `inputDropReasonCount` is the saturating sum of `staleInputDropCount` and `failedInputDropCount`. The duration is unavailable before the first successful readback. A plugin owns its downstream measurements.

The [terminal claim sequence](01-session.md#terminal-contenders-priority-and-claim) defines which returned facts
terminal handling can select. The snapshot covers evidence incorporated before freeze. After terminal commit,
Production ignores accounting updates and releases its semantic production and wake references.
Outstanding loans remain with their exact owners and bridges for late settlement.

## Statistics publication

The dirty flag tracks changes to exposed statistics. A successful readback can change the exposed capture count even if the mean remains the same. Stats candidates retain an exact statistics generation and are revalidated before commitment.

Ordinary publication is activity-driven. When Control reaches the Stats stage, it samples elapsed realtime before checking settled Active admission. A clock exception offers `InternalFailure`. Candidate preparation requires a nonnegative sample, changed statistics, and at least one second since the previous committed ordinary snapshot's sample, initially the session-creation sample. Invalid time evidence or checked deadline overflow during candidate preparation also offers `InternalFailure`. The checked deadline is `lastStatsPublicationNanos + 1,000,000,000`. Committing a still-current candidate clears the dirty flag, records that sample as the new publication time, and reserves its complete snapshot before unlocked Flow assignment.

Physical assignment and collector observation can occur later and have no minimum-spacing promise. There is no Stats-only wake, periodic heartbeat, or catch-up. Ineligible or suspended turns leave changes pending. Terminal publication bypasses cadence and assigns frozen final Stats before terminal State through the [publication protocol](02-coordination.md#terminal-publication).

## Implementation and verification

- [SessionProduction](../../src/main/kotlin/io/screenstream/capture/internal/session/production/SessionProduction.kt),
  [SessionReadBridge](../../src/main/kotlin/io/screenstream/capture/internal/session/production/SessionReadBridge.kt)
  and [SessionCoordinator](../../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt)
  implement bounded production, exact settlement and accounting publication.
- [SessionStatsAccumulator](../../src/main/kotlin/io/screenstream/capture/internal/session/production/SessionStatsAccumulator.kt) owns the capture counters and readback mean.
- [Pacing tests](../../src/test/kotlin/io/screenstream/capture/internal/session/production/PacingCalculatorTimingTest.kt)
  and [production tests](../../src/test/kotlin/io/screenstream/capture/internal/session/production/SessionProductionStateTest.kt)
  exercise timing and identity. [Prefreeze accounting tests](../../src/test/kotlin/io/screenstream/capture/ScreenCaptureSessionPrefreezeAccountingTest.kt)
  distinguish selected results from draining. See `SES-05`, `SES-06`, `INP-01`, `SES-07` and `TERM-01` in the
  [verification catalogue](../03-testing/02-verification-contracts.md#topology-production-and-plugin-input).
- [Frame outcomes](../../src/test/kotlin/io/screenstream/capture/ScreenCaptureSessionFrameOutcomeIntegrationTest.kt), [resize currentness](../../src/test/kotlin/io/screenstream/capture/ScreenCaptureSessionResizeCurrentnessTest.kt), and [Encoding Link correlation](../../src/test/kotlin/io/screenstream/capture/internal/session/SessionEncodingLinkCorrelationTest.kt) exercise Busy, readiness invalidation and layout replacement, and exact transferred-input evidence.
