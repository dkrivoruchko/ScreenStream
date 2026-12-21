# Capture and consume JPEGs

[Add the encoder](../README.md#add-the-encoder) to your Android module.

Before capture, [prepare the Android host](../../engine/docs/usage.md#prepare-the-android-host).
Obtain fresh consent for each run and promote the service to the foreground before acquiring the projection.

## Run capture

<a name="run-capture-and-subscribe"></a>
Copy the Kotlin file below into your Android module. If you use several capture examples,
put each in a separate package.

1. Create a `CaptureOwner` named `owner` with the service’s coroutine scope and context.
   Supply fast, nonblocking callbacks that never throw.
2. In `offer`, accept a JPEG byte array, the capture settings and geometry used for those
   pixels, the JPEG quality and the original read grant time in nanoseconds.
   Initialize everything `offer` uses before starting capture. It runs on a delivery
   thread. Bound any queue behind it and decide what to drop when full.
3. In `onFinished`, inspect `Stopped.reason` or `Failed.problem`. In `onFailure`, handle exceptions
   from projection acquisition, session creation, startup, delivery or [shutdown](#stop-capture).
4. After foreground promotion, use the non-null consent result as `resultData`.

Start capture with `val job = owner.start(resultData)`. To stop capture, call
`owner.stop()`. To wait for cleanup, call `job.join()` from a separate, active coroutine.
Do not block the main thread. Job completion alone does not confirm that the projection stopped.

Call `start` and `stop` on the main thread. Wait for the previous job to finish before starting
another run. Never join the capture job or restart capture from a callback.

The example fits images within 1280 × 720 and limits
[read grants](../../engine/docs/settings.md#set-frame-timing) to 30 per second.
Use `ScreenCaptureParameters()` for the default [image size and timing](../../engine/docs/settings.md).
Each run creates a fresh `JpegEncoder` with the default
[compression backend](architecture.md#how-compression-is-selected), `JpegBackendMode.Auto`.
Choose `JpegBackendMode.FrameworkOnly` at construction to skip native loading.

The example creates the encoder before acquiring the projection.
`ScreenCaptureSession.create` attaches the encoder synchronously, once per run.
If session creation throws, stop the projection. On success, only the session may use or stop it.
Enter `try` immediately after creation so every exit requests stop, even if startup never runs.

```kotlin
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import io.screenstream.capture.CaptureOutputInfo
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.jpeg.JpegBackendMode
import io.screenstream.capture.jpeg.JpegEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

class CaptureOwner(
    private val scope: CoroutineScope,
    private val context: Context,
    private val offer: (ByteArray, CaptureOutputInfo, Int, Long) -> Unit,
    private val onFinished: (ScreenCaptureState.Terminal) -> Unit,
    private val onFailure: (Exception) -> Unit,
) {
    private var captureJob: Job? = null

    fun start(resultData: Intent): Job {
        check(captureJob?.isCompleted != false) { "Capture is still running" }
        return startCapture(scope, context, resultData, offer, onFinished, onFailure)
            .also { captureJob = it }
    }

    fun stop() {
        captureJob?.cancel()
    }
}

private fun startCapture(
    scope: CoroutineScope,
    context: Context,
    resultData: Intent,
    offer: (ByteArray, CaptureOutputInfo, Int, Long) -> Unit,
    onFinished: (ScreenCaptureState.Terminal) -> Unit,
    onFailure: (Exception) -> Unit,
): Job = scope.launch {
    val initial = ScreenCaptureParameters(
        outputSize = OutputSize.TargetSize(1280, 720),
        frameRate = FrameRate.MaxFps(30),
    )
    val outcome = try {
        captureJpegs(context, resultData, initial, offer)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onFailure(failure)
        return@launch
    }
    onFinished(outcome)
}

private suspend fun captureJpegs(
    context: Context,
    resultData: Intent,
    initial: ScreenCaptureParameters,
    offer: (ByteArray, CaptureOutputInfo, Int, Long) -> Unit,
): ScreenCaptureState.Terminal = coroutineScope {
    val jpeg = JpegEncoder(quality = 80, backendMode = JpegBackendMode.Auto)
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

The example calls `start()` and `awaitStopped()` concurrently so a failure
in either can interrupt the other. The child starts capture once while its parent waits for
shutdown. If creation fails and stopping the projection also throws an ordinary exception,
the example preserves the original failure.

`startCapture` reports the result through `onFinished` or `onFailure`.
If capture exits with `CancellationException`, neither callback runs.
Cancelling the job cannot retract a callback already in progress.
Use job completion for cleanup. It does not confirm that the projection stopped.

### Startup

The example ignores the startup result. Only `ScreenCaptureStart.Ready`
confirms readiness. `ScreenCaptureStart.Stopped` means capture stopped before
readiness. Neither result guarantees an image or fresh pixels.

The example subscribes before starting capture. A JPEG can arrive before
`start` returns. Check that `offer` receives a nonempty JPEG. Your app owns
the byte array.

Keep the main Looper responsive. See
[Startup and cancellation](../../engine/docs/usage.md#startup-and-cancellation).

## Stop capture

<a name="stop-and-check-shutdown"></a>
`owner.stop()` cancels the capture job, even during startup.
If a session exists, the `finally` block calls `requestStop()` inside
[`coroutineScope`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/coroutine-scope.html),
before scope exit waits for children.

Cancellation alone leaves shutdown unconfirmed.
[Limit the remaining wait](../../engine/docs/usage.md#limit-the-remaining-wait)
if service teardown requires confirmation. Call `confirmShutdown` in `finally`
immediately after `session.requestStop()`. Report shutdown only through the
helper’s callbacks. Do not report it again from `onFinished` or `onFailure`.
Handle startup errors separately. If shutdown remains unconfirmed, apply
your service’s failure policy.

The budget covers only the remaining engine wait. Callback completion has no
deadline. `awaitStopped()` waits without requesting stop. It can return while
encoding, delivery and graphics cleanup continue. The example also waits for
the subscriber. Keep callback resources alive until its job finishes.

## Handle failures

A failed capture can shut down successfully. In that case, `onFinished` can
receive `Failed`.

| Where it failed | What to check |
| --- | --- |
| Setup or startup | Handle projection acquisition and session creation errors. For a startup `ScreenCaptureException`, use its `problem`. |
| Capture | `consumeFrames` can return normally when capture fails. During the run, check `session.state.value`. |
| Encoding | Check [`encodingFailureCount`](monitoring.md#understand-encoder-metrics). Capture can continue with the previous compatible JPEG still available. Some encoding failures can end the run. |
| <a name="subscriber-failures"></a>Delivery | If the delivery thread fails to start or the callback throws, the subscription ends. `consumeFrames` propagates the failure unless cancellation wins. |
| Shutdown | Handle `ScreenCaptureShutdownException` separately. Its `outcome` can be null. Neither a cancelled wait nor a shutdown failure returns projection ownership. |

If images stop arriving, [check capture, encoding and delivery](monitoring.md#if-jpegs-stop-arriving).

If `offer` throws `CancellationException`, capture can continue without a
subscriber. Other uncaught failures in the
[subscriber coroutine](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/launch.html)
cancel the capture scope. To keep capturing after a recoverable consumer
failure, handle it inside the child and let cancellation propagate.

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

## Replace a subscriber

Only one `consumeFrames` call can hold the subscription, even before attachment.
A competing call throws `IllegalStateException`. With no active subscriber and
admission closed, the call returns immediately. Encoding can run without a subscriber.

1. In [`captureJpegs`](#run-capture), keep the subscriber’s
   `Job` returned by `launch(start = CoroutineStart.UNDISPATCHED)`.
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
[completion of the enclosing scope](#stop-capture) indefinitely.

## Change settings

<a name="change-settings-and-check-progress"></a>
For controls during capture, expose `session` and `jpeg` inside the protected
`try` block after creation and before startup. Detach the controls on exit.

Serialize edits and keep `var desired = initial` across changes.
See how [`CaptureControls`](../../engine/docs/settings.md#change-settings-and-recover)
serializes updates and retries.

1. To lower the read limit, create `val next = desired.copy(frameRate = FrameRate.MaxFps(15))`.
2. Set `desired = next` only if `session.tryUpdate(next)` returns `true`.
   Handle `ScreenCaptureException` at the update site.
3. Check [`session.state`](../../engine/docs/settings.md#check-which-settings-took-effect)
   for the applied output. If capture is suspended, follow the
   [recovery steps](../../engine/docs/settings.md#resume-a-suspended-session).

A capture update can be too early or too late. A later edit can supersede an
accepted request.

To change JPEG quality independently, call `jpeg.tryUpdateQuality(70)`.
A `true` result confirms acceptance. Rapid changes can coalesce. If the call
returns `false`, the encoder has stopped accepting work. Tell the user that
quality changes are unavailable for this run.

Quality is a hint from 0 to 100. Invalid values throw `IllegalArgumentException`
even after stop. You can set quality before attachment. While admission is open,
repeating the same value succeeds without requesting work. A change clears the
cache and can re-encode existing pixels. Inspect each delivered frame for the
quality actually used.

## Monitor encoding and delivery

<a name="read-encoder-statistics"></a>
Call `jpeg.snapshotStats()` from any thread. The snapshot covers one encoder.
It counts encodes, cache publications and callback results separately. Encoding
and delivery can finish after capture stops, so later snapshots can change.

- <a name="read-jpeg-statistics"></a>[Understand encoder metrics](monitoring.md#understand-encoder-metrics).
- <a name="show-live-statistics"></a>[Show live metrics](monitoring.md#show-live-metrics).
- <a name="if-jpegs-stop-arriving"></a>[Check why JPEGs stopped arriving](monitoring.md#if-jpegs-stop-arriving).
