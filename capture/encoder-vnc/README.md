# ScreenStream VNC Encoder

This Kotlin library encodes complete RFB framebuffer updates on request.
Viewers can connect before screen capture starts and stay connected across
capture runs.
A slow viewer can miss intermediate images.

## Requirements

- Android API 24 or later. Match or exceed the [root compile SDK](../../build.gradle.kts),
  including its minor API level.
- Before capture, [prepare the Android host](../engine/docs/usage.md#prepare-the-android-host).
  Obtain fresh user consent for each run and start the foreground service.
- Capture assumes SDR and sRGB. On API 33 and later, an image explicitly identified
  as Display P3 can [end capture even in grayscale](../engine/docs/settings.md#size-and-transform-the-image).
- Scaling can mix pixels across crop edges. **Never rely on cropping for redaction.**
- Protect screen content in your app’s queues, storage and transport.
- Supply a VNC server that handles the handshake, authentication, message
  parsing, transport security and deadlines.

## Add the encoder

In this checkout, add `implementation(project(":capture:encoder-vnc"))`
to your Android module’s dependencies. The [library build](build.gradle.kts) exposes
[Capture Engine](../engine/README.md) and coroutines.

## Getting started

### Verify a standby update

Use your server and a VNC client to check delivery before requesting screen capture.

1. Create a [`Desktop` with a standby logo](docs/usage.md#run-capture) as in the
   Kotlin example. Leave capture stopped.
2. After authenticating the client, [open a viewer](docs/rfb.md#open-a-viewer)
   with `desktop.encoder.openViewer(fallbackSize, onReady)`. Send the viewer’s
   `initialSize` and `initialFormat` in ServerInit.
3. Apply client messages in wire order. For a full nonincremental request,
   call `viewer.request(rect, incremental = false)` with the requested rectangle.
   Use [one writer per viewer](docs/rfb.md#write-an-update) to send the update.

The client should display your standby logo. This verifies RFB delivery
without capturing the screen. Call `viewer.close()` on disconnect and
`desktop.close()` when the server shuts down.

## Documentation

- <a name="run-capture"></a>[Run capture](docs/usage.md#run-capture).
- <a name="stop-capture"></a>[Stop capture](docs/usage.md#stop-capture).
- <a name="open-a-viewer"></a>[Open a viewer and handle RFB messages](docs/rfb.md#open-a-viewer).
- <a name="write-an-update"></a>[Write an update](docs/rfb.md#write-an-update).
- <a name="backpressure-and-memory"></a>[Understand backpressure and memory use](docs/architecture.md#backpressure-and-memory).
- <a name="read-encoder-statistics"></a>[Monitor encoding and delivery](docs/monitoring.md).

## Development

See the [maintainer guide](internal/README.md) for implementation details and tests.
