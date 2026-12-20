# Capture resources and readback

[Internal guide](README.md)

Android sends the projection through a virtual display to a **target**. The target gives the renderer access to the latest image. The installed plan determines how the renderer transforms that image and writes the result into the sink's RGBA loan.

[`CaptureOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureOwner.kt) serializes projection, graphics and cleanup work on the Capture handler. It reports which plan and source it installed, whether a read may have consumed an image and whether the owner remains usable. [Session](01-session.md) decides whether those results still apply to the run.

## Command admission

Capture reserves a slot for one ordinary command (Open, Apply or Read) before posting it. A separate slot lets Capture post Retire while ordinary work is outstanding.

An accepted command can enter before the post returns, enter later or never run. A false return rules out entry. If posting throws an `Exception`, Capture can reject the command only by revoking it before entry. A revoked runnable does nothing. After settling the rejected request or loan, acknowledge the [rejection](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureProtocol.kt) to release the slot.

## Projection and callbacks

1. After adopting the projection, Capture attempts Open at most once. [`ProjectionOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/ProjectionOwner.kt) registers the [MediaProjection callback](https://developer.android.com/reference/android/media/projection/MediaProjection) with an explicit main-looper handler that outlives Capture. Registration can throw after taking effect, so record the need to unregister before calling Android.
2. Open prepares EGL, the target and listener, then the renderer. Each EGL owner, target and renderer permits only one open attempt. A target combines an external OES texture, a multi-buffer [SurfaceTexture](https://developer.android.com/reference/android/graphics/SurfaceTexture) and its `Surface`. With the owning context current, Capture sets linear filtering and clamp-to-edge wrapping before creating the `SurfaceTexture`.
3. Check for retirement immediately before the sole virtual display creation attempt. If retirement is pending, skip creation. Otherwise request the target dimensions and plan density with no surface. Adopt the returned display before offering the initial surface.

Reconfiguration keeps this display. Capture skips resize only if the dimensions and density match the last configuration request that returned normally.

### Open failures

When display creation finishes without returning a handle, Capture knows the initial target is unattached. It can retire the target after listener removal. It issues no display detach or release proof. Any server allocation is beyond Capture's reach. Once the initial surface offer begins, an ambiguous outcome requires proof of display release.

If cleanup succeeds, a null display or a `SecurityException` from creation means `CaptureUnavailable`. Other ordinary creation failures, callback registration failures and unclassified setup exceptions mean `InternalFailure`.

A failed Open runs [physical retirement](#physical-retirement) inline and keeps the primary cause. A cleanup failure or uncertainty about remaining resources changes the problem to `InternalFailure`. If Open determines the startup failure, the startup exception carries the selected cleanup failure as a suppressed exception. If cleanup reports only unresolved ownership, attach that failure instead. Omit a throwable identical to the primary cause. See [SessionCaptureRetirementTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionCaptureRetirementTest.kt).

### Which callbacks can reach Session?

[`CaptureLink`](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt) tracks the latest positive content dimensions and visibility separately for the adopted projection. Control can consume them only after committing Open. Failure or cutoff clears both.

Queued callbacks can still enter after unregister, so a flag controls admission. An admitted `onStop` closes admission to later projection callbacks, reports the adopted identity and requests retirement. Even after a failed Open and completed cleanup, that stop can still affect the outcome until Session claims it.

[`runCaptureCallback`](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureCallbackBoundary.kt) reports a callback `Exception` once with the exact registration or source token and original exception. Only callback failures with a current identity reach Session. The boundary contains an `Exception` thrown while reporting. A throwable outside `Exception` escapes either call unchanged. If the callback throws it, reporting never starts.

## Graphics validity

[`EglOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/EglOwner.kt) creates an unshared OpenGL ES 2.0 context and an offscreen surface (pbuffer) with at least eight bits per RGBA channel. Binding makes this context current on the Capture thread, with the pbuffer as both read and draw surface. Capture verifies the exact display, context, read surface and draw surface.

Each group of GLES commands checks the recorded binding, thread and graphics health. Inline loan returns and stop waiters can change the current binding. Recheck the actual display, context and surfaces before Apply, before acquiring an image, after pixel transfer and before deleting names during retirement.

### Required capabilities

Query capabilities on the bound context before target creation. Use high fragment precision when both range entries and the reported precision for `GL_HIGH_FLOAT` are positive. Three zeros select medium precision. Any other report fails setup.

**`CaptureUnavailable`** requires valid evidence and clean results from the applicable probes. EGL finds no matching configuration, the extension list lacks the exact `GL_OES_EGL_image_external` token, or a complete output framebuffer has fewer than eight bits in any RGB channel. Insufficient color depth during Apply invalidates the owner.

**`ResourceExhausted`** applies if EGL setup fails with `EGL_BAD_ALLOC`, if the target or output exceeds the texture size limit or either viewport dimension limit, or if constructing the `SurfaceTexture` or `Surface` throws `Surface.OutOfResourcesException`.

**`InternalFailure`** covers invalid capability reports, other EGL setup errors and an incomplete framebuffer. A null or malformed extension list counts as an invalid report.

Check [GLES error precedence](#how-graphics-failures-are-classified) before interpreting a probe. [Open cleanup](#open-failures) or [Apply rollback](#when-the-previous-plan-survives) can change the final result.

### How graphics failures are classified

The linked program remains usable after the renderer detaches its shaders. Deleting the shaders is a separate group of GLES commands with its own error check.

Each group calls `glGetError` once after the commands return normally or throw a contained `Exception`. Select the first applicable failure in order.

1. An exception from the commands.
2. An exception from the error check.
3. A nonzero GL error.
4. A malformed or unsuccessful command result.

A selected `CaptureBoundaryFailure` preserves its problem and cause. A selected `GL_OUT_OF_MEMORY` means `ResourceExhausted`. Other ordinary failures mean `InternalFailure`.

[GLES 2.0 §2.5](https://registry.khronos.org/OpenGL/specs/es/2.0/es_full_spec_2.0.pdf) permits undefined results after memory exhaustion and arbitrary selection among pending errors. One probe may miss exhaustion. Capture therefore treats all GL resources in the context as unusable after any group failure. No further rendering, repair or individual name deletion is safe. A throwable outside `Exception` escaping the commands, error check or binding validation invalidates the context and propagates unchanged. A raw `OutOfMemoryError` yields no typed result or automatic cleanup proof.

## Target replacement

Different region and crop requests can yield the same physical plan. Session skips Apply when [`hasSameCaptureConfigurationAs`](../src/main/kotlin/io/screenstream/capture/internal/capture/CapturePlan.kt) finds a match. It compares the resolved rectangle, source dimensions and density, rotation, mirror, color, target mode and minimum extent, and output dimensions.

[Session](02-configuration.md#physical-convergence) keeps the requested settings even when it skips Apply. Sink preparation must still match the current revision and exact RGBA layout. Each attempt has its own `PreparationId`.

When Apply is necessary, Capture verifies the current EGL binding before checking graphics capacity. It then [checks the retained target](06-image-pipeline.md#checking-the-retained-target) with `canReuseTarget`. A compatible target keeps its source identity and extent, even when density changes. Otherwise Capture prepares one unattached candidate alongside the current target.

### When the previous plan survives

Capture can recover from a failed candidate only while the renderer still has its previous settings. Clean rollback requires healthy EGL, no cleanup failure and no remaining candidate resources. Production can resume only when Session confirms the installed plan matches the current request.

| Before renderer mutation | Effect on the installed plan |
| --- | --- |
| Healthy preflight capacity denial or cleanly rolled back candidate capacity denial | `ResourceDenied`. The old plan stays readable. |
| Other candidate setup exception with clean rollback | `OperationLocal` with `InternalFailure` and original cause. The old plan stays readable. |
| Incomplete rollback or unhealthy EGL | `OwnerInvalidated`. Keep the original cause and report `InternalFailure`, except for the allocation case below. |

Only a current `ResourceDenied` after the first `Active` reservation can [suspend capture in response to Apply](02-configuration.md#suspension-and-recovery). A current `Failed` can end the run even with `OperationLocal` scope. Owner invalidation can end it even for an obsolete request.

A primary `GL_OUT_OF_MEMORY` during candidate setup retains `ResourceExhausted` only if rollback adds no failure and leaves at most GL names in that same namespace. Android residue or a rollback error, including GLES memory exhaustion during deletion, changes the result to `InternalFailure`.

After a raw setup `OutOfMemoryError`, explicit unattached rollback can release only the resources already adopted. Observe the same release order and limits as [retirement](#physical-retirement).

### Installing the plan

1. Apply the renderer settings. Any failure from this point invalidates the owner because the previous rendering state may already be lost. For instance, a shape change deletes the old output before allocating its replacement, even for equal byte counts.
2. If reusing the target, continue at step 4. Otherwise fence and remove the old listener, install the candidate listener and call `setSurface` with a distinct surface. An entered call that throws an `Exception` leaves both attachments uncertain, invalidates the owner and skips resize. A call that never returns holds the command and both targets without an Apply result.
3. On normal return, verify the receipt names the exact old and new surfaces. Promote the candidate and source immediately. Keep the old target for retirement. This establishes local selection only. Compositor attachment, producer drain and frame delivery need independent evidence.
4. Configure the display. A failed resize invalidates even a reused target. After promotion, failed or stalled resize retains both targets. Install the plan and report `Applied` only after successful configuration and any required old-target retirement.

When Apply or Read invalidates the owner, Capture stops reporting source opportunities and blocks further rendering and readback before clearing the command slot or publishing the result. Later Apply and Read commands that pass the retirement cutoff fail before platform work. Such a Read returns `OwnerInvalidated` with `InternalFailure` through its exact port, leaving the source unconsumed and loan unchanged.

A display resize failure can invalidate the owner while EGL remains healthy. After verifying the binding, [physical retirement](#physical-retirement) can still delete the renderer’s GL objects.

Exercise these boundaries in [CaptureOwnerApplyFailureTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerApplyFailureTest.kt) and [CaptureOwnerTargetReplacementTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerTargetReplacementTest.kt).

## Source opportunities and readback

A frame signal offers a chance to read the latest image. Frame callbacks, reads and listener removal share the Capture looper. Only the current [`TargetOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/TargetOwner.kt) can offer an opportunity through its unfenced listener for that exact texture. The first signal makes one opportunity available. Signals coalesce while available or reserved. A later callback can announce an image that a previous read already acquired.

### Acquiring and validating a frame

1. Before posting, require a direct writable buffer at position zero with limit equal to capacity. At entry require the exact installed plan instance, matching owner and source, and the full range with capacity equal to the RGBA byte count. Reserve one available opportunity. Failure at these gates skips acquisition and leaves the loan and source untouched.
2. [`GlesRenderer`](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt) latches the latest image with `updateTexImage()` while the owning context is current. Mark possible consumption before the call because it can consume the image even if it throws. Latch first in the checked group because [Android's EGL consumer](https://android.googlesource.com/platform/frameworks/native/+/android-17.0.0_r1/libs/nativedisplay/surfacetexture/EGLConsumer.cpp#326) can clear prior GL errors. Validate the acquired transform for finite values and check [color](06-image-pipeline.md#color-and-precision).
3. Bind the current output and texture, then upload the matrix from this image. Refresh any pending draw settings before drawing.
4. Draw once at final size. Time only `glReadPixels` using elapsed realtime, including possible GPU waits. The layout dimensions, unsigned-byte RGBA format and pack alignment of one make the write exactly fit the validated loan. A cleared duplicate preserves the original buffer's position and limit. Failed transfers can leave partial bytes.
5. Require a clean GLES error check. Verify the EGL binding, bind again to detect context loss and recheck the binding. Any graphics failure rules out a successful fill and further use of the graph. Only then verify the original buffer position and limit. Require a representable, nonnegative duration. Range or timing failure consumes this opportunity with operation-local `InternalFailure`. The next image remains eligible.

### Which settings survive a draw?

The private context keeps one linked program across draws. The first supported draw configures fixed state, the sampler, packing and vertex arrays. Keep both direct vertex buffers alive across target and output replacement. The first draw after Open or Apply uploads transform, clamp and color settings even for unchanged dimensions. An image rejected for its color space leaves pending setup intact. A setup failure on the next supported image consumes it and invalidates the graph.

### Returning the result

Settle the reservation and release the command slot. Return the result once through the matching port [outside the owner lock](README.md#what-the-session-gate-protects). The coordinator can discard a late loan inline on the Capture thread.

`SourceAvailability` restores physical availability only if the latch could not have consumed the image. `CaptureLink` separately requires explicit `sourceOpportunityAvailable` evidence for the same usable source. Settlement exceptions trigger inline retirement and invalidate the owner while preserving any prior read failure. See [returning the loan](04-frames.md#returning-the-loan).

[GlesRendererReadbackTest](../src/test/kotlin/io/screenstream/capture/internal/capture/GlesRendererReadbackTest.kt) simulates guarded writes and competing failures. Inspect fixed state and buffer lifetimes in the renderer. The [raw image tests](08-image-oracles.md) exercise a guarded slice on device.

## Physical retirement

A retirement request closes admission. Accepted ordinary commands entering afterward return `CutoffInert`. A cutoff Open still retires the projection. Entered work keeps its dependencies until settlement.

Physical retirement runs at most once. Open failure or cutoff, read reservation settlement failure or an unexpected command `Exception` can trigger it inline. If retirement has already returned when requested, reuse the outcome without posting Retire. Any Retire already reserved still needs to settle.

### Stop and release order

1. Fence projection callbacks. On API 24–33 attempt eligible detach and release of a known display before stopping projection. If release reports a failure, still attempt to stop the projection.
2. Stop the projection, record the local outcome before notifying waiters, then attempt to unregister the callback. [`ProjectionStopCompletion`](../src/main/kotlin/io/screenstream/capture/internal/capture/ProjectionStopCompletion.kt) keeps the first local outcome or definite Retire rejection. Once the result is final, an `Exception` from notifying a waiter cannot prevent callback removal. Later cleanup cannot change the result.
3. Fence listeners before clearing them, even after partial installation. On API 34+, attempt eligible detach and display release here. Recheck healthy EGL before retiring the renderer and targets. Continue independent cleanup after ordinary failures. Attempt each eligible cleanup action at most once.

In [Android 13 AOSP](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/services/core/java/com/android/server/display/VirtualDisplayAdapter.java#205), projection stop removes the virtual display from the adapter's map. A later [explicit release](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/services/core/java/com/android/server/display/VirtualDisplayAdapter.java#159) can then miss the display it needs to destroy. Releasing first reduces this risk when the engine initiates shutdown. An external stop can still win the race.

In [Android 14 AOSP](https://android.googlesource.com/platform/frameworks/base/+/android-14.0.0_r1/services/core/java/com/android/server/display/VirtualDisplayAdapter.java#234), projection stop leaves the display in the map, allowing the engine to stop projection first.

On every API, attempt display release even after a detach failure. A normal release establishes local detachment while preserving the earlier failure. It cannot prove server-side destruction.

[CaptureOwnerRetirementTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerRetirementTest.kt) checks the engine’s call order on modeled API levels 33 and 34 when display release fails.

### Evidence required to release a target

For each target, confirm that its listener was removed or never installed. Proof of display release or definite absence must come from that target's projection owner.

| Target | Additional evidence required |
| --- | --- |
| Known unattached | None |
| Attached current | Exact detach or display release |
| Ambiguous initial attachment or either side of ambiguous replacement | Display release |
| Retiring old target | Exact replacement receipt or display release |

Release `Surface`, then `SurfaceTexture`. Delete the OES name only while EGL remains healthy. An Android release failure blocks that target's remaining releases. Outstanding listeners or Android objects block healthy EGL teardown and display initialization release. Renderer residue also blocks healthy teardown. An unusable context can still be destroyed to settle its own GL names.

### EGL and thread cleanup

After any bind attempt, even a failed one, require successful unbind on the binding thread and observed `EGL_NO_CONTEXT` before destroying context and pbuffer. Exact context destruction settles only its own names independently of subsequent failures. Release the display initialization only after confirming acquisition and establishing that both resources are absent or retired. A false return from `eglInitialize` acquires nothing. An interrupted initialization remains unproved.

[`AndroidEglPlatform`](../src/main/kotlin/io/screenstream/capture/internal/capture/EglPlatform.kt) serializes engine initialization and termination because a concurrent initializer can observe success during final termination. Balance each successful `eglInitialize` with one eligible `eglTerminate`. Shared use depends on [Android loader reference counting](https://android.googlesource.com/platform/frameworks/native/+/master/opengl/libs/EGL/egl_display.cpp) and balanced independent clients outside this lock. Portable EGL provides no such reference counting.

Under this Android model, a second owner with its own initialization must remain usable while the first owner retires, even if the first cannot unbind its context. [EglOwnerSharedDisplayTest](../src/test/kotlin/io/screenstream/capture/internal/capture/EglOwnerSharedDisplayTest.kt) models texture-name generation with a live binding across context destruction and after failed unbind. Actual texture creation, native teardown and GPU completion remain unobserved.

Denying initialization release is permanent. After confirmed unbind, finish with `eglReleaseThread` because [later EGL calls can recreate thread state](https://registry.khronos.org/EGL/specs/eglspec.1.5.pdf). Its failure leaves a separate obligation. Never-bound setup needs no such step.

### Cleanup failures and thread exit

`CaptureOwner.retireResources` records cleanup failures separately from resources that may still be held. It selects a failure by priority, checking listeners, display, binding check, renderer, targets, EGL and projection in that order. A binding failure therefore outranks an earlier unregister failure. Retain resources whose release remains unproved.

Capture can claim a single `quitSafely()` call once retirement has been requested and its outcome is available. All ordinary work, result delivery and settlement of revoked posts must also have finished. Invoke `quitSafely()` outside the owner lock.
