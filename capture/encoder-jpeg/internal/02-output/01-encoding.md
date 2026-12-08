# Encoding

Encoding turns a completed Capture read into one immutable JPEG payload. It owns the reusable carrier, backend selection, codec resources, mutable assembly, and physical settlement. JPEG's output owner checks the exact Engine revision and admits completed payloads for publication. See the public [JPEG backend seam](../../docs/architecture.md#jpeg-backend-seam) and [immutable storage and frame identity](../../docs/architecture.md#immutable-storage-and-frame-identity).

## Contents

- [Responsibility boundary and owned state](#responsibility-boundary-and-owned-state)
- [Carrier loan and the Capture boundary](#carrier-loan-and-the-capture-boundary)
- [Backend selection and fallback](#backend-selection-and-fallback)
- [Framework and Native production](#framework-and-native-production)
- [Transactional segmented output](#transactional-segmented-output)
- [Immutable segmented storage](#immutable-segmented-storage)
- [Pre-submission construction failures](#pre-submission-construction-failures)
- [Reconciliation and operation results](#reconciliation-and-operation-results)
- [Failure containment and retirement](#failure-containment-and-retirement)
- [Implementation and verification](#implementation-and-verification)

## Responsibility boundary and owned state

One `EncodingOwner` exists per session. It exclusively owns:

- the installed checked RGBA layout and one compatible direct carrier;
- the carrier's exact loan/use state and active `JpegEncodingInput` capability;
- Framework/Native backend state and session-lifetime native backend health;
- reusable Framework Bitmap and optional row scratch;
- one exact reservation for preparation, production, or retirement, with no queue;
- one mutable transaction per encode and every tentative segment; and
- retirement obligations and late or nonreturning codec roots.

Engine owns capture and the revision fence. Encoding reports its private result after settling physical work. [Production](../01-session/01-production.md) owns currentness checks, pacing, cache, frame identity, and output accounting. [Delivery](03-delivery.md) owns callback handoff and the frame borrow.

The owner installs the exact operation before dispatching it to JPEG's shared cached workers. The operation's
runnable waits for acceptance before entering its task body once. Reentrant execution on the submitting thread
rejects the dispatch, even if dispatch then throws an ordinary exception. An accepted task can enter and finish
before submission returns. Acceptance alone leaves entry and return unproved. A definite rejection rolls back
only the unaccepted operation and restores its exact ready input, if any, for synchronous settlement. Only a
normal task-body return releases the exact reservation, before result reporting outside the owner gate. A
successor can be reserved while the earlier result is being reported. An escaping task failure or a
nonreturning task keeps its reservation. Codec occupancy remains independent of the output callback handoff and cadence.

Dispatch runs outside the owner gate. A worker that arrives early waits on the operation's monitor and
restores any interruption after the decision. The worker leaves that monitor before running the task or
taking the owner gate, so waiting for acceptance cannot block admission, cutoff, or rejection rollback.

## Carrier loan and the Capture boundary

The carrier is one direct writable range whose capacity is exactly the checked RGBA layout byte count, `4 * outputWidth * outputHeight`, within `Int.MAX_VALUE`. Allocation adopts the returned backing buffer before validating its shape, so a malformed range remains owned for retirement. Lending passes that same buffer through `Borrowed.buffer`. Lending, filled handback, codec entry, and return to idle reset its position to zero and limit to capacity. Engine validates the loan against the current layout, and the codec verifies the range before consuming it. The carrier moves through these states.

```text
idle -> loaned to Capture -> ready for Encoding -> entered codec -> idle
        loaned to Capture -> discarded -> idle
        ready for Encoding -> discarded -> idle
```

`JpegEncodingInput` is both the loan and the only capability allowed to settle it. It retains the exact carrier, direct buffer reference, and owner. The carrier's layout determines the byte count. Settlement requires the exact input and buffer identities at each ownership transition. Capture receives the writable buffer while Engine owns the handback decision. The [Engine read bridge](../../../engine/internal/01-session/03-production.md#read-bridge-and-production-progression) defines the settlement evidence. [JPEG production](../01-session/01-production.md#read-bridge-and-production-progression) follows the loan through codec submission and output.

Queue acceptance, cancellation, elapsed time, terminal state, and reference loss leave settlement due. Before Engine installs the Capture read request, it can discard the exact unentered loan directly. After installation, the matching physical return or definite rejection before entry permits handback. After codec entry, the exact carrier remains in use until its explicit release, including when compression never starts.

Managed retirement clears the JPEG carrier owner's reference to the direct buffer. The managed runtime governs reclamation. A native-malloc carrier retires only after the exact native free call returns normally. The owner marks `FreeAttemptClaimed` before calling JNI, preventing another attempt even when an uncontained throwable escapes. The native memory's lifetime ends at free regardless of Java references to its view.

## Backend selection and fallback

Framework JPEG uses Android's managed [`Bitmap.compress`](https://developer.android.com/reference/android/graphics/Bitmap#compress(android.graphics.Bitmap.CompressFormat,%20int,%20java.io.OutputStream)) path over the RGBA carrier. Native JPEG uses the optional registered JNI path and the platform's weak Bitmap compressor. `FrameworkOnly` selects Framework and bypasses optional library resolution and all Native JNI entry points.

A newly selected Framework runtime uses a managed direct carrier. A Framework runtime retains a native-malloc carrier only when it switched in place from Native.

The exhaustive `Auto` selection policy uses the requested mode, sticky library availability shared by sessions using the SDK's defining class loader, platform compressor support, the current compatible output plan and its RGBA layout and runtime, and the per-session `NativeHealthCell`. Device identity or allowlists, benchmarks, image scoring, diagnostics, memory prediction, and test results are excluded.

`Auto` distinguishes library-load unavailability from later failure. The exact base `UnsatisfiedLinkError` or any caught `SecurityException` from the narrow `System.loadLibrary` boundary is sticky clean unavailability and selects Framework. This includes a [`JNI_OnLoad` rejection](02-native-abi.md#exports-shrinking-and-packaging) reported as that base error. Classification uses exception types only. Other ordinary `Exception` values at that boundary poison availability and fail selection. Other `Error` types, including `UnsatisfiedLinkError` subclasses, propagate without publication. Capability and JNI failures occur after the load boundary and retain their own failure classification.

After a successful library load, the session makes a [platform capability probe](02-native-abi.md#facade-and-registered-methods) when it first needs to establish its health cell. A normal unsupported result selects Framework. A supported result selects Native with a native-malloc carrier. A disabled cell stays disabled for the lifetime of the session, including across runtime replacement. An enabled cell contradicting sticky clean unavailability is internal failure. An uncontained load throwable publishes no result, so a later call retries.

A coherent `SafeCompressorRejection` is the sole runtime fallback signal. The transition requires a cleanly aborted transaction and reusable codec and carrier resources. Encoding applies it only to the exact installed runtime and health cell, before any codec retirement request. Encoding disables Native, switches the installed runtime to Framework while retaining the carrier, and returns `TargetReadinessInvalidated`. The dropped frame is settled at that point. Framework becomes ready only after a later preparation and can encode a later admitted frame. Generic JNI, wire, ownership, transaction, and cleanup failures retain their ordinary failure handling.

Native-health disable is owner-wide evidence even if the rejected production became obsolete. [Engine's stale-result policy](../../../engine/internal/01-session/01-session.md#stale-results-and-owner-health) and [JPEG production accounting](../01-session/01-production.md#accounting-before-terminal-freeze) determine how that settled result affects readiness, cache, and counters before freeze.

## Framework and Native production

### Framework Bitmap adoption invariant

Framework accepts an adopted Bitmap for use only when both API bands prove exact dimensions, a mutable non-recycled software `ARGB_8888` Bitmap, and valid row/storage shape.

On API 24–25, the owner checks the common invariant without accessing API-26 color-management symbols. The [API-26 Bitmap API diff](https://developer.android.com/sdk/api_diff/26/changes/android.graphics.Bitmap) identifies `Bitmap.getColorSpace()` and the `ColorSpace` additions that begin at API 26.

On API 26 and later, use additionally requires a non-`HARDWARE` configuration and exact sRGB (`ColorSpace.get(ColorSpace.Named.SRGB)`). In both API bands, the row/storage checks require `rowBytes >= 4W`, nonnegative byte counts, checked `rowBytes * H <= Int.MAX_VALUE`, `byteCount == rowBytes * H`, and `allocationByteCount >= byteCount`.

The owner adopts the returned Bitmap before checking these properties. A Bitmap-validation `Exception`, or an `Exception` or `OutOfMemoryError` from row-scratch allocation, returns the adopted Bitmap as an owner residue for retirement. That residue prevents installing a replacement Bitmap over the unresolved owner.

Framework production reuses one mutable software `ARGB_8888` Bitmap. Tight RGBA rows use `copyPixelsFromBuffer`. Padded Bitmap rows use one reusable width-sized `IntArray` and `setPixels`. Row conversion reads R, G, and B by byte and constructs opaque ARGB integers, independent of the carrier buffer's byte order. A frame performs one RGBA transfer and one `Bitmap.compress(JPEG, quality, stream)` call. After a normal compression return, Framework closes the producer and checks its recorded fault before interpreting the codec Boolean. With a fault-free `false`, Encoding reports `CompressionRejected` only after Bitmap and carrier use settle and the transaction aborts cleanly. Framework remains ready. [Production accounting](../01-session/01-production.md#accounting-before-terminal-freeze) defines the drop and its Engine-facing settlement.

Native production passes tight, top-down, opaque RGBA with sRGB dataspace to the weak [NDK Bitmap compressor](https://developer.android.com/ndk/reference/group/bitmap#androidbitmap_compress) when the platform probe succeeds. JNI transfers segments synchronously into transaction-owned managed storage. [Managed invocation evidence](02-native-abi.md#managed-invocation-evidence) determines whether the transaction can commit or must abort after producer close and carrier settlement.

Both backends interpret the carrier as sRGB. The [Engine image contract](../../../engine/internal/02-capture/03-image-pipeline.md#color-and-readback) defines the pixels and the limits of upstream color conversion.

The [Native ABI contract](02-native-abi.md) owns registration, the wire protocol, and the configured export and packaging requirements.

## Transactional segmented output

Each encode owns one `ManagedEncodedTransaction`. Closing the producer ends write access and leaves the bytes tentative. Commit requires a successful codec outcome, a closed producer, positive checked byte count, exact segment normalization, and successful construction of `ImmutableEncodedPayload`. Commit transfers exclusive segment ownership to the immutable payload and removes all mutable producer references. On a returned failure path without a committed payload, Encoding attempts to abort the transaction. An unproved abort is an unsafe settlement failure. After successful commit, Encoding detaches the exact payload from the transaction before reporting a result. Retirement may suppress that result after detach. No returned result exposes tentative bytes.

Encoding may complete an immutable payload for stale production. [JPEG output commit](../01-session/01-production.md#output-identity-and-cache-compatibility) requires the current capture revision and JPEG settings.

Framework validates the full write range and cumulative length before writing. A nonempty write fills any available tail space first. If bytes remain, it allocates one segment with capacity `maxOf(acceptedByteCount, remainingByteCount)`, using the accepted count after the tail copy. A single-byte write needing a new tail uses `maxOf(acceptedByteCount, 1)`. If the new allocation fails, bytes already accepted into the old tail remain tentative and the transaction faults. The [Native writer](02-native-abi.md#native-writer-and-synchronous-transfer) prepares every required node before changing its accepted prefix, and synchronous transfer appends exact-length managed segments. Both backends retain full segments as-is through commit. Framework copies only a partially used tail, and consumers can explicitly copy the full payload into one contiguous array.

Transactions retain a sticky first fault and use checked cumulative `Int` length. Byte-count overflow records `ResourceExhausted`. A negative write length, malformed range, or ownership mismatch records internal failure. During codec production, a named segment, tail-normalization, or payload-construction allocation denial can be reported as `ResourceExhausted` only after codec and carrier use settle and the transaction aborts cleanly. Partial bytes never accompany a failure result.

### Transaction state and transfer

`ManagedEncodedTransaction` starts `Open`. Abort clears the tentative arrays and recorded cause while preserving the first failure kind. The exact committed payload can detach once by identity, without copying.

| State | Producer access | Close | Commit | Abort |
| --- | --- | --- | --- | --- |
| `Open` | Allows writes and other open producer operations. | Enters `ProducerClosed`. | Faults and returns `false`. | Enters `Aborted`. |
| `ProducerClosed` | Any operation that requires an open producer faults and throws. | Idempotent. | Enters `Committed` with positive, successfully frozen output. An empty or failed freeze faults and returns `false`. | Enters `Aborted`. |
| `Faulted` | Rethrows the recorded cause. | Preserves the fault. | Returns `false`. | Enters `Aborted`. |
| `Committed` | Throws the transaction failure signal. | Throws. | Throws. | Throws. |
| `Aborted` | Throws the transaction failure signal. | Throws. | Throws. | Returns `false`. |

The first failure kind and cause remain sticky while faulted. Containing an `OutOfMemoryError` propagated through a codec callback requires the identical error recorded by a named transaction allocation site. Allocation of segments, segment-list capacity, the outer frozen array, a normalized tail, and the payload wrapper have explicit containment. Output remains tentative until commit succeeds.

## Immutable segmented storage

`ImmutableEncodedPayload` adopts the supplied outer `Array<ByteArray>` and every inner array without copying. Constructor checks validate storage shape by requiring a positive `byteCount`, a nonempty outer array, nonempty segments, a cumulative length within `Int.MAX_VALUE`, and exact equality of that sum to `byteCount`. Codec success and transaction commit establish complete encoded output without parsing JPEG syntax.

Immutability depends on exclusive ownership transfer. The producer relinquishes every mutable alias to both array levels. Storage does not clone, flatten, pool, mutate, expose an iterator, or promise reclamation timing. `copyTo` computes `destinationOffset + byteCount` in `Long` and validates the entire destination range before its first write. A negative offset or insufficient space throws `IndexOutOfBoundsException` and leaves the destination unchanged. A valid copy writes the segments in order with `System.arraycopy` and returns `byteCount`. The internal storage helper `toByteArray()` allocates an exact array and calls `copyTo`. `EncodedJpegFrame.toByteArray()` checks the active borrow, allocates one exact caller-owned array, and copies through the payload's `copyTo`. Both paths preserve the JPEG-owned bytes. [Delivery](03-delivery.md#borrowed-frame-lifetime) owns the borrow.

`EncodedFrameRecord` retains a payload alongside immutable capture metadata, JPEG options, and output identity. [Production](../01-session/01-production.md#output-identity-and-cache-compatibility) explains how a fresh commit creates that identity and cached-first delivery reuses it. Cache and handoff retain the payload through its immutable interface.

## Pre-submission construction failures

Framework and Native production each construct their producer transaction before a `ProductionOperation` can be published or submitted. A contained transaction-constructor `OutOfMemoryError` becomes `ResourceExhausted` only after the exact ready input is settled through its own return path. Any other throwable from transaction construction, including an ordinary `Exception`, propagates by identity and leaves the ready loan retained. An ordinary `Exception` from constructing the backend attempt triggers synchronous loan settlement and reports internal failure. An `Error` or other non-`Exception` from that boundary propagates by identity with settlement unproved and the loan retained. None of these paths creates a production task, exposes tentative bytes, or invokes a production callback.

[`ENC-03`](../03-testing/02-verification-contracts.md#enc-03) maps the constructor-injection checks and adjacent failure paths.

## Reconciliation and operation results

Backend mode is fixed for the session. Preparation reuses a usable, backend-ready runtime with matching checked dimensions. A usable Framework runtime with a matching layout, idle carrier, and empty Bitmap-owner slot can prepare its Bitmap in place. This includes a runtime switched from Native to Framework that retains its native-malloc carrier. During that same-shape fallback, a Bitmap allocation failure before a Bitmap is returned leaves the runtime eligible to retry with the original carrier. An adopted Bitmap that fails validation or scratch setup remains owned and must retire before replacement.

A reported Bitmap setup failure for a newly created runtime leaves it retirement-only, even if no Bitmap was returned. The next preparation retires it before selecting a new runtime. Other replacements also retire the old Bitmap and carrier before allocating successors. After old-layout cleanup, preparation rechecks plugin cutoff before entering successor setup. An unproved release prevents setup and leaves the old resources retained.

During preparation, a named carrier, Bitmap, or row-scratch allocation denial reports `ResourceExhausted`. An adopted Bitmap remains owned for retirement if row-scratch allocation fails.

Preparation reports readiness or `EncoderInputFailure` through the exact `EncoderInputEvents.prepared` callback. Admission rejection reports failure inline. A rejected dispatch releases the unentered reservation and reports inline with the dispatcher cause if available. An accepted preparation reports once after normal task return releases its reservation. Cutoff before entry skips setup and reports a closed preparation failure after release. `EncoderSession.tryBorrow` requires a successfully prepared runtime, free operation reservation, and idle carrier.

Accepted codec work retains its exact private `EncodingResultCallback` until it releases the reservation. On definitive codec dispatch rejection, Encoding attempts cleanup inline and returns `EncoderInputFailure` without invoking that callback. Physical settlement can remain unproved. An accepted operation cut off before entry reports `SuppressedByCutoff` after clean local settlement. Encoding reports one of these results after ordinary return.

- `Encoded`, with one immutable payload and encode duration.
- `CompressionRejected`, for a safely settled Framework codec rejection.
- `TargetReadinessInvalidated`, after the settled Native rejection changes backend readiness.
- `Failed`, with the applicable stable problem and optional cause.
- `SuppressedByCutoff`, when accepted work is cleanup-only at retirement.

`EncodingInputSettlement.Transferred` hands settlement responsibility to JPEG. Acceptance alone gives no callback-delivery guarantee. [JPEG production](../01-session/01-production.md#read-bridge-and-production-progression) correlates the private callback with transfer and reports completion to Engine under the [public loan contract](../../../engine/docs/encoder-plugin.md#lend-and-return-an-input-buffer).

Successful duration evidence requires nonnegative start time, a finish no earlier than start, and checked subtraction. Framework samples immediately before the RGBA transfer and, on the success path, after compression and producer close but before Bitmap and carrier settlement. Native samples after carrier entry and again after returned invocation, producer close, and carrier settlement. Transaction commit follows those samples. Timing failure cannot be converted into a successful encode.

No result exposes carrier identity, backend name, transaction state, or tentative bytes.

## Failure containment and retirement

Each owner serializes setup, codec use, and retirement. On ordinary failure it attempts to close or abort producer access, finish Bitmap or native use, and return the exact carrier when proved. The normal task return releases operation occupancy before result reporting. An ambiguous or nonreturning operation can retain its task and owned resources. Unproved settlement prevents successor reuse.

Retirement closes new loans and codec work immediately. An exact outstanding loan or operation defers its start and keeps the affected resources rooted. A real late return can settle that work and make the resources eligible for retirement. After JPEG accounting freezes, a late result only settles its own work. With no runtime, retirement completes inline. Otherwise it retires an idle Framework Bitmap owner before its carrier. Bitmap recycle is attempted at most once. The owner clears the Bitmap and scratch only after `recycle()` returns normally and `isRecycled` is true. Unproved Bitmap release blocks carrier retirement.

A definitive retirement dispatch rejection records one failure and retains the runtime. The internal retirement callback receives the same recorded failure whether it was installed before or after the rejection.

`ScreenCaptureSession` exposes logical stop. `EncoderSession.requestClose()` requests physical close, while
the physical retirement result stays within the JPEG codec owner. JPEG fences output before requesting codec
retirement in both `requestCutoff()` and `requestClose()`, including a direct close after an Engine construction
failure. JPEG uses one carrier and a reusable Bitmap, with no same-frame backend retry, persistent native JPEG
payload, background native continuation, or zeroization promise. These choices bound the number of codec resources and preserve exact ownership for cleanup. Engine defines [dispatch and completion evidence](../../../engine/internal/01-session/02-coordination.md#dispatch-and-completion-evidence) and [stable problem mapping](../../../engine/internal/01-session/01-session.md#stable-problem-mapping).

## Implementation and verification

- [EncodingOwner](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/EncodingOwner.kt), [EncoderRuntime](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/EncoderRuntime.kt), and [RgbaCarrier](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/resources/RgbaCarrier.kt) own the operation reservation, layout preparation, loan identity, health, and retirement. [JpegWorkers](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkers.kt) supplies the shared pool for codec dispatch, consumer delivery, and stats publication. [EncodingResult](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/EncodingResult.kt) defines the private result.
- [FrameworkBitmapOwner](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/resources/FrameworkBitmapOwner.kt), [FrameworkJpegProduction](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/production/FrameworkJpegProduction.kt), and [NativeJpegProduction](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/production/NativeJpegProduction.kt) own acquisition, codec entry, and settlement. The [Native ABI](02-native-abi.md) extends the Native call boundary.
- [ManagedEncodedTransaction](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/transaction/ManagedEncodedTransaction.kt), its [Framework](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/transaction/FrameworkEncodedTransaction.kt) and [Native](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/encoding/transaction/NativeEncodedTransaction.kt) implementations, and [ImmutableEncodedPayload](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/storage/ImmutableEncodedPayload.kt) own commit and storage.
- [Verification contracts](../03-testing/02-verification-contracts.md#encoding-and-native-abi) `ENC-01`–`ENC-09` and [`STO-01`](../03-testing/02-verification-contracts.md#sto-01) map the relevant evidence. Focused [transaction lifecycle tests](../../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/ManagedEncodedTransactionLifecycleTest.kt), [pre-submission failure tests](../../src/test/kotlin/io/screenstream/capture/jpeg/internal/encoding/EncodingOwnerPreSubmissionFailureTest.kt), and [storage tests](../../src/test/kotlin/io/screenstream/capture/jpeg/internal/storage/ImmutableEncodedPayloadStorageTest.kt) cover those seams. Source inspection establishes the named allocation catches. Dynamic evidence requires the corresponding allocation failure to be exercised.
