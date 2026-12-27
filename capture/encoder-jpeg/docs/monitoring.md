# Monitor JPEG delivery

Use `jpeg` and `session` from the [capture example](usage.md#run-capture)
to track encoding and delivery. If JPEGs stop arriving,
[check the capture session and subscriber](#if-jpegs-stop-arriving).

## Understand encoder metrics

<a name="read-jpeg-statistics"></a>
`val stats = jpeg.snapshotStats()` reads one immutable snapshot inside
`captureJpegs`. Counts accumulate for this encoder and can change after
capture stops.

| Field | What it measures |
| --- | --- |
| `encodedFrameCount` | Successful encodes, including re-encodes and discarded JPEGs. |
| `publishedFrameCount` | JPEGs added to the cache, even without a subscriber. |
| `staleFrameCount` | Successful JPEGs invalidated before their first selection for delivery, including unpublished JPEGs. |
| `deliveredFrameCount` | Normal callback returns, including replays. |
| `encodedFps` | Successful encodes in the last full one-second window. |
| `encodingFailureCount` | Failed encodes. A native attempt and its retry count as one encode. |
| `callbackFailureCount` | Failed deliveries after JPEG selection, including replays. |
| `averageEncodingDuration` | Mean time to encode a JPEG successfully, including discarded JPEGs. Excludes input waits and delivery. `null` before the first success. |
| `lastEncodedByteCount` | Size in bytes of the last successful encode, even if discarded. `null` before the first success. |

FPS windows start when the encoder attaches. The example below shows a dash
for `null` until the first window ends. Zero means an empty window. A later
snapshot can include an encode that finished in that window but was counted late.

A snapshot taken before `offer` returns excludes the current callback.
A normal return counts even if your queue drops the copy. Slow subscribers
can skip publications. Subtracting counts cannot measure dropped frames. See
[how to read the counters](architecture.md#read-the-counters) and
[`JpegStats`](../src/main/kotlin/io/screenstream/capture/jpeg/JpegStats.kt)
for details. Inside `captureJpegs`, `session.stats.value` reads the engine’s
separate `StateFlow` of RGBA capture statistics.

## Show live metrics

<a name="show-live-statistics"></a>
In the [capture example](usage.md#run-capture), import
`kotlinx.coroutines.delay`. Supply a fast, thread-safe, nonthrowing
`showStats: (String) -> Unit` callback.

1. Add `private val showStats: (String) -> Unit` before `offer` in the
   `CaptureOwner` constructor. Pass the callback when creating the owner.
2. Add `showStats: (String) -> Unit` before `offer` in both `startCapture`
   and `captureJpegs`. Pass `showStats` before `offer` in both calls.
3. In `captureJpegs`, replace only `session.awaitStopped()` with the block
   below. Keep the outer `finally`.

```kotlin
val refresh = launch {
    while (true) {
        val s = jpeg.snapshotStats()
        showStats(
            "Encoded ${s.encodedFrameCount}, " +
                "published ${s.publishedFrameCount}, " +
                "delivered ${s.deliveredFrameCount}, " +
                "encode FPS ${s.encodedFps ?: "—"}"
        )
        delay(1_000)
    }
}
try {
    session.awaitStopped()
} finally {
    refresh.cancel()
}
```

The child coroutine samples even when no frames arrive. Cancel it on exit so
the scope can finish. A refresh can still be running when cancelled. Keep
its resources alive until the capture job finishes.

## If JPEGs stop arriving

1. Check `session.state`. Failure to allocate the current RGBA buffers can end
   capture. For a suspension, correct the image request or
   [retry a settled suspension](../../engine/docs/settings.md#resume-a-suspended-session).
   Changing quality cannot resume capture.
2. Check that the subscriber is still running. Compare `encodingFailureCount`
   with `callbackFailureCount`. A failed encode can leave the previous
   compatible JPEG available.
3. Follow the engine’s [observation rules](../../engine/docs/settings.md#monitor-capture).
   Diagnostic events can be lost. Engine flows stay open after shutdown.
   Collect them in a separate scope or cancel the collectors on exit so
   `captureJpegs` can finish.
