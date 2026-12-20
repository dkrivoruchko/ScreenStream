# ScreenStream JPEG Encoder

Use this Kotlin library to receive complete JPEG images from an Android screen capture.
It runs with [Capture Engine](../engine/README.md) on Android API 24 and later.
Your app provides a projection, chooses what to capture and decides where to send each image.

The encoder keeps the latest compatible JPEG. A slow subscriber can miss images while
encoding continues. A new subscriber can receive an image from the cache before the
next screen change. Choose this model when you can tolerate gaps and repeated content.

## Add the encoder

In this checkout, add `implementation(project(":capture:encoder-jpeg"))` to your
Android module’s dependencies. The [library build](build.gradle.kts) exposes Capture
Engine and coroutines. Match or exceed the compile SDK including its minor API level
in the [root build](../../build.gradle.kts).

## Stream JPEGs

[Prepare the Android host](../engine/docs/usage.md#prepare-the-android-host),
then [run the capture example](docs/usage.md#run-capture-and-subscribe).
Use a fresh `JpegEncoder` as the RGBA sink for each run and one subscriber at a time.
Copy each JPEG inside its callback. [Stop the session](docs/usage.md#stop-and-check-shutdown)
on every exit.

## Choose size, quality and timing

By default the engine halves each source dimension, keeps color and reads as new
images and capacity permit. Change [image size and read timing](../engine/docs/settings.md)
through the session. [Choose JPEG quality](docs/usage.md#change-settings-and-check-progress)
on the encoder. The default hint is 80 out of 100. The default backend policy tries
native compression and can use the Android framework.

JPEG compression can change colors and detail. The engine assumes SDR and sRGB.
On API 33 and later, an image explicitly identified as Display P3 can
[end capture even in grayscale](../engine/docs/settings.md#size-and-transform-the-image).
Scaling can mix pixels across crop edges. Never rely on cropping for redaction.
Protect screen content in your app’s queues, storage and transport.

See [From RGBA to JPEG](docs/architecture.md) for memory use, backpressure and how
to interpret encoding and delivery statistics. For changes to the library, start
with the [maintainer guide](internal/README.md).
