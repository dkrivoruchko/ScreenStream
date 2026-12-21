# Check captured images

[Maintainer guide](README.md) · [Test the capture engine](testing.md)

Both oracles compute expected results independently of the
[production image pipeline](image-pipeline.md).

| Input | Detects | Misses |
| --- | --- | --- |
| [Known Canvas image](#raw-rgba-fixture) | A single RGBA pixel outside tolerance, including at a cut | Android projection scaling and target reuse decisions |
| [Real projection](#real-projection-rgba) | Wrong output information, stale markers and errors inside guarded patches | Mixing at cut edges, physical target reuse and shader precision |

## Raw RGBA fixture

Run [GlesRendererRawPixelTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/GlesRendererRawPixelTest.kt)
with the [instrumented test setup](testing.md#instrumented-tests).
The modeled API level drives `SessionPlanResolution`. The device determines
rendering behavior and [fragment precision](capture.md#required-capabilities).

[CanvasRendererFixture](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/CanvasRendererFixture.kt)
bypasses session coordination and `CaptureOwner`. It drives `EglOwner`
and `TargetOwner` through a real frame listener, external OES texture,
GLES draw and readback. Canvas draws a density-free bitmap at target size
without filtering, antialiasing or dithering. The opaque grid runs top down.

```text
#FF0000 #B34D26 #000000 #00FFFF #00FF00
#FF00FF #404040 #808080 #C0C0C0 #FFFFFF
#0000FF #7030B0 #26994D #008080 #FFFF00
```

| Raw input | Cases |
| --- | --- |
| Full 5 × 3 | Left columns 0–1, right columns 2–4, crop `(1,0,1,1)`, single-pixel magnification, all rotation and mirror combinations, scaling, Stretch, AspectFit and fractional grayscale |
| Full 10 × 6 | Repeat each texel in a 2 × 2 block. Check selection, crop, Stretch on modeled API 31 and reductions requiring full resolution. With crop `(1,0,1,1)` at half scale, red at `(0,2)` rounds from 90.5 to 91. |
| Downscaled | On modeled API 32 supply the 10 × 6 source already reduced to 5 × 3. Check rotated and mirrored scaling, aligned right-half crop, fit and stretch. |
| Provisional | On modeled API 34 with unconfirmed dimensions, expand the grid with a red center. Expect one red pixel despite the requested crop and grayscale. |

Rotation and mirroring preserve the center. Check neutral provisional
settings separately in [SessionPlanResolutionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionPlanResolutionTest.kt).

### Compare every pixel

1. Check target mode, minimum dimensions, Canvas extent and final size
   against the test literals. The [acquired transform](https://developer.android.com/reference/android/graphics/SurfaceTexture)
   can change per image. [assertIdentityGrid](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/RawPixelCase.kt)
   requires the matrix to map `(u,1-v)` back to `(u,v)` within `1e-3` texel
   per axis at every normalized texel center. Investigate a failed grid
   premise before interpreting pixel differences.
2. [RawPixelOracle](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/RawPixelOracle.kt)
   resolves selection, crop and output size on the CPU. Undo mirror and
   rotation at each [output pixel center](image-pipeline.md#inverse-mapping-and-sampling).
   For normalized source coordinate `a`, use `q = a × targetExtent − 0.5`.
3. Require integral mapped edges. The CPU clamps the neighbors `floor(q)`
   and `floor(q)+1` to retained texels and keeps the original fractional
   weights. The [shader clamps coordinates](image-pipeline.md#sampling-at-cut-edges).
   Interpolate bilinearly with exact ratios on the CPU. Round RGB half
   up once, then use `(77R + 150G + 29B + 128) >> 8` for grayscale.

Require a writable direct buffer at position zero with capacity and limit
equal to the packed, top-down RGBA byte count. Check every pixel before
anchor assertions. Allow absolute error per RGB channel up to 2 for
`highp` or 6 for `mediump`. Require equal grayscale channels and alpha 255.
The CPU must match literal anchors exactly. Device RGB keeps its tolerance.
If the pixel loop fails at an anchor, compare the CPU expectation with
that literal. Interior anchors can expose compressed coordinates.

The separate translucent black Canvas fill (alpha 64, `SRC`) requires
exact opaque black. If input reaches the shader opaque, alpha passthrough
could also pass.

### Interpret precision evidence

Record `naturalFragmentPrecision` per case and device. Setup failure can
leave it unknown. The fixture logs `selected/attempted` before posting
and `exercised` after readback. Both precede the pixel verdict. Leave the
other branch unverified. Mark unavailable high precision inapplicable
on that device.

[GLSL ES qualifiers](https://registry.khronos.org/OpenGL/specs/es/2.0/GLSL_ES_Specification_1.00.pdf)
specify minima. Forcing `mediump` cannot establish minimum-precision
behavior. These device tests leave phone-sized sampling, arbitrary
transforms and unknown or non-sRGB inputs unverified. For large images,
check landmarks separately against binary64 reference coordinates.

### Same target

`sameTargetApplyRestoresWholeSourceSampling` keeps a 5 × 3 target and
8 × 8 Stretch output. Each post changes the center and has its own CPU
reference. Check whole-source anchors `(0,3)` and `(3,7)` for stale clamps.

1. Start with a red center. Crop one pixel per side and use green.
2. Switch to grayscale with yellow. Post magenta without reapplying.
3. Restore the whole source in color with blue.

The fixture checks limits before each Apply. Guarded reads also switch
2 × 1 → 1 × 2 → 2 × 1 at equal byte counts. Both sequences and `stretch-8x8`
check 16 bytes of `0x5A` on each side of the loan.

Inspect [GlesRenderer](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt)
for [uniform upload frequency](capture.md#which-settings-survive-a-draw).
[GlesRendererReadbackTest](../src/test/kotlin/io/screenstream/capture/internal/capture/GlesRendererReadbackTest.kt)
models Display P3 deferring scalar plan uploads until the next supported image.

## Real-projection RGBA

Check [device isolation](testing.md#device-requirements),
[consent and coverage skips](testing.md#consent-and-scene-coverage) and
[restoration](testing.md#shutdown-and-restoration).
[ProjectionSceneView](../src/androidTest/kotlin/io/screenstream/capture/ProjectionSceneView.kt)
draws three rows of four tiles inside insets and 5% margins. Each tile has
a base patch and a marker keyed by tile, run seed and checkpoint. Keep
each history to at most seven image checkpoints for distinct markers.

### Check a projected frame

1. After a live settings update, wait for matching `Active` **before**
   redrawing with a new marker. An obsolete read could otherwise consume
   the only new image. Qualify the scene with a native screenshot at
   display resolution. Recheck scene stability after sampling.
2. [ProjectionImageOracle](../src/androidTest/kotlin/io/screenstream/capture/ProjectionImageOracle.kt)
   computes expected [geometry and sizing](../docs/settings.md#size-and-transform-the-image)
   from the measured scene. Current histories use color without requested
   rotation or mirroring. Select full width or the right half starting
   at `width / 2`, then crop. The oracle also supports `LeftHalf`.
3. Require `Active` with the requested parameters, measured `captureGeometry`
   including density, expected `appliedSourceRect` and `finalImageSize`.
4. Require a newer sequence than the last inspected at the prior checkpoint,
   matching output information and passing pixels including the current
   markers. Recheck the scene and active output. Below API 34 require
   null `isCapturedContentVisible`.

[RecordingProjectionSink](../src/androidTest/kotlin/io/screenstream/capture/sink/RecordingProjectionSink.kt)
reuses pixel storage. Ordinary checkpoints inspect matching copies of the
latest recording and can miss replaced frames.

Exclude four pixels per side to avoid patch boundaries. For RGBA, first
clip to the source and round mapped edges inward. Apply mean absolute
error (MAE) limits separately to each RGB channel.

| Limit | Native screenshot | Submitted RGBA |
| --- | --- | --- |
| Interior smaller than 8 × 8 after guards | Fail the sample | Skip the patch and check remaining coverage |
| Required coverage | Every patch | At least four bases and four markers, together spanning at least two tile rows and two columns |
| Patch MAE | 2 | 24 |
| Maximum row MAE | 6 | 36 |
| Alpha | 255 in sampled interiors | 255 at every pixel |
| Neutral patch channel means | Spread ≤ 8 | Spread ≤ 8 |

Require exactly `width × height × 4` packed, top-down RGBA bytes. Mean
brightness must rise by at least 32 between adjacent retained neutral
base levels in the submitted frame.

### Live changes

Each image checkpoint needs a fresh frame. For explicit bounds the tests
round halves up and thirds and quarters down. `ScaleFactor` and `AspectFit`
round half up with a one-pixel minimum. `Stretch` uses exact bounds.

| Test | Changes | Expected |
| --- | --- | --- |
| [Output size](../src/androidTest/kotlin/io/screenstream/capture/ProjectionOutputSizeTest.kt) | Two scenes each at default half scale and explicit half-size Stretch. Scale round trips 1 → ½ → 1 and ½ → ¼ → ⅜ → ¾ → ½. | Correct dimensions and fresh markers throughout. |
| Target-size round trip | Full scale → AspectFit within half width and full height → Stretch to one-third width and quarter height → half-size Stretch → full scale | Whole-display mapping after each change |
| [Region and crop](../src/androidTest/kotlin/io/screenstream/capture/ProjectionRegionAndCropTest.kt) | Right half and asymmetric crop at fixed size and half scale, then restoration | Remapped pixels even at unchanged output dimensions |
| [Invalid crop recovery](../src/androidTest/kotlin/io/screenstream/capture/ProjectionRegionAndCropTest.kt) | Set left crop to `Int.MAX_VALUE`, then restore valid half-display Stretch | [Suspend](configuration.md#suspension-and-recovery) with that request, `InvalidRequest` and prior `lastOutputInfo`. Pass the recovery checkpoint. |
| [Display changes](../src/androidTest/kotlin/io/screenstream/capture/ProjectionDisplayChangeTest.kt) | Quarter turn and back at full and default scales. Shrink to another aspect ratio and restore at default scale. | New [geometry](configuration.md#geometry-authority) and matching pixels |
| [System stop](testing.md#system-stop) | Cast or screen lock | Passing whole-display checkpoint before the action |

These checks leave the first resize callback and display release order
relative to projection stop unverified.

### App window

On API 34+, [ProjectionAppWindowTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionAppWindowTest.kt)
translates the selected scene to task coordinates. Match capture dimensions
to measured window bounds. At the selected-task checkpoint, require
`isCapturedContentVisible` to be true. Under cover, require false visibility
and output information matching the selected task. On restoration, require
true visibility and a newer frame matching the remeasured task.

[CoveringTaskOracle](../src/androidTest/kotlin/io/screenstream/capture/CoveringTaskOracle.kt)
first requires a synthetic frame from the covering base patches to trigger
detection. Verify that the actual cover has the same display and base
patches. Observe every active recording from before cover through the
restored sequence, including replacements. Retain the first frame that
differs from the original output dimensions or matches the cover, even
if restoration fails.

Compare overlapping base patches with at least 4 × 4 pixels left after
four-pixel guards. Require a difference above 48 in some RGB channel
and a pair of channels whose order reverses with a gap above 48 in both
colors. A covering match requires all nine points of a 3 × 3 grid within
24 of the cover in every RGB channel. Leakage elsewhere can escape detection.

### Diagnose a failed checkpoint

Match the run and stage in the [test results](testing.md#inspect-results).
[ProjectionCaptureFixture](../src/androidTest/kotlin/io/screenstream/capture/ProjectionCaptureFixture.kt)
allows 15 seconds per checkpoint wait.

| Record | Meaning |
| --- | --- |
| `-stage` | Stage status and failure. An update or redraw can fail before either image check. |
| `-native-failure` | Screenshot qualification did not finish successfully. Check `screenshotAcquired`, `oracleReturned` and `verdict` before blaming pixels. |
| `-image-failure` | Active-state or RGBA sampling failure. `artifactInspected=true` identifies the inspected copy. Otherwise any PNG shows the latest available recording as a fallback. |
| `-frame` | Exported frame metadata. For the same run and stage, compare `sequence` with `artifactSequence` in `-image-failure` when both exist. |

Read `verdict` only when `oracleReturned=true`. A passing verdict can
precede a timeout if the scene changes or the deadline expires. Errors
confined to `epoch-*` markers suggest stale pixels. Failed image export
can prevent either failure record. Check suppressed exceptions.

Only tests using requested shutdown may continue after `CheckpointTimeout`.
Require a retained failing RGBA verdict, matching `Active` and null
visibility below API 34. The test still fails after cleanup. Cancellation
and failed health checks end the scenario.

## Verify a change

In [GlesRendererRawPixelTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/GlesRendererRawPixelTest.kt),
trace `magnificationRepeatsRetainedEdgePixelsWithoutBleedingAcrossCuts`,
case `left-half-scale-2-retained-edge`.

1. Select the left two columns of the 5 × 3 grid. At 2× expect 4 × 6.
2. Output pixel `(3,0)` maps to source X = 1.75. The shader clamps X to
   1.5 in source pixels. The CPU clamps both horizontal neighbors to
   column 1. Expect RGB `(179,77,38)` exactly on the CPU and within the
   [device tolerance](#compare-every-pixel) on readback.
3. Without the clamp, a 25% contribution from the excluded black pixel
   would give about `(134,58,29)` by calculation. That exceeds both RGB
   tolerances. A projection check can miss this bleed behind its guard.
