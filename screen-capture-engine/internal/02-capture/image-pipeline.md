# Image pipeline

This contract connects authoritative source geometry, Capture rendering, and Encoding payload commit. Public parameters and effective-output semantics belong in the [usage guide](../../docs/usage.md#change-capture-parameters) and [architecture guide](../../docs/architecture.md#requested-and-applied-output); physical ownership belongs in [Capture](capture.md) and [Encoding](../03-output/encoding.md).

This page is the canonical implementation reference for image coordinates, sizing, Target selection, and color/readback semantics. It complements the public guides rather than redefining their input domain or lifecycle behavior.

## Contents

- [Operation order](#operation-order)
- [Geometry and inverse coordinates](#geometry-and-inverse-coordinates)
- [Retained-edge sampling](#retained-edge-sampling)
- [Output sizing and addressability](#output-sizing-and-addressability)
- [Target selection and reuse](#target-selection-and-reuse)
- [Applied output identity](#applied-output-identity)
- [Color and readback](#color-and-readback)
- [Implementation and verification](#implementation-and-verification)

## Operation order

One fresh frame follows this logical order:

```text
authoritative source geometry
→ source-region selection
→ unrotated crop
→ clockwise rotation
→ mirror in the rotated image
→ output sizing
→ source-dataspace check and nominal-sRGB interpretation
→ color mode
→ opaque top-down RGBA readback
→ one JPEG encode
→ immutable payload commit
```

Session resolves geometry, the retained rectangle, transforms, and sizing before Capture reads. With the plan installed, Capture latches the latest `SurfaceTexture` image, checks the acquired transform for finite values, applies the [source-color policy](#color-and-readback), draws one OES pass, and reads directly into the exact RGBA carrier. [Encoding](../03-output/encoding.md#transactional-segmented-output) owns the transaction that commits only a complete immutable JPEG. Encoding may commit a mechanically complete stale payload. [Production](../01-session/production.md#output-identity-and-cache-compatibility) owns whether that payload may be published.

## Geometry and inverse coordinates

All geometry is integer pixel geometry in unrotated capture coordinates until rotation. Rectangles use an inclusive left/top and exclusive right/bottom edge. For authoritative source `(W,H)`, Full is `(0,0,W,H)`; a half selects `(0,0,W/2,H)` or `(W/2,0,W,H)`, with integer division and the right half owning the final odd column. A half requires source width at least two. For a selected rectangle `(L0,0,R0,H)`, crop insets `(l,t,r,b)` produce `(L0+l,t,R0-r,H-b)`. Reject the crop if `l >= R0-L0`, `r >= (R0-L0)-l`, `t >= H`, or `b >= H-t`. These checks reject an empty retained axis without summing the insets. In the inverse equations, `(sx0,sy0)` is the retained origin and `(Sw,Sh)` its size.

The oriented dimensions are `(Sw,Sh)` at 0°/180° and `(Sh,Sw)` at 90°/270°. For output pixel center `(i,j)`, let

```text
u = (i + 0.5) * Rw / Ow
v = (j + 0.5) * Rh / Oh
```

where `(Rw,Rh)` is the oriented source size and `(Ow,Oh)` is the final output size. First undo mirror in the oriented image: Horizontal replaces `u` with `Rw - u`, Vertical replaces `v` with `Rh - v`, and None leaves both unchanged. Then undo the clockwise rotation:

```text
0°:   xs = u       ys = v
90°:  xs = v       ys = Sh - u
180°: xs = Sw - u  ys = Sh - v
270°: xs = Sw - v  ys = u
```

The source coordinate is `p = ((sx0 + xs) / W, (sy0 + ys) / H)`. Capture derives the affine coefficients in binary64 from the mapped origin and two unit-axis points, checks their range and finiteness, then converts them to binary32 for upload. The vertex shader evaluates the transform at the quad vertices. Each fragment receives the interpolated coordinate, subject to shader precision.

## Retained-edge sampling

For the applied half-open rectangle `(L,T,R,B)`, the renderer derives logical bounds `xmin = (L + 0.5) / W` when `L > 0`, otherwise `0`; `xmax = (R - 0.5) / W` when `R < W`, otherwise `1`; and the corresponding `ymin`/`ymax` from `T`, `B`, and `H`. Each fragment clamps `p` in logical image space, then samples once with linear filtering at the coordinates derived from `M × (clampedX, 1 - clampedY, 0, 1)`, where `M` is the matrix from the same acquired `SurfaceTexture` image. The GL readback row at framebuffer `y = 0` already represents the logical output top. When both sides cut a one-pixel dimension, their clamp bounds coincide. An uncut side keeps its whole-image bound. Edge repetition is defined on the retained logical grid. The clamp cannot undo Android’s upstream filtering or establish a boundary in the producer’s original pixels. The [capture component](capture.md#rendering-and-readback) owns the renderer mechanics.

The fixture-specific identity-grid CPU oracle and its upstream-resampling limit belong to the [image test oracles](../04-testing/image-test-oracles.md#raw-rgba-fixture).

## Output sizing and addressability

Let `(Rw,Rh)` be the oriented retained source size and `(Ow,Oh)` the final output size. Sizing uses the logical source dimensions, even when Capture uses a smaller producer Target.

For `ScaleFactor`, calculate each axis in binary64:

```text
scaled = axis * factor
rounded = floor(scaled + 0.5)
outputAxis = max(1, rounded)
```

Both `scaled` and `rounded` must be finite, and `rounded` must lie in `0..Int.MAX_VALUE`, before conversion and the one-pixel clamp. A positive factor that rounds a small dimension to zero therefore produces one pixel; an overflowing result is rejected rather than clamped into a representable size.

For `AspectFit` with requested positive bounds `(Aw,Ah)`, compare checked `Aw*Rh` and `Ah*Rw`:

```text
if Aw*Rh <= Ah*Rw:
    Ow = Aw
    Oh = clamp((Aw*Rh + Rw/2) / Rw, 1, Ah)
else:
    Oh = Ah
    Ow = clamp((Ah*Rw + Rh/2) / Rh, 1, Aw)
```

The products and rounding sums use checked `Long` arithmetic; all divisions in this formula are integer division. The added half-denominator gives half-up rounding. A retained `5 x 3` source with `8 x 8` bounds therefore derives `8 x 5`. `Stretch` uses the requested positive bounds exactly.

Representable image geometry and an addressable RGBA carrier are separate checks. Unrepresentable output dimensions are `InvalidRequest`. After sizing, `Rgba8888Layout` checks `rowBytes = 4 * Ow` and `byteCount = rowBytes * Oh` with exact multiplication; both must fit `Int.MAX_VALUE`. An unaddressable or deterministically denied carrier is `ResourceExhausted`. Capture then applies its own texture/viewport capacity checks. The public [error guide](../../docs/usage.md#handle-errors-and-recovery) owns caller handling.

## Target selection and reuse

Session selects a downscale candidate only on API 32+ with authoritative geometry, `SourceRegion.Full`, zero crop, and `OutputSize.ScaleFactor` strictly below `1.0`. Both `TargetSize` modes select Full. For source `(W,H)`, choose that minimum as follows:

```text
g = gcd(W, H)
rw = W / g
rh = H / g
requiredWidth, requiredHeight = (Ow, Oh) at 0°/180°, (Oh, Ow) at 90°/270°
k = min(g, max(1, ceil(requiredWidth / rw), ceil(requiredHeight / rh)))
```

The ceiling is computed by integer quotient plus one only for a nonzero remainder, with checked arithmetic. If `k < g`, create a Downscaled Target `(rw*k, rh*k)`; otherwise keep the Full Target `(W,H)`. Products must remain positive representable dimensions; arithmetic overflow rejects the plan as `ResourceExhausted`. This is the smallest integer aspect multiple sufficient for both rotation-aware output axes.

A healthy Target can be reused only when the source dimensions and Target mode stay unchanged. A Full Target then already has the required extent. A Downscaled Target must cover the new rotation-aware minimum on both axes and can keep a larger existing extent. The aspect and whole-Target source mapping remain valid because both extents were derived for the same source dimensions. For source `(W,H)` and Target `(Tw,Th)`, aspect equality means exact integer `Tw*H == Th*W`, which the current implementation satisfies by construction because every Downscaled Target is an integer multiple of the same reduced source ratio. The whole-Target mapping cannot assume that a size-compatible, different-aspect Surface contains no bars. Reuse must preserve the mapping, not merely update effective metadata. A source-size change always replaces the Target, even when the old Target would fit. From API 32, Android uniformly fits and centers the content in the Surface. A mismatch with either the VirtualDisplay or the Surface aspect can cause letterboxing. [Android projection sizing](https://developer.android.com/media/grow/media-projection#media_projection_size), [Android captured-content resize](https://developer.android.com/reference/android/media/projection/MediaProjection.Callback#onCapturedContentResize(int,%20int))

Capture configures the VirtualDisplay to the selected Target’s extent and current density, using the retained extent rather than a newly resolved smaller minimum on reuse. [Target replacement](capture.md#target-replacement) owns attachment, promotion, resize, and retirement ordering. This requests a reduced physical input size, not different logical source/output dimensions or transform order; configured extents do not measure actual producer-buffer allocation or performance. API 24–31 always use the full Target. API 34+ uses a full Target for [provisional capture setup](../01-session/session.md#first-active-and-start-settlement); requested-output resolution and effective-output publication require authoritative dimensions.

## Applied output identity

The public [requested and applied output model](../../docs/architecture.md#requested-and-applied-output) defines `requestedParameters`, `Active.outputInfo`, and each frame's applied metadata. Session resolves `CaptureOutputInfo` from the requested parameters, authoritative width and height, Metrics density, applied source rectangle, and final size. `CapturePlan` carries the physical configuration needed to render. The [Session geometry rules](../01-session/session.md#configuration-and-geometry-adoption) govern which dimension source is authoritative. A live update or geometry/backend-health transition can leave the latest request and effective output different during reconciliation. Rendering must use the installed plan; a consumer must use the frame's `outputInfo`, never reconstruct its meaning from a current request.

[Production](../01-session/production.md#output-identity-and-cache-compatibility) owns exact image-cache comparisons and metadata identity. Cache compatibility compares the specified image-affecting parameter values as well as resolved geometry; equivalent physical rectangles alone are insufficient. [Capture](capture.md#rendering-and-readback) refreshes all private image parameters on every Apply, so reusing an FBO cannot preserve stale image parameters.

## Color and readback

After sampling, the RGB8 reference clamps each channel to `[0,1]` and rounds it with `floor(255*c + 0.5)`. Color uses those quantized channels. The grayscale reference is `Y = (77*R8 + 150*G8 + 29*B8 + 128) >> 8`. Both shader variants implement the equivalent weighted floating-point expression `floor((77/256)*R8 + (150/256)*G8 + (29/256)*B8 + 0.5)`, subject to the selected shader precision. The shader writes opaque alpha. Use the [fixture tolerances](../04-testing/image-test-oracles.md#raw-bounds-and-precision-evidence) for precision-specific verification. Channels are interpreted as gamma-coded sRGB; that interpretation is an assumption about the sampled input, not proof of its color encoding. The result is opaque, top-down RGBA8888 in the exact tight layout, encoded under the same nominal-sRGB interpretation by either JPEG backend.

[OES external-texture sampling](https://registry.khronos.org/OpenGL/extensions/OES/OES_EGL_image_external.txt) preserves the source colorspace and transfer encoding. Clamping, quantization, grayscale arithmetic, and selecting sRGB for the encoder do not establish conversion from another gamut or transfer function. Color fidelity is therefore best effort for unknown or unconverted inputs; the engine does not promise general color conversion, HDR tone mapping or output, linear-light grayscale, or cross-GPU bit identity. On API 33+, an exact `DATASPACE_DISPLAY_P3` value skips draw and readback after acquisition. A healthy GLES postprobe settles the result as operation-local `UnsupportedColorSpace` with the source opportunity consumed. For a failed postprobe, apply the [Capture failure precedence](capture.md#gles-validity-and-failure-scope). Unknown, exact sRGB, and all other dataspace values take the best-effort path.

The mandatory Framework backend and optional Native backend must consume the same RGBA semantics. Native and early downscale are transparent accelerations: they may differ in ordinary platform filtering or JPEG byte size while preserving dimensions, transforms, color mode, ownership, and public failure meanings. [Encoding](../03-output/encoding.md) owns backend selection and the prohibition on same-frame fallback.

## Implementation and verification

[SessionPlanResolution](../../src/main/kotlin/io/screenstream/capture/internal/session/topology/SessionPlanResolution.kt) resolves authoritative geometry, output sizes, and the Target minimum. [Rgba8888Layout](../../src/main/kotlin/io/screenstream/capture/internal/Rgba8888Layout.kt) checks byte addressability. [GLRenderer](../../src/main/kotlin/io/screenstream/capture/internal/capture/GLRenderer.kt) implements inverse coordinates, retained-edge bounds, shaders, and readback.

`SessionPlanResolutionGeometryTest` and `Rgba8888LayoutValidationTest` exercise integer geometry and carrier limits; `GLRendererRawPixelTest` exercises actual pixels on a device. The [image test oracles](../04-testing/image-test-oracles.md) own the exact CPU fixture interpretation, filtering limits, color tolerances, and decoded-JPEG comparisons; the [verification catalog](../04-testing/verification-contracts.md) owns the stable image obligations.
