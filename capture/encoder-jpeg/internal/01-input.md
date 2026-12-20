# RGBA loans and shutdown

[Maintainer guide](README.md)

[JpegSession](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegSession.kt)
keeps one slot for an outstanding loan or a frame waiting for the worker. A second
buffer lets the engine read the next image while the worker uses the first. The
engine’s [loan](../../engine/docs/encoder-plugin.md#return-a-loan) and the time
JPEG needs the pixels end at different points.

## Prepare a layout

The engine serializes [preparations](../../engine/docs/encoder-plugin.md#prepare-and-lend-storage).
Under the state lock, revoke the old lender, clear its pending availability signal
and record the new preparation. The first request claims worker startup. If startup
fails, release that claim and reject the exact request. A later request can try again.

1. Between encodes, with no loan outstanding, the
   [worker](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegWorker.kt)
   releases incompatible bitmap storage. The session drops references to incompatible
   input buffers and pending or retained pixels. Compare both dimensions. Equal
   byte counts can describe different shapes.
2. Recheck admission and preparation identity after retirement. A concurrent
   cutoff may have claimed rejection. Reuse a compatible pair of direct buffers
   or allocate two outside the lock. Worker startup and direct allocation map
   `OutOfMemoryError` to `ResourceExhausted` and ordinary exceptions to `InternalFailure`.
3. Claim the report by clearing the matching pending preparation under the lock.
   Install the buffers and new preparation before calling `ready` outside it.
   A new preparation can arrive before that report returns. If admission closed,
   reject the claimed request instead. Never report again for a displaced request.

[JpegBitmapTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBitmapTest.kt)
holds retirement across cutoff. [JpegEncoderTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegEncoderTest.kt)
checks lender replacement, buffer shape and single attachment.

## Borrow and return

The lender verifies its exact preparation and open admission before touching the
slot. A revoked lender returns `Busy`. The engine
[borrows at most one buffer at a time](../../engine/docs/encoder-plugin.md#consume-a-frame-synchronously).
The live lender still guards against a second borrow during a loan. In that
case, or while a frame waits for the worker, it records demand and returns
`Busy` even if one buffer is free.

Reserve the loan and current continuity token together. Exclude the worker’s
retained buffer and clear the selected buffer before lending it. The engine gets
exclusive access to a writable direct range with position zero and limit and
capacity equal to the layout byte count. The
[range check](../src/main/kotlin/io/screenstream/capture/jpeg/internal/RgbaInput.kt)
also guards compressor input. See [RgbaInputTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/RgbaInputTest.kt).

1. Both hooks mark their own loan returned before freeing the slot. A duplicate
   returns `InputFailure(InternalFailure)` without touching a newer loan.
2. `discard` skips the pixels. `submit` accepts pending input only for the installed
   preparation, open admission, unchanged token and a live active revision. The
   submission can establish the active revision before its first notification.
3. Both ordinary returns give `Handback.Done` immediately, including a skipped
   submission. JPEG never owes a deferred completion. An accepted input still
   occupies the slot until taken or dropped. Signal `inputAvailable()` outside the
   lock once there is demand, an installed preparation, open admission and a free
   slot. Another borrow can race the signal.

Trace this through `pendingFrameAppliesBackpressureUntilWorkerTakesIt` in
[JpegEncoderTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegEncoderTest.kt).
The worker signals after taking pending input so the next read can overlap encoding.

## Reuse across capture changes

[FrameMetadata](../src/main/kotlin/io/screenstream/capture/jpeg/internal/FrameMetadata.kt)
pairs the loan’s continuity token with the original revision and read grant time.
On every pause clear the active revision. A continuity break also changes the token,
drops pending input and invalidates the cache. A later pause cannot undo that break.
An incompatible active plan independently triggers the same invalidation.

A rate-only change can preserve pixels. Require an active destination revision,
open admission, the same token and matching image settings and geometry through
`hasSameImageConfigurationAs`. Keep the worker’s buffer reserved even when its
pixels become unusable. The worker can still be reading it.
[JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt)
covers repeated pauses, pending input, same-size plan changes and
[retries after resumption](02-encoding.md#retry-after-a-pause).

## Cutoff and close

The engine can close admission before invoking
[cutoff](../../engine/docs/encoder-plugin.md#cut-off-and-close). Record an already
obsolete revision by invalidating its token before dropping revision state.
Close local admission once, clear the cache, wake waiters and release session
references. Reject a still-pending preparation outside the lock. `requestClose`
uses the same path, including factory cleanup after attachment.

Cutoff does not join either thread. Late loans and in-progress encodes keep their
own references. A late submit settles without scheduling work. The worker requests
cutoff on exit and releases the pool references and bitmap. An already selected
[JPEG remains borrowed](04-delivery.md#borrowed-frame-lifetime) independently.
[JpegEncoderTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegEncoderTest.kt)
exercises late submit and discard. [JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt)
holds a callback beyond worker exit.
