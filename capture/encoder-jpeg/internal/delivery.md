# Deliver JPEGs

[Maintainer guide](README.md)

[JpegEncoderState](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderState.kt)
holds the latest publication and one subscription. When the delivery thread
claims a JPEG, it pins the bytes until the callback finishes. Engine
[cutoff](input.md#cutoff-and-close) clears the cache and prevents new claims.
It cannot revoke a claim. Encoding and delivery totals can still change.

## Protect cached and borrowed bytes

[JpegBlockPool](../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlockPool.kt)
keeps up to three sets of blocks. A callback can hold an older JPEG while
a newer one occupies the cache and the worker writes a third.

1. Under [`gate`](README.md#what-the-lock-protects), take a snapshot of the
   cached and borrowed sets. Exclude both from reuse. Only the worker
   publishes, so until its next publication a new claim can pin only the
   cached set already excluded.
2. Outside `gate`, choose the largest available set or allocate one.
   Open an idle or reusable ready set for writing.
   [JpegBlocks](../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlocks.kt)
   checks the total against `Int.MAX_VALUE` and reserves enough 64 KiB
   blocks for the entire write before copying. Keep the first write fault.
3. Close the output to end writes. Only a closed, nonempty, error-free set
   can become ready for [publication](encoding.md#publish-only-complete-output).
   Discard unpublished attempts, keeping the allocated blocks. After a
   shorter rewrite, expose only the new byte count.

On worker exit, release the pool’s references without resetting the blocks.
A callback can still be reading them.
[JpegBlocksTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlocksTest.kt)
checks mixed writes across blocks, bad ranges, fault retention, shorter
rewrites and a third write while two sets remain protected.

## Borrowed frame lifetime

Under `gate`, require open admission and a subscription with no close
request. If present, the caller’s job must be active. Before each claim,
recheck the current quality generation and require an
[active, compatible destination](input.md#preserve-image-continuity).
A pause blocks claims but can preserve the cache. Loss of continuity or a
quality change clears it.

Compare the cached [EncodedJpeg](../src/main/kotlin/io/screenstream/capture/jpeg/internal/EncodedJpeg.kt)
by object identity with this subscription’s last claim. Skip the same
object. Distinct publications can share a timestamp or reuse blocks. A new
subscriber has no previous claim and can replay an eligible cached JPEG.

1. Mark the JPEG claimed and pin its blocks together under `gate`. A pause,
   eviction, quality change, cancellation or cutoff can follow before
   callback entry. The selection still stands.
2. Invoke the callback outside `gate` with a fresh
   [JpegFrame](../src/main/kotlin/io/screenstream/capture/jpeg/JpegFrame.kt),
   even on replay. Check the receiving thread and live borrow on each
   access. Validate the entire destination range before copying so a bad
   offset or short array leaves the destination untouched.
3. Revoke the wrapper in `finally`. Under `gate`, unpin the blocks and
   record the delivery outcome. An escaped wrapper stays invalid even
   during a later callback on the same thread.

A slow callback can miss intermediate publications. The next claim takes
the latest eligible JPEG. See `slowCallbackPinsBytesWhileNewPublicationsCoalesce`
in [JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt).

## Cancel or replace a subscription

`consumeFrames` checks for a competitor under `gate` before checking
admission. If the slot is occupied, the call throws `IllegalStateException`
even before attachment or after cutoff. With a free slot and closed admission,
the call returns immediately. Otherwise reserve the slot before starting the
delivery thread. A second concurrent claim could overwrite the only
`borrowedBlocks` reference and expose live bytes to reuse.

While waiting for a JPEG, recheck eligibility on each wakeup, including
after an interrupt. An interrupt alone does not cancel the subscription.
If cancellation interrupts the caller’s wait for completion while delivery
is still running, request closure under `gate` and wake the thread. Await
completion in `NonCancellable` before clearing the slot. The delivery thread
completes the result outside `gate` because the caller can resume inline.

| Ending | Caller result | Next subscriber |
| --- | --- | --- |
| Thread construction or startup fails | The failure propagates. | The slot is released without a claim. |
| Admission closes | The call returns normally after any claimed callback finishes, unless delivery fails or cancellation wins. | After slot release, the call returns without starting a thread. |
| Caller cancellation wins | Cancellation propagates after any claimed callback finishes. | After slot release, a subscriber can replay an eligible JPEG if admission remains open. |
| Callback throws | The throwable propagates unless cancellation wins. | After slot release, a subscriber can replay the same JPEG if admission stays open and the cached JPEG remains eligible. |

A blocked callback can delay replacement indefinitely. Follow the
[caller procedure](../docs/usage.md#replace-a-subscriber) outside the callback.
`JpegDeliveryTest` checks competition before attachment and replay after a
callback failure. It injects a thread construction failure, without
simulating an operating system refusal to start the thread.

## Account for work

Read [JpegStats](../src/main/kotlin/io/screenstream/capture/jpeg/JpegStats.kt)
as a snapshot taken under `gate`. For field definitions, see
[encoder metrics](../docs/monitoring.md#understand-encoder-metrics).
In-flight work can update a later snapshot even after cutoff.

| Event | Counters |
| --- | --- |
| An encode succeeds | Count one success, even if unpublished. Count publication only when the JPEG enters the cache. |
| An encode fails | Count one failure. A native attempt and its [framework retry](encoding.md#backend-selection-and-fallback) form one encode. A skipped or failed retry after safe rejection counts as one failure. |
| Retained pixels are encoded again | Count a new encode, including a [retry after a pause](encoding.md#retry-after-a-pause). |
| A successful encode misses publication | Count it stale if the quality generation changed, continuity broke or the last revision is obsolete. |
| An unclaimed cached JPEG is invalidated | Count it stale once. Replacement or shutdown alone adds nothing. |
| A JPEG is claimed | Permanently exclude it from stale counts, even if the callback throws. |
| Delivery ends after a claim | Count a normal callback return or a failed delivery, including on replay. A failure counts even if cancellation hides it from the caller. |

A pause alone does not decide staleness. In
[`verifyReencodeAfterRatePause`](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt),
the first JPEG enters the cache. The second finishes during a rate-only
pause with admission open and the last revision obsolete. It counts as
stale. A compatible retry publishes the same pixels. Expect three successful
encodes, two publications and one stale JPEG.

At cutoff, an obsolete last revision invalidates both an unclaimed cache
entry and any in-flight encode that succeeds later. `Closed` alone adds
nothing.

Start timing after backend selection. Stop when the JPEG is complete,
before publication. Include the framework bitmap copy and any preceding
native attempt. Only successful encodes update the mean duration and last
size. Both start at `null`. Cumulative counts saturate at `Long.MAX_VALUE`.
When the success count saturates, the mean stops changing. The last size
and FPS windows still update.

For `encodedFps`, divide elapsed realtime since attachment into one-second
windows. Assign each success by completion time. A boundary sample belongs
to the new window. Keep the latest occupied window and the preceding
window’s count, zero across a gap. Snapshots read the last full window
without advancing either counter. Expect `null` until the first window
ends and zero for an empty window. Late accounting can revise a window
already sampled. See [JpegEncoderStateTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderStateTest.kt).

## Verify a change

[Run the local tests](testing.md#run-local-tests). In
[JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt),
`cancellationHoldsSlotUntilCallbackReturnsEvenAfterCutoff` blocks inside
the callback before it copies the frame.

1. The test cancels the subscriber, waits for cancellation processing,
   requests cutoff and waits for worker exit.
2. Expect the subscriber to remain unfinished. A competing call must throw
   `IllegalStateException`. The delivery count must still be zero. Early
   completion could let the caller release resources the callback still uses.
3. The test releases the callback and joins the subscriber. Expect marker 4
   at quality 80 in the copy. The delivery count must now be one.

The test uses mocked compression. For cancellation between claim and
callback entry, inspect `JpegEncoderState.deliverFrames`. For cancellation
racing a callback failure, trace `runDelivery` and `consumeFrames`.
