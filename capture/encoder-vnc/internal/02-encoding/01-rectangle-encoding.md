# Rectangle encoding

[Internals](../README.md) · [Architecture](../../docs/architecture.md) · [Verification contracts](../03-testing/02-verification-contracts.md)

The [peer encoding session](../../src/main/kotlin/io/screenstream/capture/vnc/VncEncodingSession.kt)
reads a pinned region of [capture input](../01-capture/01-capture-input.md) and returns a complete
payload owned by the host. The host selects the rectangle, wire format and encoding on every
request. [VNC settings](../../docs/usage.md#choosing-vnc-settings)

## Pixels and Raw

[Pixel packing](../../src/main/kotlin/io/screenstream/capture/vnc/RfbTrueColorPixelFormat.kt) reads
RGB from the top-down RGBA input and scales each channel to its TrueColor maximum with nearest-integer
rounding. It discards alpha and writes zero to unused bits. The channel fields must fit the negotiated
pixel width and be disjoint. The codec checks the requested rectangle against the admitted frame.

[Raw](../../src/main/kotlin/io/screenstream/capture/vnc/VncEncodingSession.kt) writes
full-width packed pixels in row order, using the negotiated byte order. It checks the payload byte
count before allocating the array. Raw bypasses compression and can run on a session with open
ZRLE history. [RFC 6143 Raw](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.1)

For 32-bit pixels with channel maxima of 255 and byte-aligned shifts, Raw copies RGB bytes
directly to their negotiated positions.

[Idle Raw](../../src/main/kotlin/io/screenstream/capture/vnc/VncIdleImage.kt) allocates the checked
wire payload for the requested rectangle. Zero-initialized pixels supply the black background.
Only the portion that overlaps the centered bitmap needs sampling and TrueColor packing. The bitmap
snapshot and the returned bytes are the pixel storage used by an idle encode.

## ZRLE tiles and compact pixels

[ZRLE](../../src/main/kotlin/io/screenstream/capture/vnc/internal/encoding/ZrleEncoder.kt) traverses
tiles in row-major order starting at the rectangle origin. It clips each tile to the rectangle with
a maximum size of 64 × 64 pixels. A tile uses the solid form if all of its packed pixels match.
Other tiles use the raw form. The encoder packs each source pixel once. It writes the first pixel
immediately and fills in any matching prefix only when it encounters a different packed color.

ZRLE uses three-byte CPIXEL for 32-bit TrueColor at wire depth 24 or less when the shifted channel
masks fit in either the low or high three bytes. If both fit, this codec chooses the low three bytes.
The negotiated byte order applies to the selected bytes. Other formats use the full pixel width.
[RFC 6143 CPIXEL](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.5) ·
[RFC 6143 ZRLE](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.6)

## Compression, ordering and retirement

Each peer lazily opens one zlib `Deflater` and uses its array interfaces on Android API 24 and later.
The default factory opens the compressor at the platform's default level. The encoder writes tiles
directly into a reusable input buffer with room for four maximum-size raw tiles. When a batch is
ready, `NO_FLUSH` consumes its input before the encoder reuses the buffer. At the end of the
rectangle, `SYNC_FLUSH` makes the remaining output available and keeps the stream open. Output from
a reusable compression chunk accumulates in a small initial segment and up to 8 KiB per additional
segment, within the rectangle's payload cap. The encoder assembles these segments into one exact
array with a four-byte big-endian compressed length. The host owns every returned array and any
delivery queue. [Android Deflater](https://developer.android.com/reference/java/util/zip/Deflater)

The peer session serializes encodes with close. If a failure occurs after compressor input might
have advanced the stream, it retires the peer codec and propagates the original failure. It releases
capture input on the failure path. Explicit close ends the compressor after any entered encode
finishes. The host closes the session if it abandons, reorders or only partly delivers a successful
ZRLE payload. [Caller ordering contract](../../docs/usage.md#codec-lifetime-and-ordering)
