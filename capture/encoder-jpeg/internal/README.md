# Maintaining the JPEG encoder

Start with the [host example](../docs/usage.md) and the
[image path](../docs/architecture.md). The encoder depends on the engine’s public
[RGBA sink contract](../../engine/docs/encoder-plugin.md). Keep its tests independent
of engine implementation classes and fixtures.

To follow one frame, start with the [RGBA loan](01-input.md#borrow-and-return),
then trace [publication](02-encoding.md#publish-only-complete-output) and the
[subscriber’s claim](04-delivery.md#borrowed-frame-lifetime). For native encoding,
follow the [segment transfer](03-native-abi.md#freeze-and-copy-segments) before
publication.

## Find the owner of a change

1. **No next borrow?** Check the [loan slot](01-input.md#borrow-and-return) in
   [JpegSession](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegSession.kt)
   and which preparation can receive an availability signal.
2. **Unexpected quality or missing image after a pause?** Follow
   [JpegWorker](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegWorker.kt)
   through [work selection and publication](02-encoding.md).
3. **Native path missing or returning an error?** Compare the
   [native ABI](03-native-abi.md) with the
   [registration table](../src/main/cpp/screen_capture_engine_jni.cpp) and
   [backend policy](02-encoding.md#backend-selection-and-fallback).
4. **Delivery or counters lagging?** Check [selection and cancellation](04-delivery.md)
   in [JpegEncoderState](../src/main/kotlin/io/screenstream/capture/jpeg/internal/JpegEncoderState.kt).
5. **Which check can expose the regression?** [Choose a test](05-testing.md#choose-a-check)
   or [check the public API](05-testing.md#check-the-public-api) from a separate
   Kotlin consumer. For a wrong image, identify the
   [decoded pixels and scene](06-image-oracles.md) the test actually judged.

## Execution and ownership

[JpegEncoder](../src/main/kotlin/io/screenstream/capture/jpeg/JpegEncoder.kt)
creates shared state before attachment. A subscription or quality change can
come first. Only one attachment can win, even if a previous run has stopped.

1. The engine attaches an idle session synchronously and later calls the sink
   hooks. A late discard can run on the thread returning the read. Keep the
   hooks short and leave the engine’s graphics state untouched.
2. The first admitted preparation starts the run’s worker. It serializes layout
   preparation, compression and bitmap release. Only this worker publishes JPEGs.
3. Each subscription starts its own delivery thread. It selects a publication
   under the state lock and invokes the app outside it. Its completion can
   resume the consuming coroutine on that same thread.

## What the lock protects

Use the shared `gate` for admission, preparation and loan ownership, input changes,
quality generation, cache and delivery claims, and statistics. Both threads wait
on the same monitor for different conditions. Wake all waiters when their decisions
can change and check the conditions again under the lock.

Sample live engine admission and revision status when reserving work. Notifications
can lag. Keep buffer allocation, compression, engine reports, user callbacks and
coroutine completion outside the lock. Before a report can trigger more work,
make the ownership change visible. Before publishing or selecting a JPEG, recheck
image compatibility and the quality generation.

Follow [cutoff](01-input.md#cutoff-and-close) and
[subscription completion](04-delivery.md#cancel-or-replace-a-subscription)
separately. A stop request can close admission while an earlier operation still
holds its resources.
