# Maintaining the VNC encoder

The VNC encoder lends Capture Engine a buffer for one RGBA frame. The engine
paces reads and can discard a loan. The encoder keeps the latest usable image
and prepares RFB updates on request. The server owns each connection.

See the [capture example](../docs/usage.md#run-capture), the
[writer example](../docs/rfb.md#write-an-update) and the engine’s
[RGBA sink contract](../../engine/docs/encoder-plugin.md).

## Find the code for a change

| Symptom | Guide | Source | First check |
| --- | --- | --- | --- |
| A static image is missing after a pause | [Image continuity](input.md#preserve-image-continuity) | [CaptureSession](../src/main/kotlin/io/screenstream/capture/vnc/internal/CaptureSession.kt) | [CaptureSessionTest](../src/test/kotlin/io/screenstream/capture/vnc/input/CaptureSessionTest.kt) |
| An update misses pixels or exceeds the rectangle limit | [Dirty regions and rectangle limits](encoding.md#dirty-regions-and-rectangle-limits) | [PixelRegion](../src/main/kotlin/io/screenstream/capture/vnc/internal/PixelRegion.kt) | [PixelRegionTest](../src/test/kotlin/io/screenstream/capture/vnc/region/PixelRegionTest.kt) for coverage or [RectangleLimitTest](../src/test/kotlin/io/screenstream/capture/vnc/region/RectangleLimitTest.kt) for overflow |
| Colors or pixel order are wrong | [Raw and ZRLE](encoding.md#raw-and-zrle-encoding) | [UpdateEncoder](../src/main/kotlin/io/screenstream/capture/vnc/internal/UpdateEncoder.kt) | [FramebufferUpdateTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/FramebufferUpdateTest.kt) |
| Screen Sharing decodes the wrong colors | [macOS pixel packing](encoding.md#macos-screen-sharing) | [ViewerSession.encodingFormatLocked](../src/main/kotlin/io/screenstream/capture/vnc/internal/ViewerSession.kt) | [AppleZrleTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/AppleZrleTest.kt) |
| A request disappears after renegotiation | [Commit or restore](delivery.md#commit-or-restore) | [ViewerSession.Update.restoreLocked](../src/main/kotlin/io/screenstream/capture/vnc/internal/ViewerSession.kt) | [ViewerSessionTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerSessionTest.kt) |
| A resize loses a request | [Framebuffer bounds](delivery.md#resize-the-framebuffer) | [ViewerSession.request](../src/main/kotlin/io/screenstream/capture/vnc/internal/ViewerSession.kt) | [ViewerResizeTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerResizeTest.kt) |
| Stop misses a write or an old timer closes a viewer | [Stop and expiry](delivery.md#stop-and-expiry) | [ViewerSession.pendingWriteLocked](../src/main/kotlin/io/screenstream/capture/vnc/internal/ViewerSession.kt) | [ViewerStopTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerStopTest.kt) |
| Output is truncated or contains stale bytes | [Flush and seal output](encoding.md#flush-and-seal-output) | [UpdateOutput](../src/main/kotlin/io/screenstream/capture/vnc/internal/UpdateOutput.kt) | [UpdateOutputTest](../src/test/kotlin/io/screenstream/capture/vnc/output/UpdateOutputTest.kt) |
| Encoded totals differ from delivered bytes | [Account for work](delivery.md#account-for-work) | [ViewerSession.finishPreparation](../src/main/kotlin/io/screenstream/capture/vnc/internal/ViewerSession.kt) | [VncEncoderStatsTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/VncEncoderStatsTest.kt) |

## Follow one frame

1. The engine fills a loan and calls `submit`. The session returns `Handback.Done`
   immediately. Accepted pixels still occupy the [candidate slot](input.md#lend-and-return-a-buffer).
2. When a previous image and viewers exist, the input worker compares the two
   images. It rechecks continuity and publishes the new image. Each viewer
   accumulates changes independently.
3. An encoding worker [reserves an update](delivery.md#reserve-an-update) for
   one viewer. It selects requested dirty pixels and retains the screen image.
4. The worker encodes the rectangles and [seals the output](encoding.md#flush-and-seal-output).
   ZRLE commits before the first tile enters the compressor.
5. The worker releases its image reference, publishes valid output and signals
   the writer.
   The writer claims the update with `poll()`. Raw and DesktopSize
   [commit](delivery.md#commit-or-restore) when `beginWrite()` returns `WriteResult.Ready`.
6. The writer sends the bytes and returns the blocks through `finish`.

One image can supply many updates or none. Without a published image, viewers
can request the [standby logo](../docs/architecture.md#when-viewers-receive-the-standby-logo).
A [resize](../docs/rfb.md#handle-a-size-change) carries no pixels.

## Execution and ownership

| Runs on | Work | Owner |
| --- | --- | --- |
| Session creation thread | Attach a single-use capture run synchronously. | [CaptureRun](../src/main/kotlin/io/screenstream/capture/vnc/CaptureRun.kt) |
| Engine threads | Lend storage and handle `submit` or `discard` without waiting for comparison. | `CaptureSession` |
| One input worker started by the first admitted preparation of each run | Allocate buffers, compare images and publish the current screen. | `CaptureSession` |
| Fixed set of encoding workers | Prepare one viewer update at a time per worker. Each worker owns its conversion tables, background row and tile scratch. | [VncEncoder](../src/main/kotlin/io/screenstream/capture/vnc/VncEncoder.kt) and `UpdateEncoder` |
| Server reader | Apply [client messages](../docs/rfb.md#handle-client-messages) in wire order. | Server |
| One writer per viewer | Finish each claim before polling again, even on disconnect. | Server |

A viewer can move between workers, so `ViewerSession` owns its ZRLE stream.
A callback can leave an encoding worker interrupted. `VncEncoder` clears
that status before the next viewer or gate wait.

## What the lock protects

`VncEncoder.gate` orders input publication, viewer registration, reservations,
commit, delivery outcomes and stop. An insertion-ordered set queues each viewer
at most once. The worker removes the first entry and rechecks eligibility when
reserving work. [OutputBlockPool](../src/main/kotlin/io/screenstream/capture/vnc/internal/OutputBlockPool.kt)
locks its idle blocks separately.

| Rule | What breaks |
| --- | --- |
| Wake all waiters when conditions change. Recheck each condition under the lock. | Input and encoding workers wait for different conditions. Waking just one can leave the other stalled. |
| Keep large pixel allocations, comparison, rectangle planning and compression outside the lock. | A slow encode can delay unrelated viewers and stop. |
| Report to the engine and invoke viewer callbacks outside the lock. | A callback can stall every viewer while it holds the lock. |
| Recheck validity under the lock before commit and publication. | Cancellation during encoding can otherwise let obsolete work through. |
| Reuse storage only after its last owner releases it. | A reused buffer can change pixels during comparison or bytes during a write. |

Engine admission and revision status checks are allowed under `gate`. Either
can wait for the session lock, but neither calls back into the encoder.

## Verify a change

[Choose a check](testing.md#choose-a-check) that exposes the regression. Keep
tests independent of engine implementation classes and fixtures. For API changes,
[compile a separate consumer](testing.md#check-the-public-api).

For example, [ViewerSessionTest](../src/test/kotlin/io/screenstream/capture/vnc/viewer/ViewerSessionTest.kt)
uses one worker in `invalidFormatsAndFailedDeliveryIsolateOnlyTheAffectedViewer`.
One viewer’s callback queues the next viewer, interrupts the worker and throws.
Only the failing viewer should close with `DeliveryFailed`. The healthy viewer’s
readiness callback must see a clear interrupt status, and that viewer must
receive the standby logo.
A leaked interrupt can disrupt an unrelated connection.
