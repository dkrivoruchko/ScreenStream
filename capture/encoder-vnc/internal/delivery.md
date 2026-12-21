# Deliver framebuffer updates

[Maintainer guide](README.md)

A **claim** gives the writer sole responsibility for returning the output
blocks. A **commit** requires the server to deliver the update or close the
connection. Either can happen first. Engine cutoff freezes the run’s totals
without waiting for committed updates or reclaiming a writer’s blocks.

## Reserve an update

[ViewerSession](../src/main/kotlin/io/screenstream/capture/vnc/internal/ViewerSession.kt)
allows one active update per viewer. Under `gate`, take the accumulated
requests, [select dirty pixels](encoding.md#dirty-regions-and-rectangle-limits)
and snapshot the negotiation and source continuity. Retain a screen reference
only for a pixel update that reads it. New requests and changes can accumulate
immediately.

With no screen, use the standby image. A [compatible pause](input.md#preserve-image-continuity)
keeps the screen but blocks reservation until it becomes usable again.
A newer frame with the same continuity and dimensions can leave a reservation
valid. Its changes stay dirty for a later request. Requiring the same frame
identity throughout encoding could starve a viewer on a busy screen.

[EncodingPreferences](../src/main/kotlin/io/screenstream/capture/vnc/EncodingPreferences.kt)
processes each SetEncodings list in the reader, one ID at a time. This avoids
an array sized by the peer. The viewer copies the encoding profile and
DesktopSize support before taking `gate`.

## Output ownership

1. **Preparing.** The worker owns the output. In `finishPreparation`, release
   the screen reference under `gate`, including on [handled failures](encoding.md#handle-failures).
   Publish only [sealed output](encoding.md#flush-and-seal-output) that is
   still valid. Otherwise the worker releases the blocks. If the viewer
   closed during preparation, the worker also ends its compressor.
2. **Ready.** The viewer owns the blocks until a successful `poll()`. Closing
   the viewer releases unclaimed output.
3. **Claimed.** Only the writer can return the blocks. After all transport
   access ends, [finish the claim](../docs/rfb.md#write-an-update) exactly
   once, even after cancellation, expiry or closure.

On a handled encoding failure or `finish(Failed)`, the worker or writer
releases its own blocks. Closing the viewer drops the failed update without
releasing the blocks a second time.

Signal readiness or closure outside `gate`. Calls can overlap. Closure can
overtake a wakeup. An `Exception` from `onReady` closes an open viewer with
`DeliveryFailed`. Each [encoding worker](../src/main/kotlin/io/screenstream/capture/vnc/VncEncoder.kt)
clears its interrupt status after preparation so a callback cannot leave the
next viewer or the worker’s next wait interrupted.

The [pool](../src/main/kotlin/io/screenstream/capture/vnc/internal/OutputBlockPool.kt)
caches up to 12 MiB of idle blocks across viewers. Removing the last viewer
clears the cache and disables caching until another arrives.

## Commit or restore

**Raw and DesktopSize** commit when `beginWrite()` returns `WriteResult.Ready`.
A claim can still be cancelled before then. **ZRLE** commits immediately
before the first tile enters the compressor, even before publication.
Discarding bytes after advancing the [shared history](encoding.md#encode-zrle-tiles)
would leave the decoder behind.

Before commit, `Update.validLocked` checks that the encoder and viewer are
open, the update is still current and uncancelled, and the source continuity,
usability, size and negotiation still match. A compatible pause can end before
the next check. Continuity loss cancels uncommitted screen work permanently.
Changing the pixel format, encoding profile or DesktopSize support cancels an
uncommitted update even if pixel packing stays the same. An unsupported
pixel format closes the viewer.

After commit, image changes and supported renegotiation leave the update intact.
For uncommitted work on an open connection, merge reserved requests and
selected dirty pixels back into the newer work when a check fails.

1. **Before publication**, the worker restores the reservation if preparation
   is cancelled or the validity check fails.
2. **After publication**, an invalid update still occupies the viewer.
   Claim it if needed. When `beginWrite()` returns `Cancelled`, send no bytes
   and call `finish(Cancelled)` to restore the reservation.

Closing the encoder can cancel even committed ZRLE before the server receives
the viewer’s close callback. For a current claim, `finish` selects the first
matching row under `gate` and applies the selected result there for rows 1–3.
It then releases the output outside `gate` in every case. It ignores duplicate
calls.

| State and outcome | Result |
| --- | --- |
| Viewer closed, or encoder closed with `Cancelled` | Drop the reservation. |
| Uncommitted with `Cancelled` | Restore the reservation and reschedule pending work. |
| Committed with `Sent` | Consume the reservation, adopt any resize and reschedule pending work. |
| `Failed` or any other mismatch | After releasing the output, call `terminate(DeliveryFailed)`. Another close or matching expiry can set the reason first. |

## Resize the framebuffer

A size mismatch reserves the request for a standalone DesktopSize update.
If support is missing, recheck validity before closing the viewer with
`ResizeUnsupported`. Restore an obsolete reservation instead.

While delivery is pending, clip new requests independently to both old and
proposed bounds. A request can intersect just one of them. On cancellation,
keep the old bounds and restore the original demand alongside the new requests
clipped to those bounds. On `Sent`, adopt the proposed bounds and only the
new requests clipped to them. Mark the whole new framebuffer dirty. A committed
resize can still take effect after capture stops.

## Stop and expiry

[Engine cutoff](input.md#cutoff-and-close) removes live pixels but leaves the
run registered. [Stopping the run](../docs/usage.md#stop-capture) also cuts
off input if needed, unregisters the run and snapshots outstanding commits
under the same `gate` used for commit and delivery. Calling `stop()` again on
that run returns an empty list.

A snapshot can include ZRLE before the writer can poll it. If no screen image
is published when the run stops, an uncommitted standby claim can survive
and commit later without a handle from that snapshot.

The first snapshot caches one `PendingWrite` per committed update. Stopping
a later run returns the same handle while the write remains pending on an
open viewer. The handle refers only to the viewer, so a timer cannot retain
a settled update through it.

Expiry checks handle identity against the viewer’s current update under
`gate`. If delivery won, the timer has no effect. If expiry wins, close only
that viewer with `Expired` and signal the server. The writer still owns any
claimed blocks until `finish`.

## Account for work

`CaptureRun.snapshotStats()` reports [run totals](../docs/monitoring.md#understand-encoder-metrics).
Only reservations that retain a screen frame can contribute. Standby and
DesktopSize have no frame.

1. In `ViewerSession.prepare`, time `UpdateEncoder.encode` through sealing.
   Read `UpdateOutput.byteCount` before sealing flips the buffers. Include
   the RFB headers and any ZRLE flush bytes.
2. In `finishPreparation`, check the frame’s owner under `gate` before
   releasing the frame or checking publication validity. The owner must still
   be the registered run. [CaptureSession](../src/main/kotlin/io/screenstream/capture/vnc/internal/CaptureSession.kt)
   also checks cutoff. If cutoff wins before a committed ZRLE update is
   recorded, the writer still owes the update but the totals exclude it.
3. Count one Raw or ZRLE success per sealed update, regardless of rectangle
   count, publication or delivery. A handled encode or seal failure increments
   only the failure count. An encode that returns `false` changes nothing.
   A reservation failure can close the viewer with `EncodingFailed` before
   measurement starts.

Both running means use the total successful update count across viewers.
Counts saturate at `Long.MAX_VALUE`. Both means stop changing when the combined
count saturates. Recording a result invalidates the cached snapshot under
`gate` and leaves earlier snapshots unchanged.

## Verify a change

Use the [local checks](testing.md#run-local-tests) to run
`zrleCommitsBeforePollAndSurvivesCutoffAndRenegotiation` in
[ViewerStopTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerStopTest.kt).

1. Wait for readiness, then cut off input and stop before polling. Expect
   one pending write and one counted ZRLE update. A second stop returns none.
2. Switch to Raw and change the pixel format. The claimed update must still
   decode to the original screen image using ZRLE.
3. Begin the next standby write. Expiring the old handle must return `false`.
   Matching by viewer alone could close this newer write. The standby updates
   leave the total at one.

This test stops after sealing. To check cutoff during compression, trace
`commitZrle` through `finishPreparation` and the cutoff check in
`CaptureSession.recordEncodedLocked`.

In [ViewerSessionTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerSessionTest.kt),
`partiallyConsumedLeaseSurvivesCloseWhileOtherViewersAdvance` checks that
claimed bytes survive closure while other viewers use the pool.
`ViewerStopTest.expiryIsBoundToOneUnfinishedViewerCommit` checks handle reuse
across runs and expiry of one viewer’s write while another viewer continues.
