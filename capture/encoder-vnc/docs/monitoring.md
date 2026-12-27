# Monitor VNC updates

Use `run` and `session` from the [capture example](usage.md#run-capture)
to track encoding and capture. Your server measures [delivery to each viewer](#track-delivery-to-each-viewer).
If updates stop arriving, [check capture, requests and delivery](#if-updates-stop-arriving).

## Understand encoder metrics

<a name="read-vnc-statistics"></a>
`val stats = run.snapshotStats()` reads one immutable
[`VncEncoderStats`](../src/main/kotlin/io/screenstream/capture/vnc/VncEncoderStats.kt)
snapshot inside `Desktop.capture`. It covers all viewers of one run.
You can take a final sample after `run.stop().forEach(::scheduleDeadline)`.

| Field | What it measures |
| --- | --- |
| `rawUpdateCount` | Screen updates encoded as Raw. |
| `zrleUpdateCount` | Screen updates encoded as ZRLE. |
| `encodedUpdateCount` | Screen updates successfully encoded as Raw or ZRLE. |
| `encodingFailureCount` | Failures during encoding or sealing. Excludes reservation failures, cancellations and delivery failures. |
| `averageEncodingDuration` | Mean time from rectangle planning through sealing. Excludes queueing, frame comparison and delivery. |
| `averageUpdateByteCount` | Mean encoded size in bytes, including RFB headers and excluding TLS. |

One frame encoded as Raw for one viewer and ZRLE for another adds two to
`encodedUpdateCount`, even if one delivery fails. A frame that serves no
requests adds none. Standby and DesktopSize updates are excluded.

Each sealed screen update recorded before input cutoff counts once, even if
later cancelled. Both averages are `null` until the first success. Failures
leave them unchanged. Counts saturate at `Long.MAX_VALUE`, and both averages
stop changing when `encodedUpdateCount` saturates.

Input cutoff freezes the totals, including on input failure or `run.stop()`.
You can still sample the stopped run. Each new run starts at zero.

## Show live metrics

<a name="show-live-statistics"></a>
In the [capture example](usage.md#run-capture), import `android.os.SystemClock`.
The example already imports `kotlinx.coroutines.delay`. Supply a fast, thread-safe,
nonthrowing `showStats: (String) -> Unit` callback.

1. Add `internal val showStats: (String) -> Unit` before `disconnect` in the
   `Desktop` constructor. Pass the callback when creating `desktop`.
2. In `Desktop.capture`, replace only `session.awaitStopped()` with the block
   below. Keep the outer `finally`.

```kotlin
val refresh = launch {
    var previousMs: Long? = null
    var previousCount = 0L
    while (true) {
        val captured = session.stats.value.capturedFrameCount
        val count = run.snapshotStats().encodedUpdateCount
        val nowMs = SystemClock.elapsedRealtime()
        val elapsedMs = previousMs?.let { nowMs - it } ?: 0L
        val rate = if (elapsedMs > 0 && count < Long.MAX_VALUE) {
            "%.1f".format((count - previousCount) * 1_000.0 / elapsedMs)
        } else {
            "—"
        }
        showStats("RGBA $captured, encoded $count, updates/s $rate")
        previousCount = count
        previousMs = nowMs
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
Clear old values when starting a run. If you post updates to the UI, ignore
any queued messages from previous runs.

Each run starts with a fresh baseline. The rate uses the actual elapsed time
between samples and counts encoded updates per second across all viewers.
A dash means there is no usable interval yet or the count has saturated.
One screen image can produce several updates, so the rate cannot tell you
the screen frame rate.

The engine’s [capture counters](../../engine/docs/settings.md#monitor-capture)
and encoder snapshots update independently. `capturedFrameCount` counts
successful RGBA fills, including obsolete ones. Subtracting counts cannot
measure dropped frames.

## Track delivery to each viewer

Record these separately for each connection in the [server’s writer](rfb.md#write-an-update).

1. Count bytes as the socket accepts them, including partial writes even
   if the update later fails. With TLS, this includes encryption overhead.
2. Count a complete update only on `DeliveryOutcome.Sent`. This means the
   socket accepted the whole update, including any TLS ciphertext. It does
   not confirm that the client displayed it.
3. On `Sent`, record `update.pixelEncoding` if non-null. Standby updates
   also use Raw or ZRLE. DesktopSize leaves the previous encoding unchanged.

## If updates stop arriving

1. Check `session.state.value`. If the session is `Suspended`,
   [check the cause and resume capture](../../engine/docs/settings.md#resume-a-suspended-session).
   Missing capture metrics must become available before capture can resume.
2. If capture continues, check for a connected viewer and an
   [outstanding request](rfb.md#handle-client-messages). An incremental request can
   wait indefinitely if nothing changes in its area. DesktopSize carries
   no pixels. Check for a pending request within the new bounds.
3. Check that the [writer](rfb.md#write-an-update) is making progress.
   An unfinished update prevents another one for that viewer. Check
   [write deadlines](usage.md#stop-capture) and whether the writer called
   `finish` after all transport access ended.
4. If `onReady` or `poll()` reports a [`CloseReason`](../src/main/kotlin/io/screenstream/capture/vnc/Viewer.kt),
   disconnect that viewer and [check the failure](usage.md#handle-failures).
   A reservation failure can close a viewer with `EncodingFailed` without
   increasing `encodingFailureCount`.
