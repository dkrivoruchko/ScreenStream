# Capture and consume JPEGs

[Add the encoder](../README.md#add-the-encoder) and follow the
[Android host guide](../../engine/docs/usage.md#prepare-the-android-host).
Call the function below from a cancellable job in the foreground service after
promotion. Pass the non-null result data from a fresh successful consent request.
Keep the job so the user can stop capture even during startup.

Start with [capture](#run-capture-and-subscribe) and
[shutdown](#stop-and-check-shutdown). To see progress,
[read JPEG statistics](#read-jpeg-statistics).

## Run capture and subscribe

Supply a fast, nonblocking `offer` function. It receives an app-owned JPEG array,
the capture settings and geometry used for those pixels, the JPEG quality and the
original read grant time in nanoseconds. Bound any queue behind it and choose what
to drop when the queue fills.

```kotlin
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.jpeg.JpegEncoder
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

suspend fun captureJpegs(
    context: Context,
    resultData: Intent,
    initial: ScreenCaptureParameters,
    offer: (ByteArray, CaptureOutputInfo, Int, Long) -> Unit,
): ScreenCaptureState.Terminal = coroutineScope {
    val jpeg = JpegEncoder(quality = 80)
    val manager = checkNotNull(
        context.getSystemService(MediaProjectionManager::class.java),
    )
    val projection = checkNotNull(
        manager.getMediaProjection(Activity.RESULT_OK, resultData),
    )
    val session = try {
        ScreenCaptureSession.create(context, projection, jpeg)
    } catch (failure: Throwable) {
        try {
            projection.stop()
        } catch (stop: Exception) {
            if (stop !== failure) failure.addSuppressed(stop)
        }
        throw failure
    }

    try {
        launch(start = CoroutineStart.UNDISPATCHED) {
            jpeg.consumeFrames { frame ->
                val bytes = ByteArray(frame.byteCount)
                frame.copyTo(bytes)
                offer(
                    bytes,
                    frame.outputInfo,
                    frame.quality,
                    frame.readGrantTimeNs,
                )
            }
        }
        launch { session.start(initial) }
        session.awaitStopped()
    } finally {
        session.requestStop()
    }
}
```

### Startup

The factory attaches the encoder once. If creation fails, the app must stop the
projection. After success only the session can use or stop it. Always create a
fresh encoder for a new run.

The example subscribes before starting capture. Initialize everything the callback
uses first. A JPEG can arrive before `start` returns.

The example ignores the startup result. Only `ScreenCaptureStart.Ready` confirms
readiness. `ScreenCaptureStart.Stopped` means capture stopped before readiness.
Neither result guarantees a JPEG. Keep the main Looper responsive and follow the
[startup and cancellation rules](../../engine/docs/usage.md#startup-and-cancellation).
Startup and the passive shutdown wait run concurrently so a failure in either can
interrupt the other.

### Subscriber failures

If starting the delivery thread or calling `offer` fails, the subscription ends.
`consumeFrames` propagates the failure unless cancellation wins. If `offer` throws
`CancellationException`, capture can continue without a subscriber. Other uncaught
failures in the [subscriber coroutine](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/launch.html)
cancel the capture scope. Handle those around `captureJpegs`. To keep capturing
after a recoverable consumer failure, handle it inside the child and let
cancellation propagate.

## Stop and check shutdown

Cancel the owning job to stop. The example requests stop in `finally` inside
[`coroutineScope`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/coroutine-scope.html),
before scope exit waits for children. This also covers a run that never started.
Let caller cancellation propagate.

1. Handle acquisition and factory failures and any startup `ScreenCaptureException`
   around the call. Use its `problem` for decisions.
2. On normal return, inspect `Stopped.reason` or `Failed.problem`. A failed capture
   can shut down successfully. The example waits for the subscriber too.
3. Handle `ScreenCaptureShutdownException` separately. Its `outcome` can be null.
   Neither a cancelled wait nor a shutdown failure returns projection ownership.

If your [foreground service](../../engine/docs/usage.md#prepare-the-android-host)
needs shutdown confirmation before teardown, add the engine’s
[bounded shutdown check](../../engine/docs/usage.md#limit-the-remaining-wait)
immediately after `requestStop()` in `finally`. Record that result once and apply
the service’s failure policy if shutdown remains unconfirmed. The budget covers
only the remaining engine wait. Callback completion has no deadline.
`awaitStopped()` alone can return while encoding, delivery and graphics cleanup
continue. Keep callback resources alive until the subscriber job actually finishes.

## Keep a frame

A `JpegFrame` is borrowed. **Read its properties and copy the bytes on the receiving
thread before the callback returns.** Access from another thread or after return
throws `IllegalStateException`. The immutable metadata and copied bytes remain yours.

For reusable storage, call `frame.copyTo(destination, offset)` and use only the
returned number of bytes starting at that offset. A negative offset or insufficient
space throws `IndexOutOfBoundsException` and leaves the destination unchanged.
Keep the array reserved until every reader has finished with the copy.

Interpret the bytes using `frame.outputInfo` and `frame.quality`. A frame already
selected can arrive after a setting changes, cancellation or stop. The elapsed
realtime sample `readGrantTimeNs` precedes the engine’s buffer borrow. Both
[replay and re-encoding](architecture.md#when-pixels-can-return) can repeat it.

## Read JPEG statistics

`val stats = jpeg.snapshotStats()` reads one immutable snapshot inside
`captureJpegs`. Counts accumulate for this encoder and can change after
capture stops.

| Field | What it measures |
| --- | --- |
| `encodedFrameCount` | Successful encodes, including re-encodes and discarded JPEGs. |
| `publishedFrameCount` | JPEGs added to the cache, even without a subscriber. |
| `deliveredFrameCount` | Normal callback returns, including replays. |
| `encodedFps` | Successful encodes in the last full one-second window. |
| `encodingFailureCount` | Failed encodes. A native attempt and its retry count as one encode. |
| `callbackFailureCount` | Failed deliveries after JPEG selection, including replays. |

FPS windows start when the encoder attaches. The example below shows a dash
for `null` until the first window ends. Zero means an empty window. A later
snapshot can include an encode that finished in that window but was counted late.

A snapshot taken before `offer` returns excludes the current callback.
A normal return counts even if your queue drops the copy. Slow subscribers
can skip publications. Subtracting counts cannot measure dropped frames. See
[how to read the counters](architecture.md#read-the-counters) and
[`JpegStats`](../src/main/kotlin/io/screenstream/capture/jpeg/JpegStats.kt)
for details. Inside `captureJpegs`, `session.stats.value` reads the engine’s
separate `StateFlow` of RGBA capture statistics.

### Show live statistics

For live updates, add a fast, thread-safe, nonthrowing
`showStats: (String) -> Unit` parameter before `offer` and import
`kotlinx.coroutines.delay`. Supply `showStats` in your app.
Replace only `session.awaitStopped()` in the
[capture example](#run-capture-and-subscribe). Keep the outer `finally`.

```kotlin
val refresh = launch {
    while (true) {
        val s = jpeg.snapshotStats()
        showStats(
            "Encoded ${s.encodedFrameCount}, " +
                "published ${s.publishedFrameCount}, " +
                "delivered ${s.deliveredFrameCount}, " +
                "encode FPS ${s.encodedFps ?: "—"}"
        )
        delay(1_000)
    }
}
try {
    session.awaitStopped()
} finally {
    refresh.cancel()
}
```

The child coroutine samples even when no frames arrive. Cancel it on exit so
the scope can finish. A refresh can still be running when cancelled. Keep
its resources alive until the capture job finishes.

### If JPEGs stop arriving

1. Check `session.state`. Failure to allocate the current RGBA buffers can end
   capture. For a suspension, correct the image request or
   [retry a settled suspension](../../engine/docs/settings.md#resume-a-suspended-session).
   Changing quality cannot resume capture.
2. Check that the subscriber is still running. Compare `encodingFailureCount`
   with `callbackFailureCount`. A failed encode can leave the previous
   compatible JPEG available.
3. Follow the engine’s [observation rules](../../engine/docs/settings.md#observe-capture).
   Diagnostic events can be lost. Engine flows stay open after shutdown.
   Collect them in a separate scope or cancel the collectors on exit so
   `captureJpegs` can finish.

## Change settings and check progress

For controls during capture, expose `session` and `jpeg` inside the protected
`try` block before startup and detach the controls on exit. Choose the backend at
construction. Use `JpegEncoder(backendMode = JpegBackendMode.FrameworkOnly)` to
skip native loading. The default is [`Auto`](architecture.md#how-compression-is-selected).

This excerpt runs in a serialized app control with `var desired = initial` kept
across edits. Add the import `io.screenstream.capture.FrameRate`. Supply
`showQualityUnavailable()` for your UI.

```kotlin
val next = desired.copy(frameRate = FrameRate.MaxFps(15))
if (session.tryUpdate(next)) {
    desired = next
}
if (!jpeg.tryUpdateQuality(70)) {
    showQualityUnavailable()
}
```

The two requests are independent. Each returns true on acceptance, and a later
edit can supersede it. A capture update can be too early or too late. Check
[`session.state`](../../engine/docs/settings.md#check-which-settings-took-effect)
for the applied output. Handle `ScreenCaptureException` at the update site.

Quality is a hint from 0 to 100. Invalid values throw `IllegalArgumentException`
even after stop. You can set quality before attachment. While admission is open,
repeating the same value succeeds without requesting work. A change clears the
cache and can re-encode existing pixels. After admission closes a valid update
returns false. Inspect each delivered frame for the quality actually used.

## Replace a subscriber

Only one `consumeFrames` call can hold the subscription, even before attachment.
A competing call throws `IllegalStateException`. With no active subscriber and
admission closed, the call returns immediately. Encoding can run without a subscriber.

1. Keep the `Job` returned by the first `launch` in the
   [capture example](#run-capture-and-subscribe).
2. From another live coroutine, call [`cancelAndJoin()`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/cancel-and-join.html)
   on that job. If the wait is cancelled, wait for completion from a live owner
   before releasing resources or replacing the subscriber.
3. Once the job finishes, launch a new `consumeFrames` call on the same encoder
   if the run is still open. It can replay the latest compatible image.
   Launch the replacement in the original capture scope if `captureJpegs` must
   wait for it. If another scope owns it, keep and join its job separately.

Each subscription has a dedicated delivery thread. `cancel()` requests cancellation.
A selected callback can still begin. Even on cancellation, `consumeFrames` waits
for that callback to finish. Never wait inside the callback for its own subscription
to finish. A blocked callback can delay replacement and
[completion of the enclosing scope](#stop-and-check-shutdown) indefinitely.
