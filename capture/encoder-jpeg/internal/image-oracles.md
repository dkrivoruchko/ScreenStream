# Check decoded JPEGs

[Maintainer guide](README.md) · [Device tests](testing.md#run-device-tests) · [Projection consent, privacy and cleanup](testing.md#projection-prerequisites-and-cleanup)

| Input | Detects | Misses |
| --- | --- | --- |
| [Tiles through JNI](#native-compression) | Wrong colors, orientation or dimensions in native output | Framework behavior and real scene changes |
| [Gray noise through JNI](#native-compression) | Lost data near the end of a multi-segment JPEG | Projection and capture geometry |
| [Injected tiles](#framework-compression) | Framework compression errors during projection | Whether the screen content is current |
| [Changing screen markers](#real-screen-content) | Stale images, wrong mapping or metadata after updates | Which backend handled an `Auto` frame on API 30 or later |

Judge the decoded pixels. Matching bytes across backends, file size and
size changes with quality cannot establish correctness.

## Tile pattern

[DeviceJpegFixture](../src/androidTest/kotlin/io/screenstream/capture/jpeg/DeviceJpegFixture.kt)
builds a top-down, opaque 64 × 48 RGBA image. At quality 80, check these
16 × 16 tiles in row order. The values are RGB.

```text
#E02020  #B34D26  #20B0C0  #20C040
#C020C0  #404040  #808080  #D0D0D0
#2040E0  #7030B0  #26994D  #E0C020
```

1. Require nonempty bytes that decode as `image/jpeg` at 64 × 48 with
   alpha 255 at every pixel.
2. Sample local coordinates 4 through 11 inclusive on each axis. For each
   channel, require mean absolute error at most 24 across each tile interior
   and 36 in each interior row. A whole-image average can hide a bad row.
3. For each gray tile, require at most 8 between the highest and lowest
   channel means. The average of the three means must increase by at least
   32 from one gray tile to the next.

## Native compression

Check which methods in [NativeJpegCompressorTest](../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressorTest.kt)
ran on the selected API level.

Through API 29, `libraryLoadsWithoutPlatformCompressor` calls
`System.loadLibrary` directly before requiring a null compressor. A null
result alone could hide a load failure. This test performs no encode.

On API 30 and later, both tests require a compressor from the production
loader. `nativeCompressorEncodesTilePattern` checks the [tiles](#tile-pattern)
after a registered JNI call. For [segment transfer](native-abi.md#freeze-and-copy-segments),
follow `nativeCompressorTransfersMultipleSegments`.

1. Encode 512 × 512 opaque gray noise at quality 80 with seed 12345.
   Require more than 65,536 JPEG bytes and a final `FF D9` marker.
2. Remove the last byte from a copy to test only the marker check.
   Decode the original as `image/jpeg` at 512 × 512. A decoder can accept
   truncated input, so also compare the last row with the noise. Require
   mean absolute error at most 36 per channel.
3. Encode and check the tiles again with the same compressor. This exercises
   the reused sink with fresh output.

## Framework compression

[FrameworkOnlyTest](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/FrameworkOnlyTest.kt)
runs `frameworkCompressorEncodesTilePattern` under `framework-only`. It needs
[real projection consent](testing.md#projection-prerequisites-and-cleanup).
On an active submission the wrapper replaces the captured pixels with tiles
before returning the loan to the encoder.

Inspect the `tile-pattern` JPEG and metadata. Check the stretch request,
output dimensions, quality and [tile values](#tile-pattern). This history
skips scene matching, so it has no `frame-await` verdict or first checkpoint
wait snapshot.

## Real screen content

These histories use `Auto` with real projection. Record the method, history
and run ID together. Through API 29 a successful encode implies framework
compression. From API 30, `Auto` alone cannot identify which backend
produced a frame.

| History | Test method | What to check |
| --- | --- | --- |
| `live-full-downscale-full` | [liveScaleRoundTripPreservesMapping](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ScreenCaptureProjectionSizingTest.kt) | Mapping at scales 1.0 → 0.5 → 1.0. Only this history decodes bounds in every callback, including transitions, to check `image/jpeg` and the frame’s own `finalImageSize` before queueing. |
| `invalid-crop-recovery` | [invalidCropSuspendsAndRecoveryProducesFreshContent](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ScreenCaptureProjectionReconfigurationTest.kt) | Suspension with `InvalidRequest` and the last applied metadata. A valid update must restore fresh content. |
| `quality-only-reconfiguration` | [qualityOnlyUpdatesPreserveGeometryAndDeliverRequestedQualityMetadata](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ScreenCaptureProjectionReconfigurationTest.kt) | Quality 80 → 65 → 80 with unchanged active output and fresh scenes. |

Both reconfiguration histories stretch to a fixed target, half the display
width and height rounded up. In the crop history, compare `valid-before`,
`invalid-crop` and `recovered`. Then `cropped` removes one quarter of the
display width from the left and one third of its height from the bottom,
rounding down. Check the exact applied rectangle, remaining colors and
markers in `cropped` and `full-restored`.

### Establish freshness

The [test host](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionTestHost.kt)
derives marker colors from the run seed and scene epoch. The
[fixture](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionCaptureFixture.kt)
allows seven checkpoint epochs per history so the markers stay distinct
from the initial scene and earlier checkpoints.

1. Qualify a display screenshot against the measured scene. Drawing can
   precede presentation. Derive the expected output and wait for matching
   `Active` metadata.
2. Allow a separate, cooperative 15-second wait for a JPEG. Match the run
   ID and require a higher local callback `sequence` than at the previous
   matched checkpoint. Check the metadata and current scene markers. Allow
   transitional frames without a fixed warmup count.
3. If the scene changes, qualify it again within the remaining budget.
   Reject a changed display. Rebuild the expectation and clear the retained
   match if the qualified scene changed. Keep a verdict only if the scene
   stays current throughout inspection.

Callbacks can start before the wait. Each callback, including `FrameworkOnly`,
copies the JPEG and records metadata before returning. Require `readGrantTimeNs`
between the elapsed-realtime samples just before session creation and at
callback entry, inclusive. Replays and re-encodes can repeat that time.
The four-slot channel drops the oldest copy when full.

### Judge the pixels

[ProjectionImageOracle](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionImageOracle.kt)
uses measured geometry and public parameters. It handles full or half
selection, crop, scale or stretch, zero rotation, no mirror and color output.
Match parameters, display dimensions and density, applied source rectangle,
final size and JPEG quality.

1. Require a screenshot at the measured display size. For the JPEG, clip
   patches to the source rectangle and map them to output coordinates.
   Round left and top up, right and bottom down.
2. Exclude four pixels at each edge. An interior smaller than 8 × 8 fails
   screenshot qualification. Skip such patches in the JPEG.
3. Before waiting for a JPEG, require at least four base patches and four
   epoch markers together spanning at least two rows and two columns.
   Reuse these interiors until the scene needs requalification.
4. Decode the JPEG as `image/jpeg` at the expected size. Reject the bitmap
   if `hasAlpha()` returns true. Require opaque samples in both images.

| Limit | Display screenshot | Decoded JPEG |
| --- | --- | --- |
| Maximum mean absolute error per channel across a patch | 2 | 24 |
| Maximum mean absolute error per channel in any patch row | 6 | 36 |
| Maximum spread of channel means in a neutral patch | 8 | 8 |
| Minimum increase in mean level between consecutive retained neutral base patches in expected order | Unchecked | 32 |

## Diagnose a checkpoint

Match history, run ID, stage and sequence in the [exported results](testing.md#inspect-results).
[ProjectionEvidence](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionEvidence.kt)
writes to `cache/engine-projection-evidence/<run-id>/` under the target context
and exports run-prefixed copies through `ResultsReporter`. In `environment`,
`backendMode` records the request, `ABIs` lists device capabilities and
`process64Bit` records process bitness. [Verify the loaded ABI separately](testing.md#native-artifact-evidence).

Start with `history-outcome` and `<stage>-stage` for reached and unreached
work, failures and cleanup. For `Auto`, compare `<stage>-input` with the
`native` PNG and `native-oracle` verdict. Here `native` means the display
screenshot. After requalification use `<stage>-requalified-<sequence>-native`,
its `-oracle` record and `<stage>-input-<sequence>`.

Compare `<stage>-frame-await` with the `matched` JPEG and metadata, then
check `<stage>-verdict` if present. The `first-matched` image is historical.
The `latest` image may lack matching metadata.

| Observation | Interpretation |
| --- | --- |
| `waitTimedOut=null` or a recorded `failure` | Inspect the exception and stage record. Check the source, host and session before judging pixels. |
| Timeout with `verdict=null` | Structural failure. No match remains. Requalification can clear a prior match. |
| Timeout with a passing verdict, changed scene or lost applied state | Structural failure. Stop dependent work. |
| Timeout with a retained failing match, current scene and healthy applied state | Image failure. Independent checkpoints can continue, but the history fails. |
| Image passes and cleanup fails | Report the cleanup failure separately. The history still fails. |

For example, compare `default-quality`, `lower-quality` and `default-restored`.
Each accepted quality update must immediately preserve the active output.
Expect fresh markers at 80, 65 and 80 respectively. At `lower-quality`, a
JPEG tagged 65 with old markers can be transitional. If that failing match
remains at timeout in the same qualified scene with a healthy session,
the image check fails. Each checkpoint draws a new scene, so this history
cannot prove that the encoder re-encoded retained pixels. To verify
re-encoding without another read, see
`frameworkReencodesCopiedPixelsWithOriginalMetadataAfterBufferReuse` in
[JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt).

In `first-frame-receipt`, `nativeQualifiedNanos` marks initial screenshot
qualification. Compare encoded, failed, stale, published and delivered counts
and callback failures in `jpegStatsAtWaitOutcome` and `jpegStatsAfterConsumer`.
Only after normal consumer completion require `deliveredFrameCount`,
`callbackCount` and `successfulSendCount` to agree with zero callback failures.
A successful send counts a queued copy. It may never be inspected. Engine
`statsAtWaitOutcome` can lag. `statsAfterStop` follows a normal `awaitStopped()`
return.

For optional SurfaceFlinger diagnostics, append
`-Pandroid.testInstrumentationRunnerArguments.engine.captureGeometryDiagnostics=true`
to the [projection command](testing.md#projection-prerequisites-and-cleanup).
The fixture requests snapshots once per `Auto` history after the first
qualified image failure. Each stdout capture is capped at 1 MiB. Exit status
and stderr are unavailable. The dumps and JPEG are separate observations.
Missing, truncated or denied output is inconclusive. Report diagnostic errors.
The image verdict cannot prove physical target reuse, graphics resource
release or performance.
