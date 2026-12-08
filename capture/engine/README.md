# ScreenStream Capture Engine

ScreenStream Capture Engine is a Kotlin SDK for Android API 24 and later. It transforms authorized display content or, where Android supports it, app-window content into SDR RGBA8888 frames. A `CaptureEncoder` supplied by your app lends the buffers. Each submitted frame carries its applied settings, geometry, and capture-grant timestamp.

- [Usage](docs/usage.md) covers Android host setup and session integration.
- [Architecture](docs/architecture.md) explains capture, coordination, and resource ownership.
- [Implement a capture encoder](docs/encoder-plugin.md) defines the plugin contract.

## Quick start

Run this helper in a coroutine owned by your capture lifecycle. Cancel that coroutine to request stop.
`encoder` is your app's [capture encoder](docs/encoder-plugin.md).

```kotlin
suspend fun captureScreen(session: ScreenCaptureSession): ScreenCaptureState {
    try {
        session.start()
        return session.state.first {
            it is ScreenCaptureState.Stopped || it is ScreenCaptureState.Failed
        }
    } finally {
        withContext(NonCancellable) { session.stop() }
    }
}
```

After your app meets the [Android host requirements](docs/usage.md#prepare-the-android-host), create the session, launch the helper, and install a completion hook so cancellation before the helper enters still requests shutdown:

```kotlin
val session = ScreenCaptureEngine.createSession(context, mediaProjection, encoder = encoder)
val captureJob = ownerScope.launch {
    onCaptureEnded(captureScreen(session))
}
captureJob.invokeOnCompletion { session.requestStop() }
```

If `createSession()` throws and you abandon the run, call `mediaProjection.stop()`. `onCaptureEnded` is your app's handler for the terminal state; the helper returns that state when the state wait and cleanup both succeed. If cleanup succeeds, a startup failure reported by `start()` propagates as `ScreenCaptureException`. With successful cleanup, an owner or Android stop that wins after start admission and before startup success is settled propagates as `CancellationException`. This can happen while the caller's job is still active. In that case, the launched coroutine completes as cancelled and `onCaptureEnded` is skipped. See [Startup details](docs/usage.md#startup-details) for cancellation handling and the [complete integration example](docs/usage.md#complete-lifecycle-integration) for separate capture and shutdown reporting.

## What your app owns

Your app obtains Android capture authority and a `MediaProjection` for the selected screen or, where supported, app window. Before creating a session, meet Android's permission and foreground-service requirements. The SDK does not provide that host setup; follow the [Android host requirements](docs/usage.md#prepare-the-android-host).

After `createSession()` succeeds, the SDK owns the projection. Your app controls the run through its session. Start with the desired image settings, update them while the session is running, and observe state and statistics. Each session supports one run. When it is no longer needed, await `session.stop()`; the [lifecycle guide](docs/usage.md#run-a-capture-session) covers startup, cancellation, target cleanup, and stopping from a context that cannot suspend.

The plugin owns processing after handback. Your app controls how it uses, buffers, protects, and retains any frame data it keeps.

In this checkout, add `implementation(project(":capture:engine"))` to the consuming Android module. See the [module build configuration](build.gradle.kts).

## Capture capabilities

### Image control

**Composition.** Select the full source, its left half, or its right half, then crop, rotate, and mirror the image. Choose color or grayscale output. [Image sizing](docs/usage.md#image-and-geometry) can scale the result by a factor, fit it inside bounds without padding, or stretch it to exact dimensions.

**Live changes.** [Update settings](docs/usage.md#change-capture-parameters) without restarting the session. Each frame includes its own settings, captured area, and final dimensions, so the bytes stay paired with the right metadata as capture changes.

### Processing and handoff

**Work per image.** The [GPU pipeline](docs/architecture.md#one-final-size-processing-path) combines cropping,
sizing, rotation, mirroring and color processing in one pass and reads only the final-size pixels into the exact
direct RGBA range. Compatible graphics and target resources are reused while they suit the current settings.
Combining transforms avoids a full intermediate image for each step.

**Capture timing.** [Timing controls](docs/usage.md#frame-timing) let capture follow source availability, cap fresh
admission, or sample less often. The engine checks eligibility before reading back from the GPU and coalesces
waiting source opportunities.

**Frame handoff.** One `EncoderSession` serves a capture session. The engine binds each read to one loan, then
submits its filled buffer with the applied metadata and elapsed-realtime timestamp or returns the loan unused.
A busy plugin can signal when it can lend again. The engine coalesces waiting capture opportunities.

### Monitoring and recovery

**Run state.** A Kotlin Flow reports startup, active output, settings changes, pauses, and completion. A `Suspended` session can resume when settings or capture conditions change. Resubmitting eligible settings can request reevaluation; a retry can be superseded before a capture attempt starts or leave the session suspended. The SDK has no retry timer. [Lifecycle states](docs/usage.md#lifecycle-states) · [Retry suspended capture](docs/usage.md#retry-suspended-capture)

**Capture health.** [Statistics](docs/usage.md#statistics) show captured fills, readback duration, and input drop reasons. Diagnostics add troubleshooting context. State and the SDK's stable problem categories guide [error handling and recovery](docs/usage.md#handle-errors-and-recovery).

## Design

The engine checks currentness when it decides whether to submit a filled loan. A newer request can make that image obsolete while an Android call or plugin operation is still using its resources. Work that has already entered can finish with its original metadata. Each owner needs evidence that the work has settled before releasing the resources it used. [Architecture](docs/architecture.md) explains this model.

## Practical limits

- Capture timing is best effort; frames may be delayed or skipped.
- RGBA output assumes standard dynamic range (SDR) and sRGB colors. Faithful color reproduction and conversion from high dynamic range (HDR) are not guaranteed. On API 33 and later, captured frames explicitly identified as Display P3 are rejected; see the [color limits](docs/usage.md#color-assumptions-and-limits).
- Android may omit protected content, including windows marked `FLAG_SECURE`.
- A frame submitted before a settings change can still be in use afterward. Use that frame's own metadata.
- A terminal state does not prove that all outstanding reads, encoder retirement or Android graphics cleanup have finished.
