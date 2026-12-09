Usage · [Architecture](architecture.md) · [Encoder plugin](encoder-plugin.md)

# Using ScreenStream Capture Engine

ScreenStream Capture Engine turns an Android `MediaProjection` into transformed SDR RGBA8888 frames. Your app supplies a `CaptureEncoder`, chooses image and timing settings, and starts capture. The encoder lends input buffers and processes the filled loans. During the run your app can change capture settings and observe state, statistics, and diagnostics.

In this guide:

- [Prepare the Android host](#prepare-the-android-host)
- [Run a capture session](#run-a-capture-session)
- [Supply an RGBA input](#rgba-input)
- [Change image settings and timing](#change-capture-parameters)
- [Configure a session and its capture metrics](#configure-a-session)
- [Monitor state, statistics, and diagnostics](#monitor-capture)
- [Handle errors and retry suspended capture](#handle-errors-and-recovery)
- [Look up session operations](#api-reference)

## Prepare the Android host

The SDK supports Android API 24 and later. See the [module build configuration](../build.gradle.kts) for current build settings. Your app requests [media-projection consent](https://developer.android.com/media/grow/media-projection) and obtains a `MediaProjection` for each run. The SDK declares no permissions or app components and starts no service.

On Android 10 or later, if your app targets API 29 or later, declare `android:foregroundServiceType="mediaProjection"` and `android.permission.FOREGROUND_SERVICE`. Obtain user consent, promote the service to the foreground with that type, then call `getMediaProjection()`. Keep the service in the foreground throughout capture. On Android 14 or later with targetSdk 34 or later, also declare `android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION`. Follow Android’s [foreground service launch restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).

For every run, obtain fresh user consent and call `getMediaProjection()` once with the successful result. Pass the session the unused, live projection. The session registers its callback and creates the run’s sole virtual display. Start the session promptly after obtaining the projection. Android can reject an expired projection grant.

> [!IMPORTANT]
> Supply a `MediaProjection` acquired in accordance with Android’s requirements for each `ScreenCaptureSession`; your app owns acquisition and consent policy. A successful `createSession()` transfers projection ownership to the session. From then on, only the session may use or stop that projection. If creation throws, your app retains ownership.

Android may exclude protected content, including windows marked [`FLAG_SECURE`](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE).

## Run a capture session

Pass the authorized projection and a `CaptureEncoder` to `ScreenCaptureEngine.createSession()`. On success,
the session owns the projection and has one idle encoder session. Call `start()` to begin capture. A
`ScreenCaptureSession` accepts at most one start over its lifetime. See [RGBA input](#rgba-input) for the plugin
boundary.

### Complete lifecycle integration

Run this in a coroutine owned by your app's lifecycle, and cancel that coroutine when its owner no longer needs capture. `context` and `mediaProjection` come from your Android host setup. `initialParameters` is a `ScreenCaptureParameters` value. Call `start()` for capture defaults or build the request as in [Change capture parameters](#change-capture-parameters). Choose a capture metrics source when [creating the session](#select-capture-metrics).

Run this body after adopting the projection into your coroutine’s lifecycle. If your app acquires the projection before launch, its owner must stop the projection if the body never enters. If you create the session before launch, use the [precreated-session lifecycle pattern](#share-control-with-the-app-lifecycle).

`encoder` is your app's [capture encoder](encoder-plugin.md). `reportCaptureProblem` handles startup or terminal
capture problems.
`reportShutdownProblem` handles a failure from `stop()`. Both reporters run on the caller's dispatcher.
Shutdown reporting runs inside `withContext(NonCancellable)`.

```kotlin
val session = try {
    ScreenCaptureEngine.createSession(
        context = context,
        mediaProjection = mediaProjection,
        encoder = encoder,
    )
} catch (failure: Throwable) {
    try {
        mediaProjection.stop()
    } catch (stopFailure: Exception) {
        if (stopFailure !== failure) failure.addSuppressed(stopFailure)
    }
    throw failure
}
try {
    session.start(initialParameters)
    val terminal = session.state.first {
        it is ScreenCaptureState.Stopped || it is ScreenCaptureState.Failed
    }
    if (terminal is ScreenCaptureState.Failed) reportCaptureProblem(terminal.problem)
} catch (failure: ScreenCaptureException) {
    reportCaptureProblem(failure.problem)
} finally {
    withContext(NonCancellable) {
        try {
            session.stop()
        } catch (failure: ScreenCaptureException) {
            reportShutdownProblem(failure.problem)
        }
    }
}
```

The example lets `CancellationException` propagate after cleanup, including a normal stop before startup success is
settled. [Startup details](#startup-details) shows how to treat that case as normal completion. Cleanup awaits
`stop()` even after caller cancellation. The wait has no deadline. Encoder and graphics retirement can finish later.

### Startup details

`start()` publishes `Starting` on the calling thread and suspends as needed to await readiness. Keep inline observers nonblocking. A normal return means an `Active` state has been assigned and startup success has been settled. Startup does not wait for a source image or an RGBA submission, and the state need not still be `Active` when the caller resumes. The encoder session can receive a frame before the caller resumes from a successful `start()`. Observing `Active` alone does not mean `start()` has completed: the engine checks that capture is still usable after publishing that state. If settings or capture conditions invalidate that check, `start()` remains pending until a later usable `Active` configuration or a terminal outcome.

A preparation failure before admission throws `ScreenCaptureException`. If a stop closes admission before an otherwise valid `start()` reaches the admission check, the call throws `IllegalStateException`, even if terminal state has not been published yet. After admission, a normal owner stop or Android projection stop that wins before startup success is settled makes `start()` throw `CancellationException`, and a failure that wins at that boundary makes it throw `ScreenCaptureException` with the selected problem. Both outcomes are possible even if `Active` was already observed and the caller's job is still active. Once startup success is settled, a later stop cannot revoke it.

The engine observes Android's projection-stop callback only after it registers that callback while opening capture. If Android has already revoked the projection by then, opening capture can fail startup instead.

The engine measures a ten-second startup window from an elapsed-realtime sample taken before admission, including deep sleep. The first `Active` eligibility check must sample before expiry. Reservation and publication can follow that sample. A current sample at or after expiry can fail startup with `CaptureUnavailable`. Rejection of required startup scheduling can fail it with `InternalFailure`. If dispatch of the scheduled expiry check fails, a later startup check can report `InternalFailure`. Without another startup check or a terminal outcome, `start()` can remain pending. The caller can resume after the deadline. Reserving the first `Active` publication ends the window: if that `Active` is invalidated before startup success is settled, no new window starts, and `start()` stays pending without a deadline until a later usable `Active` or a terminal outcome.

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

One app lifecycle owner should coordinate startup, parameter changes, observation, and cleanup. Other app code may share the session: public synchronous operations and Flow getters are thread-safe, but they do not make an app's read–copy–update atomic. Serialize changes to the app-owned desired parameters. If startup runs in another coroutine, use the [running-or-terminal check](#change-capture-parameters) before submitting updates. Sharing the session reference lets other app code control the same run; the session still owns the projection.

If you create the session before launching its owner coroutine, start the lifecycle body with `ownerScope.launch(start = CoroutineStart.UNDISPATCHED)` and put its `try/finally` at the start of that body. The body enters on the launching thread even if the owner has already been cancelled, so it reaches the cleanup path. Keep `withContext(NonCancellable) { session.stop() }` in `finally`. Call the launch from the owner’s dispatcher if the inline prefix must run there.

```kotlin
// session is the app-owned session created before the launch.
val captureJob = ownerScope.launch(start = CoroutineStart.UNDISPATCHED) {
    try {
        session.start(initialParameters)
        val terminal = session.state.first {
            it is ScreenCaptureState.Stopped || it is ScreenCaptureState.Failed
        }
        if (terminal is ScreenCaptureState.Failed) reportCaptureProblem(terminal.problem)
    } catch (failure: ScreenCaptureException) {
        reportCaptureProblem(failure.problem)
    } finally {
        withContext(NonCancellable) {
            try {
                session.stop()
            } catch (failure: ScreenCaptureException) {
                reportShutdownProblem(failure.problem)
            }
        }
    }
}
```

### Stop a capture run

Call `session.stop()` for every created session when capture is no longer needed, including one that never starts or whose startup fails. Every entered `stop()` first requests shutdown, even if its caller is already cancelled. Before Control takes over, that request can invoke the plugin cutoff and publish terminal values on the calling thread. An exception from that publication or a non-`Exception` throwable from the hook propagates from the call. The wait for logical shutdown suspends. Normal return confirms that new work is closed, final statistics and terminal state are assigned, startup is settled, and the projection stop call returned normally. Another run requires a new session and host-provided projection authority.

Repeated calls share the shutdown result. Cancelling a caller cancels only its wait; shutdown remains requested and another caller may keep waiting. The [lifecycle example](#complete-lifecycle-integration) uses `NonCancellable` to await cleanup after owner cancellation. A required shutdown dispatch or projection-stop failure throws `ScreenCaptureException` with `InternalFailure`, independently of the capture outcome; a session already in `Failed` can stop successfully. Required work that never completes can leave the wait pending.

A required shutdown dispatch can fail before terminal state and final statistics are assigned, startup is settled, or the projection stop call is made. If it fails before the projection stop call, the projection can remain unstopped and still belongs to the session.

The plugin cutoff hook can throw an ordinary exception and prevent the Engine from requesting plugin closure even
when `stop()` succeeds. Outstanding reads, plugin work, and graphics cleanup can finish later.
See [plugin retirement](encoder-plugin.md#cut-off-and-close-the-encoder-session).
Android permission and foreground-service responsibilities remain with the [host](#prepare-the-android-host).

Use `session.requestStop()` when the calling context cannot suspend or later work does not depend on completion.
It is idempotent and closes admission to start, update, and new capture work before returning. Before Control
takes over, `requestStop()` can invoke the plugin cutoff hook and publish terminal state on the calling thread.
An exception from that publication or a non-`Exception` throwable from the hook propagates from the call.
Use `stop()` to await logical shutdown. A new session can run with independent projection authority and its own
encoder session while physical work from the previous run settles.

## RGBA input

Supply a `CaptureEncoder` when creating the session. Its `EncoderSession` lends direct buffers for transformed
RGBA8888 pixels. The engine uses `submit()` for qualifying fills and `discard()` for unused loans. An unresolved
read can keep its loan after the session ends. Use each submitted frame's own
[applied output information](#applied-output-information) and timestamp. See
[Implement a capture encoder](encoder-plugin.md) for the loan and cleanup contract.

## Change capture parameters

Keep the settings your app wants in an app-owned `desired` value. `updateParameters()` submits that complete value; returning does not mean those settings are already producing images. `Active.outputInfo` reports the applied output configuration, and the revision passed to `EncoderInputResult.Borrowed.submit(revision, presentationTimeNs, onComplete)` describes that particular frame.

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

The call is accepted once the engine enters its running phase and only before the session begins ending. The published state can briefly still be `Starting` when updates become acceptable; a state snapshot is not an atomic admission check. Before that running phase, or if shutdown wins the race, the call throws `IllegalStateException` and changes nothing. The call does not wait for state publication, reconfiguration, or a frame. A newer accepted change can supersede a request before the engine applies it. Work already admitted under older settings may finish later. Use the submitted descriptor when interpreting those pixels.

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

`ScreenCaptureParameters` is immutable and compares capture settings by value. `ScreenCaptureParameters.DEFAULT` equals `ScreenCaptureParameters()`. `copy()` takes the same seven named properties as the constructor, retains omitted values, and returns a new `ScreenCaptureParameters`. [Validation and errors](#handle-errors-and-recovery)

After recovery or reconfiguration, the first submitted RGBA frame may use source content already available to the capture path; its pixels need not have been captured after recovery. Images can briefly appear scaled or positioned incorrectly while Android applies new geometry, without a fixed transient-frame count or convergence deadline. An equal update is normally a no-op; [Retry suspended capture](#retry-suspended-capture) explains its one recovery use.

### Image and geometry

- `sourceRegion: SourceRegion = SourceRegion.Full`. `LeftHalf` and `RightHalf` require at least 2 px of source width. `RightHalf` gets the extra column on odd widths.
- `crop: CropInsetsPx = CropInsetsPx.ZERO`. `CropInsetsPx(left: Int, top: Int, right: Int, bottom: Int)` removes nonnegative insets from the unrotated selection and must leave content.
- `rotation: Rotation = Rotation.Degrees0`. Choose `Degrees0`, `Degrees90`, `Degrees180`, or `Degrees270`. `Rotation.degrees: Int` is clockwise.
- `mirror: Mirror = Mirror.None`. Mirroring applies to the rotated image: `Horizontal` flips left and right, and `Vertical` flips top and bottom.
- `outputSize: OutputSize = OutputSize.ScaleFactor(0.5)`. `ScaleFactor(factor: Double)` requires a finite positive factor. It rounds each oriented dimension with `floor(dimension * factor + 0.5)` in binary64. A nonfinite result or one outside `0..Int.MAX_VALUE` is reported as `InvalidRequest`; valid results are clamped to at least 1 px. Integer rounding can slightly alter the aspect ratio.
- `OutputSize.TargetSize(widthPx: Int, heightPx: Int, contentMode: OutputSize.ContentMode = OutputSize.ContentMode.AspectFit)` takes positive dimensions. `AspectFit` uses one scale without padding and can upscale; it rounds the non-limiting dimension to the nearest pixel, rounding half-pixel ties up, with a 1 px minimum. `Stretch` uses the exact dimensions and can distort the image. For example, a full 1920×1080 source fitted into `TargetSize(widthPx = 1280, heightPx = 1280)` produces an unpadded 1280×720 image.
- `colorMode: ColorMode = ColorMode.Color`. `Color` preserves quantized capture RGB. `Grayscale` applies the weighted conversion below.

The engine selects, crops, rotates, mirrors, and resizes the image, then applies the color mode. During upscaling, the renderer clamps sampling at cut edges toward retained pixel centers. Shader precision and the acquired image transform can affect which pixels contribute. Source selection cannot undo Android's upstream resampling or serve as a privacy-redaction boundary. See [output sizing](../internal/02-capture/03-image-pipeline.md#output-sizing-and-addressability) and [retained-edge sampling](../internal/02-capture/03-image-pipeline.md#retained-edge-sampling).

### Frame timing

`frameRate: FrameRate = FrameRate.Auto`. `Auto` follows source availability and processing capacity. `MaxFps(fps: Int)` accepts `FrameRate.MAX_FPS_RANGE` (`1..120`) and caps the rate of fresh-read grants based on their elapsed-realtime timestamps. `SamplingInterval(interval: Duration)` gates fresh-image admission only. The first eligible grant can be immediate. Later grant timestamps under the same pacing history are at least `interval` apart. `FrameRate.SAMPLING_INTERVAL_RANGE` is the inclusive range of valid intervals from 1,000 to 3,600,000 ms. For example, `FrameRate.SamplingInterval(2.seconds)` requires at least two seconds between grant timestamps. Read execution and encoder callbacks can occur closer together.

Timing is best effort. Design for delayed or skipped images without a catch-up burst. Adopting a changed
`frameRate` resets the capture timing history, so the next fresh image can become eligible immediately once
capture is ready. An equal-parameter retry preserves that history. These settings govern fresh capture reads.
The plugin controls the timing of any downstream work.

### Applied output information

`CaptureOutputInfo` and its nested values are immutable and use structural equality.

| Property | Meaning |
| --- | --- |
| `parameters: ScreenCaptureParameters` | Applied capture settings. |
| `captureGeometry: CaptureGeometry` | Adopted logical source `widthPx` and `heightPx` before the requested rotation, and the metrics source’s logical `densityDpi`. All three values are positive `Int`s. See [Select capture metrics](#select-capture-metrics). |
| `appliedSourceRect: ImageRect` | Nonempty selected and cropped rectangle inside that geometry, before rotation and mirroring. `leftPx` and `topPx` are inclusive, `rightPx` and `bottomPx` exclusive. All are `Int`. |
| `finalImageSize: ImageSize` | Positive output `widthPx` and `heightPx`, both `Int`. |

### Color assumptions and limits

RGBA frames are opaque and top-down. The engine assumes SDR and sRGB, with no guarantee of color fidelity or HDR conversion. Grayscale uses the gamma-coded RGB8 reference `(77 * R + 150 * G + 29 * B + 128) shr 8`. GPU shader precision can shift sampled positions and channel values, more so on devices without high-precision fragment shaders. See [color and readback](../internal/02-capture/03-image-pipeline.md#color-and-readback).

On API 33 and later, the engine rejects images whose [`SurfaceTexture.getDataSpace()`](https://developer.android.com/reference/android/graphics/SurfaceTexture#getDataSpace()) is exactly `DATASPACE_DISPLAY_P3`. If the session still accepts that read for its active capture configuration, it fails with `UnsupportedColorSpace`. See [Handle errors and recovery](#handle-errors-and-recovery). Other dataspace values give no color-fidelity assurance. Earlier APIs lack this observation.

## Configure a session

Image and timing parameters can change during a run. Select the metrics source when creating the session.

### Select capture metrics

The engine needs dimensions and density to configure capture. A `CaptureMetricsSource` supplies these values and reports when they are unavailable. The session subscribes to its configured source to receive those changes. Selecting a metrics source does not change the display or app window authorized by Android’s consent flow.

With `captureMetricsSource = null`, `createSession()` uses the supplied context's application context to follow `Display.DEFAULT_DISPLAY` through its `DisplayManager`.

`CaptureMetricsSource.fromDisplay(context: Context, display: Display): CaptureMetricsSource` returns a reusable source fixed to the exact supplied `Display`. It requires an application context, a display service, a valid supplied display, and a valid same-ID association. Missing requirements throw `IllegalArgumentException`. Losing that association reports unavailable metrics. A valid association can restore them.

Both built-in sources read density from the selected display. On API 24–30, width and height are the display's real size. On API 31 and later, they are the maximum window bounds of a window context for that display: the display area available to an application window, including insets. This area can be smaller than the logical display and does not depend on the host Activity window. On API 31–33, if the built-in capture size has a different aspect ratio from the mirrored display, Android can scale the whole display to fit and add bars.

Each subscription observes independently. If you call `subscribe()` on a `fromDisplay` source directly, handle both a thrown setup exception and `Observer.onFailure()`, which can run before `subscribe()` returns, and close the returned handle when done. `close()` stops admitting observer calls and performs or waits for the single cleanup attempt, which includes the display-listener unregister. It can throw a recorded failure from display-listener or window-context cleanup. Repeated or concurrent closes do not retry that cleanup and report the same recorded outcome. `close()` does not wait for other in-flight work: an observer call admitted before `close()` can start or continue after it returns. On API 31 and later, a window-context unregister left to in-flight work can finish after `close()` returns. A failure that arrives after that return is not reported.

If you configure any explicit source, including one from `fromDisplay`, `createSession()` retains that exact source and does not access, forward, or retain its own `context` argument. The source must keep its display, window, Activity, and lifecycle choices consistent with the content authorized by consent.

The device API level determines which dimensions the engine uses:

- On API 24–33, the metrics source’s width, height, and density determine capture geometry.
- On API 34 and later, source width and height are provisional until the engine adopts the first valid [`MediaProjection.Callback.onCapturedContentResize()`](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback#onCapturedContentResize(int,%20int)) dimensions. Adopted resize dimensions then determine capture dimensions; source dimensions do not override them. The source must still report a complete positive `CaptureMetrics` value for density and availability, though its width and height are not used.

A resize takes effect when the engine adopts it. A frame submitted after Android reports the resize but before adoption can still carry the previous geometry. Use the dimensions in each submitted frame’s descriptor.

On API 34 and later, `Active` and geometry-dependent request validation wait for that authoritative resize. The requested crop and output need not fit the provisional dimensions, though resources needed for initial setup can still be unavailable. These rules apply to default, fixed-display, and custom sources alike.

### Custom capture metrics

Implement `CaptureMetricsSource.subscribe(observer: CaptureMetricsSource.Observer): AutoCloseable`. Each subscription is independent. Report `onMetricsChanged(metrics: CaptureMetrics?)` with the latest value or `null` for unavailable geometry. `CaptureMetrics(widthPx: Int, heightPx: Int, densityDpi: Int)` is immutable, uses structural equality, and rejects nonpositive values with `IllegalArgumentException`.

`onComplete()` freezes availability at the last value. Positive metrics remain usable while close is pending. Unavailable metrics stay unavailable. Once the handle is adopted, completion while unavailable can fail startup with `CaptureUnavailable` until the session reserves its first `Active` state. `onFailure(cause: Throwable)` can report `InternalFailure` while the session can still accept failure. The cause is opaque diagnostic data, even when its type would ordinarily propagate if thrown. Later notifications after completion, failure, or retirement are ignored.

Return the exact non-null close handle promptly. Publish the current value and report later changes asynchronously. Notifications may be inline, reentrant, concurrent, or on source-owned threads. The session applies them in the order it admits them and can coalesce intermediate values; serialize the calls if their order matters. Subscribe and close may run on engine workers. The source owns how its close handles in-flight notifications. There is no callback deadline.

The session subscribes at most once and needs the returned handle before it can become ready. It attempts close at most once after completion, failure, or retirement, including for a late handle. A thrown `Exception` from subscribe, or from close before the session retires, can fail the session with `InternalFailure` while failure is still admissible. If unavailable completion could still fail startup, a close failure that the session observes first can surface as `InternalFailure` while failure is still admissible. A non-`Exception` throwable from `subscribe()` or `close()` on an engine worker stops the session's metrics processing, and the failure reaches that thread's uncaught-exception handler. If subscribe throws before returning its handle, the source owns cleanup. An attempted close does not prove that resources were released.

## Monitor capture

Use state to decide how the run is progressing, statistics to measure its work, and diagnostics for optional troubleshooting context. Each has a separate flow:

| Signal | Role |
| --- | --- |
| `state: StateFlow<ScreenCaptureState>` | Lifecycle, applied output, recoverable pause, and final outcome. |
| `stats: StateFlow<ScreenCaptureStats>` | Captured fills, mean readback duration and input drop reasons. |
| `diagnosticEvents: SharedFlow<ScreenCaptureDiagnosticEvent>` | Best-effort context for logs and support reports. |

The getters return stable read-only flows. Collection does not start capture, and the flows stay open after termination. Cancel collection with the app lifecycle. `state` and `stats` retain independent latest snapshots and may conflate updates.

Keep collectors nonblocking. Immediate or unconfined dispatch can run them inline with publication. Do not synchronously reenter session operations that wait for publication. Use an app-owned nonblocking handoff such as `trySend` and do the waiting work in a separate consumer. A collector dispatcher failure during an ordinary `state` or `stats` assignment can fail the run with `InternalFailure`. The affected flow can stop waking collectors even as its latest value changes. A dispatcher failure during terminal publication can leave `start()` or `stop()` pending even if the affected flow already stored its value. The session still requests independent retirement after an ordinary publication exception. The exception can propagate from a session call that publishes inline or reach the Control thread's uncaught-exception handler. Android's default handler terminates the app process.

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
| `Starting` | Start was accepted and the first `Active` or a terminal state has yet to be assigned. |
| `Active` | Current applied `outputInfo`, `requestedParameters`, and `isCapturedContentVisible`. |
| `Reconfiguring` | Changing output; `requestedParameters`, `lastOutputInfo`, and `isCapturedContentVisible`. |
| `Suspended` | Recoverable pause; `problem`, `requestedParameters`, `lastOutputInfo`, and `isCapturedContentVisible`. |
| `Stopped` | Permanent normal outcome; `reason`, `requestedParameters`, and `lastOutputInfo`. |
| `Failed` | Permanent failure; `problem`, `requestedParameters`, and `lastOutputInfo`. |

`Starting` does not imply that a source image has arrived or a frame has been submitted. In `Active`, `requestedParameters` is the same value as `outputInfo.parameters`. During `Reconfiguring`, `requestedParameters` is being reconciled and fresh production is paused. Previously admitted work may still finish.

`lastOutputInfo` is historical configuration; it does not describe current availability or prove that a frame was submitted. It is non-null in `Reconfiguring` and `Suspended`, and nullable in terminal states. Terminal states keep the latest accepted request, or defaults if start was never accepted. Only `InvalidRequest`, `CaptureUnavailable`, and `ResourceExhausted` can appear in `Suspended`.

`isCapturedContentVisible` reports the latest visibility observation adopted by the session, or `null` when none has been adopted. It is always `null` on device API 24–33. A `false` value is informational and leaves capture admission unchanged.

`Stopped.reason` is a `ScreenCaptureStopReason`:

- `Requested` means the owner requested stop with `stop()` or `requestStop()`, or cancellation was observed by a start call allowed to stop that run under the [startup cancellation rules](#startup-details).
- `ProjectionStopped` means Android’s projection-stop callback reported that the projection had stopped.

If stop and failure compete before the terminal outcome is fixed, `ProjectionStopped` takes priority, then `Requested`, then the first failure. Once a terminal state is fixed, later events do not change it.

### Statistics

`ScreenCaptureStats` is an immutable structural snapshot. At creation it has zero counters and no readback sample.

| Field | Meaning |
| --- | --- |
| `capturedFrameCount` | Exact successful RGBA fills selected before final freeze, including stale fills or fills whose handback later fails. |
| `averageReadbackDuration` | Mean elapsed time spent in successful pixel readback calls selected for accounting, including stale fills. The interval can include waiting for earlier GPU work. `null` means no sample. A measured zero is valid. |
| `staleInputDropCount` | Successful fills selected for discard because their capture work was already obsolete at the handback decision. |
| `failedInputDropCount` | Selected failed reads and immediate handback failures for selected reads, including contained handback exceptions. A failed read followed by a failed discard adds one failure. |
| `inputDropReasonCount` | Saturating sum of the reasons. A stale fill and failed discard can add both. |

Counts saturate at `Long.MAX_VALUE`. Source coalescing, busy input, and pacing deferral add zero drops. Input
acquisition failure, read-construction failure, discard before read installation, and definite read dispatch
rejection contribute zero samples or drops. Pending handback alone and deferred plugin results add zero drops.
A deferred result can still affect [capture readiness or the run outcome](encoder-plugin.md#report-failures-and-diagnostics).

Activity while `Active` can publish a changed snapshot when its elapsed-realtime sample is at least 1,000 ms
after the previous committed sample, initially the session-creation sample. Assignment and collection can occur later or
close together. There is no timer or catch-up. Changes remain pending while suspended. Work processed outside
`Active` can still contribute before final freeze.

Final statistics are assigned before terminal state. Outstanding work can miss the freeze, and results processed
after it cannot change the final snapshot. Independent flow collectors may skip assignments and have no
combined snapshot or delivery-order guarantee.

### Diagnostics

`ScreenCaptureDiagnosticEvent` instances use identity equality. Each carries a positive, unique session-local `sequence: Long`, approximate, non-monotonic Unix-epoch `timestampEpochMillis: Long`, extensible `source: String` and `eventName: String`, a noncontractual `message: String`, and optional `cause: Throwable?`. The flow has no replay and uses a bounded buffer. Events can be lost or arrive out of sequence. A diagnostic collector's dispatcher failure can leave waiting collectors unwoken. Late plugin reports can arrive after terminal State. Do not parse messages, and do not treat event presence, absence, count, order, throwable identity or type, loss, or collector behavior as proof of lifecycle progress or completed cleanup, even when they appear repeatable on a particular device; use state, `ScreenCaptureProblem`, and operation results instead.

## Handle errors and recovery

Constructors reject locally invalid values with `IllegalArgumentException`: negative crop insets, nonpositive or nonfinite sizes, and out-of-range timing values. The session checks geometry during startup and reconfiguration. A half-region request on a source narrower than 2 px, a crop that leaves no content, or an unrepresentable output dimension reports `InvalidRequest`. Representable dimensions whose RGBA layout exceeds supported addressability report `ResourceExhausted`. `updateParameters()` does not throw these geometry-dependent problems.

Temporary metrics unavailability or a pending initial API 34+ resize can leave `start()` pending. Before the first `Active`, a current problem that prevents readiness, such as a plan rejection, fails startup if it wins [terminal selection](#lifecycle-states). After the first `Active`, `InvalidRequest`, `CaptureUnavailable`, and `ResourceExhausted` can suspend the run instead. Read `ScreenCaptureException.problem` for a startup failure reported by `start()`, `Suspended.problem` for a [recoverable pause](#lifecycle-states), and `Failed.problem` for a terminal failure. Correct or retry a suspended request in the same session. After a terminal outcome, another run requires a new session and independent projection authority. Messages, causes, and suppressed throwables are diagnostic context. See [startup cancellation](#startup-details) and [shutdown failure](#stop-a-capture-run) for their separate operation results.

| Problem | Meaning and response |
| --- | --- |
| `InvalidRequest` | Correct the request or wait for geometry that can satisfy it. |
| `CaptureUnavailable` | Check projection authority, metrics availability, and the host lifecycle. A missing required graphics capability fails the run. See [Graphics validity and cleanup](architecture.md#graphics-validity-and-cleanup). |
| `ResourceExhausted` | Reduce output demand, or let an explicit app action retry the settled desired settings under app policy. The category does not name the denied resource or signal when resources are available. |
| `InternalFailure` | When selected as the run problem, it is terminal. Preserve optional diagnostics. |
| `UnsupportedColorSpace` | Terminal when reported as the session problem. Grayscale does not remove the restriction. |

A Display P3 rejection from an obsolete read can be discarded without failing the current session.

### Retry suspended capture

An equal update normally does nothing. When the current desired value has settled in `Suspended` and no newer request or reevaluation is pending, `updateParameters(desired)` requests one reevaluation of the retained settings. The SDK evaluates the same immutable object it already retained; an equal caller-created copy does not replace it. A pending reevaluation coalesces equal requests. New settings or shutdown can supersede it before any attempt, and a persistent problem can suspend the same settings again.

For example, a user action can retry the paused request. If another writer submits different settings first, passing an older `Suspended` snapshot's settings is a new update. This uses the same app-owned `desired` value as [Change capture parameters](#change-capture-parameters); serialize this action with other changes to `desired`:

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

Relevant geometry or Metrics changes can reopen convergence. If usable Metrics are unavailable, retrying the same settings can leave the session suspended until usable Metrics arrive. A `Suspended` value indicates a pause. Choose when to retry using app policy, user action, or evidence that conditions changed. The SDK provides no automatic retry loop, retry timer, or resource-availability signal.

## API reference

### Session operations

Public session and capture types are in `io.screenstream.capture`. The [encoder plugin contract](encoder-plugin.md) is in `io.screenstream.capture.encoder`. The session’s synchronous operations and Flow getters are thread-safe. `start()` and `stop()` suspend while awaiting their results. See [startup](#startup-details) and [shutdown](#stop-a-capture-run) for work that can run on the caller’s thread. `ScreenCaptureSession` is an identity handle.

| Operation | Contract |
| --- | --- |
| `ScreenCaptureEngine.createSession(context, mediaProjection, encoder, captureMetricsSource): ScreenCaptureSession` | [Ownership](#prepare-the-android-host) and [configuration](#select-capture-metrics). The default metrics path requires a usable application context and display service or throws `IllegalArgumentException`. |
| `suspend fun start(initialParameters: ScreenCaptureParameters): Unit` | [Single accepted start, readiness, and cancellation](#startup-details). Without an argument, capture defaults apply. Repeated, terminal, or race-losing invocations can throw `IllegalStateException`. |
| `fun updateParameters(parameters: ScreenCaptureParameters): Unit` | [Update admission](#change-capture-parameters) and [equal retry](#retry-suspended-capture). |
| `suspend fun stop(): Unit` and `fun requestStop(): Unit` | [Shutdown and its completion boundary](#stop-a-capture-run). |

If an update cannot allocate its tracking identity, the call throws `ScreenCaptureException` with `InternalFailure` and offers `Failed` with that problem as the run outcome. The normal [terminal priority](#lifecycle-states) still applies. `ScreenCaptureException.problem: ScreenCaptureProblem` gives the stable classification.

See [frame and geometry values](#applied-output-information), [parameter types](#image-and-geometry), [metrics and observers](#custom-capture-metrics), and [flows, states, statistics, and diagnostics](#monitor-capture).

[Architecture](architecture.md#engine-and-encoder-integration) explains how the engine coordinates capture and input handback.
