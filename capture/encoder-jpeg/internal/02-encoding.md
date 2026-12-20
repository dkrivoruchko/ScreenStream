# Encoding and publication

[Maintainer guide](README.md)

[JpegWorker](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegWorker.kt)
serializes preparation, encoding and bitmap retirement. The engine paces reads.
The worker can publish as soon as compression succeeds and the image is eligible.

## Choose the next image

Under the [shared lock](README.md#what-the-lock-protects), check admission and
give an eligible preparation priority. Otherwise choose fresh compatible pending
input and retain it for encoding. Moving it out of the pending slot can unblock
[another loan](01-input.md#borrow-and-return).

Sample the current quality generation at work selection. A change creates a new
identity even if the numeric value returns to an earlier value. The sequence
80 → 65 → 80 must invalidate work selected under the first 80. An equal update
leaves the generation alone. See
[JpegEncoderState](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderState.kt)
and `qualityRoundTripFencesOldGenerationAndPrefersPendingPixels` in
[JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt).

Without fresh input, a quality change or pending retry can use compatible retained
pixels. Look first for a direct buffer, then for a bitmap with valid metadata.
Record the attempted generation, consume any pending retry and claim the availability
signal before releasing the lock. With no eligible work, wait and recheck on wakeup.

## Backend selection and fallback

`FrameworkOnly` skips the native path. On its first encode, an `Auto` worker asks
[NativeJpegCompressor](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor.kt)
to load the library and probe the platform compressor.

1. [NativeLibraryLoader](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeLibraryLoader.kt)
   serializes loading and caches its first classification. An exact
   `UnsatisfiedLinkError` or any `SecurityException` means unavailable. Other
   `Exception` instances mean failed. Other throwables, including subclasses of
   `UnsatisfiedLinkError`, escape without caching a status. See
   [NativeLibraryLoaderTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeLibraryLoaderTest.kt).
2. Unavailability or an unsupported compressor selects the framework. After a
   successful load each worker probes independently. A failed load classification
   or throwing probe cannot select fallback. `probeFailureStopsWorkerBeforeCompression`
   in [JpegBackendTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBackendTest.kt)
   checks the worker’s response when the mocked `createIfAvailable` throws.
   It does not execute the platform probe.
3. Only a [safe native rejection](03-native-abi.md#interpret-the-result) allows
   switching after an attempt. Discard its blocks and disable native encoding
   for this run. Retry once with the framework only if the generation still
   matches and the image remains usable. Even a skipped retry leaves the
   framework selected. If a pause prevents that framework attempt, resumption
   alone does not retry the rejected input. Fresh input or a changed quality
   generation can start another encode. Resource exhaustion alone leaves native
   selected.

[JpegBackendTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBackendTest.kt)
checks safe rejection, a quality change during fallback, failed retries, unavailable
native support, missing output, write faults and fatal worker errors.

## Copy into a bitmap

[FrameworkJpegCompressor](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/FrameworkJpegCompressor.kt)
checks the direct range again, including on fallback. It lazily creates a mutable
`ARGB_8888` bitmap. Check dimensions, configuration, liveness, allocation size and
stride. On API 26 and later also require sRGB.

With a matching stride, `copyPixelsFromBuffer` advances the source position to
the limit. For a padded bitmap, read the red, green and blue bytes by absolute
index, set alpha to opaque without reading it and pack each row into a reusable
ARGB array for `setPixels`. This avoids byte-order assumptions and leaves the
source position unchanged. The lender resets the range before lending the buffer
again. Clear old metadata before touching pixels.
Only a complete copy installs the new metadata. The direct buffer can then return
to circulation while the worker compresses or later reuses the bitmap.

Only an `OutOfMemoryError` while allocating the bitmap or scratch row reports
`ResourceExhausted`, provided any required cleanup succeeds. An `Exception`
during creation, validation or copying reports `InternalFailure`, as does an
`OutOfMemoryError` during validation or copying.
Report through the input’s original preparation even if a newer layout exists.
A failed release during validation or scratch setup takes priority and carries
the earlier failure as suppressed. [JpegBitmapTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBitmapTest.kt)
checks row order, allocation and copy errors, release and cutoff races.

## Publish only complete output

The worker obtains [writable blocks](04-delivery.md#protect-cached-and-borrowed-bytes)
for each attempt. After a normal compressor return, close the output and inspect
its recorded write failure before interpreting the result. A compressor can
swallow a write exception. Treat the exact resource exception recorded by a
framework write as a failed attempt if it escapes compression.

1. Missing blocks, exhausted storage, a false framework result or empty managed
   output fail the encode. A failed attempt cannot replace an older cache entry.
2. On success, sample completion time and construct
   [EncodedJpeg](../src/main/kotlin/io/screenstream/capture/jpeg/internal/EncodedJpeg.kt)
   with the original metadata and selected generation. Recheck both generation
   and [image validity](01-input.md#reuse-across-capture-changes) under the lock.
   Mark the blocks ready, replace the cache and wake waiters only if eligible.
3. Record a successful encode even when publication loses the race. Discard every
   unpublished attempt. A native attempt and its framework retry together give
   [one encoding result](04-delivery.md#account-for-work).

If an `Exception` or `LinkageError` escapes the processing loop, the worker
offers `InternalFailure` through the last revision, even an obsolete one.
Without a revision it uses the pending or installed preparation. If neither
is available, it cannot report the failure. The engine determines which
[failures apply](../../engine/docs/encoder-plugin.md#report-failures-and-diagnostics).
Other throwables escaping the loop skip this report. Cleanup still runs. An
uncaught throwable can terminate the app process.
On exit the worker requests [cutoff](01-input.md#cutoff-and-close) and releases
storage. This final cleanup runs outside those handlers, so a bitmap release
failure there can escape.

## Retry after a pause

A successful encode can miss publication because the active revision is absent
or already obsolete. With open admission, unchanged continuity and the same quality
generation, keep the metadata identity for one retry. Release the unsuccessful
publication’s blocks. Wait for compatible retained pixels and a live destination.

Fresh input or a new generation supersedes that retry. Consume it before encoding
so a second pause cannot schedule another retry for the same attempt. If capture
resumes compatibly before the original encode finishes, it can publish directly.
[JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt)
checks both backends, obsolescence before notification, superseding input,
continuity loss and cutoff.
