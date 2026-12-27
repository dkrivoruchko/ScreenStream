# Serve RFB framebuffer updates

Use one `Viewer` per authenticated connection. Your server handles the RFB
handshake, message parsing, transport security and deadlines. You can serve
viewers before, during and between capture runs with `desktop.encoder` from
the [capture example](usage.md#run-capture).

## Open a viewer

After authentication, call `desktop.encoder.openViewer(fallbackSize, onReady)`.
Set up the [writer’s wakeup signal](#connect-the-writer) first. Send
`viewer.initialSize` and `viewer.initialFormat` in ServerInit. Both are fixed
at open, even if the screen changes during the handshake.

The encoder uses the last screen size published in the current run. Between
runs and before the first image, it uses your `FramebufferSize` estimate.
Keep it current and check `fallbackSize.isSupported`. Each dimension must be
in `1..65535` and the RGBA byte count must fit in an `Int`.

- `openViewer` throws `IllegalArgumentException` only if it needs the fallback
  and the size is unsupported. A closed encoder throws `IllegalStateException`.
- The same size limits apply to capture output. If the encoder rejects the
  current layout with `ResourceExhausted`, [startup or capture can fail](../../engine/docs/settings.md#respond-to-a-capture-problem).

### Handle client messages

Give each connection one reader. Parse and apply client messages in wire order.
The viewer starts with Raw encoding and no resize support.

| Client message | Viewer call | What to check |
| --- | --- | --- |
| SetPixelFormat | `viewer.setPixelFormat(PixelFormat(...))` | Pass the fields in wire order. Disconnect on `false`. The format was rejected or the viewer was already closed. |
| SetEncodings | `viewer.setEncodings(preferences)` | Apply the complete list, even when empty. It replaces previous preferences. |
| FramebufferUpdateRequest | `viewer.request(UpdateRect(x, y, width, height), incremental)` | All four fields are unsigned 16-bit values. A nonincremental request forces a refresh within the framebuffer. |

Read other recognized messages in full. Handle them in the server or ignore
them when the protocol permits, without calling `Viewer`. If the message
type is unknown or the reader cannot parse it safely, disconnect.

**Pixel format.** Under [RFB §7.4.1 SetPixelFormat](https://github.com/rfbproto/rfbproto/blob/master/rfbproto.rst#741setpixelformat),
clients must not send SetPixelFormat while a FramebufferUpdateRequest is
outstanding. The default is little-endian 32-bit true color with depth 24 and
RGB shifts 0, 8 and 16. The encoder accepts [true-color formats](../src/main/kotlin/io/screenstream/capture/vnc/PixelFormat.kt)
with 8, 16 or 32 bits per pixel and depth from 1 through that width. Each
channel maximum must be in `1..65535` and one less than a power of two.
The shifted fields must fit without overlap.

**Encodings.** Keep one `EncodingPreferences` per reader. Call `reset()`
before each list and `add(id)` for every signed ID in order, including
across partial reads. The viewer takes a snapshot before `setEncodings`
returns. The first Raw (0) or ZRLE (16) wins, with Raw as the fallback.
DesktopSize (−223) enables resizing independently of that choice.

For macOS Screen Sharing, if ZRLE wins and the list contains both 1011 and
1002, the encoder packs one format as three-byte pixels instead of four.
This applies only to little-endian 32-bit true color with depth 32, channel
maxima of 255 and RGB shifts 16, 8 and 0. Raw and other formats are unaffected.
The encoder ignores other IDs.

**Requests.** Requests merge within framebuffer bounds. An empty intersection
contributes nothing. The whole framebuffer starts dirty. A change marks
a 64 × 64 block dirty, even if a later frame reverses it. The encoder selects
dirty pixels within the requested area. A reply can include unchanged neighbors
and satisfy several requests. An incremental request can wait indefinitely
if no pixels in its area are dirty.

### Handle a size change

Without a published image, the encoder serves the [standby logo](architecture.md#when-viewers-receive-the-standby-logo)
centered at its original size and clipped to the viewer’s framebuffer.
If capture pauses with the published image preserved, new requests wait
for compatible capture to resume or for the encoder to remove the image.

If a pending or new request finds a screen image with different dimensions,
the encoder prepares DesktopSize alone if the client supports it. Otherwise,
it closes the viewer with `ResizeUnsupported`.
DesktopSize carries no pixels. Requests arriving during the resize are clipped
separately to the old and proposed bounds. A request can intersect one set
of bounds but miss the other.
Successful delivery adopts the new bounds. Cancellation preserves the old ones.
The client can request the new image after the resize, or a request may
already be pending within the new bounds.

## Write an update

Give each [viewer](../src/main/kotlin/io/screenstream/capture/vnc/Viewer.kt)
one writer. Call `poll()` only after finishing the previous claim.
`PollResult.Wait` means wait for a wakeup. `PollResult.Closed` is permanent.
A `Prepared` update belongs to the writer until `finish`, even on disconnect.

After [commit](architecture.md#when-an-update-becomes-committed), deliver the
entire update or disconnect. Raw and DesktopSize commit when `beginWrite()`
returns `WriteResult.Ready`. ZRLE commits before the first tile enters the
compressor. A committed update can still use the previous format and encoding
after renegotiation. Even committed ZRLE can return `Cancelled` on closure.

Supply a synchronous `writeAll`. Consume the ordered read-only buffers,
advancing their positions as needed for partial writes. Return only after the
socket accepts the entire update, including any TLS ciphertext. Throw if
delivery fails. Release all references before returning or throwing.

```kotlin
import io.screenstream.capture.vnc.CloseReason
import io.screenstream.capture.vnc.DeliveryOutcome
import io.screenstream.capture.vnc.PollResult
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.WriteResult
import java.nio.ByteBuffer

class UpdateWriter(
    private val viewer: Viewer,
    private val writeAll: (List<ByteBuffer>) -> Unit,
) {
    fun drain(): CloseReason? {
        while (true) {
            when (val result = viewer.poll()) {
                PollResult.Wait -> return null
                is PollResult.Closed -> return result.reason
                is PollResult.Prepared -> deliver(result)
            }
        }
    }

    private fun deliver(update: PollResult.Prepared) {
        var outcome = DeliveryOutcome.Failed
        try {
            when (val write = update.beginWrite()) {
                WriteResult.Cancelled -> outcome = DeliveryOutcome.Cancelled
                is WriteResult.Ready -> {
                    writeAll(write.buffers)
                    outcome = DeliveryOutcome.Sent
                }
            }
        } finally {
            update.finish(outcome)
        }
    }
}
```

Call `beginWrite()` once, immediately before the first socket write or TLS
wrap. On `Cancelled` send no bytes and finish with `DeliveryOutcome.Cancelled`.
On `Ready` use `Sent` only after full delivery, otherwise `Failed`.
Call `finish` exactly once **after all transport access ends**, including on
cancellation or closure. With asynchronous I/O, keep the claim until every
consumer releases the pooled memory. Enqueuing the buffers is insufficient.

### Connect the writer

Put this function in a separate file in the same package as `UpdateWriter`.
Call it once per authenticated connection with `desktop.encoder`, the
fallback size, `writeAll` as above and these server operations.

- `sendServerInit` writes ServerInit completely or throws.
- `startReader` starts the independent message reader and returns promptly.
  On EOF or failure, the reader closes the viewer and aborts the transport.
- `abortTransport` marks this connection closed and interrupts blocked I/O
  independently of the writer. Make it fast, thread-safe, idempotent and
  nonthrowing. It must work even before `openViewer` returns. Both startup
  operations must handle a connection that has already closed.

`onReady` can run on any thread and overlap viewer calls or other callbacks.
Return promptly. Keep blocking I/O off the callback and the main thread.
A null reason only asks the writer to poll. A closure can overtake a wakeup
or arrive during a write. The channel retains a wakeup even if it races with
`poll()`. Once closed, the channel ignores late wakeups.

```kotlin
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.capture.vnc.Viewer
import io.screenstream.capture.vnc.VncEncoder
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

suspend fun serveViewer(
    encoder: VncEncoder,
    fallbackSize: FramebufferSize,
    sendServerInit: (Viewer) -> Unit,
    startReader: (Viewer) -> Unit,
    writeAll: (List<ByteBuffer>) -> Unit,
    abortTransport: () -> Unit,
) {
    try {
        withContext(Dispatchers.IO) {
            val wake = Channel<Unit>(Channel.CONFLATED)
            val viewer = encoder.openViewer(fallbackSize) { reason ->
                if (reason == null) {
                    wake.trySend(Unit)
                } else {
                    abortTransport()
                    wake.close()
                }
            }
            try {
                sendServerInit(viewer)
                startReader(viewer)
                val writer = UpdateWriter(viewer, writeAll)
                for (signal in wake) {
                    ensureActive()
                    if (writer.drain() != null) break
                }
            } finally {
                viewer.close()
            }
        }
    } finally {
        abortTransport()
    }
}
```

`drain()` returns a close reason or null to wait again. A write exception
escapes after `finish(Failed)`. Handle exceptions from `serveViewer` at the
connection boundary and propagate coroutine cancellation.

The server owns cleanup even if cancellation prevents the coroutine from
starting. On cancellation, timeout or disconnect, abort the transport
independently. Cancellation alone need not interrupt a blocking write.
Keep [delivery deadlines](usage.md#stop-capture) active after capture stops.

## Handle failures

On any `CloseReason` from `onReady` or `poll()`, disconnect permanently.
Call `viewer.close()` on every disconnect. The writer still finishes any claim.

| CloseReason | What to check |
| --- | --- |
| `UnsupportedPixelFormat` | The client requested an unsupported pixel format. |
| `ResizeUnsupported` | A request required a resize without negotiated DesktopSize. |
| `EncodingFailed` | Update preparation failed. A request can exceed the limit of 65,535 rectangles. |
| `DeliveryFailed` | The writer reported failure or a mismatched outcome, or `onReady` threw an exception. |
| `Expired` | `PendingWrite.expire()` found this update still unfinished. Check the [delivery deadline](usage.md#stop-capture). |
| `Closed` | The server closed the viewer or the encoder. |

For the last encoding sent, read `update.pixelEncoding` from the claim
and record it only on `Sent`. Later negotiation cannot change it.
Standby images also use Raw or ZRLE. A null value, including DesktopSize,
leaves the previous encoding unchanged. See [Track delivery to each viewer](monitoring.md#track-delivery-to-each-viewer).
