# ScreenStream Capture Engine

Capture Engine is a Kotlin SDK for Android API 24 and later. It gives your app raw pixels from a display or, where Android supports it, a single app window. Use those pixels to feed an encoder, analyze screen content or save selected images.

Your app supplies an authorized `MediaProjection` and an `RgbaSink`. The sink is the component that lends the engine a buffer and receives the finished frame. The engine transforms the image on the GPU and reads the result directly into that buffer. Your sink decides how to process, store or send the pixels.

The engine favors the latest available image. It can skip intermediate images when the sink is busy or capture is rate-limited. Choose this model if you need direct access to RGBA pixels and can tolerate gaps between frames.

## What a frame contains

By default, the engine captures the entire source in color and scales each dimension by 0.5, rounding to whole pixels. It reads new images as the source and sink allow.

Each frame consists of tightly packed, top-down rows of opaque RGBA8888 pixels. The sink lends a writable direct `ByteBuffer` at position zero, with its limit and capacity both equal to the layout’s `byteCount`. The engine has exclusive access until it calls the sink’s `submit` or `discard` hook.

Each submission carries the settings and geometry that produced those pixels, including the selected and cropped source rectangle and final dimensions. It also carries an elapsed-realtime timestamp sampled before the engine borrowed the buffer. Keep this information with the frame. The session may already be applying different settings.

## Control the image and capture rate

You can change [capture settings](docs/settings.md) during a run.

| Choice | Effect |
| --- | --- |
| Source and crop | Select the full source, left half or right half. Crop within that selection before rotation. |
| Orientation | Rotate clockwise in quarter turns, then mirror horizontally or vertically in the rotated image. |
| Output size | Scale by a factor, fit within bounds without padding or stretch to exact dimensions. Stretch can change the aspect ratio. |
| Color | Keep color or convert to grayscale. Both use the same RGBA layout. |
| Timing | Follow source availability, cap the rate of read grants or set a minimum interval between grants. |

Each grant authorizes a fresh read. Frame delivery also depends on processing capacity.

Capture requires a compatible OpenGL ES 2.0 graphics path. Output assumes SDR and sRGB. On API 33 and later, an image explicitly identified as Display P3 can end the run. The engine offers no general HDR or wide-gamut conversion.

Android can exclude protected content. Scaling can mix pixels across crop edges, so cropping cannot guarantee redaction. Protect captured data wherever your app retains or transmits it.

## Run a capture session

1. [Prepare the Android host](docs/usage.md#prepare-the-android-host) and an [RGBA sink](docs/encoder-plugin.md). Obtain fresh user consent for each run, start the required foreground service and obtain a live projection.
2. [Create and run a session](docs/usage.md#run-a-capture-session). Pass a context or metrics source, the projection and the sink to `ScreenCaptureSession.create`. If creation throws, your app must stop the projection. On success, only the session may use or stop it.
3. Call `start()` once. The first frame can arrive before or after `start()` returns. Observe `state` for the applied output, changes in availability and the final outcome. Use `stats` to assess capture work and `diagnosticEvents` for troubleshooting. Measure delivery at the sink.
4. [Change settings](docs/settings.md#change-settings-and-recover) with `tryUpdate`. A suspended session can recover when conditions improve or you correct the request. Use `tryRetrySuspended` to request another attempt with the same settings. A terminal session cannot restart.
5. Call `requestStop()` on every exit, even if the session never started. Android can also end projection. Use `awaitStopped()` to [check shutdown](docs/usage.md#check-shutdown), which can fail independently of capture. Outstanding reads, sink work and graphics cleanup can continue after a successful wait.

The [architecture guide](docs/architecture.md) explains how the engine coordinates the projection, settings and buffers, and when each resource can be released.

## Add the SDK

In this checkout, add `implementation(project(":capture:engine"))` to the consuming Android module’s `dependencies` block. That module needs at least the [engine’s compile SDK](build.gradle.kts), including the minor API level set in the [root build](../../build.gradle.kts). Your app chooses its target SDK.

Follow the [Kotlin integration guide](docs/usage.md) to create and run a session, handle cancellation and set up the Android host. For work on the SDK itself, see the [maintainer guide](internal/README.md).
