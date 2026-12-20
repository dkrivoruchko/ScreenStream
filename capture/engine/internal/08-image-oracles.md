# Check captured images

[Internal guide](README.md)

An image oracle computes the expected result independently of the [production image pipeline](06-image-pipeline.md). Choose the one that can expose the problem.

1. The [raw RGBA fixture](#raw-rgba-fixture) posts a known image to the renderer. It can catch a single pixel outside tolerance, including at a crop boundary.
2. [Real projection](#real-projection-rgba) checks Android composition, live changes and freshness. It compares guarded areas inside the image and verifies the output information carried by the frame. If a check fails, [match the verdict to the exported image](#diagnose-a-failed-checkpoint).

See [how to run the tests](07-testing.md#run-the-tests) and check the [device requirements](07-testing.md#device-requirements) before using real projection.

## Raw RGBA fixture

[GlesRendererRawPixelTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/GlesRendererRawPixelTest.kt) drives [CanvasRendererFixture](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/CanvasRendererFixture.kt) through a real frame listener, external OES texture, GLES draw and readback. The fixture posts a density-free bitmap at the target's exact size with filtering, antialiasing and dithering disabled. Its base image is this opaque 5×3 grid, shown top down.

```text
#FF0000 #B34D26 #000000 #00FFFF #00FF00
#FF00FF #404040 #808080 #C0C0C0 #FFFFFF
#0000FF #7030B0 #26994D #008080 #FFFF00
```

The modeled API level controls which plan the test selects. The actual device determines rendering behavior and shader precision.

| Input | What to check |
| --- | --- |
| Full 5×3 | Odd-width halves, crop `(1,0,1,1)`, every rotation and mirror combination, scaling, Stretch, AspectFit and fractional grayscale. |
| Full 10×6 | Selection, cropping, Stretch before API 32 and reductions that require a full-resolution target. |
| Downscaled | On modeled API 32, check rotated and mirrored scaling, aligned right-half crop, fit and stretch. |
| Provisional | On modeled API 34 with unconfirmed dimensions, check that the neutral 1×1 output stays red despite the requested crop and grayscale. |

**Full resolution.** On the 5×3 grid the left half covers columns 0–1 and the right covers 2–4. Magnification and a single retained pixel expose bleed across cuts. Interior anchors catch compressed sampling coordinates. For 10×6, repeat each texel in a 2×2 block. With the same crop at half scale, the red value at (0,2) rounds from 90.5 to 91.

**Downscaled input.** The fixture supplies a 10×6 logical source already reduced to 5×3. This isolates renderer sampling from Android projection scaling.

**Provisional input.** Expand the grid with a red center. Rotation and mirror preserve that center, so check the neutral settings separately in [SessionPlanResolutionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionPlanResolutionTest.kt). This render cannot establish session admission.

### Compare every pixel

First compare the resolved target mode, target dimensions, Canvas extent and final size with the literal expectations in the test. A device can supply a different texture transform for each image. [assertIdentityGrid](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/RawPixelCase.kt) checks the [transform acquired with that image](https://developer.android.com/reference/android/graphics/SurfaceTexture). For each normalized texel center `(u,v)`, applying the matrix to `(u,1-v)` must return `(u,v)` within `1e-3` texel per axis. If this premise fails, report the matrix separately from any pixel mismatch.

[RawPixelOracle](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/RawPixelOracle.kt) computes the reference pixels on the CPU.

1. Resolve selection, crop and output size. Undo mirror and rotation at each output pixel center. For each normalized source coordinate `a`, use `q = a × targetExtent − 0.5`.
2. Require integral mapped edges. Clamp the neighbors at `floor(q)` and `floor(q) + 1` to retained texels to prevent bleed across a cut. Keep the original fractional weights to preserve interior sampling.
3. Interpolate bilinearly with exact ratios. Round RGB half up once, then for grayscale use `(77R + 150G + 29B + 128) >> 8`.

Check the literal anchor colors against the reference and readback. For every pixel, allow an absolute error per RGB channel of at most 2 for `highp` or 6 for `mediump`. Require exact grayscale channel equality and alpha 255 throughout.

The packed, top-down RGBA image must occupy a writable direct buffer with position zero and both capacity and limit equal to the byte count. The 8×8 Stretch case checks that readback leaves guard bytes on both sides of the slice unchanged.

A separate translucent black Canvas fill (alpha 64, `SRC`) must yield exact opaque black. If the input reaches the shader opaque, alpha passthrough would also pass.

### Interpret precision evidence

Record `naturalFragmentPrecision` per case and device. Setup failure can leave it unknown. The fixture logs `selected/attempted` before posting and `exercised` after readback. Even the second entry precedes the pixel verdict. Leave the other branch unverified. If high precision is unavailable, mark it inapplicable on that device.

[GLSL ES precision qualifiers](https://registry.khronos.org/OpenGL/specs/es/2.0/GLSL_ES_Specification_1.00.pdf) specify minima. Forcing `mediump` cannot prove minimum-precision behavior. Qualify phone-sized sampling separately with large-image landmarks and binary64 reference coordinates. Arbitrary transforms and unknown or non-sRGB inputs also need separate evidence.

### Same target

Changing the crop or color mode can leave the output dimensions unchanged. To expose stale settings, `sameTargetApplyRestoresWholeSourceSampling` keeps one 5×3 target and 8×8 Stretch output. It changes the center texel on each post so reusing a previous image also fails.

<details>
<summary>Which test images expose stale sampling or a reused shape?</summary>

The whole-source posts use red and blue centers. The crop removes one pixel per side and uses a green center in color, then a yellow center in grayscale. A second grayscale read uses a magenta center without reapplying the plan. The fixture checks limits before each change. The test compares each post with its own CPU reference. Whole-source anchors at (0,3) and (3,7) expose stale clamps on either axis.

Separate guarded reads switch between 2×1 and 1×2 output and back, checking shape changes at the same byte count.

</details>

Inspect [GlesRenderer](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt) separately. Configure the sampler once per program, upload plan uniforms on the first eligible draw after each refresh and upload the acquired matrix on every draw.

## Real-projection RGBA

[ProjectionSceneView](../src/androidTest/kotlin/io/screenstream/capture/ProjectionSceneView.kt) draws three rows of four tiles inside insets and 5% margins. Each tile carries a base patch and a marker keyed by tile, run seed and checkpoint. Limit runs to seven checkpoints for distinct markers. A new submission can contain old pixels, so each checkpoint checks both the sequence number and the marker.

### Check a projected frame

1. Redraw with a new marker after any update. Qualify the measured scene with a native screenshot at display resolution. The scene must still match after sampling.
2. [ProjectionImageOracle](../src/androidTest/kotlin/io/screenstream/capture/ProjectionImageOracle.kt) expects color without requested rotation or mirror. Select the full display or right half starting at `width / 2`, then crop. Round scaled or aspect-fitted dimensions half up with a one-pixel minimum. Stretch uses exact bounds.
3. Require `Active` with the requested parameters, measured `captureGeometry` including density, expected `appliedSourceRect` and `finalImageSize`.
4. Check a submission newer than the last one inspected at the previous checkpoint. It must carry matching output information and pass the pixel checks. Recheck scene and active output. `isCapturedContentVisible` must be null below API 34.

Android composition and scaling can mix colors at patch boundaries. Exclude four pixels on each side and require an interior of at least 8×8 pixels for every sampled patch. The limits below apply to mean absolute error in each RGB channel.

| Sample | Patch limit | Worst row |
| --- | ---: | ---: |
| Native screenshot | 2 | 6 |
| Submitted RGBA | 24 | 36 |

The native screenshot must pass for **every patch**. For submitted RGBA, clip patches to the source and round their mapped edges inward before applying the guard. At least four base patches and four markers must remain. Together they must span at least two tile rows and two tile columns.

Samples must be opaque. On neutral patches the channel means may differ by at most 8. The submitted frame must contain exactly `width × height × 4` top-down RGBA bytes with alpha 255 everywhere. Mean brightness must increase by at least 32 between adjacent retained neutral base levels.

### Live changes

Choose the suite by the change you need to verify. Each image checkpoint requires a fresh frame.

1. [Output size](../src/androidTest/kotlin/io/screenstream/capture/ProjectionOutputSizeTest.kt) checks two scenes each at default half scale and explicit half-size Stretch. One round trip runs from full scale to half and back. Another starts and ends at half scale, shrinking to a quarter and growing through three-eighths and three-quarters. The target-size round trip starts and ends at full scale and covers AspectFit within half width and full height, Stretch to one-third width and quarter height, and half-size Stretch. When constructing explicit `TargetSize` bounds, the test rounds halves up and thirds and quarters down. `ScaleFactor` output always rounds half up.
2. [Region and crop](../src/androidTest/kotlin/io/screenstream/capture/ProjectionRegionAndCropTest.kt) checks right-half and asymmetric crop changes at fixed output size and half scale, including restoration. An invalid left crop of `Int.MAX_VALUE` must suspend with that request, `InvalidRequest` and the previous `lastOutputInfo`. A valid update must pass another checkpoint.
3. The [display change suite](../src/androidTest/kotlin/io/screenstream/capture/ProjectionDisplayChangeTest.kt) checks a quarter turn and return at full and default scale. At default scale it also shrinks the display within its original extent to a different aspect ratio and restores it. Each checkpoint verifies the new geometry and pixels. [Configuration](02-configuration.md) takes dimensions from captured-content resize on API 34+ and from metrics on older releases. Metrics supply density throughout.
4. Both [system stop tests](07-testing.md#system-stop) require a whole-display checkpoint before the action.

These tests leave edge mixing, physical target reuse, the first resize callback and display-release ordering relative to projection stop unverified.

### App window

On API 34+, [ProjectionAppWindowTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionAppWindowTest.kt) translates the selected scene into task coordinates. Capture dimensions must match measured window bounds. Require `isCapturedContentVisible` to change from true to false under the covering task, then back to true with a newer matching frame.

[CoveringTaskOracle](../src/androidTest/kotlin/io/screenstream/capture/CoveringTaskOracle.kt) checks every active recording from just before cover through the restored sequence, including replaced frames. Reject changed output size or a covering match. To confirm the check can detect the cover, first require a synthetic frame made from its base patches to trigger detection. Verify that the actual cover has the same base patches.

Compare overlapping base patches with at least 4×4 pixels left after four-pixel guards. The two colors must differ by more than 48 in some channel. At least one pair of channels must also reverse order with a gap above 48 in each color. A match requires all nine points of a 3×3 grid within 24 of the cover in every RGB channel. Leakage elsewhere can escape detection.

### Diagnose a failed checkpoint

[ProjectionCaptureFixture](../src/androidTest/kotlin/io/screenstream/capture/ProjectionCaptureFixture.kt) bounds individual waits at 15 seconds. A timeout alone cannot tell you whether the pixels failed.

1. Find the matching run and checkpoint in the [test results](07-testing.md#inspect-results). For an RGBA failure, look for the checkpoint’s `-image-failure` record. A frame may be unavailable and the export itself can fail.
2. Check `artifactInspected`. If false, any exported frame is a fallback from the latest recording. If true, confirm that `artifactSequence` matches `inspectedSequence` to identify the inspected copy.
3. Check `oracleReturned`. Only attribute a verdict to the inspected copy when this flag is true and the sequences match. Read `verdict` to see whether the pixels passed.

Only tests using requested shutdown may continue after `CheckpointTimeout`, and only with a retained failing RGBA verdict and matching active output. They still fail after cleanup. Other failures, including cancellation and failed health checks, end the scenario.
