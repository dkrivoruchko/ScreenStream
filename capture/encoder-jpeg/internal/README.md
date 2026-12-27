# Maintaining the JPEG encoder

The JPEG encoder lends Capture Engine a buffer for one RGBA frame. The engine
paces reads and can discard a loan. The encoder caches the latest compatible
JPEG and lends it to one subscriber at a time. The app owns any copies it keeps.

See the [capture example](../docs/usage.md#run-capture), the
[image path](../docs/architecture.md#from-capture-to-delivery) and the engine’s
[RGBA sink contract](../../engine/docs/encoder-plugin.md).

## Find the code for a change

| Symptom | Guide | Source | First check |
| --- | --- | --- | --- |
| The engine cannot borrow another buffer | [Borrow and return](input.md#lend-and-return-a-buffer) | [JpegSession](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegSession.kt) | [JpegEncoderTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegEncoderTest.kt) |
| Quality is wrong or an image is missing after a pause | [Work selection](encoding.md#choose-the-next-image) and [retry](encoding.md#retry-after-a-pause) | [JpegWorker](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegWorker.kt) | [JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt) |
| Native compression is unavailable or fails | [Fallback policy](encoding.md#backend-selection-and-fallback) and [native ABI](native-abi.md) | [NativeJpegCompressor](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor.kt) and [JNI registration](../src/main/cpp/screen_capture_engine_jni.cpp) | [JpegBackendTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegBackendTest.kt) for mocked fallback or [device checks for loading and JNI](image-oracles.md#native-compression) |
| A callback sees the wrong bytes or delays replacement | [Borrowed frame lifetime](delivery.md#borrowed-frame-lifetime) | [JpegEncoderState](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderState.kt) | [JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt) |
| Counters or reported FPS look wrong | [Accounting](delivery.md#account-for-work) | [JpegEncoderState](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderState.kt) | [JpegEncoderStateTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderStateTest.kt) for encoding and FPS or [JpegDeliveryTest](../src/test/kotlin/io/screenstream/capture/jpeg/JpegDeliveryTest.kt) for callback counts |
| A decoded image looks wrong or stale | [Pixel checks](image-oracles.md) | [FrameworkJpegCompressor](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/FrameworkJpegCompressor.kt) or [native runtime](../src/main/cpp/native_jpeg_runtime.cpp) | [Tile pattern](image-oracles.md#tile-pattern) for color or [scene markers](image-oracles.md#establish-freshness) for freshness |

## Follow one frame

1. The engine fills a loan and calls `submit`. The session returns `Handback.Done`
   immediately. Accepted pixels still occupy the pending slot.
2. The worker takes the pending pixels and selects the current quality generation.
   The engine can fill the other buffer while the worker encodes.
3. The native path [transfers segments](native-abi.md#freeze-and-copy-segments)
   into managed blocks. The framework path [copies pixels into a bitmap](encoding.md#copy-into-a-bitmap)
   and compresses it into the same type of blocks.
4. The worker [publishes complete output](encoding.md#publish-only-complete-output)
   only if the image and quality still match. Encoding can continue without a subscriber.
5. The delivery thread claims the latest eligible JPEG and pins its blocks.
   It lends a [JpegFrame](../src/main/kotlin/io/screenstream/capture/jpeg/JpegFrame.kt)
   to the callback. On exit it revokes the frame and unpins the blocks.
   The pool can reuse blocks only when neither the cache nor a callback holds them.

## Execution and ownership

`JpegEncoder` creates shared state before attachment. A subscription or quality
change can come first. Only one attachment can succeed, even after the run stops.

| Runs on | Work | Owner |
| --- | --- | --- |
| Session creation thread | Attach an idle session synchronously. | [JpegEncoder](../src/main/kotlin/io/screenstream/capture/jpeg/JpegEncoder.kt) |
| Engine threads | Handle sink calls promptly. A late discard can run on the thread returning the read. Leave the engine’s graphics state untouched. | `JpegSession` |
| One worker started by the first admitted preparation | Serialize layout preparation, compression and bitmap release. Only this worker publishes JPEGs. | `JpegWorker` |
| One delivery thread per subscription | Select a JPEG and invoke the app. Completing the subscription can resume the caller on this thread. | `JpegEncoderState` |

[Cutoff](input.md#cutoff-and-close) closes admission without joining either thread.
A claimed frame can still reach the callback. Even on cancellation, wait for
[subscription completion](delivery.md#cancel-or-replace-a-subscription) before replacement.

## What the lock protects

`JpegEncoderState.gate` protects admission, preparation and loan ownership,
input changes, quality generation, cache and delivery claims, and statistics.
[NativeLibraryLoader](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeLibraryLoader.kt)
uses its own monitor to serialize loading across runs.

| Rule | What breaks |
| --- | --- |
| Check live admission and revision status when reserving work. | Late notifications can let obsolete work through. |
| Wake all waiters when conditions change. Recheck each condition under the lock. | The worker and delivery thread wait for different conditions. Waking just one can leave the other stalled. |
| When a borrow is waiting, reserve the signal for the installed preparation only if admission is open and the slot is free. Call `inputAvailable()` outside the lock. | A missed signal can stall reads. |
| Recheck image compatibility and quality generation before publication and selection. | Returning to the same numeric quality can revive an outdated JPEG. |
| Claim and pin together. | The worker could overwrite bytes still in use by the subscriber. |
| Change ownership before reporting it. Keep buffer allocation, compression, engine reports, callbacks and coroutine completion outside the lock. | Slow work can block engine hooks. An inline caller could see incomplete state. |

## Verify a change

[Choose a check](testing.md#choose-a-check) that exposes the regression. Keep
tests independent of engine implementation classes and fixtures. For API changes,
[compile a separate consumer](testing.md#check-the-public-api). Before checking
[decoded pixels](image-oracles.md), review the [device precautions](testing.md#run-device-tests).

For example, [JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt)
holds the first encode at quality 80, changes quality to 65, submits a second
image and restores 80 before releasing the worker. In
`qualityRoundTripFencesOldGenerationAndPrefersPendingPixels`, expect two successful
encodes, one publication and one stale JPEG. Only the second image should reach
the cache at quality 80. Publishing the first would mean the old generation
survived the change.
