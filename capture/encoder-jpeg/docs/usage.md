[Overview](../README.md) · Usage · [Architecture](architecture.md)

# Using ScreenStream JPEG Capture

ScreenStream JPEG Capture combines the Capture Engine with a JPEG encoder to turn an Android `MediaProjection` into complete JPEG images. Your app creates a session, chooses image and timing settings, registers a frame consumer, and starts capture. During the run it can change those settings and observe state, statistics, and diagnostics.

## Contents

- [Prepare the Android host](#prepare-the-android-host)
- [Run a capture session](#run-a-capture-session)
- [Handle JPEG frames and consumers](#handle-jpeg-frames)
- [Change image settings and timing](#change-capture-parameters)
- [Configure a session and its capture metrics](#configure-a-session)
- [Monitor state, statistics, and diagnostics](#monitor-capture)
- [Handle errors and retry suspended capture](#handle-errors-and-recovery)
- [Look up session operations](#api-reference)

## Prepare the Android host

Follow the engine's [Android host and projection handoff requirements](../../engine/docs/usage.md#prepare-the-android-host)
when creating a session with `ScreenCaptureEngine.createSession()`.

## Run a capture session

Create and retain one `JpegEncoder` for this run. To receive JPEGs from the start, register a frame consumer
with `jpeg.registerFrameConsumer()` before calling `session.start(initialParameters)`. Keep the returned
`JpegFrameRegistration` so you can [remove or replace the consumer](#replace-or-remove-the-consumer).
Only one registration may be unresolved at a time. See [frame handling](#handle-jpeg-frames) for what to copy.

### Complete lifecycle integration

Use the engine's [lifecycle integration](../../engine/docs/usage.md#complete-lifecycle-integration) for
the owning coroutine and projection cleanup on factory failure. `initialParameters` is the desired
`ScreenCaptureParameters`. Choose the [backend mode](#session-configuration) and initial `JpegOptions` when
creating the encoder.

`enqueueOwnedFrame` is your app's image handoff. `reportCaptureProblem` handles capture problems, and
`reportShutdownProblem` handles a failure from `stop()`. All three must return promptly. The image handoff
runs on a JPEG worker. Both reporters run on the calling coroutine's dispatcher, with shutdown reporting
inside `withContext(NonCancellable)`. Your app chooses queue capacity and overflow behavior and dispatches
UI work to the main thread.

```kotlin
// This session owns the projection and controls one capture run.
val jpeg = JpegEncoder(initialOptions = JpegOptions(quality = 80))
val session = ScreenCaptureEngine.createSession(context, mediaProjection, encoder = jpeg)
// Keep the handle so cleanup can stop and await this consumer.
var registration: JpegFrameRegistration? = null
try {
    registration = jpeg.registerFrameConsumer { frame ->
        // JPEG worker: copy before returning; the app handoff must not block.
        enqueueOwnedFrame(frame.toByteArray(), frame.outputInfo, frame.encoderOptions.quality)
    }
    session.start(initialParameters)
    // Active means an applied configuration, not that a JPEG already exists.
    val terminal = session.state.first {
        it is ScreenCaptureState.Stopped || it is ScreenCaptureState.Failed
    }
    if (terminal is ScreenCaptureState.Failed) {
        reportCaptureProblem(terminal.problem)
    }
} catch (failure: ScreenCaptureException) {
    reportCaptureProblem(failure.problem)
} finally {
    // Covers registration/start failure and cancellation after creation.
    withContext(NonCancellable) {
        try {
            session.stop()
        } catch (failure: ScreenCaptureException) {
            reportShutdownProblem(failure.problem)
        } finally {
            // Await this consumer before releasing resources its callback uses.
            registration?.unregister()
        }
    }
}
```

`reportCaptureProblem` receives the problem from a `ScreenCaptureException` thrown by startup or from a
terminal `Failed` state. `reportShutdownProblem` receives the problem from a `ScreenCaptureException` thrown
by `stop()`. Registration throws `IllegalStateException` when admission is closed or another registration
is unresolved. The example lets `CancellationException` propagate after cleanup, including when a normal
stop wins before startup success is settled. See the [Engine startup example](../../engine/docs/usage.md#startup-details)
for handling that case as normal completion.

Cleanup waits for `stop()` and then `unregister()` even after caller cancellation. These waits have no deadline.
If the app omits `unregister()`, keep resources used by its callback alive until the callback is known to have returned.

### Startup details

JPEG startup includes readiness of the prepared encoder input layout. A JPEG frame or consumer callback can follow startup or arrive
before the caller resumes. The [engine startup contract](../../engine/docs/usage.md#startup-details) determines
readiness confirmation, the startup deadline and how cancellation or a competing terminal outcome settles start.

### Share control with the app lifecycle

Apply the engine's [app lifecycle and prelaunch cancellation contract](../../engine/docs/usage.md#share-control-with-the-app-lifecycle)
to your JPEG session. Completion of that coroutine or its prelaunch stop hook does not prove that an
independently owned registration has drained. Keep and await each registration whose callback uses
resources that your app plans to release.

### Stop a capture run

Follow the [engine stop contract](../../engine/docs/usage.md#stop-a-capture-run) for each JPEG session.
JPEG closes delivery admission as part of stopping the run. Normal return can precede the exit of an
entered consumer callback.

Use the engine's [nonawaiting stop and next-run rules](../../engine/docs/usage.md#stop-a-capture-run)
when calling `requestStop()` or creating a later session. JPEG also closes consumer-registration
admission before `requestStop()` returns. Use a fresh `JpegEncoder` for the later run. An entered callback
can outlive the session and overlap that run. Await the old registration's [`unregister()`](#replace-or-remove-the-consumer)
before releasing resources its callback uses.

## Handle JPEG frames

A frame consumer receives one complete JPEG at a time through an `EncodedJpegFrame`. Its callback runs on a JPEG worker thread. Callbacks for one registration do not overlap, but later callbacks may run on different threads. A callback can begin before `registerFrameConsumer()` returns, so initialize every value it uses before registering it.

Each encoder has one delivery slot. While a callback is waiting to enter, executing, or settling its handoff,
JPEG skips later offers. Capture can continue without a registered consumer. Keep the callback short and use
app-owned storage for work that will continue after it returns.

The callback examples below are alternatives to the callback in the [lifecycle example](#complete-lifecycle-integration). Use one there, or [unregister the current consumer](#replace-or-remove-the-consumer) successfully before registering another; a session accepts one unresolved registration at a time.

> [!WARNING]
> An `EncodedJpegFrame` is borrowed. Read its instance properties and call its copy methods only inside the receiving callback and on that callback's thread. Afterward, or from another thread, they throw `IllegalStateException`. Copy the bytes and read the metadata you need before the callback returns.

### Copy bytes and metadata together

`toByteArray(): ByteArray` returns a new app-owned array of exactly `byteCount` bytes. Read immutable metadata in the same callback and hand the two values off together:

```kotlin
val registration = jpeg.registerFrameConsumer { frame ->
    val ownedJpeg: ByteArray = frame.toByteArray()
    val outputInfo = frame.outputInfo
    val quality = frame.encoderOptions.quality
    enqueueOwnedFrame(ownedJpeg, outputInfo, quality)
}
```

The copied payload has MIME type `image/jpeg`. Your app owns the copied array and decides its access, transport, storage, retention, and deletion policy. The immutable `CaptureOutputInfo` value read in the callback may also outlive the callback; the `EncodedJpegFrame` may not.

### Reuse app storage

`copyTo(destination: ByteArray, destinationOffset: Int = 0): Int` copies the complete JPEG and returns `byteCount`.

```kotlin
var reusable = ByteArray(0)

val registration = jpeg.registerFrameConsumer { frame ->
    if (reusable.size < frame.byteCount) {
        reusable = ByteArray(frame.byteCount)
    }

    val copied = frame.copyTo(reusable)
    consumeBeforeReturn(
        jpeg = reusable,
        byteCount = copied,
        outputInfo = frame.outputInfo,
        quality = frame.encoderOptions.quality,
    )
}
```

Only `destinationOffset until destinationOffset + byteCount` is written. The complete range is validated before
copying. A negative offset or insufficient remaining space throws `IndexOutOfBoundsException` and leaves the
destination unchanged. A later callback may overwrite a reused array. Hand it to asynchronous work only if
the buffer stays reserved until that work finishes.

### Read frame identity and output information

An *output commit* accepts freshly encoded bytes as session output, even when no consumer receives them. A new consumer may first receive a compatible cached commit while the session is `Active`. It reuses the bytes, identity, and metadata without a new encode or commit. A `frameRate`-only change can preserve that cache, so its metadata may precede the current `Active.outputInfo`; the next fresh commit carries the currently applied settings.

| `EncodedJpegFrame` member | Meaning |
| --- | --- |
| `byteCount: Int` | Positive byte count of the complete JPEG. |
| `sequence: Long` | Session-local commit sequence starting at 1. It never wraps or repeats across fresh commits. A consumer may see gaps, and its first value can be greater than 1. Exhaustion offers `InternalFailure` as the run outcome, subject to terminal priority. |
| `outputTimestampElapsedRealtimeNanos: Long` | Nonnegative [elapsed-realtime](https://developer.android.com/reference/android/os/SystemClock#elapsedRealtimeNanos()) sample used for the output commit, including deep sleep. Equal timestamps are valid. It is not a source-capture or callback-entry time. |
| `outputInfo: CaptureOutputInfo` | Applied parameters and geometry for these bytes. |
| `encoderOptions: JpegOptions` | `encoderOptions.quality` is the JPEG quality hint committed with these bytes. |

The [applied capture descriptor](../../engine/docs/usage.md#applied-output-information) defines
`CaptureOutputInfo` and its immutable geometry values. Read JPEG quality separately from the same
borrowed frame. Cached-first delivery retains its original quality along with those values and bytes.

`Active.outputInfo` can describe an applied configuration before any JPEG exists. Use the frame's own descriptor when interpreting its bytes.

### Replace or remove the consumer

Keep the handle returned by `registerFrameConsumer()`. `unregister()` closes new offers and prevents a
scheduled callback from entering if its worker has yet to claim entry. A worker that claimed entry first may
invoke the callback body after closure, and `unregister()` waits for its return. On successful return, you can
release resources used by that callback and register a replacement while registration admission is open.
Repeating a successful call is safe.

The old delivery handoff can stay occupied after successful unregister. If the replacement's first eligible cached-frame check finds a compatible frame while that handoff is occupied, the opportunity counts once in `droppedDeliveries.byHandoffBusy`. The replacement can receive a later fresh output. A compatible cached frame can still be delivered if the handoff is free when the first eligible check runs.

```kotlin
val firstRegistration = jpeg.registerFrameConsumer { frame ->
    handleFirstConsumerFrame(frame)
}

// Later, from application control flow outside the callback:
firstRegistration.unregister()
releaseFirstConsumerResources()

val replacementRegistration = jpeg.registerFrameConsumer { frame ->
    handleReplacementFrame(frame)
}

// Later still:
replacementRegistration.unregister()
```

Run the replacement steps from suspending app control code. If shutdown begins between the first `unregister()` and the replacement call, `registerFrameConsumer()` throws `IllegalStateException`.

The lifecycle example waits only for the registration stored in its cleanup. If you replace the consumer, retain and await each replacement registration before releasing resources used by its callback; completion of the original coroutine does not prove those callbacks have finished.

Capture can continue without the registration. Unregistration remains available after session stop or failure
and waits for the registration's callback independently of Engine and codec cleanup. Cancellation ends only the
caller's wait. Delivery stays closed. Await the same registration from a live coroutine if you still need proof
of callback completion.

Never call `unregister()` from its own callback or block that callback waiting for unregister elsewhere. A callback has no deadline.

### Callback failures

A callback `Exception`, including `CancellationException`, leaves the registration available for later offers
unless unregistration or cutoff has begun. JPEG increments `droppedDeliveries.byCallbackFailure` if it records
the failure before final statistics freeze. Other throwables follow ordinary Kotlin/JVM propagation. An escaping
callback `Error` revokes the borrow and can leave the handoff occupied and `unregister()` pending.

A definite dispatch rejection releases the unentered handoff and offers a session-wide `InternalFailure` to
Engine [terminal selection](../../engine/docs/usage.md#lifecycle-states). On ordinary callback exit, JPEG records
return before reporting diagnostics. If an `Exception` escapes diagnostic reporting, JPEG offers `InternalFailure`.
JPEG releases the handoff when the reporting path exits. If a reporting call never returns, the handoff can stay
occupied even though `unregister()` can establish that the callback returned.

## Change capture parameters

Follow the engine's [update admission, desired-value and concurrency contract](../../engine/docs/usage.md#change-capture-parameters).
Keep an app-owned `ScreenCaptureParameters` value and update it through the capture session. Change
quality on the JPEG encoder. A capture edit and a quality edit can take effect at different frames.

```kotlin
desired = desired.copy(rotation = Rotation.Degrees90)
session.updateParameters(desired)
jpeg.updateOptions(JpegOptions(quality = 85))
```

Handle a capture update race as described by the engine contract. An already offered JPEG callback can
begin later with the exact bytes, geometry and quality that were offered.

### Image and geometry

The [engine applies all image transforms](../../engine/docs/usage.md#image-and-geometry) before the JPEG
encoder receives RGBA. Interpret a delivered JPEG using `frame.outputInfo` and `frame.encoderOptions.quality`.

### Frame timing

Capture uses the engine's [fresh-image cadence](../../engine/docs/usage.md#frame-timing). JPEG also caps
fresh output commits under `MaxFps` using its own history. `Auto` and `SamplingInterval` add no JPEG
commit delay. Pacing is best effort without catch-up bursts. Adopting a different `frameRate` resets
both histories. An equal-parameter retry preserves them, and cached-first delivery consumes neither.
Callback timing also depends on handoff availability.

### JPEG encoding

- **`JpegOptions.quality` — default `80`.** Values in `0..100` (`JpegOptions.Defaults.QUALITY_RANGE`) are JPEG encoder quality hints. `JpegEncoder(initialOptions = …)` sets the starting value. Higher values usually preserve more detail and may make larger files. A value does not promise identical bytes across devices or backends.

Call `jpeg.updateOptions()` before attachment or while ordinary admission is open. An equal update or
an update after admission closes has no effect. A filled input selects its quality when submitted to the
encoder, so a read already in progress may use the new quality. JPEG discards unpublished output from
an earlier setting and clears its cached frame. A change keeps the current Engine revision, output cadence
and normal capture opportunities. The next JPEG requires a filled input under the new setting.

Read the committed quality from `EncodedJpegFrame.encoderOptions.quality` during its callback and use
`outputInfo` for the applied capture geometry. Compare both when interpreting the delivered bytes.
[Pacing-only changes](#read-frame-identity-and-output-information) have different cached-output behavior.

If Android's framework compressor (`Bitmap.compress()`) returns `false` and JPEG safely discards the result, that frame is dropped and the framework encoder stays in use for later frames. The drop contributes to `frameProductionDrops.byFailure` if processed before final statistics freeze.

### Color assumptions and limits

JPEGs are opaque and top-down. The engine's [color assumptions and limits](../../engine/docs/usage.md#color-assumptions-and-limits)
govern RGBA input, including nominal SDR/sRGB, grayscale conversion and rejection of explicitly observed
Display P3. JPEG compression can change the decoded channel values in addition to any shader precision effects.

## Configure a session

### Session configuration

Select the JPEG backend mode with `JpegEncoder()`. Pass the encoder to the engine's session factory.
Supply [`captureMetricsSource`](../../engine/docs/usage.md#select-capture-metrics) when using a custom source.

`JpegBackendMode.Auto`, the default, selects Native when available and supported. `FrameworkOnly`
uses Android's framework JPEG encoder and makes no calls to the optional native backend.

To select Framework in the lifecycle example, construct one JPEG encoder and retain it for registration and statistics:

```kotlin
val jpeg = JpegEncoder(backendMode = JpegBackendMode.FrameworkOnly)
val session = ScreenCaptureEngine.createSession(
    context = context,
    mediaProjection = mediaProjection,
    encoder = jpeg,
)
```

`Auto` uses Framework when `System.loadLibrary` throws the exact base `UnsatisfiedLinkError` or a
`SecurityException`. Sessions that share the SDK's defining class loader share this load classification.
If the library loads, `Auto` uses Framework when the compressor probe reports no support, as on API 24–29.

While the run is open, a safely settled Native compressor rejection drops the frame without retry and
disables Native for the rest of the session. This can happen even if the rejected frame has become obsolete.
The Engine must reestablish encoder input readiness before Framework can encode a later frame. Other Native
failures follow the normal failure rules. Both backends share the public output contract. JPEG bytes can differ.

### Select capture metrics

The [engine metrics source contract](../../engine/docs/usage.md#select-capture-metrics) also applies to JPEG sessions. A committed JPEG keeps the dimensions of its own applied descriptor.
A JPEG committed after Android reports a resize but before adoption can still use the previous geometry.

### Custom capture metrics

The [engine custom-source contract](../../engine/docs/usage.md#custom-capture-metrics) also applies to a source passed through this composition.

## Monitor capture

The Engine session exposes read-only `state`, capture `stats` and `diagnosticEvents` flows. The [Engine observation contract](../../engine/docs/usage.md#monitor-capture)
defines independent snapshots, collector failure and safe handoff from observers. The JPEG encoder's separate `stats`
flow reports encoding, commits and delivery.

### Lifecycle states

Use the engine's [lifecycle states](../../engine/docs/usage.md#lifecycle-states). Reported
`requestedParameters` and `CaptureOutputInfo.parameters` contain capture properties. A quality-only
update leaves capture state and its revision unchanged. Read actual quality in the offered `EncodedJpegFrame`.
A previously admitted callback can finish after a settings change, reconfiguration or terminal transition.

### Statistics

`jpeg.stats` is a conflated `StateFlow<JpegEncoderStats>` with an initial zero snapshot. These immutable
cumulative snapshots compare by value. Engine publishes separate [capture statistics](../../engine/docs/usage.md#statistics).
Frame counts and drop fields are `Long`, `averageCommittedFps` is `Double`, durations are `Duration`, and
byte counts are `Int`.

| Field | Meaning |
| --- | --- |
| `encodedFrameCount` | Successful JPEG encodes, including successful results later discarded as stale. Cached-first delivery does not add to it. |
| `committedFrameCount` | Fresh output commits, with or without a consumer. Cached-first delivery does not add to it. |
| `frameProductionDrops.byStaleWork` | Otherwise-successful fresh work discarded because it became obsolete. |
| `frameProductionDrops.byFailure` | Failed codec processing after transfer, including obsolete work accepted before final freeze. |
| `frameProductionDrops.total` | Saturating sum of the two production-drop fields. Source coalescing, pacing skips, and output without a consumer are excluded. |
| `droppedDeliveries.byHandoffBusy` | Delivery opportunities skipped because the prior callback handoff was occupied. |
| `droppedDeliveries.byCallbackFailure` | Entered callbacks that threw an `Exception` and were accepted for accounting. |
| `droppedDeliveries.total` | Saturating sum of both delivery-drop fields. Producing without a consumer is not a delivery drop. A definitely rejected callback submission is not counted as a delivery drop; see [Callback failures](#callback-failures). |
| `averageCommittedFps` | Finite, nonnegative rate from first to latest output commit. Its span includes suspension and deep sleep. It is zero with fewer than two commits or no positive interval. |
| `averageEncodingDuration` | Finite, nonnegative mean of successful real encodes, including successful stale work; zero without a sample. |
| `lastEncodedByteCount` | Latest successful encoded-size sample, including successful stale work; zero before the first encode. |
| `averageEncodedByteCount` | Rounded nonnegative mean of successful encoded sizes, capped at `Int.MAX_VALUE`; zero before the first encode. |

Counters and totals saturate at `Long.MAX_VALUE`. The FPS is `(committedFrameCount - 1)` divided by the first-to-latest commit span in seconds. It stays unchanged during idle periods. Work processed outside `Active` can still contribute before final freeze.

Activity while `Active` can sample changed measurements once one elapsed second has passed since the last
sample, initially encoder attachment. There is no timer or catch-up. Logical cutoff freezes eligible JPEG
evidence and requests asynchronous publication. After Engine stop, `jpeg.stats.value` gives the latest snapshot
already published. If the worker rejects the publication task, the frozen snapshot can remain unpublished and an
earlier value can persist. Engine and JPEG have separate freeze points and conflated flows. A terminal race can
put different evidence in the two snapshots. Physical callback and codec retirement remain independent of
statistics publication.

### Diagnostics

The engine publishes the [diagnostic flow](../../engine/docs/usage.md#diagnostics). Codec and delivery
diagnostics provide context. Use operation results and the session state to establish progress or cleanup.

## Handle errors and recovery

Constructing `JpegOptions` rejects quality outside `0..100` with
`IllegalArgumentException`. The engine's [error and recovery contract](../../engine/docs/usage.md#handle-errors-and-recovery)
defines capture validation, recoverable suspension, failure categories and terminal selection. Lowering
quality or selecting grayscale does not remove a current Display P3 rejection. Backend fallback follows
[session configuration](#session-configuration). Callback failure follows the separate
[delivery rules](#callback-failures).

### Retry suspended capture

Follow the [Engine retry contract and example](../../engine/docs/usage.md#retry-suspended-capture) to reevaluate
the current suspended `ScreenCaptureParameters`. JPEG options are independent of the equality check and the
retry. A change to JPEG options alone leaves suspended capture paused.

## API reference

### Session operations

The public JPEG types are in `io.screenstream.capture.jpeg`. The capture session and its operations and Flow
getters follow the [engine API contract](../../engine/docs/usage.md#api-reference).
`JpegFrameRegistration` is an identity handle. Registration is thread-safe and synchronous, without
waiting on capture, encoding, callbacks or cleanup. The suspending `unregister()` is main-safe.

| Operation | Contract |
| --- | --- |
| `JpegEncoder(backendMode: JpegBackendMode = JpegBackendMode.Auto, initialOptions: JpegOptions = JpegOptions())` | Select a [JPEG backend](#session-configuration) and starting options, then supply the encoder when creating the engine session. |
| `fun updateOptions(options: JpegOptions): Unit` | Submit new [JPEG options](#jpeg-encoding) independently of capture settings. |
| `fun registerFrameConsumer(consumer: (EncodedJpegFrame) -> Unit): JpegFrameRegistration` | Register before or after `start()` while registration admission is open and no other registration remains unresolved. Registration does not start capture. See [borrowed frames](#handle-jpeg-frames) and [consumer replacement](#replace-or-remove-the-consumer). An occupied or closing session rejects registration with `IllegalStateException`. |
| `JpegFrameRegistration` · `suspend fun unregister(): Unit` | [Consumer completion and cancellation](#replace-or-remove-the-consumer). Calling it from its own callback throws `IllegalStateException`. |
| `val stats: StateFlow<JpegEncoderStats>` | The latest published [JPEG statistics](#statistics), independent of the capture session's statistics. |
| `session.stop()` and `session.requestStop()` | [Engine shutdown and its completion boundary](#stop-a-capture-run). |

See [frame and geometry values](#read-frame-identity-and-output-information), [parameter types](#image-and-geometry), [metrics and observers](#custom-capture-metrics), and [flows, states, statistics, and diagnostics](#monitor-capture).
