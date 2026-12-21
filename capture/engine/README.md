# ScreenStream Capture Engine

Capture Engine is a Kotlin SDK for reading pixels from an Android display or, where supported, a single app window. It reads the latest available image and can skip frames when capture is rate-limited or your app is busy.

Your app supplies an authorized `MediaProjection` and an `RgbaSink`. The sink lends the engine a buffer and receives the transformed pixels. Use a sink from the [JPEG encoder](../encoder-jpeg/README.md) or [VNC encoder](../encoder-vnc/README.md), or implement your own.

<a name="control-the-image-and-capture-rate"></a>By default, the engine captures the full source in color and halves each dimension, rounding up to whole pixels. Change [capture settings](docs/settings.md) during a run to select a region, crop, rotate, mirror, resize, convert to grayscale or adjust capture timing.

## Requirements

- Android API 24 or later with a compatible OpenGL ES 2.0 graphics path.
- A [foreground service](docs/usage.md#prepare-the-android-host) and fresh user consent for each run.
- A compile SDK that matches or exceeds the [engine’s compile SDK](build.gradle.kts), including the minor API level in the [root build](../../build.gradle.kts). Your app chooses its target SDK.

## What a frame contains

Frames contain tightly packed, top-down rows of opaque RGBA8888 pixels. Keep each frame with its own settings, geometry and [read grant time](docs/settings.md#set-frame-timing). The session may already be applying different settings.

Output assumes SDR and sRGB. The engine offers no general HDR or wide-gamut conversion. On API 33 and later, an image identified as Display P3 can end the run.

Android can exclude protected content. Scaling can mix pixels across crop edges, so **cropping cannot guarantee redaction**. Protect captured data in storage and in transit.

## Add the SDK

In this checkout, add the following to your Android module’s `dependencies` block.

```kotlin
implementation(project(":capture:engine"))
```

The SDK also exposes `kotlinx-coroutines-core`.

## Getting started

1. <a name="run-a-capture-session"></a>Obtain fresh consent, then promote your service to the foreground. Keep a stop action available throughout the run.
2. In a cancellable service coroutine, create the [sample sink](docs/encoder-plugin.md#consume-a-frame-synchronously) before obtaining the projection. Set `maxFrameBytes` to cover the largest expected output frame at four bytes per pixel. The sink rejects larger layouts.
3. [Create the session](docs/usage.md#obtain-the-projection-and-create-the-session) with `ScreenCaptureSession.create`. If creation throws, stop the projection. On success, only the session may use or stop it.
4. Immediately enter the `try` block in the [capture example](docs/usage.md#run-a-capture-session). Call `start()` once. In `finally`, call `requestStop()` on every exit, even if startup never ran.

With `redSampleSink`, an `onSample` call confirms that the sink received pixels. The image may repeat, and the call can arrive before `start()` returns. `ScreenCaptureStart.Ready` alone does not guarantee a frame.

Use `awaitStopped()` to [check shutdown](docs/usage.md#check-shutdown). Shutdown can fail independently of capture. Outstanding reads, sink work and graphics cleanup can continue after a successful wait.

## Documentation

- [Run a capture session and handle cancellation](docs/usage.md)
- [Configure capture, monitor progress and recover from suspension](docs/settings.md)
- [Implement an RGBA sink](docs/encoder-plugin.md)
- [Understand how capture works](docs/architecture.md)

## Development

See the [maintainer guide](internal/README.md) for code, ownership rules and tests.
