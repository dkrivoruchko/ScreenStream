# ScreenStream JPEG Capture

ScreenStream JPEG Capture is the JPEG encoder for the [Capture Engine](../engine/README.md). It delivers complete still JPEG images with the quality and capture geometry applied to each image.

- [Usage](docs/usage.md) — host setup, integration examples, and the caller contract.
- [Architecture](docs/architecture.md) — encoding, output and resource ownership.
- [Internal guide](internal/README.md) — implementation and verification.

## Quick start

Add `implementation(project(":capture:encoder-jpeg"))` to the consuming Android module.
Create and retain a fresh `JpegEncoder` for each capture run. Pass it to the Engine session factory and
keep the handle returned by `jpeg.registerFrameConsumer()`. The [JPEG lifecycle example](docs/usage.md#complete-lifecycle-integration)
shows how to copy a JPEG, stop the Engine session and separately await `unregister()`.

## What your app owns

The [Engine host guide](../engine/docs/usage.md#prepare-the-android-host) defines consent, foreground service
and projection ownership. Your app owns any queues, transport, storage, access and retention for JPEG copies.
See the [module build configuration](build.gradle.kts).

## Capture capabilities

### Image control

Apply [capture settings](../engine/docs/usage.md#image-and-geometry) through Engine and
[quality settings](docs/usage.md#jpeg-encoding) through `JpegEncoder`.
Each delivered frame carries its own capture settings, committed JPEG quality, captured area and final dimensions.

### Processing and delivery

**Encoding.** JPEG consumes the engine's [final-size RGBA](../engine/docs/architecture.md#one-final-size-processing-path)
through the Android framework encoder or an [optional native compressor](docs/usage.md#session-configuration).
The [JPEG commit cadence](docs/usage.md#frame-timing) governs when fresh output can become available.

**Frame handoff.** The encoder accepts one unresolved consumer registration at a time. Read metadata or copy
bytes into a new array or reusable buffer during the callback and on its thread. While capture is `Active`,
a new consumer may first receive a compatible cached JPEG. The encoder has one delivery handoff. A previous
consumer's handoff can still occupy it after unregistration, and later offers are skipped while the slot is
occupied. See [frame handling](docs/usage.md#handle-jpeg-frames).

### Monitoring and recovery

The Engine session exposes [capture observations](../engine/docs/usage.md#monitor-capture). The encoder's
separate [JPEG statistics](docs/usage.md#statistics) report encodes, commits, production and delivery drops,
average commit rate and encoding time, and latest and average encoded sizes. Use session state and stable
problem categories to guide [error handling and recovery](docs/usage.md#handle-errors-and-recovery).

## Design

The [JPEG output owner](docs/architecture.md#engine-and-jpeg-wiring) ties the codec result to its capture
revision and JPEG settings. It checks both before reserving a new commit or handoff. JPEG owns the codec and callback lifecycle.

## Practical limits

- The [engine capture limits](../engine/README.md#practical-limits) also apply to JPEG input. JPEG compression can change decoded color values further.
- A callback already scheduled before a settings change can still deliver its older image. Use that frame's own metadata.
- Await [consumer unregistration](docs/usage.md#replace-or-remove-the-consumer) before releasing resources used by that callback.
