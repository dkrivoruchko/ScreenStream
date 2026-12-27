# Run screen capture for a VNC server

[Add the encoder](../README.md#add-the-encoder) to your Android module.

Before capture, [prepare the Android host](../../engine/docs/usage.md#prepare-the-android-host).
Obtain fresh consent for each run and promote the service to the foreground before acquiring the projection.

To check delivery without capturing the screen, start with the [standby test](../README.md#verify-a-standby-update).

## Run capture

Copy the Kotlin file below into your Android module. If you use several capture examples,
put each in a separate package.

1. Create one `Desktop` named `desktop` when the server starts. Supply a
   `serverScope` that stays active across runs and a `disconnect` callback
   that aborts the given viewer’s connection. Keep `disconnect` fast,
   thread-safe, idempotent and nonthrowing. `onReady` can also signal closure.
   Use `desktop.encoder` to [serve viewers](rfb.md) before, during and between runs.
2. Create a `CaptureOwner` named `owner` with the service’s coroutine scope and context.
   Pass `desktop` to the owner. Supply fast, nonblocking callbacks that never throw.
3. In `onFinished`, inspect `Stopped.reason` or `Failed.problem`. In `onFailure`, handle exceptions
   from projection acquisition, session creation, startup or [shutdown](#stop-capture).
4. After foreground promotion, use the non-null consent result as `resultData`.

Start capture with `val job = owner.start(resultData)`. To stop capture, call
`owner.stop()`. To wait for cleanup, call `job.join()` from a separate, active coroutine.
Do not block the main thread. Job completion alone does not confirm that the projection stopped.

Call `start` and `stop` on the main thread. Wait for the previous job to finish before starting
another run. Never join the capture job or restart capture from a callback.

The example fits images within 1280 × 720 and limits
[read grants](../../engine/docs/settings.md#set-frame-timing) to 30 per second.
Use `ScreenCaptureParameters()` for the default [image size and timing](../../engine/docs/settings.md).

Each attempt needs a fresh `CaptureRun`. Calling `newRun()` before stopping
the previous run or after closing the encoder throws `IllegalStateException`.
Enter `try` immediately after `newRun()` so even an acquisition failure frees the run.
`ScreenCaptureSession.create` attaches the run synchronously.
If session creation throws, stop the projection. On success, only the session may use or stop it.

```kotlin
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import io.screenstream.capture.FrameRate
import io.screenstream.capture.OutputSize
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.vnc.PendingWrite
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.VncEncoder
import io.screenstream.capture.vnc.VncLogo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class CaptureOwner(
    private val scope: CoroutineScope,
    private val context: Context,
    private val desktop: Desktop,
    private val onFinished: (ScreenCaptureState.Terminal) -> Unit,
    private val onFailure: (Exception) -> Unit,
) {
    private var captureJob: Job? = null

    fun start(resultData: Intent): Job {
        check(captureJob?.isCompleted != false) { "Capture is still running" }
        return startCapture(scope, context, resultData, desktop, onFinished, onFailure)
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
    desktop: Desktop,
    onFinished: (ScreenCaptureState.Terminal) -> Unit,
    onFailure: (Exception) -> Unit,
): Job = scope.launch {
    val initial = ScreenCaptureParameters(
        outputSize = OutputSize.TargetSize(1280, 720),
        frameRate = FrameRate.MaxFps(30),
    )
    val outcome = try {
        desktop.capture(context, resultData, initial)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onFailure(failure)
        return@launch
    }
    onFinished(outcome)
}

class Desktop(
    private val serverScope: CoroutineScope,
    private val disconnect: (Viewer) -> Unit,
) : AutoCloseable {
    val encoder = VncEncoder(
        maxParallelism = 2,
        logo = VncLogo(
            width = 48,
            height = 64,
            argb = IntArray(48 * 64) { index ->
                if (index % 48 in 16..31) Color.TRANSPARENT else Color.WHITE
            },
            backgroundArgb = Color.BLACK,
        ),
    )

    internal fun scheduleDeadline(pending: PendingWrite) {
        serverScope.launch(start = CoroutineStart.UNDISPATCHED) {
            delay(5_000)
            if (pending.expire()) disconnect(pending.viewer)
        }
    }

    override fun close() = encoder.close()
}

private suspend fun Desktop.capture(
    context: Context,
    resultData: Intent,
    initial: ScreenCaptureParameters,
): ScreenCaptureState.Terminal = coroutineScope {
    var session: ScreenCaptureSession? = null
    val run = encoder.newRun()
    try {
        val manager = checkNotNull(
            context.getSystemService(MediaProjectionManager::class.java),
        )
        val projection = checkNotNull(
            manager.getMediaProjection(Activity.RESULT_OK, resultData),
        )
        session = try {
            ScreenCaptureSession.create(context, projection, run)
        } catch (failure: Throwable) {
            try {
                projection.stop()
            } catch (stop: Exception) {
                if (stop !== failure) failure.addSuppressed(stop)
            }
            throw failure
        }

        launch { session.start(initial) }
        session.awaitStopped()
    } finally {
        session?.requestStop()
        run.stop().forEach(::scheduleDeadline)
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

Before capture, a full update shows a white pause symbol on black. To
verify live capture, change something visible on screen and request another
update. If the client receives a resize, request the new image [after the
resize](rfb.md#handle-a-size-change). Check that the change appears on the client.

Keep the main Looper responsive. See
[Startup and cancellation](../../engine/docs/usage.md#startup-and-cancellation).

### Customize the encoder

Choose a positive worker count and a `VncLogo` when creating `VncEncoder`.
The logo copies one packed, straight-alpha ARGB pixel per element in top-down
rows without padding. Use an opaque ARGB background. To fill the array from
a software bitmap, call [`Bitmap.getPixels`](https://developer.android.com/reference/android/graphics/Bitmap)
with offset 0 and stride equal to the width. Hardware bitmaps reject this call.

## Stop capture

`owner.stop()` cancels the capture job, even during startup.
If a session exists, the `finally` block calls `requestStop()` inside
[`coroutineScope`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/coroutine-scope.html),
before scope exit waits for children.

1. If a session exists, call `requestStop()` first so the encoder can safely
   reject pending preparation.
2. Call `run.stop()` even if attachment failed or the engine already cut off
   input. The first call returns outstanding [committed updates](rfb.md#write-an-update),
   including ZRLE updates still being compressed. Repeated calls on the same
   run return an empty list.
3. Schedule a delivery deadline for every returned [`PendingWrite`](../src/main/kotlin/io/screenstream/capture/vnc/CaptureRun.kt).
   Keep timers alive across runs. If an update is still pending on an open
   viewer when a later run stops, that run returns the same handle. Keep the
   earlier deadline.

Cancellation alone leaves shutdown unconfirmed.
[Limit the remaining wait](../../engine/docs/usage.md#limit-the-remaining-wait)
if service teardown requires confirmation. Call `confirmShutdown` in `finally`
**after** scheduling deadlines and only if `session != null`. If no session
was created, skip the wait without reporting a timeout.

Report shutdown only through the
helper’s callbacks. Do not report it again from `onFinished` or `onFailure`.
Handle startup errors separately. If shutdown remains unconfirmed, apply
your service’s failure policy.

The budget covers only the remaining engine wait. `awaitStopped()` waits
without requesting stop. It can return while encoding, delivery and graphics
cleanup continue.

After `run.stop()` returns, the example schedules a five-second timer for each
pending write. On engine-initiated shutdown, `awaitStopped()` can delay
scheduling indefinitely. Keep normal transport deadlines active.

At each deadline, call `pending.expire()`. If it returns `true`, it closed
`pending.viewer`. Abort delivery on that connection. If it returns `false`,
do nothing. A late timer cannot affect a finished update or a newer one.

Stopping capture keeps viewers connected. Continue handling requests between
runs. Deliver each committed update in full or close the connection. Screen
updates can still reach the socket after capture stops. Stopping cannot erase
pixels already displayed by a client.

On disconnect, call `viewer.close()`. On server shutdown, stop capture and
wait for `job.join()` to return before closing the viewer connections.
Then call `desktop.close()` and cancel `serverScope` last. Each writer still
owns its claimed update until it calls `finish`.

## Handle failures

A failed capture can shut down successfully. In that case, `onFinished` can
receive `Failed`.

| Where it failed | What to check |
| --- | --- |
| Setup or startup | Handle projection acquisition and session creation errors. For a startup `ScreenCaptureException`, use its `problem`. |
| Capture | Viewers can stay connected and receive the standby logo after capture fails. During the run, check `session.state.value`. |
| Encoding | `EncodingFailed` closes the affected viewer. Capture and other viewers can continue. [`encodingFailureCount`](monitoring.md#understand-encoder-metrics) excludes reservation, standby and DesktopSize failures. |
| Delivery | A failed write or an exception from `onReady` closes an open viewer with `DeliveryFailed`. At the [delivery deadline](#stop-capture), `pending.expire()` closes the viewer with `Expired` only if it is still open and the same update is unfinished. |
| Shutdown | Handle `ScreenCaptureShutdownException` separately. Its `outcome` can be null. Neither a cancelled wait nor a shutdown failure returns projection ownership. |

If `onReady` or `poll()` reports a [`CloseReason`](../src/main/kotlin/io/screenstream/capture/vnc/Viewer.kt),
disconnect that viewer.

If images stop arriving, [check capture, requests and delivery](monitoring.md#if-updates-stop-arriving).

## Change settings

For controls during capture, expose `session` inside the protected `try`
block after creation and before startup. Detach the controls on exit.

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

Changing only the frame rate preserves the current image. Changes to image
settings can show viewers the standby logo until the next frame. If a pending or later
request finds a published image whose size differs from the viewer’s framebuffer,
the encoder prepares [DesktopSize](rfb.md#handle-a-size-change) if the client supports
it. Otherwise, it closes the viewer with `ResizeUnsupported`.

## Monitor encoding and delivery

<a name="read-encoder-statistics"></a>
Call `run.snapshotStats()` from any thread. The snapshot covers all viewers
of one run. It counts screen encoding work until input cutoff. Your server
tracks delivery separately for each viewer.

- [Understand encoder metrics](monitoring.md#understand-encoder-metrics).
- [Show live metrics](monitoring.md#show-live-metrics).
- [Track delivery to each viewer](monitoring.md#track-delivery-to-each-viewer).
- [Check why updates stopped arriving](monitoring.md#if-updates-stop-arriving).
