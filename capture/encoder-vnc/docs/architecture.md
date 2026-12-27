# How capture and delivery interact

The engine controls [when to read the screen](../../engine/docs/settings.md#set-frame-timing).
A [capture run](usage.md#run-capture) keeps the latest screen image for all viewers.
Each [viewer](rfb.md#open-a-viewer) requests updates independently.
Your server writes the encoded bytes to each connection.

## From capture to delivery

The encoder can publish a screen image even with no viewers. It compares
successive images in 64 × 64 blocks when it has viewers and a previous
image. Each viewer accumulates its own requests and changes. A single
image can supply several updates or none.

The diagram shows one viewer with a pending request. A resize takes a
separate path and carries no pixels.

```mermaid
flowchart TD
    accTitle: From a screen image to one VNC viewer
    accDescr: Each viewer requests part of the shared screen image or standby logo. The encoder prepares a resize or encodes requested dirty pixels. One writer sends the update.
    Read["Engine reads RGBA"] --> Compare["Check for changes"]
    Compare -->|Compatible| Image["Latest published image"]
    Image --> Select["Select source for this viewer"]
    Logo["Standby logo"] -->|No published image| Select
    Request["Viewer request"] --> Select
    Select --> Resize{"Size changed?"}
    Resize -->|Supported resize| Size["DesktopSize only"]
    Resize -->|No| Pixels["Select requested dirty pixels"]
    Pixels -->|Pixels available| Encode["Encode Raw or ZRLE"]
    Size --> Writer["One writer per connection"]
    Encode --> Writer
```

An incremental request can wait indefinitely for a change in its area.
A nonincremental request forces a refresh. If a request finds an image
whose size differs from the viewer’s framebuffer and the viewer lacks
DesktopSize support, the encoder closes that viewer.
See [how the server handles requests and resizes](rfb.md#handle-client-messages).

## When viewers receive the standby logo

Viewers can stay connected across runs. What a request can return depends
on whether the encoder can still use the published image.

| Situation | What the viewer receives |
| --- | --- |
| No image yet, image continuity lost or capture stopped | The standby logo in the viewer’s current framebuffer until a new image appears. |
| Capture paused with the published image preserved | New requests wait for compatible capture to resume or for the encoder to remove the old image. |
| Update already committed | The complete update or a disconnect, even if capture stops. |

## When an update becomes committed

After commit, skipping an update could leave the viewer out of sync.
The server must deliver it in full or close the connection.

- **Raw and DesktopSize** commit when `beginWrite()` returns `WriteResult.Ready`.
- **ZRLE** commits before the first tile enters the compressor. Later
  updates depend on the same compression history. [Stopping capture](usage.md#stop-capture)
  can therefore leave a committed update that is still being compressed.

A pause does not cancel a committed update. For an uncommitted screen
update, the result depends on when the encoder checks it. If the check
finds capture paused with the image preserved, two cases apply.

- **During preparation**, the encoder restores the request without passing
  the update to the writer.
- **After the writer claims the update**, `beginWrite()` returns `Cancelled`.
  On an open connection, `finish(DeliveryOutcome.Cancelled)` restores the request.

If compatible capture resumes before the check, the update can remain valid.
See [Write an update](rfb.md#write-an-update).

## Backpressure and memory

### Where frames can be skipped

| Stage | What can wait or be skipped |
| --- | --- |
| Before a read | The engine [borrows one buffer](../../engine/docs/encoder-plugin.md#lend-a-buffer-or-signal-backpressure) before acquiring the latest image. A pending frame blocks the next borrow even with a free buffer. The source can advance meanwhile. |
| Before publication | Submission returns the loan immediately. The pending frame keeps the only candidate slot during comparison. The input worker can retain the result through a compatible pause and publish it on resume without a new read. Loss of continuity discards the candidate and removes the published image. |
| Before delivery | Each viewer has at most one update in progress. A slow viewer can miss intermediate images while others advance. Its writer holds encoded bytes without tying up an encoding worker or retaining the screen image. |

[Encoder metrics](monitoring.md#understand-encoder-metrics) count encoded
screen updates even if delivery later fails.

### Budget for memory

Each RGBA buffer needs 4 × width × height bytes at the [output size](../../engine/docs/architecture.md#from-projection-to-pixels).
These estimates exclude engine resources. Work from a previous run can still
hold memory when the next run starts.

| Stage | What to budget for |
| --- | --- |
| Capture | Up to `maxParallelism + 2` direct buffers per run for encoding workers, the current image and one candidate. At 1920 × 1080 with `maxParallelism = 2`, four buffers total about 31.6 MiB. Without viewers, the pool shrinks to at most two buffers as readers release older images. |
| Encoding | `maxParallelism` limits concurrent encodes across viewers and runs. Each worker keeps conversion tables and tile storage for its lifetime. |
| Encoding | Each viewer tracks regions for the connection and retains compression history from its first ZRLE encode. Fragmented requests need more masks and rectangles. |
| Delivery | One complete update per viewer. A full Raw update needs width × height × negotiated bytes per pixel plus headers. ZRLE size depends on content. Allow for unused space in 64 KiB blocks. Claimed blocks stay in use until `finish`. |
| Delivery | The encoder caches up to 12 MiB of idle blocks across viewers. It reuses them or clears the cache when the last viewer leaves. In-flight updates use additional memory. |
| Delivery | The server owns transport buffers until I/O completes. Limit connections and stalled writes. |
