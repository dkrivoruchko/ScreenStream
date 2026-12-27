# Capture frames with ScreenCaptureSession

[Add the SDK](../README.md#add-the-sdk) to your Android module. This example sends transformed
screen images to an [RGBA sink](encoder-plugin.md) that samples one pixel per frame.

## Prepare the Android host

Obtain fresh consent for each run and promote the service to the foreground before acquiring the projection.

Your app owns the service, consent flow and protection of captured data. The engine declares no
permissions or components. This manifest fragment assumes a current target SDK. Replace
`.CaptureService` with your service.

```xml
<manifest
    xmlns:android="http://schemas.android.com/apk/res/android">
    <uses-permission
        android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission
        android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
    <application>
        <service
            android:name=".CaptureService"
            android:exported="false"
            android:foregroundServiceType="mediaProjection" />
    </application>
</manifest>
```

1. From a visible activity, launch `MediaProjectionManager.createScreenCaptureIntent()` for a result.
   Android can offer a [display or app window](https://developer.android.com/media/grow/media-projection)
   where supported. If the user declines, end the attempt. Continue only with `Activity.RESULT_OK`
   and non-null result data.
2. Pass the result to your service while the app can
   [start a foreground service](https://developer.android.com/develop/background-work/services/fgs/launch).
   Use `startForegroundService` on API 26 and later or `startService` on earlier releases.
3. Promptly call `startForeground` with a notification. Use a notification channel on API 26 and later
   and the `mediaProjection` service type on API 29 and later. If launch or promotion fails, report
   the failure and stop any service started for this attempt.
4. [Acquire the projection](https://developer.android.com/reference/android/media/projection/MediaProjectionManager#getMediaProjection(int,%20android.content.Intent))
   once in the capture job below and start capture promptly. The engine registers the callback and
   creates the sole virtual display. Stay in the foreground throughout capture. Never replay a grant
   on service restart.

Keep an in-app stop action available even when
[notifications are hidden](https://developer.android.com/develop/ui/compose/notifications/notification-permission#exemptions).
Route UI and notification stop actions to the service’s capture job without sending a new start
command. Cancel the service scope in `onDestroy` as a fallback.

For a dedicated, unbound service with one start command per run, return `START_NOT_STICKY` from
`onStartCommand`. Keep the service in the foreground through the
[bounded shutdown check](#limit-the-remaining-wait).

Protect captured data wherever you send or retain it. Android may exclude protected content such as
windows marked [`FLAG_SECURE`](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE).

## Choose initial settings

By default, the engine captures the full source in color with automatic timing. It halves each
dimension, rounding up to whole pixels. The example fits images within 1280 × 720 and limits
[read grants](settings.md#set-frame-timing) to 30 per second.

The included [`redSampleSink`](encoder-plugin.md#consume-a-frame-synchronously) allows four bytes
per pixel, or `1280 * 720 * 4` bytes per frame. If you change the output bounds, set a positive
`maxFrameBytes` that covers the largest expected frame. The sink rejects larger layouts with
`ResourceExhausted`, which can fail startup or end the run.

## Run a capture session

Copy the Kotlin file below into your Android module. If you use several capture examples,
put each in a separate package.

1. Create a `CaptureOwner` named `owner` with the service’s coroutine scope and context.
   Supply fast, nonblocking callbacks that never throw.
2. `onSample` runs on an engine thread. It receives the red value of the top-left pixel (0–255),
   the applied output description and the read grant time in nanoseconds. You can keep all three and
   [check which settings took effect](settings.md#check-which-settings-took-effect).
3. In `onFinished`, inspect `Stopped.reason` or `Failed.problem`. In `onFailure`, handle exceptions
   from projection acquisition, session creation, startup or [shutdown](#check-shutdown).
4. After foreground promotion, use the non-null consent result as `resultData`.

Start capture with `val job = owner.start(resultData)`. To stop capture, call
`owner.stop()`. To wait for cleanup, call `job.join()` from a separate, active coroutine.
Do not block the main thread. Job completion alone does not confirm that the projection stopped.

Call `start` and `stop` on the main thread. Wait for the previous job to finish before starting
another run. Never join the capture job or restart capture from a callback.

<a name="obtain-the-projection-and-create-the-session"></a>The example creates the sink before
acquiring the projection. `ScreenCaptureSession.create` attaches the sink synchronously.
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
import io.screenstream.capture.ScreenCaptureProblem
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.sink.CaptureRevision
import io.screenstream.capture.sink.FrameSubmission
import io.screenstream.capture.sink.Handback
import io.screenstream.capture.sink.InputFailure
import io.screenstream.capture.sink.RgbaLoan
import io.screenstream.capture.sink.RgbaPreparation
import io.screenstream.capture.sink.RgbaSession
import io.screenstream.capture.sink.RgbaSink
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

class CaptureOwner(
    private val scope: CoroutineScope,
    private val context: Context,
    private val onSample: (red: Int, output: CaptureOutputInfo, readGrantTimeNs: Long) -> Unit,
    private val onFinished: (ScreenCaptureState.Terminal) -> Unit,
    private val onFailure: (Exception) -> Unit,
) {
    private var captureJob: Job? = null

    fun start(resultData: Intent): Job {
        check(captureJob?.isCompleted != false) { "Capture is still running" }
        return startCapture(scope, context, resultData, onSample, onFinished, onFailure)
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
    onSample: (Int, CaptureOutputInfo, Long) -> Unit,
    onFinished: (ScreenCaptureState.Terminal) -> Unit,
    onFailure: (Exception) -> Unit,
): Job = scope.launch {
    val initial = ScreenCaptureParameters(
        outputSize = OutputSize.TargetSize(1280, 720),
        frameRate = FrameRate.MaxFps(30),
    )
    val outcome = try {
        captureFrames(context, resultData, initial, onSample)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onFailure(failure)
        return@launch
    }
    onFinished(outcome)
}

private suspend fun captureFrames(
    context: Context,
    resultData: Intent,
    initial: ScreenCaptureParameters,
    onSample: (Int, CaptureOutputInfo, Long) -> Unit,
): ScreenCaptureState.Terminal = coroutineScope {
    val sink = redSampleSink(1280 * 720 * 4, onSample)
    val manager = checkNotNull(
        context.getSystemService(MediaProjectionManager::class.java),
    )
    val projection = checkNotNull(
        manager.getMediaProjection(Activity.RESULT_OK, resultData),
    )
    val session = try {
        ScreenCaptureSession.create(context, projection, sink)
    } catch (failure: Throwable) {
        try {
            projection.stop()
        } catch (stop: Exception) {
            if (stop !== failure) failure.addSuppressed(stop)
        }
        throw failure
    }

    try {
        launch { session.start(initial) }
        session.awaitStopped()
    } finally {
        session.requestStop()
    }
}

private fun redSampleSink(
    maxFrameBytes: Int,
    onSample: (red: Int, output: CaptureOutputInfo, readGrantTimeNs: Long) -> Unit,
): RgbaSink = RgbaSink { _ ->
    object : RgbaSession {
        override fun prepare(input: RgbaPreparation) {
            val bytes = input.layout.byteCount
            if (bytes > maxFrameBytes) {
                input.reject(InputFailure(ScreenCaptureProblem.ResourceExhausted))
                return
            }

            val storage = ByteBuffer.allocateDirect(bytes)
            input.ready {
                storage.clear()
                object : RgbaLoan(storage) {
                    override fun discard(): Handback.Immediate = Handback.Done

                    override fun submit(frame: FrameSubmission): Handback {
                        val revision = frame.revision
                        if (revision.status != CaptureRevision.Status.Active) {
                            return Handback.Done
                        }
                        return try {
                            val red = buffer.get(0).toInt() and 0xff
                            onSample(red, revision.outputInfo, frame.readGrantTimeNs)
                            Handback.Done
                        } catch (cause: Exception) {
                            InputFailure(ScreenCaptureProblem.InternalFailure, cause)
                        }
                    }
                }
            }
        }

        override fun requestClose() = Unit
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

## Startup and cancellation

An `onSample` call confirms that the sink received pixels. The image may repeat, and the first
sample can arrive before `start()` returns. To display readiness, inspect the result of the same
`start` call in the child.

1. `ScreenCaptureStart.Ready` means the engine published `Active` and then confirmed readiness.
   The first frame may still be pending. Once the engine decides `Ready`, `start()` can return it
   even if the session stops before the caller resumes.
2. `ScreenCaptureStart.Stopped` means an app or system stop ended an accepted start before readiness.
   Revocation before the engine registers its projection callback can instead fail startup.
3. A startup failure throws `ScreenCaptureException`. Use its `problem` to decide what to report.
   Failure before the session accepts the call can leave `NotStarted`, so a state observer alone
   can miss the failure.

Keep the stop action available during startup. Cancellation before the job runs leaves no
projection to release.

The session accepts only one start. A call that reaches admission after another start won
or admission closed throws `IllegalStateException`. When a start observes cancellation, it
requests stop if the session is still fresh or that call won admission. Cancelling a losing
start leaves the winner alone.

To [monitor capture](settings.md#monitor-capture) or
[change settings](settings.md#change-settings-and-recover), expose the session to your app controls
inside the protected `try` block before starting capture. Keep controls available because capture
can pause before `start` returns. Detach them on exit.

### Why startup can keep waiting

Keep the main Looper responsive. On API 34 and later it receives the first required captured-content
resize. The engine samples elapsed realtime before accepting the start. The eligibility sample for
the first `Active` must fall strictly within the next ten seconds. Temporary metrics loss does not
extend this window. Expiry can produce `CaptureUnavailable`. Clock or scheduling failures can
produce `InternalFailure`.

Reserving the first `Active` publication consumes the deadline. If readiness changes during
publication, startup can wait indefinitely for a usable configuration or termination. A later
check can confirm readiness without a distinct state emission.

## Check shutdown

`owner.stop()` cancels the capture job, even during startup.
If a session exists, the `finally` block calls `requestStop()` inside
[`coroutineScope`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/coroutine-scope.html),
before scope exit waits for children.

`requestStop()` closes admission to new work, even on an idle session. It is safe to repeat.
It can invoke sink cutoff and publish state inline, so keep callbacks nonblocking.
The session attempts to stop the projection at most once.

`awaitStopped()` waits without requesting stop. Cancelling a waiter leaves the shared result intact.
Cancellation alone leaves shutdown unconfirmed.

1. **Normal return** confirms that the engine assigned final statistics and terminal state, startup
   settled and the local projection stop call returned normally. Inspect `Stopped.reason` or
   `Failed.problem`. A failed capture can shut down successfully.
2. **Shutdown failure** can come from a required dispatch, terminal assignment or projection stop.
   Handle `ScreenCaptureShutdownException` separately in `onFailure`. Its `outcome` stays null if
   dispatch failed before the engine chose an outcome, even if state changes later. A failed
   publication skips the waits for startup and projection stop.
3. **Pending shutdown** can last indefinitely, even after terminal state appears, if required work
   stalls. Keep owner cancellation available.

With an immediate or unconfined dispatcher, `start()` and `awaitStopped()` can resume on the thread
reporting completion. Never block it. When `awaitStopped()` resumes inline, the engine’s EGL context
may still be current. Leave its context and binding untouched. Run graphics work on your own thread
with your own context.

### Limit the remaining wait

If job completion triggers service teardown, copy this optional helper into a separate Kotlin
file in the same package. It checks shutdown even after cancellation or startup failure.

```kotlin
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.capture.ScreenCaptureState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

suspend fun confirmShutdown(
    session: ScreenCaptureSession,
    budgetMs: Long,
    onOutcome: (ScreenCaptureState.Terminal) -> Unit,
    onTimeout: () -> Unit,
    onShutdownFailure: (ScreenCaptureShutdownException) -> Unit,
) {
    withContext(NonCancellable) {
        try {
            val result = withTimeoutOrNull(budgetMs) {
                session.awaitStopped()
            }
            if (result == null) {
                onTimeout()
            } else {
                onOutcome(result)
            }
        } catch (failure: ScreenCaptureShutdownException) {
            onShutdownFailure(failure)
        }
    }
}
```

1. Choose a positive `budgetMs` and provide fast, nonthrowing callbacks. Pass these four inputs
   from `CaptureOwner` through `startCapture` to the capture function.
2. In `captureFrames` or `captureJpegs`, call
   `confirmShutdown(session, budgetMs, onOutcome, onTimeout, onShutdownFailure)` in `finally`
   immediately after `session.requestStop()`. In VNC’s `Desktop.capture`, call it only if a session
   exists and **after** scheduling all pending write deadlines.
3. Use only these callbacks to record shutdown for the service. Both waits share one result.
   Do not report it again in `onFinished` or repeat a `ScreenCaptureShutdownException` in
   `onFailure`. Handle the original startup error separately and let cancellation propagate.

[`NonCancellable`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-non-cancellable/)
lets cleanup run after cancellation. The
[timeout](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/with-timeout-or-null.html)
applies only to this remaining cooperative wait. It cannot interrupt blocking calls or limit the
earlier wait during capture.

A [separate observer](settings.md#monitor-capture) can cancel `job` when it sees a terminal
state to start cleanup sooner. This can interrupt startup reporting or prevent the first wait from
returning its outcome. Keep the passive wait because an observer can miss notifications.

Timeout and shutdown failure leave shutdown unconfirmed. The session still owns the projection.
Even after successful shutdown, callbacks, graphics cleanup and
[sink closure](encoder-plugin.md#cut-off-and-close) can still be pending. Keep resources valid
until their users finish.

### Stop the service

For the [dedicated service](#prepare-the-android-host), track projection ownership in
`CaptureOwner.start` so you can also handle a job that never starts or never creates a session.

1. Before calling `startCapture`, initialize a thread-safe record for this run to “no projection”.
   Pass it through `startCapture` to `captureFrames`. Update it without blocking or throwing.
2. At the start of the `try` block that calls `ScreenCaptureSession.create`, record that you
   acquired the projection.
3. If creation fails, record a successful stop immediately after `projection.stop()` returns
   normally. If it throws, leave the stop unconfirmed.
4. If creation succeeds, record the result through the shutdown callbacks.

In `CaptureOwner.start`, immediately after assigning `captureJob`, register a fast, thread-safe,
nonthrowing [completion handler](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-job/invoke-on-completion.html)
on that job. Read the record in the handler.

1. After confirmed shutdown, post
   [`stopSelf(startId)`](https://developer.android.com/develop/background-work/services#Stopping)
   to the main thread for that command. Do the same if the job never acquired a projection or if
   the app stopped it after creation failed.
2. If projection stop is unconfirmed, apply your service’s failure policy before teardown.
