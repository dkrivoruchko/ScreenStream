# ScreenStream JPEG Encoder

This Kotlin library turns screen captures from [Capture Engine](../engine/README.md)
into complete JPEG images. Your app supplies the projection, chooses what to capture
and decides where to send each image.

The encoder keeps the latest compatible JPEG.
A slow subscriber can miss intermediate images while encoding continues.
A new subscriber can receive an image from the cache before the next screen change.

## Requirements

- Android API 24 or later. Match or exceed the [root compile SDK](../../build.gradle.kts),
  including its minor API level.
- Building from source requires the [NDK version](../../build.gradle.kts) and
  [CMake version](build.gradle.kts) set by the build, even if you select `FrameworkOnly` at runtime.
  Once you accept their licenses, the Android Gradle plugin can
  [install both automatically](https://developer.android.com/studio/projects/install-ndk#install_ndk_and_cmake_automatically).
- Before capture, [prepare the Android host](../engine/docs/usage.md#prepare-the-android-host).
  Obtain fresh user consent for each run and start the foreground service.
- Capture assumes SDR and sRGB. On API 33 and later, an image explicitly identified
  as Display P3 can [end capture even in grayscale](../engine/docs/settings.md#size-and-transform-the-image).
- Scaling can mix pixels across crop edges. **Never rely on cropping for redaction.**
- Protect screen content in your app’s queues, storage and transport.
- JPEG compression can change colors and detail.

## Add the encoder

In this checkout, add `implementation(project(":capture:encoder-jpeg"))`
to your Android module’s dependencies. The [library build](build.gradle.kts) exposes
[Capture Engine](../engine/README.md) and coroutines.

## Getting started

1. <a name="stream-jpegs"></a>Complete the [Android host setup](../engine/docs/usage.md#prepare-the-android-host) for this run.
2. Once the service is in the foreground, run the
   [capture example](docs/usage.md#run-capture) in a cancellable job.
   Use a new `JpegEncoder` as the RGBA sink for each run and one subscriber at a time.
3. Copy each JPEG on the callback thread before the callback returns.
   Check that `offer` receives a nonempty JPEG. Your app owns this copy.
   `ScreenCaptureStart.Ready` alone does not guarantee delivery.
4. [Stop the session](docs/usage.md#stop-capture) on every exit.

## Documentation

- <a name="choose-size-quality-and-timing"></a>[Choose image size and read timing](../engine/docs/settings.md). By default, the engine
  halves each dimension, keeps color and reads new images as processing capacity allows.
- [Set JPEG quality](docs/usage.md#change-settings).
  The default quality hint is 80 out of 100.
- [Check how compression is selected](docs/architecture.md#how-compression-is-selected).
  The default `Auto` policy tries native compression and can fall back to the Android framework.
- [Understand backpressure and memory use](docs/architecture.md).
- [Monitor encoding and delivery](docs/monitoring.md).

## Development

See the [maintainer guide](internal/README.md) for implementation details and tests.
