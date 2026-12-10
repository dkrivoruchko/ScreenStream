# VNC Capture internals

[Overview](../README.md) · [Usage](../docs/usage.md) · [Architecture](../docs/architecture.md)

[Architecture](../docs/architecture.md) introduces the capture run and peer encoding session.
These guides describe how the library settles work across changes to the current frame and the
peer stream. The [Capture Engine internals](../../engine/internal/README.md) cover projection,
applied revisions and graphics readback.

## Components and responsibilities

| Component | Responsibility | Lifetime | Source entry point |
| --- | --- | --- | --- |
| Capture encoder | Attaches to Engine once and exposes frame availability | One capture run | [VncCaptureEncoder](../src/main/kotlin/io/screenstream/capture/vnc/VncCaptureEncoder.kt) |
| Capture input owner | Prepares layouts, lends RGBA slots and authorizes reads | One capture run, through settlement of loans and readers | [CaptureInputOwner](../src/main/kotlin/io/screenstream/capture/vnc/internal/capture/CaptureInputOwner.kt) |
| Frame information | Describes submitted pixels and identifies one availability interval by instance | Authority for one availability interval | [VncFrameInfo](../src/main/kotlin/io/screenstream/capture/vnc/VncFrameInfo.kt) |
| Encoding session | Admits one encode at a time and owns its peer's ZRLE history | One ordered peer stream | [VncEncodingSession](../src/main/kotlin/io/screenstream/capture/vnc/VncEncodingSession.kt) |

## Guides

| To work on | Read |
| --- | --- |
| Layout preparation, loan handback, frame identity and capture cutoff | [Capture input](01-capture/01-capture-input.md) |
| Pixel packing, Raw and ZRLE output, payload ownership and peer failure | [Rectangle encoding](02-encoding/01-rectangle-encoding.md) |
| Test commands, fixtures, wire reader and evidence limits | [Testing](03-testing/01-testing.md) |
| Observable histories and their covering tests | [Verification contracts](03-testing/02-verification-contracts.md) |
