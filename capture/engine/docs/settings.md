# Configure and monitor capture

Pass a `ScreenCaptureParameters` value to [`start`](usage.md#choose-initial-settings) to choose the image transform and timing. You can change both while capture is running.

Android consent determines what you capture. To measure a particular display or supply custom geometry, choose a [metrics source](#choose-capture-metrics) when creating the session.

## Size and transform the image

Use these [`ScreenCaptureParameters`](../src/main/kotlin/io/screenstream/capture/ScreenCaptureParameters.kt)
properties to choose the pixels and the pace of new reads.

| Setting | Choices and limits | Default |
| --- | --- | --- |
| `sourceRegion` | `SourceRegion.Full`, `LeftHalf` or `RightHalf`. A half requires at least two columns. The right half gets any extra column. | `Full` |
| `crop` | `CropInsetsPx(left, top, right, bottom)` in the unrotated selection. Use nonnegative insets and leave at least one pixel on each axis. | `CropInsetsPx.ZERO` |
| `rotation` | Clockwise `Rotation.Degrees0`, `Degrees90`, `Degrees180` or `Degrees270`. | `Degrees0` |
| `mirror` | `Mirror.None`, `Horizontal` or `Vertical` in the rotated image. | `None` |
| `outputSize` | `OutputSize.ScaleFactor(factor)` with a finite positive factor, or `TargetSize(widthPx, heightPx, contentMode)` with positive bounds. | `ScaleFactor(0.5)` |
| `colorMode` | `ColorMode.Color` or `Grayscale`. | `Color` |
| [`frameRate`](#set-frame-timing) | `FrameRate.Auto`, `MaxFps(fps)` from 1 to 120, or `SamplingInterval(interval)` from one second to one hour. | `Auto` |

The engine selects the source, crops, rotates, mirrors and then scales. For example,
start with 1920 × 1080 and no crop.

1. `SourceRegion.LeftHalf` selects 960 × 1080.
2. `Rotation.Degrees90` turns it into 1080 × 960. A horizontal mirror would now swap left and right in this orientation.
3. `OutputSize.TargetSize(1280, 720)` uses `OutputSize.ContentMode.AspectFit` by default.
   The height limits the scale to 0.75, so the result is **810 × 720** without padding.

`AspectFit` can enlarge smaller images. The engine rounds scaled dimensions to the nearest
pixel, with half pixels rounded up and a minimum of one pixel. This can change
the aspect ratio. `OutputSize.ContentMode.Stretch` fills both bounds and can distort the image.

Constructors reject invalid inputs such as negative insets. The session checks geometry
when applying a request. Crop insets stay fixed in source pixels. After a resize, a crop
that used to fit can leave no pixels and cause `InvalidRequest`.

Output assumes SDR and sRGB. On API 33 and later, an explicitly observed Display P3 image
can end the run with `UnsupportedColorSpace` even for grayscale. Other inputs carry no
guarantee of gamut or HDR conversion.

An unrepresentable output dimension gives `InvalidRequest`. Valid dimensions whose packed RGBA rows or image exceed the `Int` byte limit give `ResourceExhausted`.

> [!WARNING]
> Never rely on cropping for redaction. Upstream scaling can mix pixels across selection edges.

During resize, frames may briefly appear displaced or scaled. The first submission after recovery can use content already available before recovery.

## Set frame timing

A read grant lets the engine attempt to acquire the latest image. Consecutive reads can return the same image from the producer.

The frame’s [`readGrantTimeNs`](architecture.md#from-projection-to-pixels) records elapsed
realtime in nanoseconds, including deep sleep, sampled before borrowing the buffer.
The engine acquires the image later.

`FrameRate.Auto` follows source availability and capacity. `MaxFps` caps the grant rate.
`SamplingInterval` sets a minimum gap between grant times. The first grant can be immediate.
Adopting a changed rate resets pacing history. Retrying the same request preserves it.

The engine can skip images. Reads and sink callbacks can occur closer together than their
grant times suggest.

## Change settings and recover

Keep the latest accepted request for each run. Session calls are thread-safe, but two
edits based on the same old request can overwrite each other. The example serializes
updates and retries, starting with the actual `initial` passed to `start`.

In the [capture example](usage.md#run-a-capture-session), add these imports.

```kotlin
import io.screenstream.capture.CropInsetsPx
import io.screenstream.capture.ScreenCaptureException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
```

Add this class to the same file. Use a fast, nonthrowing edit that returns a complete
request. The lock covers the entire edit, including the call to the session.

```kotlin
class CaptureControls internal constructor(
    val session: ScreenCaptureSession,
    initial: ScreenCaptureParameters,
) {
    enum class Result { Accepted, Rejected, Error }

    private val lock = Mutex()
    private var desired = initial

    suspend fun update(
        edit: (ScreenCaptureParameters) -> ScreenCaptureParameters,
    ): Result = lock.withLock {
        val next = edit(desired)
        val result = attempt { session.tryUpdate(next) }
        if (result == Result.Accepted) desired = next
        result
    }

    suspend fun retry(): Result = lock.withLock {
        attempt { session.tryRetrySuspended(desired) }
    }

    private fun attempt(action: () -> Boolean): Result = try {
        if (action()) Result.Accepted else Result.Rejected
    } catch (_: ScreenCaptureException) {
        Result.Error
    }
}
```

1. Inside `CaptureOwner`, add `private val activeControls = MutableStateFlow<CaptureControls?>(null)`
   and `val controls: StateFlow<CaptureControls?> get() = activeControls`.
2. Add `activeControls: MutableStateFlow<CaptureControls?>` before `onSample` in both
   `startCapture` and `captureFrames`. Pass `activeControls` before `onSample` in both calls.
3. In `captureFrames`, replace only the final `try`/`finally` after session creation.
   Keep the projection cleanup on creation failure.

```kotlin
try {
    activeControls.value = CaptureControls(session, initial)
    launch { session.start(initial) }
    session.awaitStopped()
} finally {
    try {
        activeControls.value = null
    } finally {
        session.requestStop()
    }
}
```

Read `val controls = owner.controls.value` when handling a user action. If it is null,
disable the action. Otherwise call these methods from a coroutine for that run.

- Limit read grants to 15 per second with `controls.update { it.copy(frameRate = FrameRate.MaxFps(15)) }`.
- Remove a crop with `controls.update { it.copy(crop = CropInsetsPx.ZERO) }`.
- [Retry a suspension](#resume-a-suspended-session) with `controls.retry()`.

Handle the result at the call site. Do not assume the capture scope runs on the UI thread.

- **`Accepted`** means the call returned true. Dispatch can still fail, even before the call returns.
- **`Rejected`** means false. Nothing changed. Updates can be too early or the run may be
  ending. The engine accepts updates from the first `Active` reservation, even if you still
  see `Starting`, until stop or failure closes admission.
- **`Error`** means the call threw `ScreenCaptureException` because revision allocation
  failed. Leave `desired` unchanged. The engine also proposes `InternalFailure` as the run
  outcome. Use the [shutdown result](usage.md#check-shutdown) to report the outcome once.
  A stop can take priority.

For an update rejected during startup, the app can keep the latest pending edit.
Use one serial event handler for new edits and resubmission. The lock cannot order
queued UI events. Discard the pending edit on a newer edit, detachment or termination.
Submit it at most once more, when `owner.controls.value === controls` and
`controls.session.state.value` is a `ScreenCaptureState.Running`. Never automatically
repeat a rejected `retry()` or carry an action into the next run.

### Check which settings took effect

1. A true result confirms acceptance. A newer request can supersede an accepted one before application.
2. While capture is paused, `Reconfiguring` and `Suspended` show the [adopted request](architecture.md#reconfiguration-and-recovery). Their `lastOutputInfo` describes the previous applied plan. An `Active` with matching `outputInfo.parameters` shows the applied settings.
3. Interpret each [submitted frame](encoder-plugin.md#return-a-loan) using its own `revision.outputInfo`. It pairs the unrotated capture geometry and cropped `appliedSourceRect` with the transformed `finalImageSize`. Already reserved submissions can arrive under older settings.

Applying settings does not force a new frame. The engine can use a pending frame notification from the same capture surface. Otherwise the next read waits for another notification, even after `Active` shows the new settings. That wait can be indefinite if the source stays quiet.

### Respond to a capture problem

Check `problem` on `ScreenCaptureState.Suspended`, `ScreenCaptureState.Failed` or a startup
`ScreenCaptureException`. A problem before the first `Active` can fail startup directly.
After the first `Active`, capture can be suspended even while `start` is still pending.

| Problem | If `Suspended` | If startup or the run failed |
| --- | --- | --- |
| `InvalidRequest` | Correct the settings. Clear the crop if it leaves no content. | Check source geometry and scaled dimensions before a new run. |
| `ResourceExhausted` | Try a smaller output to reduce buffer or graphics requirements. | Check memory and sink size limits. The [sample sink](encoder-plugin.md#consume-a-frame-synchronously) can reject the current layout and end the run. |
| `CaptureUnavailable` | Check the [metrics source](#choose-capture-metrics). Capture can resume automatically when usable metrics return. | Check projection access, metrics, [startup timing](usage.md#why-startup-can-keep-waiting), the main Looper and [graphics requirements](architecture.md#from-projection-to-pixels). |
| `VirtualDisplayUnavailable` | Does not suspend capture. | The initial `MediaProjection.createVirtualDisplay` call returned `null`. |
| `UnsupportedColorSpace` | Does not suspend capture. | Check for Display P3 or a color space rejected by the sink. |
| `InternalFailure` | Does not suspend capture. | Record `problem`. A thrown exception or diagnostic event can add context. |

A failed session cannot restart. [Check shutdown](usage.md#check-shutdown) and obtain fresh
consent for a new session.

### Resume a suspended session

First [check how to resolve the reported problem](#respond-to-a-capture-problem).
If the settings are valid and the obstacle has cleared, let the user retry the retained
request. A resize or retry cannot supply missing density. If the metrics source completes
during an outage, it cannot restore metrics for this run.

An equal update retains the original object and never retries. `tryRetrySuspended` requires
an open session settled in suspension, no pending successor and equal settings including
frame rate. A later suspension with equal settings also qualifies.

An accepted retry can be superseded by an update or stop before any attempt. A persistent
problem can suspend capture again. **An accepted retry need not produce a new state
emission.** There is no retry timer.

## Monitor capture

<a name="observe-capture"></a>
Read `session.stats.value` for one [`ScreenCaptureStats`](../src/main/kotlin/io/screenstream/capture/ScreenCaptureStats.kt)
snapshot. Counts start at zero and saturate at `Long.MAX_VALUE`. These values cover
capture input. Check the encoder and your app’s transport separately for delivery.

| Field | What it measures |
| --- | --- |
| `capturedFrameCount` | Successful RGBA fills, including obsolete ones and those whose return to the sink fails. |
| `averageReadbackDuration` | Mean duration of successful pixel readbacks, including any wait for earlier GPU work. `null` before the first sample. Zero is a valid measurement. |
| `staleInputDropCount` | Successful fills selected for discard because they were already obsolete. |
| `failedInputDropCount` | Failed reads and immediate failures returning a buffer. A failed read followed by a failed discard adds one. |
| `inputDropReasonCount` | Sum of the two drop counts. A stale fill followed by a failed discard adds two reasons for one read. |

While `Active`, activity can publish changed values. Ordinary samples are at least one
second apart, starting from session creation. Publication can happen later, so consecutive
updates can arrive closer together. There is no sampling timer. The final snapshot can
come sooner. It includes only results accounted for before [shutdown freezes the totals](architecture.md#how-capture-stops).

To follow state changes, add this function to the [controls example](#change-settings-and-recover).

```kotlin
fun CaptureOwner.observe(
    uiScope: CoroutineScope,
    onState: (CaptureControls?, ScreenCaptureState?) -> Unit,
): Job = uiScope.launch {
    controls.collectLatest { current ->
        if (current == null) {
            onState(null, null)
        } else {
            current.session.state.collect { state -> onState(current, state) }
        }
    }
}
```

Call `val observer = owner.observe(uiScope, onState)` with a UI-owned scope and a fast,
nonthrowing callback. Clear the old display on null or when the controls instance changes.
A quick restart can skip the null notification. The observer can miss terminal state
even without a restart. Cancel the observer with
`observer.cancel()` when the UI detaches.

All three session flows stay open after shutdown. Reading them never starts capture.
An indefinite collector launched as a child of the capture operation can keep it from completing.

- `state` starts at `NotStarted`. A false `isCapturedContentVisible` does not pause capture.
  Terminal states retain the latest accepted request or constructor defaults and any last applied output.
- `state` and `stats` deliver independent snapshots. Both can skip intermediate values.
  Snapshots compare by value even across sessions. Distinguish runs by session identity.
- `diagnosticEvents` has no replay. Events can be lost, arrive out of order or follow
  shutdown. Identical fields can describe separate events. Use them for troubleshooting.
  Never parse a [diagnostic message](../src/main/kotlin/io/screenstream/capture/ScreenCaptureDiagnosticEvent.kt)
  to make control decisions.

Collectors can run inline. Keep them nonblocking and avoid synchronous calls that depend
on publication finishing. A collector dispatcher failure can fail the run or interrupt
final publication. Affected collectors can miss updates even if the latest value changed.
Use [operation results](usage.md#check-shutdown) to confirm shutdown.

## Choose capture metrics

Choose a metrics source consistent with the content the user agreed to share.

1. `ScreenCaptureSession.create(context, projection, sink)` uses the application context and display service to follow the default display.
2. To follow a particular display object, pass `CaptureMetricsSource.fromDisplay(context, display)` as the first argument instead. Losing its valid association with the display service makes metrics unavailable. Restoring the association can restore capture.
3. For custom geometry, pass your own `CaptureMetricsSource`. The session retains that instance. Return a close handle promptly for each independent subscription. The session needs that handle before it can become ready. Report positive dimensions and density, then changes, using `onMetricsChanged(null)` for a temporary outage. Serialize callbacks if order matters. `onComplete()` freezes availability, so completing during an outage prevents recovery from that source. `onFailure` can end the run with `InternalFailure`. See the [interface KDoc](../src/main/kotlin/io/screenstream/capture/CaptureMetrics.kt) for callback and cleanup obligations.

The built-in sources sample real display size through API 30 and maximum window bounds from API 31. These bounds can be smaller than the display and do not track your activity window.

Through API 33 the metrics determine all capture geometry. On API 34 and later, source
dimensions are provisional. Android’s [captured-content resize](https://developer.android.com/media/grow/media-projection#customization)
supplies the dimensions for [initial validation](architecture.md#how-the-session-becomes-ready)
and later changes. Metrics must still supply availability and density.
