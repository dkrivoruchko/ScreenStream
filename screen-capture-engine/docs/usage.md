Usage · [Architecture](architecture.md)

# Using ScreenStream Capture Engine

ScreenStream Capture Engine turns an Android `MediaProjection` into complete JPEG images. Your app creates a session, chooses image and timing settings, registers a frame consumer, and starts capture. During the run it can change those settings and observe state, statistics, and diagnostics.

In this guide:

- [Prepare the Android host](#prepare-the-android-host)
- [Run a capture session](#run-a-capture-session)
- [Handle JPEG frames and consumers](#handle-jpeg-frames)
- [Change image settings and timing](#change-capture-parameters)
- [Configure a session and its capture metrics](#configure-a-session)
- [Monitor state, statistics, and diagnostics](#monitor-capture)
- [Handle errors and retry suspended capture](#handle-errors-and-recovery)
- [Look up session operations](#api-reference)

## Prepare the Android host

The SDK supports Android API 24 and later. See the [module build configuration](../build.gradle.kts) for current build settings. Your app requests [media-projection consent](https://developer.android.com/media/grow/media-projection) and obtains a `MediaProjection` for each run. The SDK declares no permissions or app components and starts no service.

On Android 10 and later, apps targeting API 29 or later must have a `mediaProjection` foreground service running before calling `getMediaProjection()` and keep it running throughout capture. On Android 14 and later, apps targeting API 34 or later must obtain user consent before starting that foreground service. See the [`MediaProjectionManager` requirements](https://developer.android.com/reference/android/media/projection/MediaProjectionManager#getMediaProjection(int,%20android.content.Intent)) and the [foreground-service manifest permissions and launch restrictions](https://developer.android.com/develop/background-work/services/fgs/service-types#media-projection).

On Android 14 and later, apps targeting API 34 or later must obtain fresh user consent for each capture run and call `getMediaProjection()` only once per consent result. Pass the SDK a projection that has not been stopped and has not created a virtual display: the session registers its projection callback and creates the run's only virtual display.

> [!IMPORTANT]
> Supply a `MediaProjection` acquired in accordance with Android’s requirements for each `ScreenCaptureSession`; your app owns acquisition and consent policy. A successful `createSession()` transfers projection ownership to the session. From then on, only the session may use or stop that projection. If creation throws, your app retains ownership.

Android may exclude protected content, including windows marked [`FLAG_SECURE`](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE).

## Run a capture session

Creating a session gives the SDK ownership of the projection without starting capture. Register a frame consumer—the callback that receives JPEGs—and retain its `FrameConsumerRegistration`, then call `start()` with the initial parameters. A session accepts at most one start over its lifetime and one unresolved consumer registration at a time; [consumer replacement](#replace-or-remove-the-consumer) explains how to change the consumer. [Startup details](#startup-details) define what a normal return from `start()` confirms. Each callback borrows its `EncodedFrame` only for that call; [frame handling](#handle-jpeg-frames) explains what to copy.

### Complete lifecycle integration

Run this in a coroutine owned by your app's lifecycle, and cancel that coroutine when its owner no longer needs capture. `context` and `mediaProjection` come from your Android host setup. `initialParameters` is the `ScreenCaptureParameters` value to start with: `ScreenCaptureParameters()` for defaults, or settings built as in [Change capture parameters](#change-capture-parameters). Choose fixed options, such as the JPEG backend policy, when [creating the session](#session-configuration).

The host owns the `MediaProjection` until `createSession()` returns successfully. If the projection was acquired before launch and the coroutine never enters, or if `createSession()` throws, the host must call `mediaProjection.stop()` when abandoning the run. If you create the session before launch, install the completion hook shown in “[Share control with the app lifecycle](#share-control-with-the-app-lifecycle).”

`enqueueOwnedFrame` is your app's image handoff. `reportCaptureProblem` handles capture problems, and `reportShutdownProblem` handles a failure from `stop()`. All three must return promptly. The image handoff runs on an engine worker. Both reporters run on the calling coroutine's dispatcher; shutdown reporting runs inside `withContext(NonCancellable)`. Your app chooses queue capacity and overflow behavior and dispatches UI work to the main thread.

```kotlin
// This session owns the projection and controls one capture run.
val session = ScreenCaptureEngine.createSession(context, mediaProjection)
// Keep the handle so cleanup can stop and await this consumer.
var registration: FrameConsumerRegistration? = null
try {
    registration = session.registerFrameConsumer { frame ->
        // Engine worker: copy before returning; the app handoff must not block.
        enqueueOwnedFrame(frame.toByteArray(), frame.outputInfo)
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

`reportCaptureProblem` receives the problem from a `ScreenCaptureException` thrown by registration or startup, or from a terminal `Failed` state. `reportShutdownProblem` receives the problem from a `ScreenCaptureException` thrown by `stop()`. The example lets `CancellationException` propagate after cleanup, including a normal stop before startup success is settled; [Startup details](#startup-details) shows how to treat that case as normal completion. Cleanup awaits `stop()` and then `unregister()` even after caller cancellation. These waits have no deadline. If the app omits `unregister()`, keep resources used by its callback alive until the callback is known to have returned.

### Startup details

`start()` suspends without blocking the calling thread, so it is safe to await on the main thread. A normal return means an `Active` state has been assigned and startup success has been settled. Startup does not wait for a source image, a JPEG, or a consumer callback, and the state need not still be `Active` when the caller resumes. A frame callback can run before the caller resumes from a successful `start()`. Observing `Active` alone does not mean `start()` has completed: the engine checks that capture is still usable after publishing that state. If settings or capture conditions invalidate that check, `start()` remains pending until a later usable `Active` configuration or a terminal outcome.

A preparation failure before admission throws `ScreenCaptureException`. If a stop closes admission before an otherwise valid `start()` reaches the admission check, the call throws `IllegalStateException`, even if terminal state has not been published yet. After admission, a normal owner stop or Android projection stop that wins before startup success is settled makes `start()` throw `CancellationException`, and a failure that wins at that boundary makes it throw `ScreenCaptureException` with the selected problem. Both outcomes are possible even if `Active` was already observed and the caller's job is still active. Once startup success is settled, a later stop cannot revoke it.

The engine observes Android's projection-stop callback only after it registers that callback while opening capture. If Android has already revoked the projection by then, opening capture can fail startup instead.

First-`Active` eligibility lasts ten seconds from an elapsed-realtime sample taken inside `start()` before admission, including deep sleep. A readiness or expiry check must run to enforce it: a check at or after expiry, made before the first `Active` publication is reserved, can fail startup with `CaptureUnavailable`, and rejection of required startup scheduling can fail it with `InternalFailure`. Publication of `Active` and resumption of the caller can occur later. Reserving the first `Active` publication ends the window: if that `Active` is invalidated before startup success is settled, no new window starts, and `start()` stays pending without a deadline until a later usable `Active` or a terminal outcome.

Caller cancellation requests stop after admission, or before admission if the invocation enters and the session is still fresh. Cancellation of a repeated or race-losing call leaves the admitted run alone. A pre-admission failure can leave `NotStarted`. The session still owns the projection.

If your app wants normal stop during startup to finish without propagating `CancellationException`, distinguish it from caller cancellation. In the lifecycle example, replace the `session.start(initialParameters)` line with this block; keep its `ScreenCaptureException` handling, the terminal-state wait, and the `finally` cleanup:

```kotlin
try {
    session.start(initialParameters)
} catch (termination: CancellationException) {
    if (!currentCoroutineContext().isActive) {
        throw termination // Preserve caller cancellation.
    }
    // Normal stop before startup success was settled: finish without reporting a failure.
}
```

This is alternative handling for the one start call, not another call to `start()`.

### Share control with the app lifecycle

One app lifecycle owner should coordinate startup, parameter changes, consumer replacement, observation, and cleanup. Other app code may share the session: public synchronous operations and Flow getters are thread-safe, but they do not make an app's read–copy–update atomic. Serialize changes to the app-owned desired parameters. If startup runs in another coroutine, use the [running-or-terminal check](#change-capture-parameters) before submitting updates. Sharing the session reference lets other app code control the same run; the session still owns the projection. The handles have different roles. `ScreenCaptureSession` controls one run and exposes its settings and observations. `FrameConsumerRegistration` controls one consumer’s delivery lifetime. An app coroutine’s `Job` controls the calling coroutine; joining it waits for that coroutine to finish, not for an independently managed registration or every engine resource.

The primary example creates the session inside its coroutine body, so cancellation before the body enters cannot leave a newly created session behind. If your app instead creates a session before launching the owning coroutine, that body might never enter. Install a completion hook outside the launched body:

```kotlin
// session is the app-owned session created before the launch.
// captureJob owns the coroutine with the lifecycle try/finally shown above.
captureJob.invokeOnCompletion {
    session.requestStop() // Also covers cancellation before that body enters.
}
```

The body still needs its own `finally` cleanup. Installing the hook after a very fast completion invokes it immediately. The hook only requests stop; it does not await a previously registered callback. Retain and await any such registration separately if its resources must be released safely.

### Stop a capture run

Call `session.stop()` for every created session when capture is no longer needed, including one that never starts or whose startup fails. It suspends without blocking the calling thread, and every entered call requests shutdown even if its caller is already cancelled. Normal return confirms that new work and delivery are closed, final statistics and terminal state are assigned, startup is settled, and the projection stop call returned normally. Another run requires a new session and host-provided projection authority.

Repeated calls share the shutdown result. Cancelling a caller cancels only its wait; shutdown remains requested and another caller may keep waiting. The [lifecycle example](#complete-lifecycle-integration) uses `NonCancellable` to await cleanup after owner cancellation. A required shutdown dispatch or projection-stop failure throws `ScreenCaptureException` with `InternalFailure`, independently of the capture outcome; a session already in `Failed` can stop successfully. Required work that never completes can leave the wait pending.

A required shutdown dispatch can fail before terminal state and final statistics are assigned or the projection stop call is made.

Session completion does not await all resource cleanup or an entered consumer callback. Await the registration's [`unregister()`](#replace-or-remove-the-consumer) before releasing resources its callback uses. Android permission and foreground-service responsibilities remain with the [host](#prepare-the-android-host).

Use `session.requestStop()` when the calling context cannot suspend or later work does not depend on completion. It is idempotent, closes start, update, and registration admission before returning, does not await shutdown, and may publish terminal state before returning. The app can then start a new session with independent projection authority. Callbacks from the old and new sessions can overlap, so protect shared callback resources until the old registration's `unregister()` completes.

## Handle JPEG frames

A frame consumer receives one complete JPEG at a time through an `EncodedFrame`. Its callback runs on an engine-selected worker thread. Callbacks for one registration do not overlap, but later callbacks may run on different threads. A callback can begin before `registerFrameConsumer()` returns, so initialize every value it uses before registering it.

The engine does not queue delivery opportunities behind a busy consumer: they are dropped. Capture can continue without a registered consumer. Keep the callback short and use app-owned storage for work that will continue after it returns.

The callback examples below are alternatives to the callback in the [lifecycle example](#complete-lifecycle-integration). Use one there, or [unregister the current consumer](#replace-or-remove-the-consumer) successfully before registering another; a session accepts one unresolved registration at a time.

> [!WARNING]
> An `EncodedFrame` is borrowed. Read its instance properties and call its copy methods only inside the receiving callback and on that callback's thread. Afterward, or from another thread, they throw `IllegalStateException`. Copy the bytes and read the metadata you need before the callback returns.

### Copy bytes and metadata together

`toByteArray(): ByteArray` returns a new app-owned array of exactly `byteCount` bytes. Read immutable metadata in the same callback and hand the two values off together:

```kotlin
val registration = session.registerFrameConsumer { frame ->
    val ownedJpeg: ByteArray = frame.toByteArray()
    val outputInfo = frame.outputInfo
    enqueueOwnedFrame(ownedJpeg, outputInfo)
}
```

`EncodedFrame.JPEG_MIME_TYPE` is the `String` constant `"image/jpeg"`. Your app owns the copied array and decides its access, transport, storage, retention, and deletion policy. The immutable `CaptureOutputInfo` value read in the callback may also outlive the callback; the `EncodedFrame` may not.

### Reuse app storage

`copyTo(destination: ByteArray, destinationOffset: Int = 0): Int` copies the complete JPEG and returns `byteCount`.

```kotlin
var reusable = ByteArray(0)

val registration = session.registerFrameConsumer { frame ->
    if (reusable.size < frame.byteCount) {
        reusable = ByteArray(frame.byteCount)
    }

    val copied = frame.copyTo(reusable)
    consumeBeforeReturn(
        jpeg = reusable,
        byteCount = copied,
        outputInfo = frame.outputInfo,
    )
}
```

Only `destinationOffset until destinationOffset + byteCount` is written. The complete range is validated before copying; a negative offset or insufficient remaining space throws `IndexOutOfBoundsException` and leaves the destination unchanged. A later callback may overwrite a reused array. Do not hand it to asynchronous work unless ownership prevents reuse until that work finishes.

### Read frame identity and output information

An *output commit* accepts freshly encoded bytes as session output, even when no consumer receives them. A new consumer may first receive a compatible cached commit while the session is `Active`. It reuses the bytes, identity, and metadata without a new encode or commit. A `frameRate`-only change can preserve that cache, so its metadata may precede the current `Active.outputInfo`; the next fresh commit carries the currently applied settings.

| `EncodedFrame` member | Meaning |
| --- | --- |
| `byteCount: Int` | Positive byte count of the complete JPEG. |
| `sequence: Long` | Session-local commit sequence starting at 1. It never wraps or repeats across fresh commits. A consumer may see gaps, and its first value can be greater than 1. Exhaustion offers `InternalFailure` as the run outcome, subject to terminal priority. |
| `outputTimestampElapsedRealtimeNanos: Long` | Nonnegative [elapsed-realtime](https://developer.android.com/reference/android/os/SystemClock#elapsedRealtimeNanos()) sample used for the output commit, including deep sleep. Equal timestamps are valid. It is not a source-capture or callback-entry time. |
| `outputInfo: CaptureOutputInfo` | Applied parameters and geometry for these bytes. |

`CaptureOutputInfo` and its nested values are immutable and use structural equality.

| Property | Meaning |
| --- | --- |
| `parameters: ScreenCaptureParameters` | Applied settings. |
| `captureGeometry: CaptureGeometry` | Authoritative unrotated geometry with positive `widthPx`, `heightPx`, and `densityDpi`, all `Int`. |
| `appliedSourceRect: ImageRect` | Nonempty selected and cropped rectangle inside that geometry, before rotation and mirroring. `leftPx` and `topPx` are inclusive, `rightPx` and `bottomPx` exclusive. All are `Int`. |
| `finalImageSize: ImageSize` | Positive encoded `widthPx` and `heightPx`, both `Int`. |

`Active.outputInfo` can describe an applied configuration before any JPEG exists. Use the frame's own descriptor when interpreting its bytes.

### Replace or remove the consumer

Keep the handle returned by `registerFrameConsumer()`. `unregister()` closes admission for new delivery offers. An already admitted callback may still enter before cutoff. On successful return, every entered callback has returned and no callback from that registration can enter. You can then release its resources and, while registration admission remains open, register a replacement. Repeating a successful call is safe.

The old delivery handoff can stay occupied after successful unregister. If the replacement's first eligible cached-frame check finds a compatible frame while that handoff is occupied, the opportunity counts once in `droppedDeliveries.byConsumerBusy`. The replacement can receive a later fresh output. A compatible cached frame can still be delivered if the handoff is free when the first eligible check runs.

```kotlin
val firstRegistration = session.registerFrameConsumer { frame ->
    handleFirstConsumerFrame(frame)
}

// Later, from application control flow outside the callback:
firstRegistration.unregister()
releaseFirstConsumerResources()

val replacementRegistration = session.registerFrameConsumer { frame ->
    handleReplacementFrame(frame)
}

// Later still:
replacementRegistration.unregister()
```

Run the replacement steps from suspending app control code. If shutdown begins between the first `unregister()` and the replacement call, `registerFrameConsumer()` throws `IllegalStateException`.

The lifecycle example waits only for the registration stored in its cleanup. If you replace the consumer, retain and await each replacement registration before releasing resources used by its callback; completion of the original coroutine does not prove those callbacks have finished.

Unregistering does not stop capture or wait for all engine resources. It remains available after session stop or failure. Cancellation cancels only that caller's wait: delivery stays closed, but callback completion is unproven, so await the same registration again from a live coroutine if completion is still required.

Never call `unregister()` from its own callback or block that callback waiting for unregister elsewhere. A callback has no deadline.

### Callback failures

A callback `Exception`, including `CancellationException`, leaves the registration active when closure settles safely. The failure increments `droppedDeliveries.byCallbackFailure` only if it is accepted for accounting before final statistics freeze. Other throwables follow ordinary Kotlin/JVM propagation and can leave callback completion unproved.

Definite rejection of a current callback submission offers `InternalFailure` as the run outcome. After acceptance, a reporting failure can leave delivery blocked while the session keeps running; neither a retry nor a session failure is guaranteed. `unregister()` can still complete after a reporting failure if the engine records callback return or pre-entry cutoff and detaches the registration. Without that proof, the wait can remain pending. An entered callback has no deadline.

## Change capture parameters

Keep the settings your app wants in an app-owned `desired` value. `updateParameters()` submits that complete value; returning does not mean those settings are already producing images. `Active.outputInfo` reports the applied output configuration, and each frame’s `outputInfo` describes that particular frame.

Choose the starting value before the session’s single `start()` call and pass it as `initialParameters`:

```kotlin
var desired = ScreenCaptureParameters(
    outputSize = OutputSize.TargetSize(widthPx = 1280, heightPx = 720),
    frameRate = FrameRate.MaxFps(30),
)

val initialParameters = desired
```

After `start()` has returned successfully, app control code can request a change. Derive it from the latest desired value so omitted properties do not reset to defaults. Serialize this read–copy–update operation in the app:

```kotlin
desired = desired.copy(
    rotation = Rotation.Degrees90,
    colorMode = ColorMode.Grayscale,
)
try {
    session.updateParameters(desired)
} catch (_: IllegalStateException) {
    // The session began ending before it could accept this update.
}
```

The call is accepted once the engine enters its running phase and only before the session begins ending. The published state can briefly still be `Starting` when updates become acceptable; a state snapshot is not an atomic admission check. Before that running phase, or if shutdown wins the race, the call throws `IllegalStateException` and changes nothing. The call does not wait for state publication, reconfiguration, or a frame. A newer accepted change can supersede a request before the engine applies it. A callback accepted under older settings may still begin later; use its own metadata rather than assuming it reflects your newest request.

If startup is running in another coroutine, wait for a running state or an early terminal outcome before submitting updates. A pre-admission failure can leave `NotStarted`, so this state wait alone cannot detect it: handle startup exceptions in the owning coroutine, stop an abandoned session, and cancel the waiter when the attempt is over:

```kotlin
val readyOrTerminal = session.state.first {
    it is ScreenCaptureState.Running ||
        it is ScreenCaptureState.Stopped ||
        it is ScreenCaptureState.Failed
}

if (readyOrTerminal is ScreenCaptureState.Running) {
    try {
        session.updateParameters(desired)
    } catch (_: IllegalStateException) {
        // Shutdown can still win after the Running state was observed.
    }
}
```

`Running` includes `Active`, `Reconfiguring`, and `Suspended`. State collection can skip intermediate values, so waiting for `Active` alone can miss the first usable configuration. An early `Stopped` or `Failed` outcome skips the update; the owning lifecycle code handles that outcome. A successful direct `start()` call needs no additional readiness wait. Neither path prevents shutdown from winning a later update.

Parameter values are immutable and use structural equality. `ScreenCaptureParameters.DEFAULT` equals `ScreenCaptureParameters()`. `copy()` takes the same eight named properties as the constructor, retains omitted values, and returns a new validated `ScreenCaptureParameters`. [Validation and errors](#handle-errors-and-recovery)

After recovery or reconfiguration, the first delivered JPEG may use source content already available to the capture path; its pixels need not have been captured after recovery. Images can briefly appear scaled or positioned incorrectly while Android applies new geometry, without a fixed transient-frame count or convergence deadline. An equal update is normally a no-op; [Retry suspended capture](#retry-suspended-capture) explains its one recovery use.

### Image and geometry

- `sourceRegion: SourceRegion = SourceRegion.Full`. `LeftHalf` and `RightHalf` require at least 2 px of source width. `RightHalf` gets the extra column on odd widths.
- `crop: CropInsetsPx = CropInsetsPx.ZERO`. `CropInsetsPx(left: Int, top: Int, right: Int, bottom: Int)` removes nonnegative insets from the unrotated selection and must leave content.
- `rotation: Rotation = Rotation.Degrees0`. Choose `Degrees0`, `Degrees90`, `Degrees180`, or `Degrees270`. `Rotation.degrees: Int` is clockwise.
- `mirror: Mirror = Mirror.None`. Mirroring applies to the rotated image: `Horizontal` flips left and right, and `Vertical` flips top and bottom.
- `outputSize: OutputSize = OutputSize.ScaleFactor(0.5)`. `ScaleFactor(factor: Double)` requires a finite positive factor. It rounds each oriented dimension with `floor(dimension * factor + 0.5)` in binary64. A nonfinite result or one outside `0..Int.MAX_VALUE` is reported as `InvalidRequest`; valid results are clamped to at least 1 px. Integer rounding can slightly alter the aspect ratio.
- `OutputSize.TargetSize(widthPx: Int, heightPx: Int, contentMode: OutputSize.ContentMode = OutputSize.ContentMode.AspectFit)` takes positive dimensions. `AspectFit` uses one scale without padding and can upscale; it rounds the non-limiting dimension to the nearest pixel, rounding half-pixel ties up, with a 1 px minimum. `Stretch` uses the exact dimensions and can distort the image. For example, a full 1920×1080 source fitted into `TargetSize(widthPx = 1280, heightPx = 1280)` produces an unpadded 1280×720 image.
- `colorMode: ColorMode = ColorMode.Color`. `Color` preserves quantized pre-JPEG RGB. `Grayscale` applies the weighted conversion below.

The engine selects, crops, rotates, mirrors, resizes, applies color mode, and encodes. Cut edges repeat retained pixels during upscaling. Source selection cannot undo Android's upstream resampling or serve as a privacy-redaction boundary. See [output sizing](../internal/02-capture/image-pipeline.md#output-sizing-and-addressability) and [retained-edge sampling](../internal/02-capture/image-pipeline.md#retained-edge-sampling).

### Frame timing

`frameRate: FrameRate = FrameRate.Auto`. `Auto` follows source availability and processing capacity. `MaxFps(fps: Int)` accepts `FrameRate.MAX_FPS_RANGE` (`1..120`) and caps both fresh-image admission and fresh output commits. `SamplingInterval(interval: Duration)` gates fresh-image admission only. The first eligible image can be admitted immediately. Later fresh-image admissions are spaced by at least `interval`. `FrameRate.SAMPLING_INTERVAL_RANGE` is the inclusive range of valid intervals from 1,000 to 3,600,000 ms. For example, `FrameRate.SamplingInterval(2.seconds)` (with `import kotlin.time.Duration.Companion.seconds`) can admit the first fresh image immediately and later fresh images at most once every two seconds, while `FrameRate.MaxFps(10)` limits fresh output commits to at most ten per second. Neither policy promises that rate.

Timing is best effort; design for delayed or skipped images, with no catch-up burst. Pacing governs fresh production; callback timing also depends on delivery, and [cached-first delivery](#read-frame-identity-and-output-information) uses neither pacing history. Adopting a different `frameRate` resets both pacing histories, so the next fresh image can become eligible immediately once capture is ready. An equal-parameter retry preserves the cadence.

### JPEG encoding

- **`jpegQuality` — default `80`.** Values in `0..100` are JPEG encoder quality hints. Higher values usually preserve more detail and may make larger files. A value does not promise identical bytes across devices or backends.

Use `ScreenCaptureParameters.JPEG_QUALITY_RANGE` when validating app UI. Changing JPEG quality invalidates cached bytes produced at the previous quality. Pacing-only changes have different [cached-output behavior](#read-frame-identity-and-output-information).

If Android's framework compressor (`Bitmap.compress()`) returns `false` and the engine safely discards the result, that frame is dropped and the framework encoder stays in use for later frames. The drop contributes to `frameProductionDrops.byFailure` if processed before final statistics freeze.

### Color assumptions and limits

JPEGs are opaque and top-down. The engine assumes SDR and sRGB, with no guarantee of color fidelity or HDR conversion. Grayscale uses the gamma-coded RGB8 reference `(77 * R + 150 * G + 29 * B + 128) shr 8`. Shader precision and JPEG loss can change decoded values. See [color and readback](../internal/02-capture/image-pipeline.md#color-and-readback).

On API 33 and later, the engine rejects the exact `DATASPACE_DISPLAY_P3` value from [`SurfaceTexture.getDataSpace()`](https://developer.android.com/reference/android/graphics/SurfaceTexture#getDataSpace()). A current rejection reports `UnsupportedColorSpace`. Other metadata gives no color-fidelity assurance. Earlier APIs lack this dataspace observation.

## Configure a session

Image and timing parameters can change during a run. The metrics source and JPEG backend policy are construction choices: put them in `ScreenCaptureConfig` before creating the session.

### Session configuration

`ScreenCaptureConfig` has identity equality and two read-only properties.

- `captureMetricsSource: CaptureMetricsSource? = null` follows the default display. An explicit source is retained by identity. See [capture metrics](#select-capture-metrics).
- `jpegBackendPolicy: JpegBackendPolicy = JpegBackendPolicy.Auto` selects Native when available and supported. `FrameworkOnly` uses Android's framework JPEG encoder and makes no calls to the optional native backend.

Use this creation call in place of the one in the lifecycle example:

```kotlin
val config = ScreenCaptureConfig(
    jpegBackendPolicy = JpegBackendPolicy.FrameworkOnly,
)
val session = ScreenCaptureEngine.createSession(
    context = context,
    mediaProjection = mediaProjection,
    config = config,
)
```

`Auto` uses Framework when `System.loadLibrary` throws the exact base `UnsatisfiedLinkError` or a `SecurityException`. Sessions that share the SDK’s defining class loader share this load classification. If the library loads, `Auto` uses Framework when the compressor probe reports no support, as on API 24–29. A safely settled native compressor rejection drops that frame without retry and switches later encoding to Framework for the session. Other native failures follow the normal failure rules. Both backends share the public output contract. JPEG bytes can differ.

### Select capture metrics

The engine needs dimensions and density to configure capture. A `CaptureMetricsSource` supplies these values and reports when they are unavailable. The session subscribes to its configured source to receive those changes. Selecting a metrics source does not change the display or app window authorized by Android’s consent flow.

With `captureMetricsSource = null`, `createSession()` uses the supplied context's application context to follow `Display.DEFAULT_DISPLAY` through its `DisplayManager`.

`CaptureMetricsSource.fromDisplay(context: Context, display: Display): CaptureMetricsSource` returns a reusable source that reads the exact supplied `Display`. It requires an application context, a display service, a valid supplied display, and a valid same-ID association. Missing requirements throw `IllegalArgumentException`. Losing that association reports unavailable metrics. A valid association can restore them.

Each subscription observes independently. If you call `subscribe()` on a `fromDisplay` source directly, handle both a thrown setup exception and `Observer.onFailure()`, which can run before `subscribe()` returns, and close the returned handle when done. `close()` fences new observations and performs or waits for the single display-listener unregister attempt. It can throw a recorded failure from display-listener or window-context cleanup. Repeated or concurrent closes do not retry that work. An entered observer or in-flight window-context cleanup can outlive `close()`.

If you configure any explicit source, including one from `fromDisplay`, `createSession()` retains that exact source and does not access, forward, or retain its own `context` argument. The source must keep its display, window, Activity, and lifecycle choices consistent with the content authorized by consent.

Android version affects which dimensions the engine uses:

- On API 24–33, the metrics source’s width, height, and density determine capture geometry.
- On API 34 and later, source width and height are provisional until Android reports the first valid [`MediaProjection.Callback.onCapturedContentResize()`](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback#onCapturedContentResize(int,%20int)). Projection resize callbacks then determine dimensions, including later resizes; source dimensions do not override them. The source’s density and availability are still required.

A later resize takes effect when the engine adopts it. Output committed after Android reports the resize but before adoption can still carry the previous geometry, and an already admitted callback can deliver an older image later. Use the dimensions in each frame's `outputInfo`.

On API 34 and later, `Active` and geometry-dependent request validation wait for that authoritative resize. The requested crop and output need not fit the provisional dimensions, though resources needed for initial setup can still be unavailable. These rules apply to default, fixed-display, and custom sources alike.

### Custom capture metrics

Implement `CaptureMetricsSource.subscribe(observer: CaptureMetricsSource.Observer): AutoCloseable`. Each subscription is independent. Report `onMetricsChanged(metrics: CaptureMetrics?)` with the latest value or `null` for unavailable geometry. `CaptureMetrics(widthPx: Int, heightPx: Int, densityDpi: Int)` is immutable, uses structural equality, and rejects nonpositive values with `IllegalArgumentException`.

`onComplete()` freezes availability at the last value. Positive metrics remain usable while close is pending. Unavailable metrics stay unavailable. Once the handle is adopted, completion while unavailable can fail startup with `CaptureUnavailable` before the first `Active`. `onFailure(cause: Throwable)` can report `InternalFailure` while the session can still accept failure. The cause is opaque diagnostic data, even when its type would ordinarily propagate if thrown. Later notifications after completion, failure, or retirement are ignored.

Return the exact non-null close handle promptly. Publish the current value and report later changes asynchronously. Notifications may be inline, reentrant, concurrent, or on source-owned threads. Subscribe and close may run on engine workers. The source owns how its close handles in-flight notifications. There is no callback deadline.

The session subscribes at most once and needs the returned handle before it can become ready. It attempts close at most once after completion, failure, or retirement, including for a late handle. A thrown `Exception` from subscribe or live close can report `InternalFailure` while failure is still admissible. Other throwables propagate normally. If subscribe throws before returning its handle, the source owns cleanup. An attempted close does not prove that resources were released.

## Monitor capture

Use state to decide how the run is progressing, statistics to measure its work, and diagnostics for optional troubleshooting context. Each has a separate flow:

| Signal | Role |
| --- | --- |
| `state: StateFlow<ScreenCaptureState>` | Lifecycle, applied output, recoverable pause, and final outcome. |
| `stats: StateFlow<ScreenCaptureStats>` | Production and delivery counters, average rates/durations/sizes, and the latest encoded size. |
| `diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent>` | Best-effort context for logs and support reports. |

The getters return stable read-only flows. Collection does not start capture, and the flows stay open after termination. Cancel collection with the app lifecycle. `state` and `stats` retain independent latest snapshots and may conflate updates.

Keep collectors nonblocking. Immediate or unconfined dispatch can run them inline with publication. Do not synchronously reenter session operations that wait for publication. Use an app-owned nonblocking handoff such as `trySend` and do the waiting work in a separate consumer. A collector dispatcher failure during an ordinary `state` or `stats` assignment can fail the run with `InternalFailure`. The affected flow can stop waking collectors even as its latest value changes. A dispatcher failure during terminal publication can interrupt shutdown and leave `stop()` pending.

In this example, the queues, their capacity and overflow policies, and the handling of a failed `trySend` belong to your app:

```kotlin
val stateCollector = ownerScope.launch(Dispatchers.Default) {
    session.state.collect { state ->
        captureControlQueue.trySend(state)
    }
}

val statsCollector = ownerScope.launch(Dispatchers.Default) {
    session.stats.collect { stats ->
        metricsQueue.trySend(stats)
    }
}

val diagnosticsCollector = ownerScope.launch(Dispatchers.Default) {
    session.diagnosticEvents.collect { event ->
        diagnosticQueue.trySend(event)
    }
}
```

Here the three `trySend` calls are nonblocking app handoffs. The receiving control, metrics, and logging work runs separately and applies the app's own buffering policy.

### Lifecycle states

States are immutable structural values. `ScreenCaptureState.Running` covers `Active`, `Reconfiguring`, and `Suspended` after the first `Active` assignment. It exposes `requestedParameters: ScreenCaptureParameters` and `isCapturedContentVisible: Boolean?`. A run can terminate before reaching `Running`. See [Startup details](#startup-details) for how a terminal outcome settles an accepted start.

| State | Meaning and fields |
| --- | --- |
| `NotStarted` | Initial state; capture has not been accepted. |
| `Starting` | Start was accepted, but no usable output is active yet. |
| `Active` | Current applied `outputInfo`, `requestedParameters`, and `isCapturedContentVisible`. |
| `Reconfiguring` | Changing output; `requestedParameters`, `lastOutputInfo`, and `isCapturedContentVisible`. |
| `Suspended` | Recoverable pause; `problem`, `requestedParameters`, `lastOutputInfo`, and `isCapturedContentVisible`. |
| `Stopped` | Permanent normal outcome; `reason`, `requestedParameters`, and `lastOutputInfo`. |
| `Failed` | Permanent failure; `problem`, `requestedParameters`, and `lastOutputInfo`. |

`Starting` does not imply a source image, JPEG, or callback. In `Active`, `requestedParameters` is the same value as `outputInfo.parameters`. During `Reconfiguring`, `requestedParameters` is being reconciled and fresh production is paused, though a previously admitted callback may finish.

`lastOutputInfo` is historical configuration; it does not describe current availability or prove that a JPEG was produced. It is non-null in `Reconfiguring` and `Suspended`, and nullable in terminal states. Terminal states keep the latest accepted request, or defaults if start was never accepted. Only `InvalidRequest`, `CaptureUnavailable`, and `ResourceExhausted` can appear in `Suspended`.

`isCapturedContentVisible` reports Android’s latest visibility observation, or `null` when none is available. It is always `null` on API 24–33. A `false` value is informational and does not itself pause or stop capture.

`Stopped.reason` is a `ScreenCaptureStopReason`:

- `Requested` means the owner requested stop with `stop()` or `requestStop()`, or cancellation was observed by a start call allowed to stop that run under the [startup cancellation rules](#startup-details).
- `ProjectionStopped` means Android’s projection-stop callback reported that the projection had stopped.

If stop and failure compete before the terminal outcome is fixed, `ProjectionStopped` takes priority, then `Requested`, then the first failure. Once a terminal state is fixed, later events do not change it.

### Statistics

`ScreenCaptureStats` is an immutable structural snapshot, initialized to zero at session creation. Accepting start alone does not publish another snapshot. `frameProductionDrops: ScreenCaptureFrameProductionDropStats` and `droppedDeliveries: ScreenCaptureDeliveryDropStats` expose `Long` fields and totals. The two frame counts are `Long`, `averageProducedFps` is `Double`, durations are `Duration`, and byte counts are `Int`.

| Field | Meaning |
| --- | --- |
| `encodedFrameCount` | Successful JPEG encodes, including successful results later discarded as stale. Cached-first delivery does not add to it. |
| `producedFrameCount` | Fresh output commits, with or without a consumer. Cached-first delivery does not add to it. |
| `frameProductionDrops.byStaleWork` | Otherwise-successful fresh work discarded because it became obsolete. |
| `frameProductionDrops.byFailure` | Failed read or encode results and associated input-settlement failures processed before final freeze, including obsolete results. |
| `frameProductionDrops.total` | Saturating sum of the two production-drop fields. Source coalescing, pacing skips, and output without a consumer are excluded. |
| `droppedDeliveries.byConsumerBusy` | Delivery opportunities skipped because the prior callback handoff was occupied. |
| `droppedDeliveries.byCallbackFailure` | Entered callbacks that threw an `Exception` and were accepted for accounting. |
| `droppedDeliveries.total` | Saturating sum of both delivery-drop fields. Producing without a consumer is not a delivery drop. A definitely rejected callback submission is not counted as a delivery drop; see [Callback failures](#callback-failures). |
| `averageProducedFps` | Finite, nonnegative rate from first to latest output commit. Its span includes suspension and deep sleep. It is zero with fewer than two commits or no positive interval. |
| `averageReadbackDuration` | Finite, nonnegative mean of successful real readbacks, including successful stale work; zero without a sample. |
| `averageEncodingDuration` | Finite, nonnegative mean of successful real encodes, including successful stale work; zero without a sample. |
| `lastEncodedByteCount` | Latest successful encoded-size sample, including successful stale work; zero before the first encode. |
| `averageEncodedByteCount` | Rounded nonnegative mean of successful encoded sizes, capped at `Int.MAX_VALUE`; zero before the first encode. |

Counters and totals saturate at `Long.MAX_VALUE`. The FPS is `(producedFrameCount - 1)` divided by the first-to-latest commit span in seconds. It stays unchanged during idle periods. Work processed outside `Active` can still contribute before final freeze.

Activity while `Active` can publish a changed snapshot when its elapsed-realtime sample is at least 1,000 ms after the previous regular sample, initially the creation sample. Assignment and collection can occur later or close together. There is no timer or catch-up. Changes remain pending while suspended.

Final statistics are assigned before terminal state. Outstanding work can miss the freeze, and results processed after it cannot change the final snapshot. Independent flow collectors may skip assignments and have no combined snapshot or delivery-order guarantee.

### Diagnostics

`ScreenCaptureDiagnosticEvent` instances use identity equality. Each carries a positive, unique session-local `sequence: Long`, approximate, non-monotonic Unix-epoch `timestampEpochMillis: Long`, extensible `source: String` and `eventName: String`, a noncontractual `message: String`, and optional `cause: Throwable?`. The flow has no replay and uses a bounded buffer. Events can be lost or arrive out of sequence. Sequence exhaustion ends emission. Do not parse messages, and do not treat event presence, absence, count, order, throwable identity or type, loss, or collector behavior as proof of lifecycle progress or completed cleanup, even when they appear repeatable on a particular device; use state, `ScreenCaptureProblem`, and operation results instead.

## Handle errors and recovery

Constructors and `ScreenCaptureParameters.copy()` reject locally invalid values with `IllegalArgumentException`: negative crop insets, nonpositive or nonfinite sizes, out-of-range timing values, and JPEG quality outside `0..100`. The session checks geometry during startup and reconfiguration. A half-region request on a source narrower than 2 px, a crop that leaves no content, or an unrepresentable output dimension reports `InvalidRequest`. Representable dimensions whose RGBA layout exceeds supported addressability report `ResourceExhausted`. `updateParameters()` does not throw these geometry-dependent problems.

Temporary metrics unavailability or a pending initial API 34+ resize can leave `start()` pending. Before the first `Active`, a current problem that prevents readiness, such as a plan rejection, fails startup if it wins [terminal selection](#lifecycle-states). After the first `Active`, `InvalidRequest`, `CaptureUnavailable`, and `ResourceExhausted` can suspend the run instead. Read `ScreenCaptureException.problem` for a startup failure reported by `start()`, `Suspended.problem` for a [recoverable pause](#lifecycle-states), and `Failed.problem` for a terminal failure. Correct or retry a suspended request in the same session. After a terminal outcome, another run requires a new session and independent projection authority. Messages, causes, and suppressed throwables are diagnostic context. See [startup cancellation](#startup-details) and [shutdown failure](#stop-a-capture-run) for their separate operation results.

| Problem | Meaning and response |
| --- | --- |
| `InvalidRequest` | Correct the request or wait for geometry that can satisfy it. |
| `CaptureUnavailable` | Check projection authority, metrics availability, and the host lifecycle. |
| `ResourceExhausted` | Reduce output demand, or let an explicit app action retry the settled desired settings under app policy. The category does not name the denied resource or signal when resources are available. |
| `InternalFailure` | When selected as the run problem, it is terminal. Preserve optional diagnostics. |
| `UnsupportedColorSpace` | Terminal when reported as the session problem. Quality or grayscale does not remove the restriction. |

A Display P3 rejection from an obsolete read can be discarded without failing the current session.

### Retry suspended capture

An equal update normally does nothing. When the current desired value has settled in `Suspended` and no newer request or reevaluation is pending, `updateParameters(desired)` requests one reevaluation of the retained settings. The SDK evaluates the same immutable object it already retained; an equal caller-created copy does not replace it. A pending reevaluation coalesces equal requests. New settings or shutdown can supersede it before any attempt, and a persistent problem can suspend the same settings again.

For example, a user action can retry the paused request. This uses the same app-owned `desired` value as [Change capture parameters](#change-capture-parameters); serialize this action with other changes to `desired`:

```kotlin
fun onRetryCaptureRequestedByUser() {
    val parameters = desired
    val state = session.state.value
    if (
        state is ScreenCaptureState.Suspended &&
        state.requestedParameters == parameters
    ) {
        try {
            session.updateParameters(parameters)
        } catch (_: IllegalStateException) {
            // The session began ending after the state check.
        }
    }
}
```

A `Suspended` value tells you the request is paused; it does not tell you that resources have become available. Choose retries using app policy, user action, backoff, or evidence your app has that conditions changed. The SDK provides no automatic retry loop, retry timer, debounce, retry rate limiter, or resource-availability signal.

## API reference

### Session operations

Public Kotlin types are in `io.screenstream.capture`. Synchronous operations and Flow getters are thread-safe. Suspending operations are main-safe. `updateParameters()`, `registerFrameConsumer()`, and `requestStop()` are synchronous and nonblocking relative to capture, encoding, callbacks, and cleanup. `ScreenCaptureSession` and `FrameConsumerRegistration` are identity handles.

| Operation | Contract |
| --- | --- |
| `ScreenCaptureEngine.createSession(context: Context, mediaProjection: MediaProjection, config: ScreenCaptureConfig = ScreenCaptureConfig()): ScreenCaptureSession` | [Ownership](#prepare-the-android-host) and [configuration](#session-configuration). The default metrics path requires an application context and display service or throws `IllegalArgumentException`. |
| `suspend fun start(initialParameters: ScreenCaptureParameters = ScreenCaptureParameters()): Unit` | [Single accepted start, readiness, and cancellation](#startup-details). Repeated, terminal, or race-losing invocations can throw `IllegalStateException`. |
| `fun updateParameters(parameters: ScreenCaptureParameters): Unit` | [Update admission](#change-capture-parameters) and [equal retry](#retry-suspended-capture). |
| `fun registerFrameConsumer(consumer: (EncodedFrame) -> Unit): FrameConsumerRegistration` | Register before or after `start()` while registration admission is open and no other registration remains unresolved; registration does not start capture. See [borrowed frames](#handle-jpeg-frames) and [consumer replacement](#replace-or-remove-the-consumer). An occupied or closing session rejects registration with `IllegalStateException`. |
| `FrameConsumerRegistration` · `suspend fun unregister(): Unit` | [Consumer completion and cancellation](#replace-or-remove-the-consumer). Calling it from its own callback throws `IllegalStateException`. |
| `suspend fun stop(): Unit` and `fun requestStop(): Unit` | [Shutdown and its completion boundary](#stop-a-capture-run). |

If an update or registration cannot allocate its tracking identity, the call throws `ScreenCaptureException` with `InternalFailure` and offers `Failed` with that problem as the run outcome. The normal [terminal priority](#lifecycle-states) still applies. `ScreenCaptureException.problem: ScreenCaptureProblem` gives the stable classification.

See [frame and geometry values](#read-frame-identity-and-output-information), [parameter types](#image-and-geometry), [metrics and observers](#custom-capture-metrics), and [flows, states, statistics, and diagnostics](#monitor-capture).
