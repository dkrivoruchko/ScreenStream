# Image test oracles

These procedures verify the image path described by public [Architecture](../../docs/architecture.md#capture-and-rgba-readback) and [Usage](../../docs/usage.md#change-capture-parameters). The internal [image pipeline](../02-capture/03-image-pipeline.md) owns the production geometry and color rules. This page owns reproducible test inputs, independent expected pixels, numeric bounds, and the limits of that evidence.

Use [Testing](01-testing.md#instrumentation) for execution and result inspection, [IMG-01](02-verification-contracts.md#img-01) for the raw-image obligation, [IMG-02](02-verification-contracts.md#img-02) for the same-Target sampling obligation, and [IMG-03](02-verification-contracts.md#img-03) for real-projection RGBA. Procedures and source do not establish a passing device run.

## Raw RGBA fixture

Generate this top-down, opaque `5 x 3` RGBA fixture in test code; do not add it to production assets:

```text
#FF0000  #B34D26  #000000  #00FFFF  #00FF00
#FF00FF  #404040  #808080  #C0C0C0  #FFFFFF
#0000FF  #7030B0  #26994D  #008080  #FFFF00
```

The source row and total byte ranges are exactly 20 and 60 bytes. [RawPixelOracle](../../src/androidTest/kotlin/io/screenstream/capture/internal/capture/RawPixelOracle.kt) stores literal top-down ARGB colors and independently calculates expected top-down RGBA bytes. Its `expandedTenBySixTarget` repeats every source pixel into a `2 x 2` block to form a `10 x 6` image; it introduces no interpolation.

[GLRendererRawPixelTest](../../src/androidTest/kotlin/io/screenstream/capture/internal/capture/GLRendererRawPixelTest.kt) uses [CanvasRendererFixture](../../src/androidTest/kotlin/io/screenstream/capture/internal/capture/CanvasRendererFixture.kt) to post the fixture through a real Canvas whose dimensions already equal the Target. The test checks the literal dimensions, the Canvas extent, the literal anchors, and every pixel. The fixture owns thread-affine graphics creation, listener/readback and exact retirement, and records the transform matrix and timestamp of the latch used for each read. For fixture images, the producer uses a density-free Bitmap and disables antialiasing, dithering, and bitmap filtering. The procedure must then drive the real listener, Target, OES texture, GLES renderer, and readback path. Comparing CPU plan values alone does not satisfy `IMG-01`.

Fixture retirement after caller interruption is verified under [TST-02](02-verification-contracts.md#tst-02); see [Android suite boundaries and selection](01-testing.md#android-suite-boundaries-and-selection).

### Required render cases

The 29 opaque-input raw-render cases consist of 27 Full cases, one producer-already-target Downscaled case, and one provisional-Full case.

The 19 base Full cases preserve LeftHalf columns 0–1, RightHalf columns 2–4, and crop `(1,0,1,1)` to `3 x 2`. They cover all four rotations with each mirror mode, including non-square 90-degree cases; `ScaleFactor(2.0)` to `10 x 6`; Stretch to `8 x 8`; AspectFit within `8 x 8` to `8 x 5`; and grayscale with fractional Stretch sampling.

Four Full regressions cover retained-neighbour boundaries: LeftHalf at scale 2, crop `(1,0,1,1)` at scale 2, that crop rotated 90 degrees and horizontally mirrored, and single retained pixel crop `(2,1,2,1)` at scale 2. Independent literal edge and interior anchors check both the CPU expectation and actual output. They distinguish excluded-neighbour bleed from vertex-endpoint compression; the single-pixel case exercises equal minimum and maximum bounds.

Four further Full cases use the expanded `10 x 6` fixture and exercise the conditions that keep resolution in Full mode:

- LeftHalf at scale 0.5 resolves to `3 x 3`.
- Crop `(1,0,1,1)` at scale 0.5 resolves to `4 x 3`. Its literal anchor `(91, 27, 197)` at `(0,2)` checks the CPU expectation and actual output; the red channel interpolates to exactly `181/2`.
- Stretch to a target size of `5 x 3` resolves to `5 x 3`.
- Scale 0.9 resolves to `9 x 5`, exercising the required aspect-multiple condition.

The Downscaled case models authoritative logical dimensions `10 x 6`, a producer already at the `5 x 3` Target, scale 0.5, rotation 90 degrees, and horizontal mirror, with output `3 x 5`. The provisional case uses a Full `10 x 6` Target and a separate neutral `1 x 1` output. Its resolver input models API 34 with dimensions not yet authoritative; it does not test Session admission or make requested parameters effective.

A separate non-opaque case, `nonOpaqueAcquiredInputProducesOpaqueOutput`, posts one solid `argb(0x40,0,0,0)` Canvas frame in `SRC` mode to the `5 x 3` Target, renders it at scale 1, and requires every output pixel to be exactly `(0,0,0,255)`. It reads no control image, so on a stack that delivers opaque input it passes without distinguishing alpha handling.

### Independent CPU oracle

The oracle implements selection, crop, inverse rotation/mirroring, output-size resolution, bilinear weights, retained-neighbour clamping, quantization, and grayscale independently of production helpers. It checks its resolved dimensions against literal case expectations. For each output pixel center it maps back to normalized Target coordinates `(a,b)` using the applied source rectangle `[L,R) x [T,B)` and orientation, then converts them to texel centers of the `Tw x Th` Target:

```text
qx = a * Tw - 0.5       qy = b * Th - 0.5
x0 = floor(qx)         y0 = floor(qy)
x1 = x0 + 1            y1 = y0 + 1
wx = qx - x0           wy = qy - y0
```

Independently clamp each neighbour index to the retained ranges. For Full, where the Target equals the logical source, these are `[L,R - 1]` and `[T,B - 1]`; for the Downscaled fixture, they are the whole Target, `[0,Tw - 1]` and `[0,Th - 1]`. Preserve the original weights `(1-wx)(1-wy)`, `wx(1-wy)`, `(1-wx)wy`, and `wxwy`; clamping indices does not recompute those weights.

Quantize each interpolated channel with `floor(clamp(value, 0, 255) + 0.5)`. The oracle evaluates the coordinates, weights, and interpolated value as exact integer ratios and rounds once per channel, so exact half ties round up. For grayscale, calculate integer `Y = (77R + 150G + 29B + 128) >> 8` from those quantized channels and write that value to R, G, and B. Expected alpha is exactly 255.

This oracle describes the known identity-grid fixtures, not an arbitrary acquired-buffer transform. Selection and scaling operate on the image Android supplies; they cannot undo resampling or other preprocessing already mixed into that image.

### Raw bounds and precision evidence

The fixture supplies a direct, writable carrier whose capacity equals the image byte count. The real Android procedure verifies resolved dimensions and mapping, top-down order, carrier position zero and exact limit after the read, every actual RGB value, alpha 255, and the literal anchors. The Stretch `8 x 8` case reads into an exact slice of a larger direct buffer and requires the guard bytes on both sides to stay unchanged, which checks the real native write boundary. Apply the tolerance corresponding to the naturally selected fragment precision:

| Raw oracle | High precision | Medium precision |
| --- | --- | --- |
| Nominal-sRGB, every RGB channel | Maximum absolute error `2` | Maximum absolute error `6` |
| Grayscale, every channel against integer Y | Maximum absolute error `2` | Maximum absolute error `6` |
| Producer-already-target Downscaled, every RGB channel | Maximum absolute error `2` | Maximum absolute error `6` |

Alpha must be exactly 255 for every pixel at either precision. Grayscale must also have exact `R == G == B`.

For each attempted case, retain its result and any `GLRendererRawPixel` precision record. After successful renderer setup, `CanvasRendererFixture` logs the naturally selected `highp` or `mediump` branch as `selected/attempted`. It logs `exercised` only after the read returns normally. The other branch stays `unexercised`. A setup failure can leave precision unobserved, and the `exercised` line precedes the pixel verdict.

If the device reports no high-precision fragment capability and naturally selects medium precision, record that path and mark the high-precision case `Not applicable` for that device. Forcing the mediump shader on high-precision hardware does not prove behavior at the GLSL ES mediump minimum. AndroidTest assembly supplies neither a selected-branch nor an exercised-branch result.

## Additional physical and inspection evidence

The bounds above apply to the listed fixtures. Unknown or non-sRGB inputs and arbitrary capture dimensions require separate color and geometry evidence. In particular, [GLSL ES 1.00 precision minima](https://registry.khronos.org/OpenGL/specs/es/2.0/GLSL_ES_Specification_1.00.pdf) leave an open device check for medium-precision sampling at phone-sized dimensions. Qualify that behavior with representative large-image landmarks on the device. For those landmarks, a binary64 CPU mapping supplies the expected coordinates.

Before comparing the pixels of each read, confirm that the posted Canvas dimensions equal the Target, then check the identity-grid premise. For each fixture texel center `(u,v)` in top-down normalized coordinates, apply the transform matrix from the same latch to `(u,1-v)`, the renderer's vertical conversion. The result must lie within `1e-3` texel of the corresponding producer texel center `(u,v)` on each axis. Report a premise failure separately from pixel failure, with the matrix.

Arbitrary acquired-buffer transforms require separate evidence. The [real-projection procedure](#real-projection-rgba) checks physical projection scaling with position-distinct tiles, including a source shrink that changes aspect ratio within the original extent and its restoration. It checks the published geometry and fresh RGBA at each step, but it does not distinguish new Target creation from reuse, so whether Capture replaced the Target remains unverified.

For [IMG-02](02-verification-contracts.md#img-02), `GLRendererRawPixelTest.sameTargetApplyRestoresWholeSourceSampling` posts the `5 x 3` fixture to one Target and renders `8 x 8` Stretch output for a whole-source read, a crop `(1,1,1,1)` read, and a restored whole-source read. Each later plan is applied through the limit preflight and `applyAfterPreflight`. Each read posts and awaits a fresh frame, and the acquired timestamps must strictly increase. Each read passes the identity-grid premise check before its pixel comparison. Both whole-source reads are compared with a fresh whole-source reference and the restricted read with its restricted-source reference. Whole-source landmarks at `(0,3)` and `(3,7)` fail on a stale clamp along either axis. Source inspection of `applyAfterPreflight` and `refreshImageParameters` supplements this pixel history by showing that the sampling bounds are refreshed.

## Real-projection RGBA

[IMG-03](02-verification-contracts.md#img-03) uses the classes in `io.screenstream.capture.device`. [ProjectionCaptureFixture](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionCaptureFixture.kt) runs each method as one history: it obtains fresh consent, creates a Session with the projection and a recording RGBA encoder on the public plugin API, and starts it. [ProjectionImageOracle](../../src/androidTest/kotlin/io/screenstream/capture/device/ProjectionImageOracle.kt) computes the expected geometry from public parameters and the measured scene, independently of Engine geometry code.

### Projection scene

A test Activity draws a dark `(24,24,24)` background. Inside its system-bar and cutout insets plus a 5% margin, it draws a panel of three rows and four columns of opaque tiles, with antialiasing and dithering disabled:

```text
#E02020  #B34D26  #20B0C0  #20C040
#C020C0  #404040  #808080  #D0D0D0
#2040E0  #7030B0  #26994D  #E0C020
```

Each tile holds two patches across its middle half width: a base patch from 1/8 to 3/8 of the tile height in the tile color, and an epoch marker from 5/8 to 7/8. The marker color comes from an eight-color palette and depends on the checkpoint, the tile, and a per-run seed, so a frame from an earlier checkpoint does not match. A history has at most seven checkpoints. The app-window scene task reverses the color order and inverts the seed, so it differs from the covering host Activity.

### Checkpoint procedure

Each checkpoint follows any parameter update and bounds each wait by 15 s:

1. Redraw the scene with the next epoch. Qualify it with a native UiAutomation screenshot of the measured display size: each patch interior, after a 4 px guard and at least `8 x 8` px, must match its color with a per-channel mean absolute error (MAE) of at most 2 and no row above 6. Sampled pixels must be opaque, and a neutral patch must keep its channel means within 8 of each other. The same scene must still be displayed afterward.
2. Compute the expected source rectangle: select `Full` or `RightHalf`, whose left edge is `width / 2`, then inset that rectangle by the crop. Compute each output dimension as `max(1, floor(side * factor + 0.5))` for `ScaleFactor`, or take the Stretch `TargetSize` exactly.
3. Wait for `Active` whose output information has the requested parameters, a `captureGeometry` equal to the measured width, height, and density, and the expected `appliedSourceRect` and `finalImageSize`.
4. Wait for a submitted frame newer than the last submission inspected at the previous checkpoint, with matching output information, that passes the RGBA oracle. The same scene must still be displayed, and the Session must still be `Active` with the same output information.

Except in the stop tests, an `AssertionError` from the frame wait, such as its timeout, is recorded instead of thrown when a failing RGBA verdict was retained. Later checkpoints can still run if the applied configuration still matches, and the method fails after cleanup. Any other checkpoint failure ends the history, including an `IllegalStateException` from a health check and cancellation.

### RGBA oracle

The frame must hold exactly `width * height * 4` bytes, and every alpha byte must be 255. Each patch is clipped to the applied source rectangle and mapped into output coordinates with its edges rounded inward. After a 4 px guard, an interior of at least `8 x 8` px is sampled. Each sampled interior must have a per-channel MAE of at most 24 and no row with a per-channel MAE above 36. A neutral patch must also keep its channel means within 8 of each other, and each retained neutral base level must have a mean at least 32 above the next darker retained level. Each frame needs at least four sampled base patches and four epoch markers, covering at least two tile rows and two tile columns, so a restricted or cropped source must still retain distributed content.

### History-specific checks

- Rotation requires a natural-portrait display whose test Activity reports `smallestScreenWidthDp < 600`. The fixture rotates the default display a quarter turn with UiAutomation, then back. Before the checkpoint, the controller display, rotation policy, and a redraw must all show the target geometry. The expected `captureGeometry` follows the rotated display. Cleanup restores the saved rotation policy and the original geometry.
- The source resize draws its scene edge to edge, so the scene view and window must cover the whole display. It derives an even shrink from the smaller of the physical and saved effective size on each axis: `4/9` of the width by `2/5` of the height, or else `2/5` by `4/9`, keeping orientation, changing aspect ratio, and at least 200 px per side. Before writing, it requires the measured display, rotation policy, and full-window scene to match the saved size, density, and policy. Using the measured insets and the oracle's clipping, rounding, and guard rules, it then predicts the shrunk scene: every native patch must keep an `8 x 8` interior, and the half-size output must keep the RGBA oracle's patch coverage. After `wm size` sets the shrink, and again after it restores the saved size, the reported physical size, override, density, rotation policy, and night mode must equal the expected state, and the display, window, and redrawn scene must show the new logical size before the default-scale checkpoint. That checkpoint expects `captureGeometry` at the new size.
- The invalid crop `CropInsetsPx(Int.MAX_VALUE, 0, 0, 0)` must publish `Suspended` with that request, `InvalidRequest`, and the previous output as `lastOutputInfo`. The valid update that follows must pass a checkpoint.
- App-window capture, on API 34+, expects `captureGeometry` width and height equal to the dimensions of the scene task's measured window bounds, and translates the scene into task coordinates. `isCapturedContentVisible` must become `true`. While the host Activity covers the task, it must become `false`. From just before the cover through the restored-task checks, every frame the recording encoder records, including frames replaced before a checkpoint could inspect them, must keep the selected output size and must not match the covering scene's guarded patches. An overlap is checked only where a covering and a selected base color differ by more than 48 in some channel and some channel pair is ordered oppositely in the two colors, with a gap of more than 48 in each. A frame fails if all nine sample points of such an overlap are within 24 of the covering color in every channel. Before the cover, a frame built from the covering reference's base patches must trigger this check. After the task returns, visibility must be `true` again and a newer frame must pass a checkpoint.

The tolerances absorb platform composition and scaling. The oracle checks guarded tile interiors, not edge sampling or every pixel; [IMG-01](02-verification-contracts.md#img-01) covers those for the raw fixture.
