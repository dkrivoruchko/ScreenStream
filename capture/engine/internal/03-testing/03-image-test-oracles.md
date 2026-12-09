# Image test oracles

These procedures verify the image path described by public [Architecture](../../docs/architecture.md#capture-and-rgba-readback) and [Usage](../../docs/usage.md#change-capture-parameters). The internal [image pipeline](../02-capture/03-image-pipeline.md) owns the production geometry and color rules. This page owns reproducible test inputs, independent expected pixels, numeric bounds, and the limits of that evidence.

Use [Testing](01-testing.md#instrumentation) for execution and result inspection, [IMG-01](02-verification-contracts.md#img-01) for the raw-image obligation, and [IMG-02](02-verification-contracts.md#img-02) for the same-Target sampling obligation. Procedures and source do not establish a passing device run.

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

Arbitrary acquired-buffer transforms and real API 32+ `MediaProjection` scaling into a smaller Surface require separate evidence. Verify physical projection scaling with asymmetric orientation landmarks and distinguish new Target creation from reuse. Include a source shrink that changes aspect ratio and would fit within the old Target. Verify that Capture replaces the Target, then check the new configuration’s asymmetric landmarks and metadata after producer convergence.

For [IMG-02](02-verification-contracts.md#img-02), `GLRendererRawPixelTest.sameTargetApplyRestoresWholeSourceSampling` posts the `5 x 3` fixture to one Target and renders `8 x 8` Stretch output for a whole-source read, a crop `(1,1,1,1)` read, and a restored whole-source read. Each later plan is applied through the limit preflight and `applyAfterPreflight`. Each read posts and awaits a fresh frame, and the acquired timestamps must strictly increase. Each read passes the identity-grid premise check before its pixel comparison. Both whole-source reads are compared with a fresh whole-source reference and the restricted read with its restricted-source reference. Whole-source landmarks at `(0,3)` and `(3,7)` fail on a stale clamp along either axis. Source inspection of `applyAfterPreflight` and `refreshImageParameters` supplements this pixel history by showing that the sampling bounds are refreshed.
