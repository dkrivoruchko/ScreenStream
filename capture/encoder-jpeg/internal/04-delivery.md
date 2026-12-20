# Delivery and statistics

[Maintainer guide](README.md)

[JpegEncoderState](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderState.kt)
holds the latest publication and one active subscription. A callback can keep
reading an older image while the worker replaces the cache. Protect both until
their respective owners let go.

## Protect cached and borrowed bytes

[JpegBlockPool](../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlockPool.kt)
allows up to three sets of blocks. Under the shared lock, take a snapshot of
the cached and borrowed sets. The sole publisher can then choose a writable set
outside the lock. Until it publishes again, a new delivery can only claim the
cache entry already excluded. Prefer the largest available set to reuse capacity.

[JpegBlocks](../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlocks.kt)
opens an idle or reusable ready set for writing. Reserve space for each whole
write before copying. Guard the total against `Int.MAX_VALUE` and retain the first
write error. Closing ends writes. Only a closed, nonempty, error-free set can be
marked ready for [publication](02-encoding.md#publish-only-complete-output).
Discard resets an unpublished attempt and keeps allocated blocks.

Only the current byte count is readable, including after a shorter rewrite.
A borrowed set can survive worker shutdown. Release the pool’s references without
resetting its contents. [JpegBlocksTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlocksTest.kt)
checks mixed writes across blocks, bad ranges, failure retention, reuse and
the third writer while cache and borrower hold distinct sets.

## Borrowed frame lifetime

The delivery thread waits under the lock. Require open admission, an open
subscription, an active caller job if present, a compatible image and the current
quality generation. Compare [publication identity](../src/main/kotlin/io/screenstream/capture/jpeg/internal/EncodedJpeg.kt)
with the last claim on this subscription. A new subscriber starts with no such
claim and can replay the cache.

Mark the JPEG claimed and pin its blocks in one decision. A quality edit, eviction
or cancellation can race callback entry after that decision. Invoke the subscriber
outside the lock. A slow callback can skip intermediate publications.

[JpegFrame](../src/main/kotlin/io/screenstream/capture/jpeg/JpegFrame.kt) uses a
fresh wrapper for every callback, including replay. Each access checks the
receiving thread and live borrow. Validate the complete destination range before
copying. Revoke the wrapper in `finally`, then release the blocks and count the
callback result under the lock. A retained wrapper cannot become valid again.

## Cancel or replace a subscription

Install a subscription under the lock before starting the delivery thread.
Check for a competitor before testing admission. Even after cutoff, a competitor
can still find an occupied slot. A failed thread start releases the slot.

A selected callback can still enter after cancellation. On cancellation during
the wait, request closure, wake the thread and await its completion in
`NonCancellable` if needed. Only then clear the subscription. The thread completes
the result outside the lock because the caller can resume inline. A callback
throwable ends the subscription and travels back to the caller unless cancellation
wins. A later subscriber can still claim a compatible cached JPEG.

[JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt)
checks pre-attachment competition, pinned bytes under replacement, cancellation
with an entered callback beyond cutoff, and replay after failure. Use the
[caller procedure](../docs/usage.md#replace-a-subscriber) for replacement.

## Account for work

Read [JpegStats](../src/main/kotlin/io/screenstream/capture/jpeg/JpegStats.kt)
as a lock-consistent snapshot. Counts saturate at `Long.MAX_VALUE`. In-flight work
can still change them after cutoff.

1. A native attempt and its [framework retry](02-encoding.md#backend-selection-and-fallback)
   count as one encode. A skipped or failed retry after a safe rejection counts
   as one failure. A complete JPEG counts as successful even if unpublished.
   Each re-encode, including a [retry after a pause](02-encoding.md#retry-after-a-pause),
   counts as a new encode.
2. Count publication on cache installation. A successful unpublished image counts
   as stale if the quality generation changed, continuity broke or the latest
   revision is obsolete. A pause without continuity loss does not itself decide
   staleness. The engine can report the previous revision as `Obsolete` during
   a pause while admission remains open. A successful encode withheld then counts
   as stale, even if a retry later publishes the same pixels. At
   [cutoff](01-input.md#cutoff-and-close), an obsolete last revision invalidates
   both an unclaimed cache entry and any encode that succeeds later. `Closed`
   alone adds nothing.
3. Invalidating an unclaimed cache entry also counts it stale once. Selection
   permanently excludes it, even on callback failure. Simple replacement or
   shutdown alone adds nothing. Count a normal callback return or failure after
   selection for each delivery, including replay.
4. Sample encode duration after backend selection through completion, including
   the bitmap copy and any preceding native attempt. Update the mean until the
   success count saturates. The duration and last size start at null.

In [`verifyReencodeAfterRatePause`](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt),
the first JPEG reaches the cache. The second finishes during a rate-only pause
while the last revision is obsolete. It counts as stale. A compatible retry
publishes the same pixels. That gives three successful encodes, two publications
and one stale JPEG.

For `encodedFps`, divide elapsed realtime since attachment into one-second windows.
Assign each success to its completion window, including a boundary sample in the
new window. Keep the latest occupied window and the count for the immediately
preceding one, zero across a gap. Snapshots read the last complete window without
advancing these counters. The value starts at null and is zero for an empty window.
A late accounting update can revise a window already sampled. See
[JpegEncoderStateTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderStateTest.kt).
