# RGBA loans and image continuity

[Maintainer guide](README.md)

[JpegSession](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegSession.kt)
uses two direct buffers and one input slot. After an accepted submission,
`Handback.Done` ends the engine’s loan. The pending frame still occupies the
slot until the worker takes it or the session drops it. A discard or skipped
submission frees the slot.

## Prepare a layout

The engine serializes [preparations](../../engine/docs/encoder-plugin.md#prepare-and-lend-storage).
Each preparation revokes the previous lender and clears pending demand under
[`gate`](README.md#what-the-lock-protects), even for an identical layout.
Record the pending preparation. The first admitted one claims worker startup.

1. The [worker](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegWorker.kt)
   prepares layouts between encodes. The current engine prepares only
   with no outstanding loan, but the worker checks for one defensively.
2. Compare both dimensions. Equal byte counts can hide different row boundaries.
   Retire any incompatible bitmap, then recheck the pending preparation and
   admission under `gate`. Cutoff can already have claimed the rejection.
3. For unchanged dimensions, reuse the buffers and keep compatible pending
   pixels. Otherwise drop the old buffers, pending input and retained input.
   Allocate two replacement buffers outside `gate` if admission is open.
4. Recheck admission and the pending preparation under `gate`. Claim the report
   by clearing the matching pending preparation. Skip a displaced request.
   Reject if admission closed. Otherwise install the buffers and lender before
   reporting `ready`. Report `ready` or `reject` exactly once outside
   `gate`. A new preparation can arrive before the report returns.

[JpegBitmapTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBitmapTest.kt)
covers cutoff during retirement. [JpegEncoderTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegEncoderTest.kt)
checks single attachment, lender replacement and buffer shape.

## Lend and return a buffer

The engine [borrows at most one buffer at a time](../../engine/docs/encoder-plugin.md#consume-a-frame-synchronously).
Check the exact preparation and admission under `gate` before touching the slot.

| Condition | Result | Next action |
| --- | --- | --- |
| Lender replaced or admission closed | `Busy` | Record no demand. |
| Installed lender, admission open, loan outstanding or frame pending | `Busy`, even with a free buffer | Record demand under the lock. |
| Installed lender, admission open, slot free | `RgbaLoan` | Clear demand and reserve the slot and continuity token together. |

Before [signalling availability](../../engine/docs/encoder-plugin.md#lend-a-buffer-or-signal-backpressure),
check the installed preparation, open admission, demand and a free slot.
Clear demand under `gate` before calling `inputAvailable()` outside it.
A retry can record demand again before the call returns. Other engine activity
can also prompt a retry. When the worker takes pending input, it can signal
before encoding so the next read can overlap compression.

Exclude the worker’s retained buffer. Clear the writable direct buffer before
lending it. Position must be zero and limit and capacity must equal the layout
byte count. The [range check](../src/main/kotlin/io/screenstream/capture/jpeg/internal/RgbaInput.kt)
also guards compressor input. See [RgbaInputTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/RgbaInputTest.kt).

Leave the buffer untouched during engine access. The sink regains access when
`submit` or `discard` begins. The engine’s loan ends when the hook returns
normally. Mark the loan returned before freeing the slot. A duplicate returns
`InputFailure(InternalFailure)` without releasing a newer loan.

`discard` skips the pixels. Both hooks normally return
[`Handback.Done`](../../engine/docs/encoder-plugin.md#return-a-loan)
immediately, even for a skipped submission. JPEG owes no deferred completion.

## Preserve image continuity

Accept a submission only with open admission, the installed preparation,
the same continuity token and an active submitted revision. Keep the original
revision and read grant time in [FrameMetadata](../src/main/kotlin/io/screenstream/capture/jpeg/internal/FrameMetadata.kt)
with the loan’s token. The current engine announces `Active` first.
The [public contract](../../engine/docs/encoder-plugin.md#reuse-across-changes)
does not guarantee that order. When `lastOutputInfo` is null, a valid submission
can establish the active revision defensively, even after continuity loss.

Clear the active revision on every pause. If continuity holds, preserve
compatible pixels even when the frame rate stays the same. A static screen
may never supply a replacement.

For reuse, require open admission, the same token and an active **destination**
revision with matching image settings and geometry. Compare with
`hasSameImageConfigurationAs`, which ignores frame rate.

Continuity loss or an incompatible activation changes the token, drops
pending pixels and invalidates the cache. A later pause cannot undo that
loss. Keep the retained buffer reserved while the worker may still be
reading it, even if its pixels are unusable.
[JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt)
covers repeated pauses, pending pixels, same-size plan changes and
[retries after resumption](encoding.md#retry-after-a-pause).

## Cutoff and close

Admission can close before [cutoff](../../engine/docs/encoder-plugin.md#cut-off-and-close).
If the last revision is obsolete, invalidate the token before dropping that
revision so late encodes retain the correct [stale count](delivery.md#account-for-work).
Close local admission once, clear the cache, wake waiters and release session
references. Reject any still-pending preparation outside the lock.
`requestClose()` uses the same path, including factory cleanup after attachment.

Worker startup or direct buffer allocation failure rejects that preparation.
Map `OutOfMemoryError` to `ResourceExhausted` and ordinary exceptions to
`InternalFailure`. Release the startup claim if startup failed. The session
can accept a later preparation if admission stays open. The engine can
[end the run](../../engine/docs/encoder-plugin.md#report-failures-and-diagnostics)
on rejection. A [failure escaping the worker loop](encoding.md#handle-failures)
ends input. On exit the worker requests cutoff and releases pool references
and the bitmap.

Cutoff does not wait for loans or join either thread. Late returns settle
without accepting new pixels. An encode in progress keeps its own references.
A [claimed JPEG](delivery.md#borrowed-frame-lifetime) stays borrowed through the
callback. `JpegEncoderTest` covers late returns and
[JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt)
holds a callback beyond worker exit.

## Verify a change

[Run the local tests](testing.md#run-local-tests). In
[JpegEncoderTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegEncoderTest.kt),
`pendingFrameAppliesBackpressureUntilWorkerTakesIt` uses a mocked compressor.

1. The test blocks the first encode and submits frame 2. Expect `Busy` and
   no signal until the worker takes frame 2.
2. During the first `inputAvailable()`, the test borrows the other buffer,
   submits frame 31 and gets `Busy` again. Clearing demand after the callback
   could lose the second signal and stall capture.
3. The test requests a replacement during the second signal. Expect two signals
   on the original preparation, none on the replacement and three publications
   in order, with pixel markers 1, 2 and 31. Lending the retained buffer could
   overwrite frame 2 before compression.

`JpegEncoderTest` also submits an image before the first `Active` notification.
For paths the JPEG tests do not isolate, inspect
[JpegSession](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegSession.kt).
Check how `Loan.handBack` handles that order after continuity loss. In
`prepare` and `prepareOnWorker`, check that another preparation remains possible
after worker startup or direct buffer allocation fails if admission stays open.
