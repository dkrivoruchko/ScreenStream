# Native JPEG ABI

This page owns the Kotlin/JNI/C++ packet, the evidence needed to interpret one invocation, and the native build configuration. [Encoding](01-encoding.md) owns backend selection, carrier loans, and transaction settlement. The [Engine image pipeline](../../../engine/internal/02-capture/03-image-pipeline.md#color-and-readback) defines the RGBA input. [Immutable segmented storage](01-encoding.md#immutable-segmented-storage) holds only committed managed bytes.

## Contents

- [Facade and registered methods](#facade-and-registered-methods)
- [Input descriptor and validation](#input-descriptor-and-validation)
- [Result block and wire statuses](#result-block-and-wire-statuses)
- [Native writer and synchronous transfer](#native-writer-and-synchronous-transfer)
- [Managed invocation evidence](#managed-invocation-evidence)
- [Error boundaries](#error-boundaries)
- [Exports, shrinking, and packaging](#exports-shrinking-and-packaging)
- [Implementation and verification](#implementation-and-verification)

## Facade and registered methods

The sole managed facade is `io.screenstream.capture.jpeg.internal.encoding.NativeJpegProcess`. Its logical library name is `screen_capture_engine`, with `libscreen_capture_engine.so` as the shared library filename. The library and the direct weak `AndroidBitmap_compress` platform function form the sole Native route. `System.loadLibrary` is the authoritative load operation. Wrappers for the registered JNI methods require a published `LibraryLoadStatus.Loaded` and never initiate loading themselves. The managed `newResultBlock()` allocates independently of library loading.

The facade's defining class owns one receiver and one library-load cell shared by its sessions. In the normal app integration this state is process-lived. The receiver retains no session or payload state. There is no alternate DSO name, reflective loader, explicit unload path, `dlopen`, `dlsym`, retained compressor function pointer, second facade, or compatibility packet. Each capability or compression call checks the weak compressor address under its own API-30 guard. A capability call that returns normally below API 30 reports unsupported. Selection and sticky load classification belong to [Encoding](01-encoding.md#backend-selection-and-fallback).

JNI registers four private instance natives in this order. These are JVM method descriptors, including their return types:

```text
nativeAllocateCarrier
(J)Ljava/nio/ByteBuffer;

nativeFreeCarrier
(Ljava/nio/ByteBuffer;)V

nativeHasWeakCompressor
()Z

nativeCompress
(Ljava/nio/ByteBuffer;JIIIIJIIILio/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink;Ljava/nio/ByteBuffer;)V
```

The sink's private method is `copyNativeSegment(Ljava/nio/ByteBuffer;I)V`. JNI resolves it on the supplied sink object before compression. An initially complete result enters synchronous transfer, which may stop before the final segment under the writer and sink rules below. Kotlin's helper delegates to the exact `NativeEncodedTransaction`; it does not retain the native view.

## Input descriptor and validation

`nativeCompress` receives these arguments in order:

1. Direct carrier `ByteBuffer` and signed 64-bit pixel byte count `B`.
2. Signed 32-bit width `W` and height `H` in pixels, row byte count, and Bitmap format.
3. Signed 64-bit Bitmap flags.
4. Signed 32-bit dataspace, compression format, and JPEG quality.
5. `NativeSegmentSink` and the direct result block.

For the current packet, `rowByteCount = 4W`, `B = rowByteCount * H`, and `0 < B <= Int.MAX_VALUE`. The Kotlin facade supplies Bitmap format `1` (`RGBA_8888`), flags `1L` (opaque alpha), dataspace `142671872` (sRGB), compression format `0` (JPEG), and quality in `0..100`. Pixels are tight, top-down RGBA. These constants describe nominal sRGB interpretation; they do not establish upstream color conversion.

Managed carrier validation requires a direct writable zero-position view with capacity and limit exactly `B`. JNI separately rejects null carrier/sink, nonpositive dimensions or byte counts, wrong constants or quality, inconsistent checked size arithmetic, a missing direct address, or direct capacity unequal to `B`. It resolves the sink method before compressor entry and narrows descriptor fields only after validation. Each of these rejections, a failed sink lookup, or an unavailable compressor completes an armed result block as `InternalFailure` with count `0`. Native does not inspect Java position, limit, or read-only flags: those are managed-side obligations.

`nativeAllocateCarrier(B)` checks `0 < B <= Int.MAX_VALUE` before allocating the range and creating its direct view. Native records the allocation address and a weak reference to the original view before returning it. Failure to create the view or register its identity frees the allocation and preserves any pending Java throwable. Encoding independently checks the layout and the returned view's exact shape.

`nativeFreeCarrier(buffer)` checks the direct range and requires the original view of a live allocation. Checking the object's identity and consuming the matching registration are serialized across calls. Foreign views and repeat frees fail with `IllegalArgumentException`. The `NativeMallocCarrier` owner still settles the loan before attempting release and makes one attempt only. The registration holds only a weak reference, so the carrier owner keeps the original view strongly reachable until the free call; a collected original view would make release fail as foreign. Managed references to the view cannot extend the native memory's lifetime. Encoded-segment views have the shorter call scope described below.

## Result block and wire statuses

Kotlin allocates a direct writable native-order buffer with capacity and limit exactly 16 bytes. Its absolute reads use two signed 64-bit words:

| Offset | Word |
| --- | --- |
| `0` | Produced byte count |
| `8` | Wire status |

Both begin at `-1` (`Pending`). Managed shape validation checks directness, writability, capacity, limit, and native byte order; it does not require position zero. Native's `ResultBlockWriter` arms only when `JNIEnv` is healthy, the result object is non-null, its direct address exists, and capacity is exactly 16. Native does not validate its Java limit, order, or writability.

An unarmed channel returns without writing; the original Pending words can remain even though JNI returned. For an armed completion, native writes produced count first and status last using field-wise `memcpy`, including when a Java throwable became pending after the address was captured. This is neither a C++ struct cast nor a cross-thread fence. Status-last is a same-task marker and does not establish invocation success on its own.

| Value | Meaning |
| --- | --- |
| `0` | `NativeTransferComplete` |
| `1` | `SafeCompressorRejection` |
| `2` | `NativeOutOfMemory` |
| `3` | `InternalFailure` |
| `4` | `JavaThrowable` |

Any other status, including Pending, decodes as `Unknown`. The wire count records bytes accepted by the native writer. The managed count records the prefix successfully copied and appended to the transaction. Rejection can report produced bytes with zero managed bytes; an interrupted transfer can report the complete native count and a shorter managed prefix. Neither creates a partial payload result.

## Native writer and synchronous transfer

One call-scoped `NativeSegmentWriter` owns a private singly linked chain of nodes with 65,536-byte payload capacity. Each node records its used byte count; every non-tail node is full. The writer maintains a checked total bounded by `INT_MAX`, a node count, an `Open → Frozen → Closed` lifecycle, and a sticky first fault. Its mutex protects chain changes; the fault cell uses relaxed atomic compare/exchange. These internal mechanisms do not permit a background compressor continuation after the call. The mutex serializes append, freeze, and free operations, but a pointer returned by `firstSegment()` remains valid only while its caller excludes close and other draining work. The JNI loop provides that exclusive drain scope; arbitrary concurrent drain/close is unsupported.

The callback requires a writer context. With that context, a zero-length append succeeds without changing the accepted bytes, including after a fault or freeze. For a nonempty append, the writer first rejects any existing fault, then checks lifecycle, data, and cumulative length, computes space left in its tail, and allocates every required new node before changing accepted bytes or links. Only after preparation succeeds does it copy into the old tail and new nodes, link the prepared chain, and advance the total. An allocation failure frees the temporary chain and preserves the previously accepted prefix. Named node-allocation failure or length overflow records `WriterFault::ResourceExhausted`. Descriptor or ownership contradictions record an internal fault.

After the compressor returns or a C++ compressor exception is contained, freeze validates exact chain shape and total byte count. Initial classification requires a successfully frozen writer without an internal fault. It checks for a pending Java throwable first (`JavaThrowable`), then writer resource exhaustion (`NativeOutOfMemory`), then a `JNI_EXCEPTION` or `ALLOCATION_FAILED` compressor result (`SafeCompressorRejection`), then `SUCCESS` with positive output (`NativeTransferComplete`). All other outcomes, including `BAD_PARAMETER`, unknown compressor results, and empty success, give `InternalFailure`.

Only an initially complete transfer enters the sink loop. JNI exposes the exact current node as a temporary direct view, calls the sink synchronously, deletes that local reference, and frees that exact front node. The sink requires a positive length and a direct view with position zero and capacity, limit, and remaining count exactly equal to that length. It allocates one exact managed array, copies once, appends it to the transaction, and only then advances the managed byte count.

A failed direct-view creation or a throwable from the sink stops transfer. JNI deletes any local view and attempts to free the exact front node. After a successful front release, a pending throwable gives `JavaThrowable`, and a null view without one gives `InternalFailure`. Failure to release the exact front node gives `InternalFailure` even with a pending throwable. Closing releases the remaining native tail; it does not reduce the produced count to the copied prefix. Final status requires coherent writer close. An internal close or chain contradiction gives `InternalFailure` even with a pending throwable. All encoded-segment views expire before their nodes are freed and must never escape their synchronous sink call. No native encoded payload persists after a clean call; only managed segments can later commit.

## Managed invocation evidence

Native samples its start time after exact carrier entry, then validates the input and allocates the result block before invocation. A contained pre-invocation `Exception` or validation failure takes the unsafe-failure path with a carrier-settlement and transaction-abort attempt. An `OutOfMemoryError` from result-block allocation escapes that boundary. `NativeJpegProduction` catches an ordinary invocation `Exception`, or the exact transaction-recorded allocation `OutOfMemoryError`, and records it independently of the wire. Other OOMs and other uncontained throwables propagate without an ordinary returned result. After a normal or explicitly contained exit, it closes managed segment input, settles the exact carrier, and records duration before classification and transaction commit or abort.

`NativeInvocationEvidenceCell` first requires all of the following:

- One recorded invocation exit and readable, correctly shaped result block.
- Proven exact carrier settlement.
- `0 <= produced <= Int.MAX_VALUE` and `0 <= copied <= produced`.
- A coherent producer: `ProducerClosed` with no fault, or `Faulted` with a recorded failure kind. Open, committed, or aborted state is not valid at this decision point.

With those prerequisites, the wire has these additional conditions:

- **Complete transfer:** no throwable or transaction fault, positive produced count, and `copied == produced`.
- **Safe rejection:** no throwable or transaction fault, and `copied == 0`. Produced count may be positive. Clean abort and owner settlement are still required before native health can be disabled.
- **Native OOM:** no throwable or transaction fault, and `copied == 0`; this is required resource exhaustion only after clean abort.
- **Java throwable:** an actual thrown value must exist, the transaction must have recorded `ResourceExhausted`, and the value must be an ordinary `Exception` or the identical `OutOfMemoryError` recorded at its allocation boundary. This also covers the transaction's checked capacity failure. A Java throwable status alone is insufficient.
- **Internal or unknown:** unsafe internal failure, regardless of otherwise plausible counts.

Missing, malformed, or contradictory evidence is unsafe internal failure. Producer-close, carrier-settlement, timing, or abort failure also prevents a safe result. A coherent complete transfer still needs successful transaction commit; a named commit allocation denial becomes resource exhaustion after abort. Only that final successful commit exposes an immutable payload. Wire values cannot turn a thrown invocation into a normal return, authorize fallback on generic JNI failure, or release an unproved carrier loan.

## Error boundaries

Every registered native entry is `noexcept` and contains C++ exceptions before they cross JNI. Only `nativeCompress` uses the wire. `nativeAllocateCarrier` returns a direct buffer or uses Java `IllegalArgumentException`, `OutOfMemoryError`, or `IllegalStateException` paths. `nativeFreeCarrier` returns `void` with Java argument/internal exception paths; `nativeHasWeakCompressor` returns a boolean or a Java internal exception. These entries do not invent wire statuses.

A caught C++ compressor exception, including `bad_alloc`, attempts to record `InternalFailure` in the writer's sticky first-fault cell. Without a prior writer resource-exhaustion fault, the wire reports `InternalFailure`. A prior resource-exhaustion fault stays recorded and follows the [initial classification order](#native-writer-and-synchronous-transfer). Successful freeze and coherent close with no pending Java throwable yield `NativeOutOfMemory`. Failed native freeze or close yields wire `InternalFailure`. Encoding reports `ResourceExhausted` for `NativeOutOfMemory` only after the [managed evidence and settlement checks](#managed-invocation-evidence) pass. Failure of those checks on a returned path yields managed `InternalFailure` and leaves the wire status as written. A C++ exception caught by the JNI compression entry or its transfer wrapper gives `InternalFailure`. Allocation entry translates its contained `bad_alloc` to Java OOM. Free and capability entries use internal Java exception paths for their contained native failures.

The four registered entries preserve an already-pending Java throwable. While it is pending, they may check exception state, delete owned local or weak global references, release owned native allocations, and write an armed result through its previously captured address. A status write leaves Java propagation intact.

[Encoding's fallback policy](01-encoding.md#backend-selection-and-fallback) owns the state transition after a safely settled rejection.

## Exports, shrinking, and packaging

The linker version map declares `JNI_OnLoad` as the sole public entry point of `libscreen_capture_engine.so` and localizes the remaining definitions. `JNI_OnLoad` obtains `JNIEnv` using `JNI_VERSION_1_6`, finds the exact facade class, registers the four methods above, and returns `JNI_VERSION_1_6`. Lookup, pending exception, or registration failure returns `JNI_ERR`. Its declaration omits `noexcept`. Its body catches every C++ exception and returns `JNI_ERR`.

On the normal AOSP load-failure reporting path, ART clears a pending `JNI_OnLoad` exception before converting the error message to a Java string. When `Runtime.loadLibrary0` receives a non-null error string from native loading, it throws a base `UnsatisfiedLinkError`. [Encoding](01-encoding.md#backend-selection-and-fallback) classifies that observed throwable as clean unavailability. [AOSP ART](https://android.googlesource.com/platform/art/+/6484611fd45e69db9f33f98bfd6864014b030ecf/openjdkjvm/OpenjdkJvm.cc#373), [AOSP libcore](https://android.googlesource.com/platform/libcore/+/de876a01b29230b877c9f408348c38a90ee724a5/ojluni/src/main/java/java/lang/Runtime.java#1090).

[CMake](../../src/main/cpp/CMakeLists.txt) requires `ANDROID_WEAK_API_DEFS=ON`, uses C++17 and hidden visibility, links `jnigraphics`, and applies `--no-undefined` plus the [version map](../../src/main/cpp/screen_capture_engine.map.txt). [Gradle](../../build.gradle.kts) supplies the weak-API setting and filters the native build to `armeabi-v7a`, `arm64-v8a`, `x86`, and `x86_64`. The [consumer rules](../../src/main/keepRules/rules.keep) use AGP's `src/main/keepRules` source set. They preserve the facade and sink binary names and retain the listed JNI members and their names, with member optimization allowed and descriptor classes included.

A packet change must keep Kotlin and C++ declarations, constants, registered names and JVM descriptors, sink lookup, writer and descriptor types, and consumer rules aligned. Registration binds each entry by name and descriptor. CMake tracks the export map as a link dependency so a map-only edit relinks the DSO. Exact build versions remain owned by the build files.

[`ABI-01`](../03-testing/02-verification-contracts.md#abi-01) defines the source inspection. In the emitted ELF, check the export surface and the weak `AndroidBitmap_compress` import. AAR and APK contents, ABI-specific loading, registration in a minified consumer, and 16-KiB alignment and runtime behavior have separate [native artifact checks](../03-testing/01-testing.md#native-artifact-evidence). Establish Native selection explicitly when verifying a registered `Auto` encode, since a successful `Auto` encode can come from Framework.

## Implementation and verification

- [NativeJpegProcess](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegProcess.kt), [NativeSegmentSink](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeSegmentSink.kt), and [NativeInvocationEvidenceCell](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/production/NativeInvocationEvidenceCell.kt) own the managed packet and classification.
- [JNI entry points](../../src/main/cpp/screen_capture_engine_jni.cpp), [native declarations](../../src/main/cpp/native_jpeg_runtime.h), and [native runtime](../../src/main/cpp/native_jpeg_runtime.cpp) own native validation, chain operations, and exception containment.
- [Verification contracts](../03-testing/02-verification-contracts.md#encoding-and-native-abi) `ENC-02`, `ENC-04`, `ENC-07`, and `ENC-09` identify the managed/native boundary checks. The [managed wire tests](../../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegProcessWireProtocolTest.kt) and [invocation evidence tests](../../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeInvocationEvidenceCellContractTest.kt) cover managed shape, status, and classification.
- The [host fake-JNI registration case](../../src/test/cpp/screen_capture_engine_jni_test.cpp#L668) checks the exact class and method packet and `JNI_ERR` paths. The [host JNI cases](../../src/test/cpp/screen_capture_engine_jni_test.cpp) and [native writer cases](../../src/test/cpp/native_jpeg_runtime_test.cpp) cover validation, transfer, bounds, and cleanup in the host harness.
- The [direct JNI device case](../../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegRuntimeTest.kt#L93) loads the library, calls the registered entries directly, and checks transfer counts, managed commit and detach, and decoded output. The [Auto Native device case](../../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegRuntimeTest.kt#L53) checks selected Native compression and exact carrier reuse and release. The [pre-API-30 device case](../../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegRuntimeTest.kt#L30) checks normal unsupported capability and Framework production after a successful load. Consult [test selection and commands](../03-testing/01-testing.md#commands-and-prerequisites) for runtime verification.
