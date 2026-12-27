# Encode and publish JPEGs

[Maintainer guide](README.md)

[JpegWorker](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegWorker.kt)
serializes layout preparation, bitmap retirement and encoding. The engine
paces reads. The worker can publish a complete, eligible JPEG to the cache
as soon as compression finishes. A separate thread can
[claim it for delivery](delivery.md#borrowed-frame-lifetime).

## Choose the next image

Under [`gate`](README.md#what-the-lock-protects), check admission and sample
the current quality generation. Compare generations by identity. In
[JpegEncoderState](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderState.kt),
80 → 65 → 80 invalidates work selected under the first 80. Setting the
current quality again leaves the generation unchanged.

1. If a [layout preparation](input.md#prepare-a-layout) is pending and
   no loan is outstanding, handle it first.
2. Take fresh compatible input from the pending slot. Retain its direct
   buffer for encoding. Freeing the slot can unblock
   [another loan](input.md#lend-and-return-a-buffer).
3. Without fresh input, look for retained pixels only if the generation
   changed since the last attempt or a [retry](#retry-after-a-pause) is
   pending. Try the direct buffer first, then the bitmap. Require an
   [active, compatible destination](input.md#preserve-image-continuity).
   Keep the original revision and read grant time. At the same generation,
   the retained metadata must be the exact object saved for the retry.

If nothing qualifies, wait and recheck on every wakeup. An interrupt alone
does not close admission. Before leaving `gate` to encode, record the
attempted generation, consume any pending retry and claim any availability signal.
Call `inputAvailable()` outside the lock before encoding so the next read
can overlap compression.

See `qualityRoundTripFencesOldGenerationAndPrefersPendingPixels` in
[JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt).

## Backend selection and fallback

`FrameworkOnly` skips native loading and probing. An `Auto` worker makes
its initial choice on the first encode.

1. **Load the library.** Workers in the same class loader share the
   [NativeLibraryLoader](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeLibraryLoader.kt).
   It serializes loading and caches the first classification, including
   failure. An exact `UnsatisfiedLinkError` or any `SecurityException` means
   unavailable. Other `Exception` instances mean failed. Other throwables,
   including subclasses of `UnsatisfiedLinkError`, escape without caching
   a status. See [NativeLibraryLoaderTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeLibraryLoaderTest.kt).
2. **Probe once per worker after a successful load.**
   [NativeJpegCompressor](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor.kt)
   checks for the [platform compressor](native-abi.md#validate-before-reading).
   An unavailable library or unsupported compressor selects the framework.
   A failed load classification or a throwing probe ends the worker.
3. **Switch only on a [safe native rejection](native-abi.md#interpret-the-result).**
   Discard the attempt’s blocks and disable native encoding for the rest
   of the run. Output storage exhaustion alone leaves native selected.
4. **Recheck before retrying.** Under `gate`, require the selected generation
   to remain current and the image to remain usable. If both hold, try the
   framework once for this encode. Even if the worker skips that attempt,
   later encodes use the framework.

In [JpegBackendTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBackendTest.kt),
`probeFailureStopsWorkerBeforeCompression` makes the mocked `createIfAvailable`
throw. It checks the worker’s response without running the platform probe.
The suite also covers unavailable native support, quality changes during
fallback, failed retries, missing output and write faults.

## Copy into a bitmap

Before copying direct input,
[FrameworkJpegCompressor](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/FrameworkJpegCompressor.kt)
[rechecks the range](../src/main/kotlin/io/screenstream/capture/jpeg/internal/RgbaInput.kt)
even after native rejection. Require a writable direct buffer at position
zero with limit and capacity equal to the layout byte count.

Allocate a mutable `ARGB_8888` bitmap on demand. Check that it is live,
matches both dimensions and has the requested configuration. From API 26,
also require sRGB. The stride must fit a packed row. Stride times height
must equal the bitmap byte count and fit the allocation.

Clear the old metadata just before writing pixels. Otherwise a partial copy
could leave a mixture of two frames available for reuse.

1. With matching strides, `copyPixelsFromBuffer` advances the source position
   to the limit.
2. With a padded bitmap, read red, green and blue by absolute byte index.
   Set alpha to opaque without reading it. Pack each row into a reusable
   ARGB array for `setPixels`. This avoids byte-order assumptions and leaves
   the source position unchanged.

Install the new metadata only after the whole copy succeeds. Release the
retained direct buffer before compression. The lender resets its range on
the next loan. The worker can still reuse the bitmap after the engine
overwrites that buffer.

If validation or scratch row setup fails, release the new bitmap. A release
failure takes precedence and carries the original failure as suppressed.
When preparing a different size, retire the old bitmap even if a failed
copy left it without metadata. [JpegBitmapTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBitmapTest.kt)
checks row order, allocation and copy errors, cleanup and cutoff races.

## Publish only complete output

Acquire [writable blocks](delivery.md#protect-cached-and-borrowed-bytes)
for each attempt. A compressor can swallow a write exception and still
report success.

1. Before returning to the worker, `NativeJpegCompressor` validates the
   [JNI result](native-abi.md#interpret-the-result). Success requires a
   positive byte count equal to the bytes copied and no write failure.
   Inconsistent results throw.
2. On normal return from either path, close the output. Check recorded
   write failures before accepting the result or allowing fallback.
   Rethrow an internal write fault. A resource fault fails the attempt.
   If framework compression throws, recover only when the throwable is
   the exact resource failure recorded by that write.
3. Require success and nonempty output. Sample completion time and create
   [EncodedJpeg](../src/main/kotlin/io/screenstream/capture/jpeg/internal/EncodedJpeg.kt)
   with the original metadata and selected generation.
4. Under `gate`, recheck the generation and image eligibility. Only then
   mark the blocks ready, replace the cache and wake waiters. A failed
   attempt cannot replace an older publication.

Discard the blocks of every unpublished attempt, even on an exception.
A complete encode still counts as successful if publication loses the race.
A native attempt and its framework retry give
[one encoding result](delivery.md#account-for-work).

## Retry after a pause

A successful encode can miss publication because the active revision is
absent or already obsolete. If admission remains open, continuity holds
and the generation still matches, save the metadata identity for one
re-encode. Wait for a compatible active destination and retained pixels.
A skipped framework fallback produced no JPEG and earns no such retry.

Fresh input or a quality change can start a new encode, superseding any
pending retry. Consume the retry before encoding so a second pause cannot
schedule another for the same pixels and generation. A new generation can
earn its own retry for those pixels.

If capture resumes compatibly before the original encode finishes, the
worker can publish directly. [JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt)
checks this defensive ordering. A rate change normally requires a
preparation that waits for the encode to finish. The suite also checks
both backends, obsolescence before pause notification, superseding input,
continuity loss and cutoff.

## Handle failures

Each failed call to `JpegWorker.encode` counts once, including a failure
during probing or bitmap copying. Bitmap retirement and final cleanup run
outside `encode` and add no encoding failures.

If bitmap setup or copying fails with an `Exception` or `OutOfMemoryError`,
release the retained input before reporting through its original preparation,
even if a newer layout exists.
The engine decides [which reports apply](../../engine/docs/encoder-plugin.md#report-failures-and-diagnostics)
and can end the run.

| Failure | Later work | Report |
| --- | --- | --- |
| No writable blocks, exhausted output storage, false framework result or empty framework output | Continue if admission stays open. | No engine report. |
| `OutOfMemoryError` allocating the bitmap or scratch row, with successful cleanup if needed | Continue if admission stays open. | `ResourceExhausted` on the original preparation. |
| Any other `Exception` or `OutOfMemoryError` during bitmap setup, validation, cleanup after failed setup or copying | Continue if admission stays open. | `InternalFailure` on the original preparation. |
| `Exception` or `LinkageError` escaping the worker loop | End input. | Offer `InternalFailure` through `JpegSession`. |
| Any other throwable escaping the loop | End input and propagate the throwable. | No worker failure report. |

[JpegSession](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegSession.kt)
reports a session failure through the last revision, even an obsolete one.
Without a revision, it reports a layout failure through the pending
preparation or, failing that, the installed one. Without either, it cannot
report the failure.

A failure retiring an incompatible bitmap escapes the loop. On exit the
worker requests [cutoff](input.md#cutoff-and-close), releases the pool’s
references and releases the bitmap. This final cleanup runs outside the
loop’s handlers. A release failure there can escape. An uncaught throwable
can terminate the app process.

## Verify a change

[Run the local tests](testing.md#run-local-tests). In
[JpegBackendTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBackendTest.kt),
`obsoleteAtNativeRejectionSkipsRetryEvenAfterCompatibleResume` uses mocked
native compression and a mocked framework bitmap.

1. The test blocks native compression of frame 1, marks the revision obsolete
   and releases the compressor with a safe rejection. Expect one failure,
   no successful encode and no publication.
2. The test pauses and resumes with compatible settings. Expect no framework
   call. Retrying frame 1 here would treat a rejection as a successful
   encode withheld during a pause.
3. The test submits frame 2. Expect one probe in total and only frame 2
   encoded by the framework at quality 80. The totals are one successful
   encode, one publication and one failure. A second native call would mean
   the worker skipped the permanent switch along with the retry.

This checks worker decisions. Use the [device checks](image-oracles.md#tile-pattern)
to verify actual compression and decoded pixels.

`JpegBitmapTest` covers retirement races and failed cleanup after validation.
`JpegBackendTest` checks reporting for `Exception` and `LinkageError`.
For failures during retirement or final cleanup and for other throwables
escaping the loop, inspect `JpegWorker.runIteration` and `run`. The tests
do not inject those failures.
