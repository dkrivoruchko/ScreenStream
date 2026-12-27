# Encode framebuffer updates

[Maintainer guide](README.md)

The [input worker](input.md#preserve-image-continuity) compares screen images
once for all viewers. Each viewer reserves its own pixels. An encoding worker
plans rectangles and seals one complete RFB update. The server
[writes the update](../docs/rfb.md#write-an-update) after claiming it.

## Dirty regions and rectangle limits

[PixelRegion.compare](../src/main/kotlin/io/screenstream/capture/vnc/internal/PixelRegion.kt)
scans tightly packed RGBA rows in 64 × 64 blocks anchored at the screen
origin. Duplicate views preserve shared buffer positions. Native-order reads
compare two pixels at a time, then four bytes for an odd tail. Stop scanning
each block at its first difference.

Without viewers or a baseline, skip comparison. A missing result marks the
whole image dirty. An empty result means the images matched. Each viewer
accumulates changes independently, even when a later frame reverses a change.

1. Use one bit per block. A set bit covers the visible block unless it has a
   mask of one 64-bit word per visible row. Clip the right and bottom edges.
   A newly changed block replaces any partial mask there.
2. Use block overlap as a quick check. Two disjoint areas can share a block.
   At [reservation](delivery.md#reserve-an-update), intersect the dirty and
   requested masks exactly. Subtract only selected pixels. Use bit operations
   for whole blocks. A full request can take the entire dirty region and leave
   a fresh one behind.
3. For a full region, use one rectangle if it fits or append full-width bands.
   Otherwise coalesce consecutive whole blocks in each block row. Scan rows
   with partial blocks for horizontal pixel spans. Merge vertically adjacent
   spans with the same left edge and width. Allocate the index by left edge
   only when adding a second rectangle.

For example, one changed pixel marks a whole block dirty. A request for the
left half consumes just that half. An incremental request for the right half
can still succeed without another image.

Limit each ZRLE rectangle to 4,194,304 pixels. A new band fits because it
covers at most 64 rows of 65,535 pixels. Check the limit again before merging.
The 16 MiB maximum pixel payload leaves room for tile and zlib overhead in
[noVNC’s 40 MiB receive queue](https://github.com/novnc/noVNC/blob/master/core/websock.js)
(`MAX_RQ_GROW_SIZE`).

An update can contain at most 65,535 rectangles. On overflow, `rectangles`
returns `null`. Retry once with the entire requested mask. Including unchanged
pixels can fill gaps without sending pixels outside the request. A second
overflow [fails the update](#handle-failures) before output. Cancellation
returns an empty plan and skips the wider retry.

## Raw and ZRLE encoding

[UpdateEncoder](../src/main/kotlin/io/screenstream/capture/vnc/internal/UpdateEncoder.kt)
writes the update and rectangle headers in network byte order. DesktopSize
has one rectangle header with new dimensions and no pixels. For pixel updates,
[PixelConversion](../src/main/kotlin/io/screenstream/capture/vnc/internal/PixelConversion.kt)
precomputes each channel’s scaled and shifted values. Rebuild the tables when
the worker sees a different format.

The first two rows assume 32 bits per pixel, little-endian order and channel
maxima of 255. Shifts are in red, green, blue order.

| Client format | Raw | ZRLE |
| --- | --- | --- |
| Shifts 0/8/16 | Copy contiguous RGBA bytes, including padding. | Three RGB bytes at depth ≤ 24. Otherwise four bytes. |
| Shifts 16/8/0 | Swap red and blue, preserving padding. | Three BGR bytes at depth ≤ 24. Otherwise four bytes, except for [macOS Screen Sharing](#macos-screen-sharing). |
| Other supported formats | Combine channels and apply wire order at full pixel width. | Apply the CPIXEL rules below. Other formats can also use three bytes. |

Only full-width Raw RGBA screen copies use batches targeting
64 KiB, with at least one row per batch. Check cancellation between batches.
Crops and blue-first output use individual rows. Swap channels directly
between accessible arrays only for heap output and a source range within
the view’s limit. Include both array offsets. Otherwise swap in pairs and
handle a final single pixel if needed.

For [compressed pixels (CPIXELs)](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.5),
32-bit layouts of depth at most 24 can use the low or high three bytes if
they hold every color bit. When both fit, prefer the low three
[by convention](https://github.com/rfbproto/rfbproto/blob/master/rfbproto.rst).
Select the bytes before applying wire order. Otherwise use the full pixel
width. [Tile encoding](#encode-zrle-tiles) uses this representation.

[VncLogo](../src/main/kotlin/io/screenstream/capture/vnc/VncLogo.kt) composites
straight alpha once. Reset the artwork view before each standby pixel update.
A previous Raw crop can leave its limit too short. For Raw, reuse a converted
background row and insert the visible part of the centered artwork. Invalidate
the row on format changes. A ZRLE tile wholly outside the logo needs only the
background color.

## macOS Screen Sharing

The observed Screen Sharing client requests depth 32 but expects three-byte
BGR pixels in ZRLE. Apply this workaround only when the latest SetEncodings
includes both 1011 and 1002, ZRLE wins and the requested true-color format
has 32 bits per pixel, depth 32, little-endian order, maxima of 255 and RGB
shifts 16/8/0.

[ViewerSession.encodingFormatLocked](../src/main/kotlin/io/screenstream/capture/vnc/internal/ViewerSession.kt)
uses depth 24 only to encode and validate that update. Keep the negotiated
format intact for Raw and standard ZRLE. [AppleZrleTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/AppleZrleTest.kt)
checks the tile bytes, including the depth 31 case that keeps standard packing.

## Encode ZRLE tiles

`UpdateEncoder.writeZrle` visits 64 × 64 tiles in row order, shortening edge
tiles. Start at each rectangle’s origin. Tiles can cross the screen’s
comparison grid. [ZrleTileEncoder](../src/main/kotlin/io/screenstream/capture/vnc/internal/ZrleTileEncoder.kt)
compares converted colors on the generic path because distinct input colors
can map to the same CPIXEL. Emit one CPIXEL for a solid tile or a raw tile
of CPIXELs otherwise. Both still go through zlib.

Only screen images with compact three-byte RGB or BGR from the first two
table rows can use runs or a palette. Check
[`hasArray()`](https://developer.android.com/reference/java/nio/ByteBuffer)
on the actual input view. A direct buffer may or may not expose its array.
Include the array offset, tile origin and full screen stride.

1. With array access, try runs across rows within one tile. Store length
   minus one in chunks of 255 with a final byte even for a zero remainder.
   One run gives a solid tile. For multiple runs, allow one byte per pixel
   plus the mode byte before zlib.
2. If runs exceed that budget, try a palette of two to four colors. Retain
   indices until the final width is known. Use one bit for two colors and
   two bits for three or four. Pack from the high bit and pad each row to a
   byte boundary.
3. Fall back to a raw tile on a fifth color or when the palette and padded
   rows cannot beat raw size. This bounds the search without compressing
   several versions of the tile.

[RFB ZRLE](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.6) uses one
ordered zlib stream per connection. The viewer creates it lazily with
`BEST_SPEED`. [Commit](delivery.md#commit-or-restore) immediately before
feeding the first tile to the compressor. Keep the stream across rectangles,
Raw updates, format changes and capture runs. Sharing or resetting it can
break the next decode. [ZrleTest](../src/test/kotlin/io/screenstream/capture/vnc/encoding/ZrleTest.kt)
checks two viewers across two runs in
`viewersKeepIndependentStreamsAcrossRectanglesRawUpdatesAndCaptureRuns`.

## Flush and seal output

[UpdateOutput](../src/main/kotlin/io/screenstream/capture/vnc/internal/UpdateOutput.kt)
uses `NO_FLUSH` between tiles. Drain each input before reusing tile scratch.
At each rectangle boundary, use `SYNC_FLUSH` with at least seven bytes free.
If the block fills, repeat with the same minimum until space remains. This
avoids repeating the [zlib flush marker](https://www.zlib.net/manual.html).
Patch the reserved length with the actual compressed byte count, including
flush bytes and excluding unused block tails.

[OutputBlockPool](../src/main/kotlin/io/screenstream/capture/vnc/internal/OutputBlockPool.kt)
supplies 64 KiB blocks for Raw and ZRLE. Below API 35, deflate into heap arrays
and advance the position by the returned count. From API 35,
[`Deflater.deflate(ByteBuffer, int)`](https://developer.android.com/reference/java/util/zip/Deflater)
writes to direct blocks and advances their positions.

Read `byteCount` before sealing flips the blocks. Skip empty blocks and use
read-only views of full blocks. Slice a partial block first to bound its
capacity. Otherwise clearing the view could expose stale bytes. The views
[share storage](delivery.md#output-ownership). Raw and DesktopSize commit
only when `beginWrite()` returns `WriteResult.Ready`.

## Handle failures

During reservation, `ViewerSession.prepare` catches only `OutOfMemoryError`.
During encoding and sealing it catches both `OutOfMemoryError` and `Exception`.
A handled failure closes only the affected open viewer with `EncodingFailed`.
After a failed encode or seal, release any retained image and output blocks.
Other throwables can escape the worker without this cleanup.

Cancellation during preparation restores uncommitted demand and selected
pixels on an open viewer. See [commit and restoration](delivery.md#commit-or-restore)
for cancellation after a claim and [Account for work](delivery.md#account-for-work)
for which attempts count.

## Verify a change

Use the [local checks](testing.md#run-local-tests) to run
`wireCountAcceptsU16MaximumThenFallsBackToDemandOrClosesOnlyThisViewer` in
[RectangleLimitTest](../src/test/kotlin/io/screenstream/capture/vnc/region/RectangleLimitTest.kt).
The test holds a write while queuing requests in a checkerboard pattern
on a 512 × 256 standby image.

1. Request 65,535 isolated pixels. Expect 65,535 Raw rectangles covering
   exactly those pixels.
2. Switch to ZRLE. Request 65,536 isolated pixels and add an incremental
   request for the whole framebuffer. The wider retry must cover the whole
   image. Closing this viewer would lose a valid request.
3. Repeat without the whole-frame request. Both plans overflow. Expect
   `EncodingFailed` for this viewer only. The other viewer still decodes
   ZRLE. Standby overflow leaves `encodingFailureCount` at zero.

`screenOverflowCountsOneFailureWithoutChangingSuccessfulUpdateMeans`
checks that screen overflow counts one failure and preserves both means.
These cases exercise rectangle overflow. They do not inject allocation
failures or other throwables.
