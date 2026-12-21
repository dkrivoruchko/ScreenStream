# Maintain the native JPEG ABI

[Maintainer guide](README.md)

One worker owns the [Kotlin receiver](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor.kt).
JNI borrows its direct RGBA buffer for one synchronous call. The native writer
owns the compressed bytes until Kotlin copies them into managed blocks. A
successful call must account for every byte before the worker can publish.

## Register the methods

When changing a name or signature, update [JNI registration](../src/main/cpp/screen_capture_engine_jni.cpp),
the Kotlin declarations and the [keep rules](../src/main/keepRules/rules.keep)
together. Preserve both class names and all three private instance methods.

1. At load time, `JNI_OnLoad` finds
   `io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor`.
   It registers `nativeIsCompressorAvailable` with descriptor `()Z` and
   `nativeCompress` with the descriptor below. Success returns `JNI_VERSION_1_6`.

   ```text
   (Ljava/nio/ByteBuffer;IIILio/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink;)I
   ```

2. On each encode, JNI looks up `copyNativeSegment` with descriptor
   `(Ljava/nio/ByteBuffer;I)Z` on the supplied [NativeSegmentSink](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink.kt).
   The receiver binds the current output to this reusable sink and clears
   the binding in `finally`.

A registration error can lead `Auto` to use the framework only if loading
raises an exact `UnsatisfiedLinkError` or any `SecurityException`. The shared
[loader](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeLibraryLoader.kt)
caches unavailability in those cases. A failed sink lookup occurs after
loading and ends the worker. See [backend selection and fallback](encoding.md#backend-selection-and-fallback).

## Validate before reading

1. Kotlin requires a writable direct buffer at position zero with limit and
   capacity equal to the layout byte count. Check quality in `0..100`, an
   unbound sink and empty output with no write failure. The caller must
   open the output before compression.
2. JNI requires a valid environment without a pending exception, non-null
   buffer and sink, positive dimensions and quality in `0..100`. Bound width
   before multiplying by four for the packed stride. Bound height before
   multiplying by that stride. Both products must fit a positive `jint`.
3. Check the exact direct capacity before requesting the pixel address.
   Reject a null address or a pending exception.
4. The probe and the encode path both check the weak `AndroidBitmap_compress`
   symbol on API 30 and later. Earlier versions have no platform compressor.
   An unavailable compressor at encode time is an internal failure.
5. After sink lookup, supply opaque RGBA8888, the packed stride and quality.
   [compressFrame](../src/main/cpp/native_jpeg_runtime.cpp) calls the platform
   compressor with sRGB dataspace and JPEG format.

## Freeze and copy segments

Keep the [native segment capacity](../src/main/cpp/native_jpeg_runtime.h) within
the [managed block limit](../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlocks.kt).

1. **Reserve the whole write.** The writer serializes appends and keeps the
   first fault. With a valid writer, a zero-byte write succeeds immediately.
   For nonempty writes, check the total against `INT_MAX`. Reserve all new
   65,536-byte segments before touching the tail. On allocation failure,
   free the new chain and preserve all accepted bytes.
2. **Freeze after compression.** Check the chain length, full non-tail
   segments, tail length and total. An exact multiple ends in a full tail.
   Drain only a successful, nonempty result with no pending exception.
3. **Serialize draining and close.** The lock no longer protects a pointer
   returned by `firstSegment`. Visit heads in order. Give the sink a direct
   view of 1–65,536 bytes at position zero with limit and capacity equal to
   the segment length. Copy synchronously. Never retain the view or an alias.
4. **Check each callback.** Delete every non-null local view reference,
   including on failure. A pending Java exception invalidates the Boolean
   result. Preserve the exception for Kotlin. Without an exception, `false`
   signals recorded resource exhaustion. Stop on either failure. Free each
   copied head only after confirmed success. Require zero bytes remaining
   at the end of a successful transfer.
5. **Close on every path.** Release any remaining segments. A failed close
   overrides even an earlier numeric resource failure.

## Interpret the result

Keep the [bridge codes](../src/main/cpp/native_jpeg_runtime.h) in sync with
`NativeJpegCompressor.interpretResult`. Never forward raw bitmap results.
For example, Android’s `ANDROID_BITMAP_RESULT_BAD_PARAMETER` has value `-1`.
Forwarding it could incorrectly authorize a retry.

The first writer fault takes precedence over a later compressor error.
A C++ exception from compression attempts to record an internal fault.
A pending Java exception reaches Kotlin directly and rules out retry.

| Native result | Required managed state | Worker action |
| --- | --- | --- |
| Positive byte count after complete transfer | Exactly that many copied bytes and no write failure | Close the output and [check publication](encoding.md#publish-only-complete-output). |
| `-1` after `ANDROID_BITMAP_RESULT_JNI_EXCEPTION` or `ANDROID_BITMAP_RESULT_ALLOCATION_FAILED` with no writer fault and clean shutdown | Zero bytes and no write failure, even if the compressor wrote native bytes | Discard the attempt, switch to the framework and [recheck eligibility](encoding.md#backend-selection-and-fallback) before retrying. |
| `-2` from size or allocation limits | Untouched output or a recorded resource failure. Only the latter permits a partial copy. | Discard the output. Keep native selected. |
| Internal failure (`-3`), zero, an unknown code or any inconsistent result | No usable output | Kotlin throws. Discard the output and end the worker. |

## Exports and packaging

[Gradle](../build.gradle.kts) selects `screenstream_jpeg`, enables weak API
references and targets `armeabi-v7a`, `arm64-v8a`, `x86` and `x86_64`.
[CMake](../src/main/cpp/CMakeLists.txt) requires `ANDROID_WEAK_API_DEFS=ON`,
uses C++17 and hidden visibility, links `jnigraphics` and applies
`--no-undefined`. The [version script](../src/main/cpp/screenstream_jpeg.map.txt)
exposes only `JNI_OnLoad`.

[Inspect the emitted artifacts](testing.md#native-artifact-evidence) for the
expected ABIs, imports, exports and AAR keep rules. Separately exercise the
registered calls in a minified consumer. A successful `Auto` run can hide
a registration failure.

## Verify a change

Run the [host native tests](testing.md#host-native-tests). In
[testSecondSegmentFailureStopsTransfer](../src/test/cpp/screen_capture_engine_jni_test.cpp),
the fake compressor produces two full segments and 13 more bytes.

1. Fail the second copy with `CopyFalse`. Expect `-2` and no pending exception.
2. With `CopyException`, expect native `-3` and the original exception still
   pending. On Android the exception would propagate to Kotlin.
3. In both cases expect two callbacks and exactly 65,536 copied bytes, all
   with value 17. A third callback means draining continued after failure.

The [runtime tests](../src/test/cpp/native_jpeg_runtime_test.cpp) check overflow,
rollback, fault precedence and cleanup. Compare the [Kotlin result tests](../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegResultTest.kt),
which vary status, byte count and write failure independently.

The host also checks registration, sink lookup, input validation and the
probe with and without a pending exception. It uses fake JNI, an available
fake compressor and a
[pinned bitmap header subset](../src/test/cpp/include/android/bitmap.h).
It cannot establish Android loading, platform callback threading or agreement
with a newer NDK. Use the [device checks](image-oracles.md#native-compression)
for loading, real JNI transfers and decoding.
