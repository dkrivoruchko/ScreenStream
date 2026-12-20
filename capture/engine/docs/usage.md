# Capture frames with ScreenCaptureSession

One session sends transformed screen images to your [RGBA sink](encoder-plugin.md). By default it captures the full source in color and scales each dimension by 0.5, rounding to whole pixels. The sink can receive frames before `start()` returns.

## Run a capture session

After [promoting the service to the foreground](#prepare-the-android-host), launch one cancellable coroutine in the service scope. Keep its job as `captureJob`.

In that coroutine, construct your `RgbaSink` and choose any [initial settings](#choose-initial-settings). Then [obtain the projection and create the session](#obtain-the-projection-and-create-the-session). **Enter this `try` block immediately after creation** in the same coroutine.

```kotlin
val outcome = try {
    coroutineScope {
        launch { session.start() }
        session.awaitStopped()
    }
} finally {
    session.requestStop()
}
```

The child starts capture once. Its parent waits for shutdown without requesting it. The calls [run concurrently](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/coroutine-scope.html) so a failure in either can interrupt the other. On normal return, `outcome` is `Stopped` or `Failed`.

Keep Stop available from the start. Call `captureJob.cancel()` to stop from the UI. The `finally` block requests stop even if startup never ran. **Cancellation alone does not confirm shutdown.** If job completion triggers service teardown, [add the bounded shutdown check](#limit-the-remaining-wait) in `finally`.

To [observe capture](settings.md#observe-capture) or [change settings](settings.md#change-settings-and-recover), expose the session to your app controls inside the protected `try` block before starting capture. Keep them available while startup is pending because capture can pause before `start` returns. Detach them on exit.

### Obtain the projection and create the session

Supply an Android `context`, the non-null `resultData: Intent` from a successful consent request and your `sink: RgbaSink`. For a working sink, use the [sample implementation](encoder-plugin.md#consume-a-frame-synchronously) of `redSampleSink(maxFrameBytes, onSample)`. It passes a pixel value, the applied output description and the read grant time to your callback.

If creation throws, your app must stop the projection. **Once creation succeeds, only the session may use or stop it.**

```kotlin
val service = context.getSystemService(
    MediaProjectionManager::class.java,
)
val manager = checkNotNull(service)
val projection = checkNotNull(
    manager.getMediaProjection(
        Activity.RESULT_OK,
        resultData,
    ),
)
val session = try {
    ScreenCaptureSession.create(
        context,
        projection,
        sink,
    )
} catch (failure: Throwable) {
    try {
        projection.stop()
    } catch (stop: Exception) {
        if (stop !== failure) {
            failure.addSuppressed(stop)
        }
    }
    throw failure
}
```

Continue immediately with [Run a capture session](#run-a-capture-session). Creation attaches the sink synchronously. If it fails, the code preserves the original error even if stopping the projection also throws an ordinary exception. Acquiring inside `captureJob` leaves no projection to release if the job is cancelled before entry.

## Choose initial settings

To fit images within 1280 × 720 and limit [read grants](settings.md#set-frame-timing) to 30 per second, prepare this request before acquiring the projection.

```kotlin
val initial = ScreenCaptureParameters(
    outputSize = OutputSize.TargetSize(1280, 720),
    frameRate = FrameRate.MaxFps(30),
)
```

Replace `session.start()` in the child with `session.start(initial)`. To verify the applied settings, [check the output](settings.md#check-which-settings-took-effect).

## Startup and cancellation

The first example needs only the final outcome. If you also display readiness, inspect the result of the same `start` call in the child.

1. `ScreenCaptureStart.Ready` means the engine published `Active` and confirmed readiness afterward. The first frame can still be pending. Once the engine decides `Ready`, `start()` can return it even if the session stops before the caller resumes.
2. `ScreenCaptureStart.Stopped` means an app or system stop ended an accepted start before readiness. Revocation before the engine registers its projection callback can instead fail startup.
3. A startup failure throws `ScreenCaptureException`. Use its `problem` to decide what to report. Failure before the session accepts the call can leave `NotStarted`, so a state observer alone can miss the failure.

Handle acquisition, creation, startup and [shutdown errors](#check-shutdown) around the operation inside `captureJob`. Let caller cancellation propagate.

The session accepts one start. It throws `IllegalStateException` if a call reaches admission after another start was accepted or after admission closed. When a start observes cancellation, it requests stop if the session is still fresh or that call won admission. Cancelling a losing start leaves the winner alone.

### Why startup can keep waiting

Keep the main Looper responsive. On API 34 and later it receives the first required captured-content resize. The engine samples elapsed realtime before accepting the start. The eligibility sample for the first `Active` must fall strictly within the next ten seconds. Temporary metrics loss does not extend this window. Expiry can produce `CaptureUnavailable`, and clock or scheduling failures can produce `InternalFailure`.

Reserving the first `Active` publication consumes the deadline. If readiness changes during publication, startup can wait indefinitely for a usable configuration or termination. A later check can confirm readiness without a distinct state emission.

## Check shutdown

`requestStop()` closes admission to new work, even on an idle session. It is safe to repeat. It can invoke sink cutoff and publish state inline, so keep callbacks nonblocking. The session attempts to stop the projection at most once.

`awaitStopped()` is passive. Cancelling a waiter leaves the shared result intact. In the first example, cancelling the owner also runs `finally`, which explicitly requests stop.

1. **Normal return** confirms final statistics and terminal state were assigned, startup settled and the local projection stop call returned normally. Inspect `Stopped.reason` or `Failed.problem`. A failed capture can shut down successfully.
2. **Shutdown failure** can come from a required dispatch, terminal assignment or projection stop. Catch `ScreenCaptureShutdownException` separately. Its `outcome` stays null if dispatch failed before an outcome was chosen, even if state changes later. A failed publication skips the waits for startup and projection stop.
3. **Pending shutdown** can last indefinitely, even after terminal state appears, if required work stalls. Keep owner cancellation available.

### Limit the remaining wait

For the [dedicated foreground service](#prepare-the-android-host), add this excerpt in `finally` immediately after `session.requestStop()`. It checks shutdown before `captureJob` completes, including after cancellation or startup failure.

Choose a positive `budgetMs: Long`. Supply fast, nonthrowing callbacks `onOutcome` for a `ScreenCaptureState.Terminal`, `onTimeout` for an unconfirmed shutdown and `onShutdownFailure` for a `ScreenCaptureShutdownException`.

```kotlin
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
```

[`NonCancellable`](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-non-cancellable/) lets the cleanup wait run after cancellation. The [timeout](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/with-timeout-or-null.html) applies only to this remaining cooperative wait. It cannot interrupt blocking calls or limit the earlier wait during capture.

A [separate observer](settings.md#observe-capture) can cancel `captureJob` when it sees a terminal state to start cleanup sooner. This can interrupt startup reporting or prevent the first wait from returning its outcome. Keep the passive wait because an observer can miss notifications.

**Report shutdown only through these callbacks.** Both waits share one result. Handle any original startup error separately and let cancellation propagate. If the first wait threw `ScreenCaptureShutdownException`, catch it outside the operation without reporting it again.

Timeout and shutdown failure leave shutdown unconfirmed. The session still owns the projection. Even after successful shutdown, callbacks, graphics cleanup and [sink closure](encoder-plugin.md#cut-off-and-close) can still be pending. Keep resources valid until their users finish.

## Prepare the Android host

Your app owns consent, the foreground service and protection of captured data. The engine declares no permissions or components. This manifest fragment assumes a current target SDK. Replace `.CaptureService` with your service.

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

1. From a visible activity, launch `MediaProjectionManager.createScreenCaptureIntent()` for a result. Android can offer a display or, where supported, an app window. If the user declines, end the attempt. Continue only with `Activity.RESULT_OK` and non-null result data.
2. Pass the successful result to your service while the app can [start a foreground service](https://developer.android.com/develop/background-work/services/fgs/launch). Use `startForegroundService` on API 26 and later or `startService` on earlier releases. Promptly call `startForeground` with a notification. Use a notification channel on API 26 and later and the `mediaProjection` type on API 29 and later. If launch or promotion fails, report it and stop any service started for this attempt.
3. Only after promotion, [obtain the projection](https://developer.android.com/reference/android/media/projection/MediaProjectionManager#getMediaProjection(int,%20android.content.Intent)) once and start capture promptly. Stay in the foreground throughout capture. The engine registers the callback and creates the sole virtual display. Obtain [fresh consent](https://developer.android.com/media/grow/media-projection) for each run. Never replay a grant on service restart.
4. Keep an in-app stop action accessible even when [notifications are hidden](https://developer.android.com/develop/ui/compose/notifications/notification-permission#exemptions). Route UI and notification stop actions to the service’s capture job without sending a new start command. Cancel the service scope in `onDestroy` as a fallback.

For a dedicated, unbound service with one start command per run, return `START_NOT_STICKY` from `onStartCommand`. Keep the service in the foreground through the [bounded shutdown check](#limit-the-remaining-wait).

Register a fast, thread-safe, nonthrowing [completion handler](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines/-job/invoke-on-completion.html) on `captureJob`. Use the shutdown callbacks to record the result for this handler. Job completion alone cannot tell you whether the projection stopped.

1. After confirmed shutdown, post [`stopSelf(startId)`](https://developer.android.com/develop/background-work/services/fgs/stop-fgs) to the main thread for that command. Do the same if the job never acquired a projection or if the app stopped it after creation failed.
2. If projection stop is unconfirmed, apply your service’s failure policy before teardown.

Protect captured data wherever you send or retain it. Android may exclude protected content such as windows marked [`FLAG_SECURE`](https://developer.android.com/reference/android/view/WindowManager.LayoutParams#FLAG_SECURE).
