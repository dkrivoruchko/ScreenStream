# Check decoded JPEGs

[Maintainer guide](README.md) · [Test selection and device precautions](05-testing.md#run-on-android)

Choose the input that can expose the defect. A tile pattern tests known colors
and orientation. Noise forces a transfer across segment boundaries. Changing
scene markers test whether a callback really carries current screen content.
JPEG bytes, file size, monotonic size changes with quality and agreement between
backends cannot establish pixel correctness.

## Tile pattern

[DeviceJpegFixture](../src/androidTest/kotlin/io/screenstream/capture/jpeg/DeviceJpegFixture.kt)
builds a top-down opaque RGBA byte array, 64 × 48 pixels at quality 80. Each tile
is 16 × 16 pixels. The rows use these RGB values.

```text
#E02020  #B34D26  #20B0C0  #20C040
#C020C0  #404040  #808080  #D0D0D0
#2040E0  #7030B0  #26994D  #E0C020
```

Require a nonempty JPEG decoded as `image/jpeg`, the expected dimensions and
alpha 255 at every pixel. In each tile sample local coordinates 4 through 11
inclusive on both axes. For each channel, mean absolute error must be at most
24 across the interior and 36 in each interior row. Local checks prevent a single
bad region from disappearing into a whole-image average.

For the three gray tiles, the largest and smallest channel means can differ by
at most 8. Successive average levels must increase by at least 32.

### Framework compression

[FrameworkOnlyTest](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/FrameworkOnlyTest.kt)
runs `frameworkCompressorEncodesTilePattern` under history `framework-only`.
It needs [real consent](05-testing.md#projection-prerequisites-and-cleanup).
The sink wrapper replaces the pixels of an active submission with the tile
pattern before handing the loan to the encoder. The `tile-pattern` stage checks
the copied JPEG, stretch request, output size and quality. Actual screen
freshness requires a separate history.

### Native compression

[NativeJpegCompressorTest](../src/androidTest/kotlin/io/screenstream/capture/jpeg/internal/encoding/NativeJpegCompressorTest.kt)
exercises the packaged library and uses SDK filters. Through API 29 the test
loads the library directly. From API 30 the production loader loads it.

1. Through API 29, `libraryLoadsWithoutPlatformCompressor` requires successful
   loading and a null compressor. It exercises no framework encode.
2. From API 30, `nativeCompressorEncodesTilePattern` requires an available
   compressor and checks the [tile verdict](#tile-pattern) after registered JNI.
3. From API 30, `nativeCompressorTransfersMultipleSegments` generates 512 × 512
   opaque gray noise with seed 12345. Require more than 65,536 JPEG bytes,
   a final `FF D9` marker, `image/jpeg` and the expected decoded dimensions.
   Test the marker check separately by removing the last byte from a copy.
   A decoder can accept a truncated stream. Compare each channel of the last row with the
   original noise, allowing mean absolute error up to 36. Then encode the tile
   pattern with the same compressor and check it again to exercise sink reuse.

## Real screen content

The following tests use `Auto` with real projection. Record the selected method
in the [projection package](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/)
alongside the history and run ID.

1. [Sizing](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ScreenCaptureProjectionSizingTest.kt)
   runs `liveScaleRoundTripPreservesMapping` under `live-full-downscale-full`.
   Check the mapping at scales 1.0 → 0.5 → 1.0. In every callback, including
   transitions, use a bounds-only decode to require `image/jpeg` and the frame’s
   own `finalImageSize` before sending the copy to the channel.
2. [Reconfiguration](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ScreenCaptureProjectionReconfigurationTest.kt)
   runs `invalidCropSuspendsAndRecoveryProducesFreshContent` under
   `invalid-crop-recovery`. After `valid-before`, require `invalid-crop` to suspend
   with `InvalidRequest` and the previous applied metadata. Check fresh content
   in `recovered`, then crop one quarter of the display width from the left and
   one third of its height from the bottom, rounding down to whole pixels.
   In `cropped` and `full-restored`, keep the stretch target fixed and check
   the exact applied rectangle, retained colors and fresh markers after convergence.
3. The same class runs
   `qualityOnlyUpdatesPreserveGeometryAndDeliverRequestedQualityMetadata`
   under `quality-only-reconfiguration`. Check quality 80 → 65 → 80 and an
   immediately unchanged active output across each accepted quality change.
   Each checkpoint draws a new scene. This history verifies quality metadata
   and fresh content. For re-encoding retained pixels without another read, see
   `frameworkReencodesCopiedPixelsWithOriginalMetadataAfterBufferReuse` in
   [JpegWorkerTest](../src/test/kotlin/io/screenstream/capture/jpeg/internal/JpegWorkerTest.kt).

### Establish freshness

The [test host](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionTestHost.kt)
draws a measured scene with markers derived from the run seed and scene epoch.
A draw can precede presentation. The [fixture](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionCaptureFixture.kt)
first qualifies a display screenshot and waits for matching active output.

In the callback, copy the JPEG and record metadata with a local callback ordinal.
Every projection callback, including `FrameworkOnly`, must have a
`readGrantTimeNs` between the elapsed-realtime samples just before session
creation and at callback entry, inclusive. Replays and re-encodes can repeat
the grant time. The channel can drop earlier copies. Use the local run ID for
correlation and require a higher callback ordinal (`sequence`) than at the
preceding matched checkpoint. Check the expected metadata and inspect the
actual scene markers for freshness.

The JPEG wait has a cooperative 15-second budget after the source and active
output qualify. If the scene changes, qualify again within the remaining budget,
reject an unexpected display change and rebuild the expectation. Clear the
current match for a changed scene. Retain a verdict only if the scene stays
current through inspection. Allow convergence within the budget without a fixed
number of warmup frames.

### Judge the pixels

[ProjectionImageOracle](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionImageOracle.kt)
derives expectations from measured geometry and public settings. It supports the
exercised selection and crop, scale factor or stretch, zero rotation, no mirror
and color output. Match parameters, display dimensions and density, applied source
rectangle, final size and quality. Require a JPEG decoded as `image/jpeg` at the
expected size without an alpha-bearing bitmap.

1. For the screenshot require the measured display dimensions. For the JPEG,
   clip patches to the source rectangle and map them to output coordinates,
   rounding left and top up and right and bottom down.
2. Guard all four edges by four pixels. An interior smaller than 8 × 8 fails
   source qualification. Exclude such patches from the JPEG comparison.
3. Before waiting for a JPEG, require at least four base and four epoch patches
   together spanning at least two rows and two columns. Insufficient coverage
   makes the output geometry unqualified. Reuse the guarded patches for each
   inspection and recompute them when requalifying a changed scene.
4. Require opaque samples. For each channel the maximum mean absolute errors
   across a patch and within any row are 2 and 6 for the screenshot, 24 and
   36 for the JPEG. Neutral channel means may differ by at most 8.
   Consecutive retained neutral base levels in expected order must differ by
   at least 32 in their means.

## Diagnose a checkpoint

[ProjectionEvidence](../src/androidTest/kotlin/io/screenstream/capture/jpeg/projection/ProjectionEvidence.kt)
writes to `cache/engine-projection-evidence/<run-id>/` under the target context
and exports run-prefixed copies through `ResultsReporter`. Match the run ID,
history, stage and ordinal across the host files.

In `environment`, `backendMode` records the request. `Auto` leaves the backend
of each frame unidentified. `ABIs` lists device capabilities and `process64Bit`
records process bitness. Establish the loaded ABI separately.

Use `first-frame-receipt` to compare JPEG counts for encoded, failed, stale,
published and delivered frames and callback failures. `jpegStatsAtWaitOutcome`
samples the first JPEG wait outcome and `jpegStatsAfterConsumer` follows consumer
completion. Only after normal consumer completion require `deliveredFrameCount`
to equal both `callbackCount` and `successfulSendCount`, with zero callback
failures. The separate engine snapshots are `statsAtWaitOutcome` and
`statsAfterStop`. The first can lag and the second follows a normal
`awaitStopped()` return.

For [`FrameworkOnlyTest`](#framework-compression), inspect the `tile-pattern`
JPEG and its metadata. It forces framework compression of injected pixels and
skips scene matching, so it has no `frame-await` verdict or wait snapshot.

For `Auto` checkpoints, follow the evidence for the measured scene.

1. Inspect `history-outcome` and the stage records for reached and unreached work.
   In `first-frame-receipt`, `nativeQualifiedNanos` records when the source
   screenshot qualified.
2. Compare `frame-await` with the `matched` JPEG and its metadata. The
   `first-matched` image is historical. The `latest` image can lack the required
   metadata. Check the `native` PNG (the source screenshot) and its
   `native-oracle` verdict separately.
3. A retained failing match at timeout with a current scene records an image
   failure. A healthy session can continue to later independent checkpoints but
   the history still fails. A timeout with a passing verdict, missing match or
   invalid source is structural and ends dependent work.

For optional SurfaceFlinger diagnostics, append
`-Pandroid.testInstrumentationRunnerArguments.engine.captureGeometryDiagnostics=true`
to the [Gradle command](05-testing.md#projection-prerequisites-and-cleanup).
The fixture requests snapshots once per `Auto` history after the first qualified
image failure. Each stdout capture is capped at 1 MiB. The dumps and JPEG
are separate observations. Missing, truncated or denied output is inconclusive.
Report diagnostic errors and cleanup failures.
The image verdict alone says nothing about physical target reuse, actual backend,
release of graphics resources or performance.
