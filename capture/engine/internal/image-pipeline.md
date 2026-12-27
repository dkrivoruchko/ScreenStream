# Map source pixels to the output image

[Maintainer guide](README.md) · [How capture works](../docs/architecture.md#from-projection-to-pixels)

If the output size is wrong, check the [applied rectangle and sizing policy](#geometry-and-output-size).
If the size is right but pixels are wrong, trace an [output pixel](#inverse-mapping-and-sampling)
back through the transforms. Keep three spaces separate.

| Space | Dimensions | Where to inspect |
| --- | --- | --- |
| Logical source | Unrotated width `W` and height `H` | `revision.outputInfo.captureGeometry` and `revision.outputInfo.appliedSourceRect` |
| Capture target | Whole projection at the requested minimum or a larger retained size | [CapturePlan](../src/main/kotlin/io/screenstream/capture/internal/capture/CapturePlan.kt) for the minimum and [TargetOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/TargetOwner.kt) for the selected extent |
| Final output | Tightly packed RGBA image of width `Ow` and height `Oh` | `revision.outputInfo.finalImageSize` and the plan's `rgbaLayout` |

For fixed geometry and parameters, changing the target preserves
[CaptureOutputInfo](../src/main/kotlin/io/screenstream/capture/CaptureOutputInfo.kt)
but can change upstream sampling. The [producer can override the default buffer size](https://developer.android.com/reference/android/graphics/SurfaceTexture#setDefaultBufferSize(int,%20int)).
The engine does not measure the actual buffer dimensions or allocation.

## Geometry and output size

[SessionPlanResolution](../src/main/kotlin/io/screenstream/capture/internal/session/SessionPlanResolution.kt)
applies the [requested transforms](../docs/settings.md#size-and-transform-the-image)
only with [authoritative dimensions](configuration.md#geometry-authority).
On API 34+, provisional setup uses the full provisional extent, neutral
transforms and a 1 × 1 color output. Sink preparation and `Active` must wait.

1. Select the full width or split at `floor(W/2)`. Halves require at least
   two columns. The right half gets any spare column.
2. Crop within the unrotated selection. Reject a leading inset that
   consumes an axis or a trailing inset that consumes the remainder.
   Subtract to avoid overflow. The rectangle includes its left and top
   edges `L,T` and excludes its right and bottom edges `R,B`. Its
   dimensions are `Sw = R-L` and `Sh = B-T`.
3. Rotate clockwise. At 90° and 270° swap the dimensions. Mirror in the
   rotated image, then use its dimensions `Rw × Rh` to resolve `Ow × Oh`.

### Resolving the sizing policy

For `ScaleFactor`, multiply each oriented dimension by the factor in
binary64 (`Double`) and round with `floor(product + 0.5)`. Require a
finite product and a rounded value in `0..Int.MAX_VALUE` before raising
zero to one.

For `TargetSize`, let `Aw × Ah` be the requested bounds. `Stretch` uses
both exactly. `AspectFit` fills the limiting axis without padding and
rounds the other to the nearest pixel, rounding ties up.

| Limiting axis | Output width | Output height |
| --- | --- | --- |
| Width if `Aw*Rh <= Ah*Rw` | `Aw` | `(Aw*Rh + Rw/2)/Rw` |
| Height otherwise | `(Ah*Rw + Rh/2)/Rh` | `Ah` |

Use `Long` products and integer division throughout the comparison and
rounding. Clamp the derived dimension between one and its bound.

Nonpositive source dimensions or density, empty selections and
unrepresentable output dimensions yield `InvalidRequest`.
[Rgba8888Layout](../src/main/kotlin/io/screenstream/capture/sink/Rgba8888Layout.kt)
requires both `4*Ow` and `4*Ow*Oh` to fit an `Int`. Overflow here yields
`ResourceExhausted`. Unexpected exceptions during provisional or definitive
plan construction yield `InternalFailure`. Graphics capacity and sink
preparation can still fail. See [SessionPlanResolutionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionPlanResolutionTest.kt).

## Target selection and reuse

A `Full` target uses the source dimensions. From API 32,
[Android scales uniformly and centers the projection](https://developer.android.com/media/grow/media-projection#surface).
A mismatched aspect ratio can therefore leave bars. Preserve the source
aspect ratio even for `Stretch` and let the renderer distort the output.

Consider `Downscaled` only on API 32+ with authoritative dimensions and
both `Ow < Rw` and `Oh < Rh`. Check the resolved output for every policy.
Even a large `AspectFit` bound can permit reduction.

### Minimum target size

Both source dimensions and all four applied edges must map to integer
target coordinates. Their greatest common divisor `g` gives the smallest
scale increment, `1/g`. Choose the smallest multiple `k/g` that lets the
oriented crop cover both output axes.

```text
g = gcd(W, H, L, T, R, B)
k = max(
    ceil(Ow / (Rw / g)),
    ceil(Oh / (Rh / g))
)
```

Compute each `ceil(n/d)` as `(n+d-1)/d` with `Long` integer arithmetic.
For `k < g`, use a minimum of `(W/g)*k × (H/g)*k`. Otherwise use `Full`.
An uncropped half of an odd-width source forces `g = 1`.

In [SessionTargetSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTargetSelectionTest.kt),
the right half of a 10 × 6 source starts at 5. Cropping one column from
the left realigns the cut at 6. Removing two bottom rows preserves that
alignment. For a 2 × 2 output, `g = 2` and `k = 1` give a 5 × 3 minimum.

### Checking the retained target

`CapturePlan.canReuseTarget` checks physical compatibility.
[CaptureOwner checks health](capture.md#target-replacement) separately.
Both modes require unchanged source dimensions and matching target mode.

| Retained target | Reuse conditions |
| --- | --- |
| `Full` | The common checks suffice. Every source edge already aligns. |
| `Downscaled` | Both retained dimensions meet the minimum and all four applied edges align at the **retained** extent. |

For `x` equal to `L` or `R`, require `(x * retainedWidth) % W == 0`.
For `y` equal to `T` or `B`, require `(y * retainedHeight) % H == 0`.
Multiply in `Long`.

Reuse keeps the source identity and avoids surface changes during shrink
and regrowth. A larger target can increase producer work. Configure the
display with the retained extent and current density. Measure performance
on the device.

## Inverse mapping and sampling

1. Start at output pixel `(i,j)`, counting from zero at the top left.
   Map its center into the oriented crop with `u = (i+0.5)*Rw/Ow` and
   `v = (j+0.5)*Rh/Oh`.
2. Undo horizontal mirroring with `u = Rw-u` or vertical mirroring with
   `v = Rh-v`. Leave both unchanged if mirroring is off.
3. Undo rotation using the unrotated crop dimensions.

| Clockwise rotation | Position within crop |
| --- | --- |
| 0° | `(u,v)` |
| 90° | `(v,Sh-u)` |
| 180° | `(Sw-u,Sh-v)` |
| 270° | `(Sw-v,u)` |

Add `(L,T)` and divide the coordinates by `W` and `H` respectively.
[GlesRenderer](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt)
subtracts normalized endpoints in `Double`, checks finite range and uploads
`Float` coefficients. The vertex shader maps the quad corners. Fragments
receive interpolated coordinates.

### Sampling at cut edges

To limit bleed during magnification, the fragment shader clamps at cut
edges using **logical source pixel centers**. Use `(L+0.5)/W` for a left
cut and `(R-0.5)/W` for a right cut. Keep 0 or 1 on uncut sides. Apply
the same rule vertically. Two cuts retaining one pixel give coincident
bounds.

For the 10 × 6 example with a 5 × 3 target, the left bound maps to
`(6+0.5)/10 × 5 = 3.25`. The first retained target texel center is 3.5.
For an aligned reduction with enough target pixels to cover the output,
the ideal sample spacing is at least one target pixel on each axis.
On each axis, the outermost sample centers therefore lie at least half
a target pixel inside the corresponding edges. Here the leftmost center
lands at `(6+0.5*4/2)/10 × 5 = 3.5`.

After clamping to `(x,y)`, the shader flips Y once to form `(x,1-y,0,1)`.
It then applies the texture matrix from the same acquired image to that
vector and takes one bilinear sample. Framebuffer row zero yields the
logical top row. Large reductions can alias.

**Cropping cannot guarantee privacy.** Precision, the acquired transform
and upstream filtering can mix pixels across cuts. [Compare every pixel](image-oracles.md#compare-every-pixel)
to check the clamp. [Live crop checks](image-oracles.md#live-changes)
sample patch interiors and can miss mixing at the cut.

## Color and precision

[External sampling](https://registry.khronos.org/OpenGL/extensions/OES/OES_EGL_image_external.txt)
retains the source color space and transfer encoding. The renderer
assumes nominal SDR sRGB. Clamp each sampled RGB channel to `[0,1]` and
quantize with `floor(255*c + 0.5)`. Grayscale uses the RGB8 reference
`(77*R8 + 150*G8 + 29*B8 + 128) >> 8`.

Both [fragment precision variants](capture.md#required-capabilities)
approximate these calculations in floating point and write opaque alpha.
See the [per-channel tolerances](image-oracles.md#compare-every-pixel).
There is no general gamut conversion, HDR tone mapping or linear-light
grayscale.

### Display P3 rejection

Entering `updateTexImage()` spends the [read opportunity](capture.md#acquiring-and-validating-a-frame).
On API 33+, check the acquired image's data space. An exact
`DATASPACE_DISPLAY_P3` match skips drawing and pixel transfer even for
grayscale. A clean GLES probe confirms operation-local `UnsupportedColorSpace`.
Group failure takes precedence. DCI P3, unknown and other values remain
best effort. Earlier devices skip the query. See
[loan return and accounting](frames.md#discarding-a-display-p3-read).

## Verify a change

Follow the [local check procedure](testing.md#local-checks) for
[CaptureOwnerTargetReuseTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerTargetReuseTest.kt).
Trace `halfSelectionChecksEdgeAlignmentAtTheRetainedExtentAfterShrink`.

1. Start with the full 12 × 12 source rectangle. Shrink the minimum to
   6 × 6. Both 8 × 8 and 9 × 9 targets should retain their source identity.
   Early replacement suggests an exact-size check.
2. Select a half with a cut at 6. At 8 × 8 the cut maps to 4. Keep the
   surface and source identity.
3. At 9 × 9 the same cut maps to 4.5. Expect a replacement surface,
   a 6 × 6 display and a new source identity. Reusing 9 × 9 suggests
   skipped alignment or a check against the minimum alone.

This modeled API 34 test uses hand-built plans. It cannot verify the
resolver, compositor, actual allocation or pixels. For shader changes,
use [GlesRendererRawPixelTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/GlesRendererRawPixelTest.kt)
with the [instrumented test setup](testing.md#instrumented-tests).
The fixture models the planning API level and renders on the actual device.
