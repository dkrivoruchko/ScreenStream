# Configure and monitor capture

Pass a `ScreenCaptureParameters` value to [`start`](usage.md#choose-initial-settings) to choose the image transform and timing. You can change both while capture is running.

Android consent determines what you capture. To measure a particular display or supply custom geometry, choose a [metrics source](#choose-capture-metrics) when creating the session.

## Size and transform the image

The default request captures the full source in color with automatic timing. It scales each dimension by 0.5, rounding half pixels up. Each dimension stays at least one pixel.

Constructors reject invalid inputs such as negative insets or nonpositive sizes. The session checks constraints that depend on the actual geometry.

1. Select the full source or one half. Selecting half requires at least two columns. An odd width gives the extra column to `RightHalf`. Apply `CropInsetsPx` to the unrotated selection. Leave at least one pixel on each axis.
2. Rotate clockwise, then mirror in the rotated image. After a quarter turn, `Mirror.Horizontal` swaps left and right in the new orientation.
3. Scale both axes with `OutputSize.ScaleFactor` or choose bounds. `OutputSize.TargetSize(1280, 1280)` fits a 1920 × 1080 image into 1280 × 720 without padding. The default `AspectFit` can enlarge smaller images. It fills the limiting axis and rounds the other to the nearest pixel, with half pixels rounded up and a minimum of one pixel. This can change the aspect ratio. `OutputSize.ContentMode.Stretch` fills both bounds and can distort the image.
4. Choose color or grayscale. Output assumes SDR and sRGB. On API 33 and later, an explicitly observed Display P3 image can end the run with `UnsupportedColorSpace` even for grayscale. Other inputs carry no guarantee of gamut or HDR conversion.

An unrepresentable output dimension gives `InvalidRequest`. Valid dimensions whose packed RGBA rows or image exceed the `Int` byte limit give `ResourceExhausted`.

> [!WARNING]
> Never rely on cropping for redaction. Upstream scaling can mix pixels across selection edges.

During resize, frames may briefly appear displaced or scaled. The first submission after recovery can use content already available before recovery.

## Set frame timing

A read grant lets the engine attempt to acquire the latest image. Consecutive reads can return the same image from the producer.

The frame’s `readGrantTimeNs` records elapsed realtime in nanoseconds, including deep sleep, sampled before borrowing the buffer. The engine acquires the image later.

`FrameRate.Auto` follows source availability and capacity. `FrameRate.MaxFps` sets a ceiling of 1–120 read grants per second. `FrameRate.SamplingInterval` spaces grants by at least the chosen interval, from one second to one hour. The first grant can be immediate. Adopting a changed rate resets pacing history. Retrying the same request preserves it.

The engine can skip images. Reads and sink callbacks can occur closer together than their grant times suggest.

## Change settings and recover

Keep your app’s latest accepted request in one place. Initialize `var desired = initial` with the immutable request passed to `start`, or use `ScreenCaptureParameters()` for defaults. **Serialize each edit from reading `desired` through storing the accepted value.** Session calls are thread-safe, but two callers copying the same older request can overwrite each other’s changes.

These excerpts run in app controls with access to the current `session` and `desired`. For example, to limit read grants to 15 per second while preserving the image settings, submit a complete updated request.

```kotlin
val next = desired.copy(
    frameRate = FrameRate.MaxFps(15),
)
if (session.tryUpdate(next)) {
    desired = next
}
```

A false result leaves the session unchanged. The session accepts updates from the moment it reserves the first `Active` until a stop or failure closes admission. You might still see `Starting` when updates become possible.

### Check which settings took effect

1. A true result confirms acceptance. A newer request can supersede an accepted one before application.
2. While capture is paused, `Reconfiguring` and `Suspended` show the [adopted request](architecture.md#reconfiguration-and-recovery). Their `lastOutputInfo` describes the previous applied plan. An `Active` with matching `outputInfo.parameters` shows the applied settings.
3. Interpret each [submitted frame](encoder-plugin.md#return-a-loan) using its own `revision.outputInfo`. It pairs the unrotated capture geometry and cropped `appliedSourceRect` with the transformed `finalImageSize`. Already reserved submissions can arrive under older settings.

Applying settings does not force a new frame. The engine can use a pending frame notification from the same capture surface. Otherwise the next read waits for another notification, even after `Active` shows the new settings. That wait can be indefinite if the source stays quiet.

### Resume a suspended session

A problem that prevents the first `Active` can fail startup directly. After that first assignment, watch for `ScreenCaptureState.Suspended`, even while `start` is still pending.

**Check the state before choosing a remedy.** A `Failed` session has ended. For example, if the [sample sink](encoder-plugin.md#consume-a-frame-synchronously) rejects the current layout with `ResourceExhausted`, startup can fail or the run can end. For another run, [check shutdown](usage.md#check-shutdown) and obtain fresh consent for a new session.

In `Suspended`, use `problem` to choose a response.

1. For `InvalidRequest`, correct the settings. If the crop leaves no content, remove the insets with the update below.
2. For `ResourceExhausted` from an output size or graphics limit, try a smaller output.
3. For `CaptureUnavailable`, check the [metrics source](#choose-capture-metrics). Capture can resume automatically when usable metrics return. A resize or retry alone cannot supply missing density. If the source completes during the outage, it cannot restore metrics for this run.

```kotlin
val corrected = desired.copy(
    crop = CropInsetsPx.ZERO,
)
if (session.tryUpdate(corrected)) {
    desired = corrected
}
```

If the session is still `Suspended`, the settings are valid and the obstacle has cleared, let the user retry the retained request. Pass the settings the app currently wants.

```kotlin
val retryAccepted =
    session.tryRetrySuspended(desired)
```

An equal update retains the original object and never retries. `tryRetrySuspended` checks that the session still accepts work, has settled in suspension with no pending successor and holds equal settings including frame rate. A later suspension with equal settings also qualifies.

If `retryAccepted` is false, the request changed nothing. A true result confirms acceptance only. An update or stop can supersede the retry before any attempt. A persistent problem can suspend capture again. **An accepted retry need not produce a new state emission.** There is no retry timer.

For both updates and retries, dispatch can fail even before the call returns true. If the engine cannot allocate a revision, the call throws `ScreenCaptureException` with `InternalFailure`. Handle that exception where the control calls the session.

## Observe capture

To follow the run from the UI, supply a UI-owned `uiScope: CoroutineScope` and a fast `onState: (ScreenCaptureState) -> Unit` callback. Use the session from the [capture owner](usage.md#run-a-capture-session).

```kotlin
val observer = uiScope.launch {
    session.state.collect { state ->
        onState(state)
    }
}
```

Call `observer.cancel()` when the UI detaches or switches sessions. Reading or collecting any of the three stable read-only flows never starts capture. They stay open after shutdown. An indefinite collector launched as a child of the capture operation would keep that operation from completing normally.

Keep collectors nonblocking because they can run inline. A failing collector dispatcher can interrupt publication or leave collectors waiting.

**`state`** starts at `NotStarted`. `isCapturedContentVisible` is informational. A false value does not pause capture. Terminal states retain the latest accepted request or constructor defaults, plus the last applied plan if any.

**`stats`** starts at zero with no readback sample. Publication follows activity, with no sampling timer. Successful fills include obsolete images. The saturating sum of drop reasons can count a stale fill and its failed discard separately. Measure delivery at the sink.

**`diagnosticEvents`** helps with troubleshooting. Events can be lost, arrive out of order or follow shutdown. There is no replay.

State and statistics hold independent snapshots that compare by value, even across sessions. Distinguish runs by session identity. Each flow can skip intermediate values. Identical diagnostic fields can describe separate events. Use [operation results](usage.md#check-shutdown) to confirm shutdown.

## Choose capture metrics

Choose a metrics source consistent with the content the user agreed to share.

1. `ScreenCaptureSession.create(context, projection, sink)` uses the application context and display service to follow the default display.
2. To follow a particular display object, pass `CaptureMetricsSource.fromDisplay(context, display)` as the first argument instead. Losing its valid association with the display service makes metrics unavailable. Restoring the association can restore capture.
3. For custom geometry, pass your own `CaptureMetricsSource`. The session retains that instance. Return a close handle promptly for each independent subscription. The session needs that handle before it can become ready. Report positive dimensions and density, then changes, using `onMetricsChanged(null)` for a temporary outage. Serialize callbacks if order matters. `onComplete()` freezes availability, so completing during an outage prevents recovery from that source. `onFailure` can end the run with `InternalFailure`. See the interface KDoc for callback and cleanup obligations.

The built-in sources sample real display size through API 30 and maximum window bounds from API 31. These bounds can be smaller than the display and do not track your activity window.

Through API 33 the metrics determine all capture geometry. On API 34 and later, source dimensions are provisional. The engine waits for a valid [captured-content resize](https://developer.android.com/media/grow/media-projection#customization) before validating the requested crop and output against authoritative dimensions. Subsequent resizes determine width and height as the engine adopts them. Metrics must still supply availability and density.
