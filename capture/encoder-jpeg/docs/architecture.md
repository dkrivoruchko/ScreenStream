[Overview](../README.md) · [Usage](usage.md) · Architecture

# JPEG Capture architecture

JPEG Capture composes the Capture Engine with a JPEG sink and output service to turn an Android
`MediaProjection` into complete JPEG frames. The [engine architecture](../../engine/docs/architecture.md)
owns host and projection handoff, lifecycle, topology, Control and Capture execution, graphics and readback.
[Usage](usage.md) owns the JPEG caller contract. The [internal guide](../internal/README.md) owns exact
algorithms, failure handling, native ABI and verification.

## Engine and JPEG wiring

The host passes a fresh `JpegEncoder` to `ScreenCaptureEngine.createSession()` under the
[Engine host contract](../../engine/docs/usage.md#prepare-the-android-host). The encoder creates one
`EncodingOwner` for the run. That owner prepares the requested input layout, retires incompatible resources
and lends input through the [Engine encoder contract](../../engine/docs/encoder-plugin.md#lend-and-return-an-input-buffer).

The application submits capture parameters to Engine and JPEG options to `JpegEncoder`. Engine
coordinates capture changes and equal retries. JPEG selects its settings at the filled-input submission.
Public capture state exposes capture parameters and applied geometry. The JPEG frame carries its own committed
encoding options. Engine owns capture revision validity and chooses the terminal outcome. `JpegOutput` checks
capture revision validity and its current settings before committing a new JPEG or offering a frame for delivery.

```mermaid
flowchart LR
    Host["App host"] -->|"projection · JPEG encoder"| Factory["ScreenCaptureEngine"]
    Factory --> Api["ScreenCaptureSession"]
    Host -->|"capture parameters"| Api
    Host -->|"JPEG options"| Output
    Api --> Control["Engine Control"]
    Control --> Capture["Engine Capture · RGBA read"]
    Sink["JPEG sink · loan and codec"] -->|"RGBA loan"| Capture
    Capture -->|"exact read return"| Control
    Control -->|"filled loan and applied capture revision"| Sink
    Sink -->|"tentative codec result"| Output["JpegOutput"]
    Control -->|"capture revision evidence"| Output
    Sink -->|"input readiness"| Control
    Output -->|"transferred input settlement, readiness invalidation or failure"| Control
    Output --> Handoff["JPEG delivery"]
    Handoff -->|"borrowed EncodedJpegFrame"| Host
```

The arrows show control and data flow. The engine coordinates Capture and the codec through exact links.
Each physical owner settles its own resources. The host uses the engine session and the JPEG module's
consumer API.

## Android capture and JPEG pipeline

### One final-size processing path

The engine combines source selection, crop, rotation, mirror, sizing and color processing in one final-size
GPU draw. It writes tight, opaque, top-down RGBA into the exact carrier lent by the JPEG encoder session. Logical
source geometry still defines the frame's capture coordinates and metadata. The [engine processing path](../../engine/docs/architecture.md#one-final-size-processing-path)
defines retained-edge sampling and source resizing. [Graphics validity and cleanup](../../engine/docs/architecture.md#graphics-validity-and-cleanup)
defines EGL validity and resource release.

### From read return to output

Engine hands the exact filled RGBA loan back with applied metadata and the capture-grant timestamp.
JPEG selects the options at handback and settles the transferred input when its candidate commits or is discarded.
A single pending commit bounds the work while the output waits for cadence. JPEG assigns the sequence and samples
the output timestamp at commit. Engine receives the input settlement, and the committed JPEG stays with the encoder
for caching and delivery.

## JPEG backend seam

JPEG reserves one codec operation at a time for preparation, encoding, or retirement, with no queue behind it.
The module's cached worker pool also executes consumer callbacks and stats publication. Codec admission and
callback handoff have separate reservations, and commit cadence has its own scheduler.

The Framework backend copies RGBA into a reusable Android bitmap, converting rows where needed, then writes JPEG bytes through [`Bitmap.compress()`](https://developer.android.com/reference/kotlin/android/graphics/Bitmap#compress) into managed segments. The Native backend uses a native RGBA carrier and NDK [`AndroidBitmap_compress()`](https://developer.android.com/ndk/reference/group/bitmap#androidbitmap_compress), available from API 30.

Native JPEG segments cross JNI through a synchronous borrowed view and are copied into managed arrays before the
native segment is freed. Counts and completion checks distinguish bytes accepted by the native writer from bytes
copied successfully. Only a complete successful transaction can become an immutable payload. See the
[native ABI contract](../internal/02-output/02-native-abi.md).

The backend mode is fixed at creation. `JpegBackendMode.Auto` separates native library availability from session
health. Sessions that share the SDK's defining class loader share the first classified library-load result. After a
successful load, each session probes platform compressor support when it first establishes Native health. Clean load
unavailability or a normal unsupported-compressor result selects Framework.

A safely settled Native compressor rejection can invalidate readiness and disable Native even if its frame has
become obsolete. Engine requests preparation again for later input, and Framework can reuse a compatible retained
native carrier. See [backend selection](usage.md#session-configuration) for the caller contract. Both backends
preserve the same public geometry, ownership, observation and delivery contracts.

## Frame ownership and bounded delivery

### Immutable storage and frame identity

Encoding builds tentative bytes inside
[`ManagedEncodedTransaction`](../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/transaction/ManagedEncodedTransaction.kt).
Closing the producer ends writes. A separate
transaction commit validates the payload, normalizes a partial tail where necessary, and transfers exclusive ownership
of the segment arrays into
[`ImmutableEncodedPayload`](../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/ImmutableEncodedPayload.kt).
The payload stays immutable through exclusive ownership, without flattening the segments into a second full JPEG array.

[`EncodedFrameRecord`](../src/main/kotlin/io/screenstream/capture/jpeg/internal/output/EncodedFrameRecord.kt)
pairs each committed payload with a sequence, output timestamp, `CaptureOutputInfo` and committed `JpegOptions`.
Cached-first delivery reuses the original bytes, sequence, timestamp, capture descriptor and options.

### Borrowed frames and app-owned bytes

Delivery lends an `EncodedJpegFrame` for the callback on that callback's thread. Return revokes access. Immutable
metadata values and copied bytes can outlive the callback. The encoder keeps ownership of the encoded payload, so
cached-first delivery can reuse it regardless of how the app retains its copies.

Callbacks for one registration are serialized on shared worker execution, without a promise that successive callbacks use the same physical thread. A callback already admitted when reconfiguration or shutdown begins keeps its original frame identity and metadata. See [frame handling](usage.md#handle-jpeg-frames).

### Backpressure and reusable JPEGs

The engine owns [source coalescing and fresh-image cadence](../../engine/docs/architecture.md#source-pacing-and-bounded-work).
On the JPEG path, a deferred encoded candidate keeps the production record occupied until it commits or is discarded.
Delivery permits one physical callback handoff across registrations for the run. While it is occupied, a later
eligible offer is dropped and counted.

The [JPEG commit cadence](usage.md#frame-timing) is independent of fresh-image grants. A cached-first offer still
requires a compatible committed frame, the current registration and a free handoff.

## Session lifecycle

The engine defines [startup, reconfiguration and terminal ordering](../../engine/docs/architecture.md#session-lifecycle).
The first usable configuration requires a prepared JPEG input layout. Startup can complete before the first encode
or callback. Closing ordinary admission prevents new output commits. Before terminal claim, JPEG cutoff fences
callbacks whose worker has yet to claim entry and freezes eligible accounting. A callback whose worker already
claimed entry can finish independently.

An entered callback or retained codec operation can outlive [logical engine stop](../../engine/docs/usage.md#stop-a-capture-run).
Successful `unregister()` independently proves that no callback for that registration may enter and every entered callback
has returned. The physical delivery handoff can remain occupied afterward. [Stop a capture run](usage.md#stop-a-capture-run)
and [consumer removal](usage.md#replace-or-remove-the-consumer) describe how the host waits for each boundary.

## Observation model

`session.stats` describes capture fills, readback and input drops. `jpeg.stats` describes successful codec work,
fresh commits and callback delivery. A successful encode can count even after its image becomes obsolete. Activity
drives publication, and the two flows freeze final accounting at separate boundaries. JPEG requests asynchronous
publication of its frozen snapshot at cutoff, so `jpeg.stats.value` can still hold an earlier snapshot when Engine
stop returns.

## Performance and memory design

The engine owns [capture-side pacing, readback and graphics reuse](../../engine/docs/architecture.md#performance-and-memory-design).
JPEG reuses compatible RGBA carriers, bitmap storage and backend state while they remain valid.

Segmented JPEG storage avoids an additional flattening copy, and cached delivery reuses a committed payload.
Deliberate copies remain at bitmap, codec-output, JNI and application ownership boundaries. `toByteArray()`
allocates a contiguous application copy. `copyTo()` writes into storage the application supplies.

Geometry and compressed size determine memory use within these concurrency bounds. Cached and borrowed frames can
retain different payloads, and the application owns its copies and queues. Late work and uncertain physical release
can keep the affected resources live after logical shutdown.
