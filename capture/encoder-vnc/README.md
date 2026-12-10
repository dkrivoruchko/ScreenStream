# ScreenStream VNC Capture

ScreenStream VNC Capture is an Android library that encodes rectangles from the
[Capture Engine](../engine/README.md) for a VNC viewer. Your app chooses Raw or ZRLE, supplies the
viewer's negotiated TrueColor format and gets the rectangle payload as an owned byte array.

## What you can do

1. Choose what to capture and how to transform it through Engine's
   [capture settings](../engine/docs/usage.md#image-and-geometry).
2. Encode a region of the current captured frame using each peer's negotiated format and selected
   encoding. Choose the region from the dimensions that apply to that frame.
3. Keep each peer's ZRLE stream open across capture restarts and format changes. Deliver that peer's
   successful ZRLE payloads in encode order.
4. Serve a centered static bitmap as a Raw rectangle while capture is idle.
   [Encode an idle rectangle](docs/usage.md#encode-an-idle-rectangle)

## Quick start

Add `implementation(project(":capture:encoder-vnc"))` to your Android module. Pass a fresh
`VncCaptureEncoder()` to Engine for each capture run. Keep one `VncEncodingSession()` per ordered
peer. Read `latestFrameInfo` on the capture encoder, choose the rectangle from
`VncFrameInfo.finalImageSize`, and encode with the exact notice and its originating encoder.
[Frame availability](docs/usage.md#observe-frame-availability) · [Encode a rectangle](docs/usage.md#encode-a-rectangle)

Your app obtains screen-sharing consent and hosts the foreground service under the
[Engine host requirements](../engine/docs/usage.md#prepare-the-android-host). It implements RFB
negotiation, framebuffer size announcements or mapping, framing, and transport.

## Learn more

| Guide | Read it to |
| --- | --- |
| [Usage](docs/usage.md) | Choose wire settings, encode and deliver a rectangle, and start or stop capture |
| [Architecture](docs/architecture.md) | Understand which components own pixels, frame authority, peer codec state and delivery |

Developers who maintain the library can continue with [VNC Capture internals](internal/README.md).
