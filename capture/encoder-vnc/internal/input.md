# RGBA loans and image continuity

[Maintainer guide](README.md)

[CaptureSession](../src/main/kotlin/io/screenstream/capture/vnc/internal/CaptureSession.kt)
attaches once per run and has one slot for a loan or candidate frame.
An accepted submission ends the engine’s loan on return, yet the pixels occupy
the slot until the worker publishes them or the session drops them. A discard
or skipped submission frees the slot.

## Prepare a layout

The engine serializes [preparations](../../engine/docs/encoder-plugin.md#prepare-and-lend-storage).
Under [`gate`](README.md#what-the-lock-protects), revoke the old lender even for
an identical layout, clear its pending demand and record the new preparation.
The first admitted preparation starts the input worker.

1. Compare both dimensions. Equal byte counts can describe different shapes.
   A shape change invalidates continuity and clears free storage. Wait for old
   pixel readers before replacing storage. Waiting for loans here is defensive.
   The current engine prepares only when it holds no loan.
   [Socket writes](delivery.md#output-ownership) hold separate output blocks.
2. Check admission before allocating a direct RGBA buffer for a new layout
   outside the lock. Skip allocation if either dimension exceeds the RFB
   limit of 65,535.
3. Claim the report by clearing the matching pending preparation under the
   lock. If cutoff already claimed it, do nothing. If admission is still open
   and the size is supported, install the storage and lender before reporting
   readiness.
4. Call `ready` or `reject` exactly once outside the lock. Reject if admission
   was closed at the check. For an oversized layout, reject just that preparation
   with `ResourceExhausted`. A successor can arrive before `ready` returns.

The pool grows on demand to `maxParallelism + 2` buffers per run. Allow one
frame per encoding worker, the published image and one candidate. With no
viewers, trim spare buffers to leave room for just the image and candidate.
Workers for departed viewers can still hold older frames.

## Lend and return a buffer

The engine [borrows at most one buffer at a time](../../engine/docs/encoder-plugin.md#consume-a-frame-synchronously).
Check the exact preparation and admission under `gate` before touching the slot.

| Condition | Result | Next action |
| --- | --- | --- |
| Lender replaced or admission closed | `Busy` | Record no demand. |
| Installed lender, admission open, candidate slot occupied or no free buffer | `Busy` | Record demand under the lock and wake the input worker. |
| Installed lender, admission open, slot and buffer free | `RgbaLoan` | Clear demand, reserve the slot and record the buffer and continuity token together. |

Reset the buffer’s position and limit with `clear()` before lending it.
This does not erase pixels. The engine gets exclusive access
to a writable direct buffer at position zero with limit and capacity equal
to the layout byte count. Leave its bytes, position and limit untouched.

The sink regains access when `submit` or `discard` begins. The engine’s
[loan ends](../../engine/docs/encoder-plugin.md#return-a-loan) when the hook
returns normally. VNC relies on the engine returning each loan once.

`discard` skips the pixels. Accept `submit` only for the installed preparation,
open admission, an unchanged token and a revision whose live status is `Active`.
Both hooks normally return `Handback.Done` immediately, even for a skipped
submission. An accepted frame keeps the slot during comparison.

The input worker can allocate another buffer if the pool has room. Once the
slot and a buffer are free, signal pending demand only for the installed
preparation with admission open. Clear demand under `gate` before calling
[`inputAvailable()`](../../engine/docs/encoder-plugin.md#lend-a-buffer-or-signal-backpressure)
outside it. A retry can record demand again before the call returns.
Other engine activity can also prompt a retry.

## Preserve image continuity

[ScreenFrame](../src/main/kotlin/io/screenstream/capture/vnc/internal/ScreenFrame.kt)
keeps the original revision, read grant time and loan token together.
Publication transfers the candidate’s initial reference to the current screen.
Comparison retains the baseline while reading it outside `gate`. Each encoding
worker reading the image retains its own reference. Only the last release
returns the buffer to its original run.

Clear the active revision on every pause. Preserve compatible pixels even
when the frame rate stays the same. A pause can outlast
[comparison](encoding.md#dirty-regions-and-rectangle-limits). Keep the result
with the candidate. A static screen may never supply a replacement.
Reactivation reschedules waiting viewers.

Continuity loss replaces the token, drops pending input and clears the published
image. A later pause cannot reverse that loss. An incompatible active plan
triggers the same invalidation. Uncommitted work based on the old image loses
validity. [Committed updates](delivery.md#commit-or-restore) still require
delivery or disconnection.

The engine currently announces `Active` before submission. The
[public contract](../../engine/docs/encoder-plugin.md#reuse-across-changes)
does not guarantee that order. An accepted submission can defensively
establish the active revision, including after continuity loss.

For reuse, require open admission, the same token and an active **destination**
revision with matching image settings and geometry. Compare with
`hasSameImageConfigurationAs`, which ignores frame rate.

## Cutoff and close

The engine can close admission before [cutoff](../../engine/docs/encoder-plugin.md#cut-off-and-close).
Cutoff revokes the lender, invalidates continuity and wakes waiters without
joining workers or waiting for loans. Reject any still-pending preparation
outside the lock. `requestClose()` uses the same path. Late returns settle
without accepting new pixels or disturbing a later run.

An input worker failure, including failed startup or allocation, cuts off
input for the run. Map `OutOfMemoryError` to `ResourceExhausted` and ordinary
exceptions to `InternalFailure`. Retain the failure because the engine can
ignore a superseded rejection and request another preparation. Reject that
request with the original failure. For an installed preparation, call
`reportLayoutFailure` outside `gate` instead of reporting readiness again.
[EncoderFailureTest](../src/test/kotlin/io/screenstream/capture/vnc/input/EncoderFailureTest.kt)
checks both reporting paths.

Engine cutoff leaves the run registered. The owner must still
[stop the run](../docs/usage.md#stop-capture) to collect outstanding writes
and allow a new attempt.

## Verify a change

Use the [local checks](testing.md#run-local-tests) to run
`busyDuringComparisonRearmsEvenBeforePreviousAvailabilityReturns` in
[CaptureSessionTest](../src/test/kotlin/io/screenstream/capture/vnc/input/CaptureSessionTest.kt).

1. The test blocks `ready`, submits the first image and gets `Busy` on the
   next borrow. Releasing the worker lets it publish the image and signal
   availability.
2. While the first `inputAvailable()` is blocked, the test submits the second
   image and gets `Busy` on another borrow. Clearing demand after the callback
   could lose the second signal and stall capture.
3. After release, expect another signal and a successful loan. The test discards
   that loan. An incremental request must return the second image.

`compatibleResumeReleasesParkedCandidateWithoutAnotherSubmission` pauses
before comparison starts. Check two cases the JVM tests do not isolate.

1. After a pause with `imageContinuityLost`, trace a valid submission on a
   fresh loan through `CaptureSession.acceptFrameLocked`. It sets the active
   revision even if the `Active` notification has yet to arrive.
2. If a compatible pause outlasts comparison, check that `CaptureSession.compare`
   keeps the candidate and its result. On resume, `ScreenFrame.compareOnce`
   must skip recomputation.
