# ScreenStream Capture Engine

ScreenStream Capture Engine is a Kotlin SDK for Android API 24 and later. It turns permitted screen content or, where Android supports it, app-window content into complete JPEG images with per-frame settings and geometry.

Read the guides:

- [Usage](docs/usage.md) — host setup, integration examples, and the caller contract.
- [Architecture](docs/architecture.md) — how the SDK works and why it is designed this way.

## Quick start

Run this helper in a coroutine owned by your capture lifecycle; cancel that coroutine to request stop. `onJpeg` receives an app-owned copy on an engine worker. Hand it off promptly.

```kotlin
suspend fun captureScreen(
    session: ScreenCaptureSession,
    onJpeg: (ByteArray) -> Unit,
): ScreenCaptureState {
    var registration: FrameConsumerRegistration? = null
    try {
        registration = session.registerFrameConsumer { frame ->
            onJpeg(frame.toByteArray())
        }
        session.start()
        return session.state.first {
            it is ScreenCaptureState.Stopped || it is ScreenCaptureState.Failed
        }
    } finally {
        withContext(NonCancellable) {
            try {
                session.stop()
            } finally {
                registration?.unregister()
            }
        }
    }
}
```

After your app meets the [Android host requirements](docs/usage.md#prepare-the-android-host), create the session, launch the helper, and install a completion hook so cancellation before the helper enters still requests shutdown:

```kotlin
val session = ScreenCaptureEngine.createSession(context, mediaProjection)
val captureJob = ownerScope.launch {
    onCaptureEnded(captureScreen(session, onJpeg))
}
captureJob.invokeOnCompletion { session.requestStop() }
```

If `createSession()` throws and you abandon the run, call `mediaProjection.stop()`. `onCaptureEnded` is your app's handler for the terminal state; the helper returns that state when the state wait and cleanup both succeed. If cleanup succeeds, a startup failure reported by `start()` propagates as `ScreenCaptureException`. With successful cleanup, an owner or Android stop that wins after start admission and before startup success is settled propagates as `CancellationException`. This can happen while the caller's job is still active. In that case, the launched coroutine completes as cancelled and `onCaptureEnded` is skipped. See [Startup details](docs/usage.md#startup-details) for cancellation handling and the [complete integration example](docs/usage.md#complete-lifecycle-integration) for separate capture and shutdown reporting.

## What your app owns

Your app obtains Android capture authority and a `MediaProjection` for the selected screen or, where supported, app window. Before creating a session, meet Android's permission and foreground-service requirements. The SDK does not provide that host setup; follow the [Android host requirements](docs/usage.md#prepare-the-android-host).

After `createSession()` succeeds, the SDK owns the projection. Your app controls the run through its session: register a JPEG consumer, start with the desired image settings, update those settings, and observe state and statistics. Each session supports one run. When it is no longer needed, await `session.stop()`; the [lifecycle guide](docs/usage.md#run-a-capture-session) covers startup, cancellation, consumer cleanup, and stopping from a context that cannot suspend.

Your app decides how to use, buffer, protect, and retain the JPEG copies. Audio capture, video encoding, storage, and transport are outside the SDK's scope.

In this checkout, add `implementation(project(":screen-capture-engine"))` to the consuming Android module. See the [module build configuration](build.gradle.kts).

## Capture capabilities

### Image control

**Composition.** Select the full source, its left half, or its right half, then crop, rotate, and mirror the image. Choose color or grayscale output and set JPEG quality. [Image sizing](docs/usage.md#image-and-geometry) can scale the result by a factor, fit it inside bounds without padding, or stretch it to exact dimensions.

**Live changes.** [Update settings](docs/usage.md#change-capture-parameters) without restarting the session. Each frame includes its own settings, captured area, and final dimensions, so the bytes stay paired with the right metadata as capture changes.

### Processing and delivery

**Work per image.** The [GPU pipeline](docs/architecture.md#one-final-size-processing-path) combines cropping, sizing, rotation, mirroring, and color processing in one pass and copies only the final-size pixels back for JPEG encoding. Graphics and encoding resources are reused while they suit the current settings. Encoding uses the Android framework encoder or an [optional native compressor](docs/usage.md#session-configuration). Combining transforms avoids a full intermediate image for each step.

**Output timing.** [Timing controls](docs/usage.md#frame-timing) let you process images as they become available, cap the output rate, or sample less often. The engine checks whether a frame is due before copying pixels from the GPU and encoding it, and keeps the newest waiting image.

**Frame handoff.** A session delivers JPEGs to at most one current consumer, registered with `registerFrameConsumer()`. Its callback receives a borrowed frame: read metadata or copy the bytes, into a new array or your own reusable buffer, during the callback and on its thread. While capture is `Active`, a new consumer may first receive a compatible cached JPEG. At most one callback per registration can be running or waiting to enter; while that handoff is occupied, later delivery opportunities are skipped, so slow callbacks build no SDK backlog. Your app controls any queue it creates with the copies. See [frame handling](docs/usage.md#handle-jpeg-frames).

### Monitoring and recovery

**Run state.** A Kotlin Flow reports startup, active output, settings changes, pauses, and completion. A `Suspended` session can resume when settings or capture conditions change. Resubmitting eligible settings can request reevaluation; a retry can be superseded before a capture attempt starts or leave the session suspended. The SDK has no retry timer. [Lifecycle states](docs/usage.md#lifecycle-states) · [Retry suspended capture](docs/usage.md#retry-suspended-capture)

**Output health.** [Statistics](docs/usage.md#monitor-capture) report session totals for produced frames and production or delivery drops. They also show average output rate, processing times, and JPEG size, plus the latest JPEG size. Diagnostics add troubleshooting context; state and the SDK's stable problem categories guide [error handling and recovery](docs/usage.md#handle-errors-and-recovery).

## Design

The engine keeps two questions apart: is this work still useful to the run, and has the component using its resources finished? A newer request can make an image obsolete at once, but it cannot make an Android call, an encoder, or an app callback return. The engine discards stale work before it becomes output and releases resources only when it has evidence that no outstanding work can still use them. [Architecture](docs/architecture.md) explains this model.

## Practical limits

- Capture timing is best effort; frames may be delayed or skipped.
- JPEG output assumes standard dynamic range (SDR) and sRGB colors. Faithful color reproduction and conversion from high dynamic range (HDR) are not guaranteed. On API 33 and later, captured frames explicitly identified as Display P3 are rejected; see the [color limits](docs/usage.md#color-assumptions-and-limits).
- Android may omit protected content, including windows marked `FLAG_SECURE`.
- A callback already scheduled before a settings change can still deliver its older image. Use that frame's own metadata.
- A terminal state does not prove that a running callback has returned or that all Android and graphics resources have finished releasing.
