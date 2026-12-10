# Using ScreenStream VNC Capture

[Overview](../README.md) · Usage · [Architecture](architecture.md)

## Contents

1. [Choosing VNC settings](#choosing-vnc-settings)
2. [Encode a rectangle](#encode-a-rectangle)
3. [Encode an idle rectangle](#encode-an-idle-rectangle)
4. [Observe frame availability](#observe-frame-availability)
5. [Run a capture session](#run-a-capture-session)

## Choosing VNC settings

The host chooses the wire encoding and passes the peer's negotiated settings to each
`VncEncodingSession.encode()` call. Raw is the RFB baseline. Select ZRLE for a peer that has
advertised support for it.
[RFC 6143 Raw](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.1) ·
[RFC 6143 ZRLE](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.6)

| Setting | What it does and choices |
| --- | --- |
| `RfbEncoding` | The host selects `Raw` (RFB encoding 0) or `Zrle` (RFB encoding 16) for this rectangle, according to the peer's negotiated support. |
| `RfbTrueColorPixelFormat` | Pass the negotiated bits per pixel (8, 16, or 32), wire depth (1 through bits per pixel), byte order, and RGB channel maxima and shifts. Depth is required explicitly and can affect ZRLE's compact pixel width. |
| `RfbRectangle` | The host selects a positive rectangle in the transformed framebuffer. Choose it against the dimensions on the exact frame notice used for this request. |
| ZRLE compression | The encoder uses solid tiles when all packed colors match and raw tiles for mixed packed colors. It derives the compact pixel width from the negotiated format. |

Apply image size, crop, rotation and other capture options through
[Engine settings](../../engine/docs/usage.md#change-capture-parameters).

## Encode a rectangle

Run this loop on one ordered worker for the peer. Each request carries an immutable snapshot of its
negotiated format and selected encoding. Keep format changes, encoding and output in peer order so
the viewer interprets each rectangle with the format used to encode it. The host supplies the current
capture encoder and writes the update and rectangle headers with the complete payload. The example
chooses up to 64 × 64 pixels from the top-left corner of the available frame.

```kotlin
import io.screenstream.capture.vnc.RfbEncoding
import io.screenstream.capture.vnc.RfbRectangle
import io.screenstream.capture.vnc.RfbTrueColorPixelFormat
import io.screenstream.capture.vnc.VncCaptureEncoder
import io.screenstream.capture.vnc.VncEncodingSession
import java.nio.ByteOrder

class PeerRectangleSettings(
    val encoding: RfbEncoding,
    val pixelFormat: RfbTrueColorPixelFormat,
)

// Use these settings when the peer negotiates little-endian RGB565 and supports ZRLE.
val rgb565Zrle = PeerRectangleSettings(
    encoding = RfbEncoding.Zrle,
    pixelFormat = RfbTrueColorPixelFormat(
        bitsPerPixel = 16,
        depth = 16,
        byteOrder = ByteOrder.LITTLE_ENDIAN,
        redMax = 31,
        greenMax = 63,
        blueMax = 31,
        redShift = 11,
        greenShift = 5,
        blueShift = 0,
    ),
)

fun servePeer(
    requests: Sequence<PeerRectangleSettings>,
    currentCaptureEncoder: () -> VncCaptureEncoder?,
    writeRectangle: (RfbRectangle, PeerRectangleSettings, ByteArray) -> Unit,
) {
    VncEncodingSession().use { peer ->
        for (settings in requests) {
            val captureEncoder = currentCaptureEncoder() ?: continue
            val frame = captureEncoder.latestFrameInfo.value ?: continue
            val size = frame.finalImageSize
            val rectangle = RfbRectangle(0, 0, minOf(64, size.widthPx), minOf(64, size.heightPx))
            val payload = peer.encode(
                captureEncoder = captureEncoder,
                expectedFrame = frame,
                rectangle = rectangle,
                pixelFormat = settings.pixelFormat,
                encoding = settings.encoding,
            ) ?: continue
            writeRectangle(rectangle, settings, payload)
        }
    }
}
```

When a request has no current frame, the example skips the encode. Your app decides whether to wait for
another notice or reconcile geometry and retry. An encode admitted before a capture change or cutoff can
finish with the original pixels. Each successful call returns a caller-owned array and releases its pixel
access before returning. Keep the request's format, encoding, rectangle, and frame descriptor with the
bytes if a subsequent stage needs those values.

### TrueColor and payloads

Each channel maximum is a positive `2ⁿ − 1` that fits in the RFB unsigned 16-bit field. The shifted
channel masks must fit within the pixel width and be disjoint. The encoder scales RGB to those ranges and
writes zeros to unused bits. `RfbRectangle` accepts origins in `0..65535` and dimensions in `1..65535`.
Invalid format or rectangle fields throw `IllegalArgumentException` on construction. An encode that
admits the notice and finds the requested rectangle outside the frame also throws
`IllegalArgumentException`. VNC preparation reports `InvalidRequest` through Engine if it receives a
layout with either framebuffer dimension above 65535.
[RFC 6143 pixel format](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.4)

Raw returns the rectangle's complete wire pixels in row order. ZRLE returns a big-endian four-byte
compressed-length field followed by that rectangle's zlib bytes. Your app handles framebuffer
announcements or mapping, RFB framing, negotiation, and transport.

### Codec lifetime and ordering

Keep one `VncEncodingSession` per ordered peer. With the default constructor argument, the first
in-bounds ZRLE request on a current frame opens a zlib compressor at the platform's default level.
The same stream spans capture runs, encoding switches and pixel format changes. Raw rectangles and
unavailable attempts leave its history intact.
Encode and deliver every successful ZRLE payload in that peer's order. If a successful ZRLE payload
is abandoned, reordered or delivered only in part, close the session and end that peer stream.
Open a new session only when the peer's decoder starts a new stream. A failure after the compressor
may have accepted input also closes the encoding session and propagates to the caller.

`close()` is idempotent and waits for an encode already in progress on that peer session.
Future calls to `encode()` throw `IllegalStateException` after closure. Close each peer separately
from stopping capture. Your app owns any queue of encoded arrays and its delivery policy.
[RFC 6143 ZRLE ordering](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.6)

## Encode an idle rectangle

Construct `VncIdleImage(bitmap)` from a readable static bitmap up to 1024 pixels per side. The image
copies the pixels at construction, so the host can recycle the source bitmap and share the idle image
across peers. Pass each peer's framebuffer dimensions, rectangle and format to
`encodeRaw()`, then write the rectangle with RFB encoding 0. The payload is a caller-owned array.
The bitmap is centered on black at its original size or scaled down to fit the framebuffer.
Encoding uses RGB and ignores alpha. Idle updates leave each peer's ZRLE stream history intact.

## Observe frame availability

`captureEncoder.latestFrameInfo` is a conflated `StateFlow<VncFrameInfo?>`, initially `null`. It can
skip instances and lag capture changes or cutoff. Read `.value` or collect the flow as a prompt, then
pass the exact instance with its originating capture encoder to `encode()`. A stale or foreign
instance produces `null` before the codec reads pixels.

Use `VncFrameInfo.finalImageSize` to choose the rectangle from the submitted frame's dimensions, even
if the Engine has already adopted newer settings. A compatible rate-only resume can offer the same
pixels through a fresh instance. The previous instance stays stale. An image continuity loss
withdraws the old pixels, including when dimensions stay the same.
[Applied output information](../../engine/docs/usage.md#applied-output-information)

## Run a capture session

Add `implementation(project(":capture:encoder-vnc"))` to your Android module. It supports Android API
24 and later. Follow the Engine host requirements to obtain user consent, establish the foreground
service, and acquire the authorized `MediaProjection`. Use a new `VncCaptureEncoder` and Engine session
for each capture run. Pass the capture encoder directly to the Engine factory and share it with
the peer workers once the session starts. `VncCaptureEncoder()` defaults to a `Dispatchers.Default`
executor and direct buffer allocation. The Engine factory transfers projection ownership on success.
[Android host requirements](../../engine/docs/usage.md#prepare-the-android-host)

Run the lifecycle code in the app's owning coroutine. The `onStarted` callback can share the encoder
and session through app-owned state and should return promptly. Observe the returned terminal state
and handle a startup `ScreenCaptureException` at the call site.

```kotlin
import android.content.Context
import android.media.projection.MediaProjection
import io.screenstream.capture.ScreenCaptureEngine
import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureParameters
import io.screenstream.capture.ScreenCaptureSession
import io.screenstream.capture.ScreenCaptureState
import io.screenstream.capture.vnc.VncCaptureEncoder
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

suspend fun runCapture(
    context: Context,
    projection: MediaProjection,
    initialParameters: ScreenCaptureParameters,
    onStarted: (VncCaptureEncoder, ScreenCaptureSession) -> Unit,
    onShutdownFailure: (ScreenCaptureException) -> Unit,
): ScreenCaptureState {
    val captureEncoder = VncCaptureEncoder()
    val session = try {
        ScreenCaptureEngine.createSession(context, projection, encoder = captureEncoder)
    } catch (failure: Throwable) {
        try {
            projection.stop()
        } catch (stopFailure: Throwable) {
            if (stopFailure !== failure) failure.addSuppressed(stopFailure)
        }
        throw failure
    }

    try {
        session.start(initialParameters)
        onStarted(captureEncoder, session)
        return session.state.first {
            it is ScreenCaptureState.Stopped || it is ScreenCaptureState.Failed
        }
    } finally {
        withContext(NonCancellable) {
            try {
                session.stop()
            } catch (failure: ScreenCaptureException) {
                onShutdownFailure(failure)
            }
        }
    }
}
```

Capture parameters and metrics belong to the Engine. Start with `ScreenCaptureParameters` and submit
a complete updated desired value with `session.updateParameters(nextDesiredParameters)` once the
session is running. The update acknowledges a request. Startup can complete before any frame is
available. Engine `stop()` confirms logical stop while entered pixel reads can still settle. The
peer's encoding session can remain open across replacement capture runs. Use `requestStop()` if the
stop caller cannot suspend.
See the [complete Engine lifecycle](../../engine/docs/usage.md#complete-lifecycle-integration)
for projection cleanup if the owning coroutine never enters, and
[session configuration](../../engine/docs/usage.md#configure-a-session) for capture metrics.
