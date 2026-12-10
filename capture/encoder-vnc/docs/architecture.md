# VNC Capture architecture

[Overview](../README.md) · [Usage](usage.md) · Architecture

The Capture Engine reads transformed screen pixels into input provided by the VNC capture encoder.
The host requests a rectangle for a peer, and the peer's encoding session turns those pixels into a
Raw or ZRLE payload. The host writes that payload to the peer.

## Components

| Component | Responsibility | Lifetime |
| --- | --- | --- |
| App host | Obtains projection consent, runs the foreground service, negotiates RFB settings, handles framebuffer geometry and delivers ordered rectangle payloads | App-defined |
| Capture Engine session | Owns the authorized projection after handoff, applies capture settings, reads RGBA into the lent input and tracks the active capture revision | One capture run |
| `VncCaptureEncoder` | Provides Engine's RGBA input, authorizes access to the latest frame and keeps pixels available for admitted reads | One capture run, through settlement of its entered work |
| `VncEncodingSession` | Encodes rectangles and owns the ZRLE stream for one ordered peer | One peer decoder stream |
| `VncIdleImage` | Owns a snapshot of a host-supplied bitmap and encodes Raw rectangles when the host serves idle updates | App-defined, shareable across peers and capture runs |
| Returned payload | Complete Raw pixels or the ZRLE length and compressed bytes, held by the app through delivery or disposal | App-defined |

```mermaid
flowchart LR
    Host["App host"] -->|"authorized projection · capture settings"| Engine["Capture Engine session"]
    Encoder["VNC capture encoder"] -->|"writable RGBA loan"| Engine
    Engine -->|"filled loan · applied metadata"| Encoder
    Encoder -->|"frame availability"| Host
    Host -->|"exact frame info · rectangle · peer settings"| Codec["Peer encoding session"]
    Encoder -->|"pinned RGBA pixels"| Codec
    Codec -->|"owned payload"| Host
    Host -->|"ordered RFB output"| Viewer["VNC viewer"]
```

Engine owns [capture geometry and graphics](../../engine/docs/architecture.md). The
[usage guide](usage.md) defines how the host calls both the capture encoder and the peer session.

## From capture to a rectangle

Engine writes into a reusable RGBA slot lent by the capture encoder. Once Engine submits a current
filled loan, the encoder makes those pixels eligible for peer requests. Each `VncFrameInfo` instance
describes the submitted pixels for one availability interval. The flow can lag an update, so the
encoder checks the exact instance, live revision and run admission when a peer requests pixels.

An admitted peer holds a read of that slot while it encodes. Engine can submit a newer frame to the
other slot while the older read finishes. Multiple peers can read the same pixels concurrently.
The peer releases its access before returning the array. The app owns any queue of encoded arrays.
[Capture input](../internal/01-capture/01-capture-input.md) ·
[Rectangle encoding](../internal/02-encoding/01-rectangle-encoding.md)

## Two lifetimes

A **capture run** owns the current frame and its storage. A pause withdraws availability. A compatible
rate change can offer the same pixels through a fresh instance when capture resumes. Loss of image
continuity requires fresh pixels, even if the frame size stays the same.

A **peer encoding session** owns the peer's compression history. It can start before capture
produces its first picture and continue across capture runs. New wire settings apply to each
request. Raw rectangles leave the ZRLE stream history intact.

| Event | Capture run | Peer encoding session |
| --- | --- | --- |
| Start capture | Engine attaches a fresh VNC capture encoder. A frame becomes available after a current submission. | An existing peer can encode once it has a current notice. |
| Stop capture | New reads are fenced and entered reads can finish. Engine's logical stop and pixel retirement have separate completion boundaries. | Keeps its ZRLE history for a later capture run. |
| Close a peer session | Other peers can continue reading the current capture. | Any entered encode finishes and the session retires the compressor. |

See [Engine stop](../../engine/docs/usage.md#stop-a-capture-run) for projection shutdown and
[codec lifetime and ordering](usage.md#codec-lifetime-and-ordering) for delivery and recovery.
