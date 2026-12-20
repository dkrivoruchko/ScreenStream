# Native JPEG ABI

[Maintainer guide](README.md)

The [Kotlin receiver](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor.kt)
borrows the worker’s direct RGBA buffer for one synchronous call. Native code owns
the compressed segments. Kotlin copies them into managed blocks before native
code frees them. Keep these boundaries aligned across both languages and shrinking.

## Register the methods

[JNI_OnLoad](../src/main/cpp/screen_capture_engine_jni.cpp) finds
`io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressor` and registers
two private instance methods. Successful loading returns `JNI_VERSION_1_6`.
The probe uses `nativeIsCompressorAvailable` with descriptor `()Z`.
The descriptor of `nativeCompress` is

```text
(Ljava/nio/ByteBuffer;IIILio/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink;)I
```

JNI looks up `copyNativeSegment` with descriptor `(Ljava/nio/ByteBuffer;I)Z`
on the supplied [NativeSegmentSink](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink.kt).
The receiver reuses that sink, binding the current output for the call and clearing
it in `finally`. Keep the [consumer rules](../src/main/keepRules/rules.keep)
in sync with both class names and all three methods. The
[host JNI test](../src/test/cpp/screen_capture_engine_jni_test.cpp) checks
registration, lookup, input validation and the probe with an available fake
compressor or a pending exception. The [device test through API 29](06-image-oracles.md#native-compression)
separately requires successful library loading and a null compressor.

On Android, a registration failure can surface as an exact `UnsatisfiedLinkError`
during loading. `Auto` can then cache unavailability and use the framework.
Verify registered native calls directly in the minified consumer.

## Validate before reading

Kotlin requires a writable direct buffer at position zero with exact limit and
capacity, a quality in 0..100, an unbound sink and empty output. JNI checks
arguments, positive dimensions, quality, direct capacity and address. Bound width
before multiplying by four and height before multiplying by the resulting stride.
Both products must fit a positive `jint`.

The probe checks the weak platform compressor on API 30 and later. Compression
requires an available compressor. Supply opaque RGBA8888, the packed stride, sRGB
dataspace and JPEG format. See the [input structure](../src/main/cpp/native_jpeg_runtime.h)
and [compressFrame](../src/main/cpp/native_jpeg_runtime.cpp).

## Freeze and copy segments

Keep the [native segment capacity](../src/main/cpp/native_jpeg_runtime.h) within
the [managed limit](../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/JpegBlocks.kt).
`copyNativeSegment` rejects any view larger than one 65,536-byte block.

1. The writer serializes appends and keeps the first fault. For each nonempty
   write, check the total against `INT_MAX` and reserve all additional 65,536-byte
   segments before changing the existing tail. An allocation failure releases the
   new chain and preserves accepted bytes.
2. Freeze the chain after compression. Validate segment counts, full non-tail
   segments, tail length and the total. A positive count requires successful
   compression and a valid nonempty chain. The
   [runtime test](../src/test/cpp/native_jpeg_runtime_test.cpp) exercises overflow,
   allocation rollback, fault precedence and cleanup.
3. Drain a successful result in order. Serialize draining and close because the
   pointer returned by `firstSegment` outlives the writer lock. For each segment,
   create an exact direct view and call the sink synchronously. Never keep that
   view or an alias. Delete every non-null local view reference, including on
   failure. Free the copied head during transfer only after confirmed success.
   The byte count remaining after transfer must be zero.
4. A pending Java exception rules out success and retry. Preserve it for Kotlin.
   A false callback result signals a recorded managed resource failure. Stop
   transferring on either path. Close the writer and release remaining segments
   even after failure. A failed close overrides the numeric result.

[Host JNI cases](../src/test/cpp/screen_capture_engine_jni_test.cpp) exercise
multiple segments and a failed second transfer. Use the
[device checks](06-image-oracles.md#native-compression) for actual JNI and decoding.

## Interpret the result

The [private result codes](../src/main/cpp/native_jpeg_runtime.h) have their own
meaning. Never pass raw Android bitmap status numbers through to Kotlin.

1. A positive `Int` must equal the bytes copied with no managed write failure.
2. `-1` permits [framework fallback](02-encoding.md#backend-selection-and-fallback).
   The compressor returned `ANDROID_BITMAP_RESULT_JNI_EXCEPTION` or
   `ANDROID_BITMAP_RESULT_ALLOCATION_FAILED` with no writer fault. Require clean
   shutdown of the writer, no pending Java exception and untouched managed output.
3. `-2` reports resource exhaustion. Managed output must be untouched or carry a
   resource failure. It can contain a partial transfer. Discard it.
4. `-3` reports internal failure. Kotlin throws on this result, zero, unknown
   statuses or inconsistent output. A pending exception can reach Kotlin directly.

An earlier writer fault takes precedence over a later compressor error. A C++
exception from compression attempts to record an internal fault. Check freeze,
transfer and cleanup independently before trusting a numeric result.

Compare the [Kotlin result cases](../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegResultTest.kt)
with the native results. They vary the status, copied byte count and recorded
write failure independently.

## Exports and packaging

[Gradle](../build.gradle.kts) requests `screenstream_jpeg`, enables weak API
references and selects `armeabi-v7a`, `arm64-v8a`, `x86` and `x86_64`.
[CMake](../src/main/cpp/CMakeLists.txt) requires the weak API flag, enables C++17,
hides symbols, links `jnigraphics` and applies `--no-undefined` and the
[version script](../src/main/cpp/screenstream_jpeg.map.txt) exposing only
`JNI_OnLoad`. Inspect the [emitted artifacts](05-testing.md#native-artifact-evidence)
before claiming packaging, export, loading or shrinking results.
