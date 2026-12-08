# Frame production, pacing, and statistics

This page owns the JPEG handback, output commit, cache, pacing, and statistics. [JPEG architecture](../../docs/architecture.md#android-capture-and-jpeg-pipeline)
shows the composed path. The [Engine production guide](../../../engine/internal/01-session/03-production.md)
owns capture admission, read settlement, and capture statistics.

## Contents

- [Responsibilities and materialized work](#responsibilities-and-materialized-work)
- [Read bridge and production progression](#read-bridge-and-production-progression)
- [Pacing calculations](#pacing-calculations)
- [Wake scheduling](#wake-scheduling)
- [Output identity and cache compatibility](#output-identity-and-cache-compatibility)
- [Accounting before terminal freeze](#accounting-before-terminal-freeze)
- [Statistics calculation and publication](#statistics-calculation-and-publication)
- [Implementation and verification](#implementation-and-verification)

## Responsibilities and materialized work

[Encoding](../02-output/01-encoding.md) owns the carrier, codec reservation, and byte assembly. `JpegOutput`
owns current JPEG settings, the pending commit, cache, output cadence and identity, and local statistics.
JPEG uses Android elapsed realtime, including deep sleep, for codec duration, output pacing, commit timestamps,
and statistics sampling. JPEG samples it independently of capture pacing. An unpublished JPEG continues to occupy
the one Engine production while its commit is deferred. An immutable commit can be cached and offered for
[delivery](../02-output/03-delivery.md) through a separate handoff.

## Read bridge and production progression

Engine uses the [read bridge](../../../engine/internal/01-session/03-production.md#read-bridge-and-production-progression)
to correlate the exact loan and decide whether to submit or discard it. At filled-input submission, JPEG
snapshots its options. It uses that quality for compression and carries the same options and applied capture
revision into output processing. The shared handback signature supplies Engine's capture-grant timestamp.
JPEG timestamps the frame with its later commit sample.

Ordinary discard and definite codec submission rejection return an immediate result without a deferred
callback. A returned failure can leave unproved physical release. On normal return of `Transferred`, the
Engine-held loan ends and JPEG owns the remaining settlement. The codec releases its reservation after normal
task return and before reporting its result. That result can arrive before submit returns. JPEG processes it
once both the result and the transfer are known. Engine independently correlates the submit return and the
exact transferred completion in either order. See the [plugin handback contract](../../../engine/docs/encoder-plugin.md#lend-and-return-an-input-buffer).

JPEG reserves codec work using the exact loan and the codec retirement fence. At commit it checks the exact
notified capture revision, its live `Active` status, and the options identity. A successfully settled carrier can be
idle while JPEG holds its immutable payload for cadence. Commit or discard settles the transferred production
outside the output gate. If commit reserved a callback handoff, JPEG reports the transferred settlement before
dispatching that handoff. Engine releases ordinary production when it consumes the matching completion. It
receives the settlement and readiness or failure evidence, while the payload stays in JPEG. A retained loan or
nonreturning codec operation requires exact settlement before ordinary successor work can proceed.

## Pacing calculations

`Auto` and `SamplingInterval` make a fresh commit immediately eligible at a nonnegative time sample.
`MaxFps` uses the [rational cadence calculation](../../../engine/internal/01-session/03-production.md#rational-maxfps-cadence)
with its own history. Only a successful JPEG commit advances the phase, once at its actual time, without
catch-up. A paused input notification with `frameRateChanged` resets the history even if the adopted rate
never becomes active. An `Active` notification also resets the history if its applied rate differs from the
last notified active rate. An equal capture retry, an image-only change, or a JPEG options change preserves
the history. Cached-first delivery reuses a commit and leaves both pacing histories intact.

## Wake scheduling

JPEG schedules at most one wake for the exact pending commit, independently of Engine's capture wake. It
recomputes eligibility on entry and can rearm an early wake for the same payload. A wake needs no new source
image, input result, or delivery activity to run. Discard cancels the exact wake and settles the transferred
input outside the output gate. A superseded wake that was already dequeued checks pending identity before
touching the slot. Invalid time or cadence evidence, a scheduling exception, or sequence exhaustion clears
the exact pending commit and reports `InternalFailure` through transferred settlement.

## Output identity and cache compatibility

`EncodedFrameRecord` pairs one complete immutable payload with a positive session-local sequence, a
nonnegative elapsed-realtime commit timestamp, its immutable `CaptureOutputInfo`, and its JPEG options. Only
a successful fresh commit consumes the proposed sequence and updates cadence, cache, and commit statistics.
The sequence starts at 1 and exhaustion at `Long.MAX_VALUE` prevents another commit. Different commits can
share a timestamp.

| Path | Bytes and metadata | Production effect |
| --- | --- | --- |
| Fresh output | Newly encoded payload and its applied output information and quality. | Takes the next sequence and commit timestamp and becomes the latest frame. |
| Cached-first delivery | Exact existing committed frame, including its original sequence, timestamp, capture metadata, and quality. | Reuses that commit for a newly eligible registration. |

An accepted unequal options update installs a fresh identity and clears the cache, including when restoring an
earlier value. It discards any pending commit, cancels its wake, and reports settlement outside the gate.
An already-reserved codec attempt still supplies its own physical settlement. Its old options identity excludes
its payload from fresh commit.

Replay requires the exact notified capture revision to report a live `Active` status when JPEG reserves the
offer. Engine owns [revision readiness and continuity](../../../engine/docs/encoder-plugin.md#observe-capture-revisions).
JPEG compares current options, `sourceRegion`, `crop`, `outputSize`, `rotation`, `mirror`, and `colorMode`
by value, plus capture geometry, applied source rectangle, and final image size. Image settings still matter if
two requests yield the same output rectangle and shape. The comparison excludes `frameRate`. A rate-only
change can retain the original frame through convergence. A subsequent `Active` notification can offer it
before more pixels arrive. That offer preserves its older `outputInfo`, and the next fresh commit uses its
own current applied descriptor. [Usage](../../docs/usage.md#read-frame-identity-and-output-information)
describes how callers interpret the frame's metadata.

A pause with `imageContinuityLost` clears the cache. Engine uses this signal for image-incompatible adoptions,
Metrics or resize changes that reconfigure a previously effective plan, suspension, and target invalidation.
A Native readiness invalidation also clears the cache immediately in JPEG. While ordinary admission remains
open, Engine invalidates input readiness and reconciles Framework preparation for subsequent frames.
Cutoff clears the cache. An admitted handoff retains its exact frame independently of the cache.

## Accounting before terminal freeze

JPEG separately accounts for codec results, fresh commits, and delivery. A deferred success can contribute its
codec sample before its output is eligible.

| Consumed evidence | Accounting and continuation |
| --- | --- |
| Successful codec result | Add encode count, duration, and byte-size samples before the commit decision. |
| Discarded pending success | Keep its successful codec sample. Add a stale-work drop for an obsolete capture revision or changed options identity. Admission closure alone adds zero. |
| Framework `CompressionRejected` | Add one production-failure drop, report settled input, and keep the backend available. |
| Native `TargetReadinessInvalidated` | Add one production-failure drop and clear the cache. Report readiness invalidation even when the capture revision or settings are obsolete. While admission is open, Engine checks readiness again before borrowing. |
| Encoding `Failed` | Add one production-failure drop and report the scoped input failure. Engine can accept it into terminal selection when its production remains current and admitted. |
| Encoding `SuppressedByCutoff` | If received before freeze, the defensive handler adds one stale-work drop and reports settled input without an encode sample. Normal session cutoff freezes JPEG accounting before codec retirement can produce this result. |
| Fresh output commit | Increment committed count and update its first and latest commit times. Delivery is independent of this count. |
| Prior handoff occupies the slot | Add one delivery-busy drop for an eligible fresh or cached-first offer. |
| Callback `Exception` accepted before freeze | Add one callback-failure drop and attempt a diagnostic. |

Pre-transfer failures and unused input contribute zero JPEG codec samples and production drops. Engine owns
their [capture accounting](../../../engine/internal/01-session/03-production.md#capture-accounting). Failures
in the output commit attempt after a successful encode preserve that encode sample and follow transferred
failure handling without adding a codec failure drop. An absent consumer or an empty first eligible cache
check adds zero delivery drops. Definite delivery submission rejection follows session failure handling and
adds zero delivery drops.

At [cutoff](../02-output/03-delivery.md#terminal-cutoff-and-physical-retirement), JPEG freezes the accepted
local evidence. Outstanding work settles independently. The separate Engine and JPEG freeze points can
select different evidence in a terminal race.

## Statistics calculation and publication

`JpegStatsAccumulator` retains independent successful-encode and fresh-commit counts. Successful encodes update encoding duration, encoded size, last encoded size, and encoded count. Output commits update committed count and the first/latest output times. Delivery and production drop counters have separate membership as above.

For each mean, use the online calculation in binary64:

```text
candidateMean = currentMean + (sample - currentMean) / newSampleCount
```

Keep the candidate only when finite and nonnegative. Otherwise retain the prior mean. The duration mean
converts the stored nanosecond value to Kotlin `Duration`. The encoded-size mean is `floor(mean + 0.5)`,
capped at `Int.MAX_VALUE`. The means are zero until the first successful encode.

For at least two output commits with positive first-to-latest elapsed span:

```text
averageCommittedFps = (committedFrameCount - 1) * 1,000,000,000 / elapsedSpanNanos
```

Compute the ratio in binary64 and use `Double.MAX_VALUE` if the result is nonfinite. With fewer than
two commits or no positive span, report zero. The span includes quiet periods, suspension, and deep sleep
between committed outputs. The value stays unchanged until another commit.

Counters saturate at `Long.MAX_VALUE` and public drop totals use saturating addition. Saturated encode counts
freeze their associated means while allowing `lastEncodedByteCount` to change. Saturated commit counts freeze
the count and first and latest timestamps, so FPS freezes. Output sequence exhaustion still prevents another
fresh commit.

Ordinary sampling is activity-driven. The exact notified revision must still be `Active`, measurements must
have changed, and at least one elapsed second must have passed since attachment or the last sample. An options
update that discards a pending commit can trigger sampling. A negative or throwing clock sample or an
overflowing sample deadline offers session-wide `InternalFailure`. Sampling has no separate timer or catch-up.

One publisher on the shared JPEG workers drains the latest pending snapshot and assigns the Flow outside the
output gate. A newer snapshot can replace an unpublished one. Cutoff records the frozen snapshot synchronously
and requests publication through the same publisher. A rejected publisher submission leaves the snapshot
pending for a later publication request, and an ordinary assignment exception is contained. A final snapshot
can remain unpublished. Engine stop can complete while `jpeg.stats.value` still holds an earlier value.

## Implementation and verification

[JpegOutput](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/output/JpegOutput.kt),
[JpegPacing](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/output/JpegPacing.kt), and
[JpegStatsAccumulator](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/output/JpegStatsAccumulator.kt)
implement these boundaries. [Verification contracts](../03-testing/02-verification-contracts.md#ses-05)
map them to the [output](../../src/test/kotlin/io/screenstream/capture/jpeg/internal/output/JpegOutputContractTest.kt)
and [pacing](../../src/test/kotlin/io/screenstream/capture/jpeg/internal/output/JpegPacingContractTest.kt) tests.
