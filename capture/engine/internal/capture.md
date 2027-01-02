# Manage capture resources and read back frames

[Maintainer guide](README.md) · [How capture works](../docs/architecture.md)

Android sends the projection through a virtual display to a **target**.
The renderer transforms the latest image into the sink's RGBA loan.
[CaptureOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureOwner.kt)
serializes this work and cleanup on the Capture handler. It reports the
installed plan and source, possible image consumption and owner usability.
[Session](session.md) decides which results still apply to the run.

Before [replacing a target](#target-replacement), check when you can
[release each target](#evidence-required-to-release-a-target). After a
[failed read](#acquiring-and-validating-a-frame), check source availability
and graphics health separately.

## Command admission

Reserve one ordinary slot for Open, Apply or Read before posting. Refuse
work if the slot is busy or retirement was requested. Open also requires
an adopted projection and permits only one submission. A separate slot
allows one Retire post while ordinary work is outstanding.

1. An accepted command can enter before the post returns, enter later or
   never run. A false return rules out entry.
2. If posting throws an `Exception`, revoke the pending command under the
   owner lock. A revoked runnable does nothing. If entry won the race,
   the command remains accepted. A throwable outside `Exception` escapes
   and leaves entry possible.
3. After settling a rejected request or [attempting discard](frames.md#dispatch-rejection-and-retirement-cutoff)
   for its matching loan,
   call [acknowledgeSettlement](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureProtocol.kt)
   to release any revoked slot. Capture acknowledges a rejected Retire
   after settling the shared stop result. Refusal before reservation
   holds no slot.

Ordinary commands entering after the retirement request return
`CutoffInert`. A cutoff Open still retires the adopted projection inline.
Work already entered keeps its dependencies until settlement. A stalled
platform call can therefore hold up retirement indefinitely.

Capture clears the slot under the [owner lock](README.md#what-the-lock-protects)
before delivering the result once through the matching port outside the
lock. Delivery can run inline work. Track it separately when
[deciding to quit](#cleanup-failures-and-thread-exit).

## Projection and callbacks

Adoption pairs this Capture owner with one projection registration token.
The adopted and owned identities initially refer to the same pair.

1. [ProjectionOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/ProjectionOwner.kt)
   registers the [MediaProjection callback](https://developer.android.com/reference/android/media/projection/MediaProjection)
   on an explicit main-looper handler that outlives Capture. Record the
   need to unregister before entering Android. Registration can throw
   after taking effect.
2. Open prepares EGL, the target and listener, then the renderer. Each
   owner permits one open attempt. With the owning context current, set
   linear filtering and clamp-to-edge wrapping on the external OES texture.
   Create its multi-buffer [SurfaceTexture](https://developer.android.com/reference/android/graphics/SurfaceTexture)
   and `Surface` to complete the target.
3. Check for retirement immediately before the sole display creation
   attempt. Skip creation if retirement is pending. Otherwise request the
   target dimensions and plan density with no surface. Adopt the returned
   display before offering the initial surface. On success, return the
   installed plan with its source and projection identities.

Reuse this display across reconfigurations. Skip resize only when dimensions
and density match the last configuration request that returned normally.

### Open failures

If creation finishes without a handle, the initial target is unattached.
It can retire after listener removal. Capture has no display to detach
or release and cannot reclaim a possible server allocation. Once the
surface offer begins, an ambiguous outcome requires display release.

With clean retirement, a null display means `VirtualDisplayUnavailable`.
A `SecurityException` from creation means `CaptureUnavailable`. Other ordinary
creation failures, registration failures and unclassified setup exceptions
mean `InternalFailure`.

Failed Open runs [physical retirement](#physical-retirement) inline and
keeps the primary cause. Cleanup failure or unresolved ownership changes
the problem to `InternalFailure`. If Open determines startup failure,
the startup exception carries the selected cleanup failure as a suppressed
exception. Use the unresolved ownership failure if that is the only
cleanup issue. Omit a throwable identical to the primary cause.
See [SessionCaptureRetirementTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionCaptureRetirementTest.kt).

### Which callbacks can reach Session?

Unregistering can leave queued callbacks. Fence admission separately.
An admitted `onStop` checks the **adopted** projection identity, fences
later callbacks, reports the stop and requests retirement. The adopted
identity survives cleanup. Even after failed Open, an admitted stop can
affect [terminal selection](session.md#terminal-selection) until Session
claims the outcome.

Resize and visibility require the **owned** projection identity, cleared
when retirement leaves no unsafe residue.
[CaptureLink](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt)
keeps the latest positive dimensions and visibility separately while
admission is open for a matching pending or installed projection. Control
can use them only after committing Open. Failure or cutoff clears both.
See [geometry authority](configuration.md#geometry-authority).

[runCaptureCallback](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureCallbackBoundary.kt)
reports a callback `Exception` once with the original exception and
registration or source token. Only the owned projection or current target
token qualifies for delivery to Session. The boundary contains an
`Exception` from reporting. A throwable outside `Exception` escapes either
call unchanged. If it escapes the callback, reporting never starts. See
[CaptureOwnerCallbackTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerCallbackTest.kt).

## Graphics validity

[EglOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/EglOwner.kt)
creates an unshared OpenGL ES 2.0 context and an offscreen surface
(pbuffer) with at least eight bits per RGBA channel. Bind the context
on the Capture thread with the pbuffer as both read and draw surface.

Each GLES command group checks the recorded binding, thread and graphics
health. Inline loan returns and stop waiters can change the actual binding.
Verify the exact display, context and both surfaces before Apply, before
acquisition, after pixel transfer and before deleting names at retirement.

### Required capabilities

Query the bound context before creating the target. For `GL_HIGH_FLOAT`,
two positive range entries and positive precision select high fragment
precision. Three zeros select medium. Reject any other combination.

Apply [error precedence](#how-graphics-failures-are-classified) before
interpreting probe results. The table assumes clean probes where required.
[Open cleanup](#open-failures) and [Apply rollback](#when-the-previous-plan-survives)
can change the final problem.

| Evidence | Problem | Owner state |
| --- | --- | --- |
| No matching EGL configuration or valid extension list missing the exact `GL_OES_EGL_image_external` token | `CaptureUnavailable` | Open retires |
| Complete output framebuffer with valid, nonnegative measurements for all three RGB channels and fewer than eight bits in at least one channel | `CaptureUnavailable` | Open retires or Apply invalidates |
| EGL setup fails with `EGL_BAD_ALLOC` | `ResourceExhausted` | Open retires |
| Minimum target or output exceeds the texture size limit on either axis or the corresponding viewport limit | `ResourceExhausted` | Open retires or healthy Apply preflight denies capacity |
| `SurfaceTexture` or `Surface` constructor throws `Surface.OutOfResourcesException` | `ResourceExhausted` | Open retires or Apply attempts candidate rollback |
| Invalid capability report, including nonpositive limits or a null or malformed extension list, or other EGL setup error | `InternalFailure` | Open retires |
| Incomplete framebuffer or missing or negative output RGB measurement | `InternalFailure` | Open retires or Apply invalidates |

### How graphics failures are classified

Detaching the shaders leaves the linked program usable. Deleting them
forms a separate GLES group. Each group calls `glGetError` once after
normal return or a contained `Exception`. Select the first applicable
failure in this order.

1. An exception from the commands.
2. An exception from the error check.
3. A nonzero GL error.
4. A malformed or unsuccessful command result.

A selected `CaptureBoundaryFailure` preserves its problem and cause.
A selected `GL_OUT_OF_MEMORY` means `ResourceExhausted`. Other ordinary
failures mean `InternalFailure`.

[GLES 2.0 §2.5](https://registry.khronos.org/OpenGL/specs/es/2.0/es_full_spec_2.0.pdf)
allows undefined results after memory exhaustion and arbitrary selection
among pending errors. One probe can miss exhaustion. Any group failure
therefore rules out further rendering, repair and individual name deletion
in this context. A throwable outside `Exception` escaping the commands,
probe or binding validation invalidates the context and propagates
unchanged. A raw `OutOfMemoryError` gives no typed result or cleanup proof.

## Target replacement

Different region and crop requests can produce the same physical plan.
Session skips Apply when [hasSameCaptureConfigurationAs](../src/main/kotlin/io/screenstream/capture/internal/capture/CapturePlan.kt)
matches the resolved rectangle, source dimensions and density, rotation,
mirror, color, target mode and minimum extent, and output dimensions.
[Session keeps the requested settings](configuration.md#physical-convergence).
Each sink preparation still needs its own `PreparationId` and must match
the current revision and exact RGBA layout.

Apply verifies the actual EGL binding before checking capacity.
If [canReuseTarget](image-pipeline.md#checking-the-retained-target) permits
reuse, keep the source identity and target extent even if density changes.
Otherwise prepare one unattached candidate alongside the current target.

### When the previous plan survives

Clean rollback requires healthy EGL, no cleanup failure and no remaining
candidate resources. The last column describes what Capture can still read.

| Failure point | Result and scope | Previous plan usable? |
| --- | --- | --- |
| Healthy preflight capacity denial or candidate capacity denial with clean rollback | `ResourceDenied` | Yes |
| Other candidate setup exception with clean rollback | `Failed`, `InternalFailure`, `OperationLocal` with original cause | Yes |
| Primary candidate `GL_OUT_OF_MEMORY` with no rollback failure and at most GL names left in the same namespace | `Failed`, `ResourceExhausted`, `OwnerInvalidated` | No |
| Otherwise incomplete rollback or unhealthy EGL | `Failed`, `InternalFailure`, `OwnerInvalidated` with original cause | No |
| Renderer mutation or any later installation failure | `Failed`, `OwnerInvalidated` | No |

Android residue or a rollback error, even GLES memory exhaustion during
deletion, changes that allocation result to `InternalFailure`. Production catches
`Exception` from candidate opening for rollback.
[TargetOwnerLifecycleTest](../src/test/kotlin/io/screenstream/capture/internal/capture/TargetOwnerLifecycleTest.kt)
explicitly drives unattached rollback after a raw `OutOfMemoryError`.
Only resources already adopted can be released that way.

Session requires the installed plan to match the current request before
production resumes. Only a current `ResourceDenied` after the first
`Active` reservation can [suspend capture on Apply](configuration.md#suspension-and-recovery).
A current `Failed` can end the run even with `OperationLocal` scope.
Owner invalidation can end it even for an obsolete request.

### Installing the plan

1. Apply the renderer settings. Mutation ends the chance to roll back.
   A shape change deletes the old output before allocating its replacement,
   even for equal byte counts.
2. For reuse, continue at step 4. Otherwise fence and remove the old
   listener, install the candidate listener and call `setSurface` with a
   distinct surface. An entered call that throws an `Exception` leaves
   both attachments uncertain, invalidates the owner and skips resize.
   A stalled call holds both targets without an Apply result.
3. On normal return, check the receipt names the exact old and new
   surfaces. Promote the candidate and source immediately. Retain the old
   target for retirement. This proves local selection only. Compositor
   attachment, producer drain and frame delivery remain unconfirmed.
4. Configure the display. Failed resize invalidates even a reused target.
   After promotion, failed or stalled resize retains both targets. Install
   the plan and report `Applied` only after successful configuration and
   any required old-target retirement.

An invalidating Apply or Read blocks source notifications, rendering and
readback before slot release or result delivery. Later Apply and Read
commands entering before cutoff fail without platform work. Such a Read returns
`InternalFailure` with `OwnerInvalidated` through its exact port, leaving
the loan and source untouched. Resize failure can leave EGL healthy enough
to delete renderer objects after a binding check. See
[CaptureOwnerApplyFailureTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerApplyFailureTest.kt).

## Source opportunities and readback

A frame signal offers one chance to read the latest image. Callbacks,
reads and listener removal share the Capture looper. Only the current
[TargetOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/TargetOwner.kt)
can signal through its unfenced listener for the exact texture. Signals
coalesce while the opportunity is available or reserved. A later callback
can announce an image already acquired. Invalidation or entry into
physical retirement ends source admission.

### Acquiring and validating a frame

1. Before posting, require a direct writable buffer at position zero with
   limit equal to capacity. At entry require the exact installed plan
   instance, matching owner and source, and the full range with capacity
   equal to the RGBA byte count. Reserve one available opportunity.
2. [GlesRenderer](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt)
   checks the current binding and marks possible consumption before
   `updateTexImage()`. Latch first in the group because
   [Android's bindTextureImageLocked](https://android.googlesource.com/platform/frameworks/native/+/android-17.0.0_r1/libs/nativedisplay/surfacetexture/EGLConsumer.cpp#326)
   can clear earlier GL errors. Require a finite transform and
   [check color](image-pipeline.md#color-and-precision) for this image.
3. Bind the output and texture, upload the image matrix and refresh
   pending settings. Draw once at final size. Time only `glReadPixels`
   with elapsed realtime, including any GPU wait. The exact dimensions,
   unsigned-byte RGBA and pack alignment of one fill the validated loan.
   A cleared duplicate preserves the original position and limit.
4. Require a clean GLES probe. Verify the EGL binding, rebind to detect
   context loss and recheck. Then validate the original buffer range
   and require a representable, nonnegative elapsed duration.

Entering the latch spends the opportunity even if the call throws.
Possible consumption alone cannot prove acquisition. A failed transfer
can leave partial bytes. Only a successful fill is eligible for
[submission](frames.md#choosing-submit-or-discard).

| Failure point | May have consumed the image? | Owner usable? |
| --- | --- | --- |
| Buffer, plan, identity or reservation check | No. Loan and source untouched | Yes if otherwise healthy |
| Binding check before latch | No | No |
| Throwing latch, invalid transform or failed metadata query | Yes | No |
| Exact [Display P3 rejection](image-pipeline.md#display-p3-rejection) on API 33+ after latch and a clean group | Yes | Yes. `UnsupportedColorSpace` skips draw, transfer and the EGL postcheck |
| Draw, transfer, GLES probe or EGL recheck failure | Yes | No |
| Changed original range or invalid elapsed arithmetic after clean transfer and checks | Yes | Yes. `InternalFailure` is operation-local |

A group failure takes precedence over a pending color rejection. Both
clock reads are inside the GLES group. This implies a clock `Exception`
invalidates graphics even if pixel transfer already returned.

### Which settings survive a draw?

The private context keeps one linked program. The first supported draw
configures fixed state, sampler, packing and vertex arrays. Keep both
direct vertex buffers alive across target and output replacement.
The first supported draw after Open or Apply uploads transform, clamp
and color settings even at unchanged dimensions. Display P3 rejection
leaves setup pending. Setup failure on the next supported draw spends
that opportunity and invalidates the owner.

### Returning the result

Settle the reservation before slot release. `SourceAvailability` restores
physical availability only if the latch could not have consumed the image.
Session separately requires open admission and explicit
`sourceOpportunityAvailable` for the same installed plan and usable source.
An eligible [failure can still end the run](frames.md#which-failures-can-end-the-run).
A settlement exception triggers inline retirement and owner invalidation
while preserving any earlier read failure.

Session can [discard a late loan](frames.md#returning-the-loan) inline
on the Capture thread. Check [capture accounting](frames.md#capture-accounting)
separately. [CaptureOwnerReadbackTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerReadbackTest.kt)
covers source settlement. [GlesRendererReadbackTest](../src/test/kotlin/io/screenstream/capture/internal/capture/GlesRendererReadbackTest.kt)
simulates guarded writes and competing failures. The
[raw image tests](image-oracles.md) exercise a guarded slice on device.

## Physical retirement

After transfer, Capture owns projection stop. A retirement request closes
[ordinary command admission](#command-admission). Physical retirement runs
at most once. Open failure or cutoff, failed read reservation settlement
or an unexpected command `Exception` can trigger it inline.
If retirement has already returned when requested,
reuse the outcome without posting Retire. A definite Retire rejection
is never retried. Without an inline path, cleanup and thread quit can
remain unattempted. See [Session shutdown receipts](session.md#shutdown-and-retirement).

### Stop and release order

1. Fence projection callbacks. On API 24–33, attempt eligible detach
   and release of a known display before stopping projection. Continue
   to stop even if release fails.
2. Stop projection and record the local result before notifying waiters.
   Then attempt callback removal. [ProjectionStopCompletion](../src/main/kotlin/io/screenstream/capture/internal/capture/ProjectionStopCompletion.kt)
   keeps the first result from local stop or definite Retire rejection.
   Once final, a waiter notification `Exception` cannot prevent callback
   removal. Later cleanup cannot change the result.
3. Fence listeners before clearing them, even after partial installation.
   On API 34+, attempt eligible detach and display release here. Recheck
   healthy EGL before retiring the renderer and targets. Continue
   independent cleanup after ordinary failures. Attempt each eligible
   action at most once.

In [Android 13 AOSP](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/services/core/java/com/android/server/display/VirtualDisplayAdapter.java#205),
projection stop removes the display from the adapter's map. A later
[explicit release](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/services/core/java/com/android/server/display/VirtualDisplayAdapter.java#159)
can miss the display it needs to destroy. Releasing first reduces this risk
when the engine initiates shutdown. External stop can still win the race.
[Android 14 AOSP](https://android.googlesource.com/platform/frameworks/base/+/android-14.0.0_r1/services/core/java/com/android/server/display/VirtualDisplayAdapter.java#234)
keeps the entry, allowing projection stop first.

Always attempt display release after detach failure. Normal release proves
local detachment and preserves the earlier failure. Server destruction
remains unconfirmed. [CaptureOwnerRetirementTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerRetirementTest.kt)
checks the call order on modeled API levels 33 and 34 with failed release.

### Evidence required to release a target

First confirm listener removal or that installation never began. Without
that proof, retain the target. Require display evidence from the same
projection owner.

| Target state | Required evidence | If proof is missing |
| --- | --- | --- |
| Known unattached | No possible attachment | Treat any uncertain offer as ambiguous |
| Attached current | Exact detach or display release | Retain the current target |
| Ambiguous initial offer or replacement | Display release | Retain the initial target or both replacement targets |
| Retiring old target | Exact replacement receipt or display release | Retain the old target |

Release `Surface`, then `SurfaceTexture`. Delete the OES name only with
healthy EGL. An Android release failure blocks the remaining releases
for that target. Outstanding listeners or Android objects block healthy
EGL teardown and release of display initialization. Renderer residue
also blocks healthy teardown. An unusable context can still be destroyed
to settle its own GL names.

### EGL and thread cleanup

After any bind attempt, even a failed one, require successful unbind on
the binding thread and observed `EGL_NO_CONTEXT`. Then attempt context and
pbuffer destruction independently. Destruction of the exact context settles
only its own names, even if later steps fail.

[AndroidEglPlatform](../src/main/kotlin/io/screenstream/capture/internal/capture/EglPlatform.kt)
serializes engine initialization and termination. A concurrent initializer
could otherwise see success during final termination. Pair each successful
`eglInitialize` with one eligible `eglTerminate`. A false return acquires
nothing. Interrupted initialization remains unproved. Release requires
confirmed acquisition and an absent or retired context and pbuffer.
Denial of initialization release is permanent.

Sharing depends on [Android loader reference counting](https://android.googlesource.com/platform/frameworks/native/+/android-17.0.0_r1/opengl/libs/EGL/egl_display.cpp#240)
and balanced independent clients outside this lock. Portable EGL makes
no such guarantee.

Under this Android model, a second owner with its own initialization of
the shared display must remain usable as the first retires, even if the
first cannot unbind its context.
[EglOwnerSharedDisplayTest](../src/test/kotlin/io/screenstream/capture/internal/capture/EglOwnerSharedDisplayTest.kt)
models texture name generation with a live binding across the first
owner's context destruction and after failed unbind.
Actual texture creation, native teardown and GPU completion remain unobserved.

After confirmed unbind, call `eglReleaseThread` last because
[later EGL calls can recreate thread state](https://registry.khronos.org/EGL/specs/eglspec.1.5.pdf).
Failure leaves a separate obligation. Never-bound setup needs no such call.
Preserve the binding during [inline loan returns](../docs/encoder-plugin.md#return-a-loan)
and [inline resumption of awaitStopped](../docs/usage.md#check-shutdown).

### Cleanup failures and thread exit

`CaptureOwner.retireResources` selects two results independently after
attempting eligible cleanup. Keep resources whose release remains unproved.

1. **Cleanup failure** checks listeners, display, binding check, renderer,
   targets, EGL and projection in order. A binding failure therefore
   outranks an earlier unregister failure.
2. **Unsafe residue** checks display, targets, renderer, EGL and projection
   in order.

Claim one `quitSafely()` call only after retirement was requested and
returned, ordinary work settled, result delivery finished and no revoked
Retire awaits acknowledgment. The claim conditions imply that a queued
accepted Retire alone need not delay quit after inline retirement returns.
Call outside the owner lock. Capture contains an `Exception` from the
call. The attempt gives no proof of thread exit.

## Verify a change

Follow the [local check procedure](testing.md#local-checks) for
[CaptureOwnerTargetReplacementTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerTargetReplacementTest.kt).
Inspect `ambiguousReplacementRequiresDisplayReleaseProofBeforeEitherTargetCanRetire`.
The modeled API 34 display accepts the new surface and then `setSurface`
throws.

1. Expect `InternalFailure` with `OwnerInvalidated` and the original cause.
   Verify no resize or detach and one display release attempt despite
   repeated retirement.
2. When release returns normally, each target's `Surface` and
   `SurfaceTexture` must be released exactly once.
3. When release throws, both targets must remain and healthy EGL teardown
   must stay blocked. Early release assumes a known attachment despite
   the missing replacement receipt.

This fixture checks local ownership decisions. Real GPU, display server
and compositor behavior remain outside its coverage.
