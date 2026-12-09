# Image pipeline

[Internal guide](README.md)

To trace a pixel from projection to output, keep three coordinate spaces separate.

| Image | What its dimensions control |
| --- | --- |
| Logical source | The full area in which Session selects a region and applies crop insets |
| Capture target | The surface that receives the whole projection, possibly at a lower resolution |
| Final output | The transformed, tightly packed RGBA image that the sink receives |

Changing the target alone must preserve the logical mapping. The renderer works backward from each output pixel to find its sample in the acquired image.

## Geometry and output size

[`SessionPlanResolution`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionPlanResolution.kt) resolves requested transforms only after [configuration](02-configuration.md#geometry-authority) adopts authoritative dimensions. Provisional setup on API 34+ uses the full provisional extent, neutral transforms and a 1 × 1 output.

1. For a source of width `W` and height `H`, select the full width or split at `floor(W/2)`. Halves require at least two columns. If the width is odd, the right half gets the spare column.
2. Crop within the unrotated selection. For each axis, reject a leading inset at least as large as the axis or a trailing inset at least as large as the remainder. Subtracting avoids overflow from adding insets. The rectangle includes its left and top edges `L,T` and excludes its right and bottom edges `R,B`. Its dimensions are `Sw = R-L` and `Sh = B-T`.
3. Rotate clockwise, swapping the dimensions at 90° and 270°. Mirror in this rotated image. Its oriented dimensions `Rw × Rh` determine the final output size `Ow × Oh` together with the sizing policy.

### Resolving the sizing policy

For `ScaleFactor`, multiply each oriented dimension by the factor in binary64 and round with `floor(product + 0.5)`. Require a finite product and check that the rounded value is in `0..Int.MAX_VALUE` before raising zero to one.

For `TargetSize`, let `Aw × Ah` be the requested bounds. `Stretch` uses both bounds exactly. `AspectFit` fills the limiting axis and rounds the other to the nearest pixel, with ties rounded up.

| Limiting axis for `AspectFit` | Output width `Ow` | Output height `Oh` |
| --- | --- | --- |
| Width when `Aw*Rh <= Ah*Rw` | `Aw` | `(Aw*Rh + Rw/2)/Rw` |
| Height otherwise | `(Ah*Rw + Rh/2)/Rh` | `Ah` |

Use `Long` arithmetic and integer division throughout the comparison and rounding. Clamp the derived dimension between one and its bound. The result needs no padding.

Empty selections and unrepresentable dimensions yield `InvalidRequest`. [`Rgba8888Layout`](../src/main/kotlin/io/screenstream/capture/sink/Rgba8888Layout.kt) separately checks that `4*Ow` and `4*Ow*Oh` each fit an `Int`. Overflow here yields `ResourceExhausted`. Graphics capacity and sink preparation can still fail.

[SessionPlanResolutionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionPlanResolutionTest.kt) checks odd-width splits, rounding and the distinction between dimension and byte-count limits.

## Target selection and reuse

A `Full` target uses the source dimensions. From API 32, [Android scales uniformly and centers the projection](https://developer.android.com/media/grow/media-projection#surface). A mismatch in aspect ratio can introduce bars. Keep the source aspect ratio even for `Stretch` and let the renderer apply the distortion.

Consider a `Downscaled` target only on API 32+ with authoritative dimensions and both `Ow < Rw` and `Oh < Rh`. Use resolved dimensions for every sizing policy. A large `AspectFit` bound can still produce a reduction.

### Minimum target size

Both source dimensions and all four edges of the applied rectangle must land on integer pixel boundaries in the target. Their greatest common divisor `g` determines the smallest possible scale increment, `1/g`. Choose the smallest multiple `k/g` that leaves enough pixels in the oriented crop to cover both output axes.

```text
g = gcd(W, H, L, T, R, B)
k = max(
    ceil(Ow / (Rw / g)),
    ceil(Oh / (Rh / g))
)
```

For `k < g` the minimum target is `(W/g)*k × (H/g)*k`. Otherwise use `Full`. For an odd-width source, an uncropped half forces `g = 1`, so no smaller target qualifies.

[SessionTargetSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTargetSelectionTest.kt) shows how cropping can realign a cut. On a 10 × 6 source, moving the right half's left edge from 5 to 6 and cropping two rows from the bottom allows a 5 × 3 target.

### Checking the retained target

[`CapturePlan.canReuseTarget`](../src/main/kotlin/io/screenstream/capture/internal/capture/CapturePlan.kt) requires unchanged mode and source dimensions. A healthy `Downscaled` target must cover both minimum dimensions. Check all four edges again at the **retained dimensions**, which can be larger than the minimum.

For example, an even-width source splits cleanly in half. A retained target with an odd width places that cut halfway through a target pixel. It [requires replacement](05-capture.md#target-replacement) even when it has enough pixels. An aligned target with enough capacity keeps its source identity. See [CaptureOwnerTargetReuseTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerTargetReuseTest.kt).

Reuse avoids surface changes during shrink and regrowth but can increase producer work and change upstream sampling even for equal output metadata. The display uses the selected extent and current density. The [producer can override the default buffer size](https://developer.android.com/reference/android/graphics/SurfaceTexture#setDefaultBufferSize(int,%20int)). Allocation and performance require measurement.

## Inverse mapping and sampling

The renderer needs the source coordinates for each output pixel. To find them, undo the transforms in reverse order.

1. Start at the center of output pixel `(i,j)`, counting from zero at the top left. Map it into the oriented crop with `u = (i+0.5)*Rw/Ow` and `v = (j+0.5)*Rh/Oh`.
2. Undo horizontal mirroring with `u = Rw-u` or vertical mirroring with `v = Rh-v`. Leave both unchanged if mirroring is off.
3. Undo the clockwise rotation using the cropped width `Sw` and height `Sh`.

| Clockwise rotation | Position within crop |
| --- | --- |
| 0° | `(u,v)` |
| 90° | `(v,Sh-u)` |
| 180° | `(Sw-u,Sh-v)` |
| 270° | `(Sw-v,u)` |

Add the crop origin `(L,T)` to the result and divide each coordinate by its source dimension `W` or `H`. [`GlesRenderer`](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt) subtracts normalized endpoints in `Double`, checks finite range and uploads `Float` coefficients. The vertex shader maps the quad corners and fragments receive interpolated coordinates.

### Sampling at cut edges

The fragment shader clamps coordinates toward the centers of retained edge pixels. For X, use a lower bound of `(L+0.5)/W` when the left edge is cut and an upper bound of `(R-0.5)/W` when the right edge is cut. Keep 0 or 1 on uncut sides. Apply the same rule vertically. Two cuts retaining one pixel give coincident bounds.

Flip Y before applying the texture matrix from the same acquired image to `(x,1-y,0,1)`. Framebuffer row zero then yields the logical top row.

With ideal alignment and adequate resolution, outer sample centers stay at least half a target pixel inside the selection. Each fragment takes one bilinear sample. Precision, the acquired transform and upstream filtering can mix pixels across cuts, so cropping cannot guarantee privacy. Large reductions can alias.

To check the clamp, [compare every pixel](08-image-oracles.md#compare-every-pixel) against the raw RGBA reference. [Live crop checks](08-image-oracles.md#live-changes) sample patch interiors and cannot detect mixing at the cut itself.

## Color and precision

[External sampling](https://registry.khronos.org/OpenGL/extensions/OES/OES_EGL_image_external.txt) retains the source color space and transfer encoding. The renderer assumes nominal SDR sRGB.

Clamp each sampled RGB channel to `[0,1]` and quantize with `floor(255*c + 0.5)`. Grayscale uses the reference `(77*R8 + 150*G8 + 29*B8 + 128) >> 8`. Both precision variants approximate this in floating point and write opaque alpha. There is no general gamut conversion, HDR tone mapping or linear-light grayscale. See the [per-channel tolerances](08-image-oracles.md#compare-every-pixel) for each precision.

### Display P3 rejection

On API 33+, the renderer checks the data space of the image it just acquired. An exact `DATASPACE_DISPLAY_P3` match consumes the opportunity but skips drawing and pixel transfer, even for grayscale. A clean GLES error check confirms operation-local `UnsupportedColorSpace`. Group failure takes precedence. DCI P3, unknown and other values remain best effort. Earlier devices skip the query.

For a matched rejection, Session discards the exact loan and submits no frame. Either a current or obsolete rejection selected before statistics freeze counts one failed drop even if discard fails.

1. A current rejection can determine the terminal problem even when discard returns a failure or throws.
2. An obsolete operation-local rejection alone cannot fail the run. After a successful discard, Session can submit a later eligible sRGB frame.

A thrown discard separately signals an ownership failure and prevents sink close. [SessionFrameFailureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFrameFailureTest.kt) and [SessionLoanFailureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLoanFailureTest.kt) inject metadata. Device evidence requires confirming exact Display P3 on the acquired image.
