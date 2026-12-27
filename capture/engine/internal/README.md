# Maintaining Capture Engine

Capture Engine turns an authorized Android projection into RGBA frames.
The [sink](../docs/encoder-plugin.md) lends the engine a buffer for each read
and keeps ownership. The engine can return it without submitting an image.

See the [capture example](../docs/usage.md#run-a-capture-session) and
[how capture works](../docs/architecture.md).

## Find the code for a change

| Symptom | Guide | Source | First check |
| --- | --- | --- | --- |
| `start()` still waits after `Active` | [Readiness after publication](session.md#publication-and-readiness) | [SessionCoordinator](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) | [SessionActiveSettlementTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionActiveSettlementTest.kt) |
| The session stopped for an unexpected reason | [Terminal selection](session.md#terminal-selection) | [SessionLifecycle](../src/main/kotlin/io/screenstream/capture/internal/session/SessionLifecycle.kt) | [SessionTerminalSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTerminalSelectionTest.kt) |
| `awaitStopped()` failed | [Shutdown and retirement](session.md#shutdown-and-retirement) | [TerminalReceipt](../src/main/kotlin/io/screenstream/capture/internal/session/TerminalReceipt.kt) | [TerminalReceiptTest](../src/test/kotlin/io/screenstream/capture/internal/session/TerminalReceiptTest.kt) |
| An accepted update leaves the output unchanged | [Request adoption](configuration.md#request-adoption) and [recovery](configuration.md#suspension-and-recovery) | [SessionConfiguration](../src/main/kotlin/io/screenstream/capture/internal/session/SessionConfiguration.kt) | [SessionCoordinatorUpdateTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionCoordinatorUpdateTest.kt) |
| Display metrics disappear | [Display observation](metrics.md#display-observation) | [DisplayMetricsObservation](../src/main/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsObservation.kt) | [DisplayMetricsSelectionTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsSelectionTest.kt) |
| A subscription stays open | [Completion](metrics.md#completion-and-failure) and [cleanup](metrics.md#close-and-resource-release) | [MetricsAttachment](../src/main/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachment.kt) | [MetricsAttachmentTest](../src/test/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachmentTest.kt) |
| The next read stalls | [Pacing](frames.md#pacing-and-backpressure) or [deferred work](frames.md#deferred-completion-and-shutdown) | [FrameProduction](../src/main/kotlin/io/screenstream/capture/internal/session/frame/FrameProduction.kt) | [SessionFrameBackpressureTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionFrameBackpressureTest.kt) |
| A successful read is discarded | [Submit or discard](frames.md#choosing-submit-or-discard) | [selectReturnedReadLocked](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) | [SessionReadCurrentnessTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionReadCurrentnessTest.kt) |
| A read returns after stop | [Outstanding work](frames.md#outstanding-work-at-shutdown) | [CaptureLink](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt) | [SessionLateCompletionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionLateCompletionTest.kt) |
| The drop count looks wrong | [Capture accounting](frames.md#capture-accounting) | [FrameProduction](../src/main/kotlin/io/screenstream/capture/internal/session/frame/FrameProduction.kt) | [SessionTerminalFrameAccountingTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionTerminalFrameAccountingTest.kt) |
| A display or graphics resource survives stop | [Target replacement](capture.md#target-replacement) and [retirement](capture.md#physical-retirement) | [CaptureOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureOwner.kt) | [CaptureOwnerRetirementTest](../src/test/kotlin/io/screenstream/capture/internal/capture/CaptureOwnerRetirementTest.kt) |
| The output dimensions are wrong | [Geometry and sizing](image-pipeline.md#geometry-and-output-size) | [SessionPlanResolution](../src/main/kotlin/io/screenstream/capture/internal/session/SessionPlanResolution.kt) | [SessionPlanResolutionTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionPlanResolutionTest.kt) |
| The size is right but pixels are wrong | [Sampling](image-pipeline.md#inverse-mapping-and-sampling) and [raw pixels](image-oracles.md#compare-every-pixel) | [GlesRenderer](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt) | [GlesRendererRawPixelTest](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/GlesRendererRawPixelTest.kt) |
| A projected frame looks stale | [Freshness and tolerances](image-oracles.md#check-a-projected-frame) | [ProjectionImageOracle](../src/androidTest/kotlin/io/screenstream/capture/ProjectionImageOracle.kt) | [ProjectionRegionAndCropTest](../src/androidTest/kotlin/io/screenstream/capture/ProjectionRegionAndCropTest.kt) |
| A public signature changed | [Check the public API](testing.md#check-the-public-api) | [ScreenCaptureSession](../src/main/kotlin/io/screenstream/capture/ScreenCaptureSession.kt) | Compile a separate Kotlin consumer. |

## Follow one frame

1. On a [Control turn](session.md#control-turns-and-dispatch), reconcile settings
   and metrics. Wait for [Capture and the sink](configuration.md#physical-convergence)
   to match the definitive plan. Check [target reuse](image-pipeline.md#checking-the-retained-target)
   in [CapturePlan](../src/main/kotlin/io/screenstream/capture/internal/capture/CapturePlan.kt) if the surface stays the same.
2. Publish `Active`, then [recheck readiness](session.md#publication-and-readiness).
   An inline collector can change the request before publication returns.
3. With an image available, Control [checks pacing and borrows](frames.md#pacing-and-backpressure)
   one buffer. `Busy` preserves the opportunity. Installing the read commits the grant.
4. Capture [acquires the latest image](capture.md#source-opportunities-and-readback),
   draws it and reads the pixels into the loan. It reports the result through [CaptureLink](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt).
5. Control [returns the loan](frames.md#returning-the-loan) through `submit` only for
   an eligible, successful fill. It discards other matching returns. After terminal
   freeze, an exact late return triggers one discard attempt on the reporting thread.
   The outcome and final statistics stay frozen.

## Execution and ownership

[SessionBootstrap](../src/main/kotlin/io/screenstream/capture/internal/session/SessionBootstrap.kt) starts two Handler threads per session. Bootstrap owns the
projection until the first Control task transfers it to Capture.

| Runs on | Work | Owner |
| --- | --- | --- |
| Control thread | Process requests and results, check readiness, pace reads and call the sink for input changes, preparation, borrowing and ordinary loan returns. | [SessionCoordinator](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) and [SinkBinding](../src/main/kotlin/io/screenstream/capture/internal/session/SinkBinding.kt) |
| Capture thread | Serialize projection and graphics work. `Open` sets up capture, `Apply` changes the plan, `Read` attempts to fill a loan and `Retire` requests cleanup. A failure can trigger cleanup earlier. | [CaptureOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureOwner.kt) |
| App’s main Looper | Receive projection callbacks and built-in display notifications. | [ProjectionOwner](../src/main/kotlin/io/screenstream/capture/internal/capture/ProjectionOwner.kt) and [DisplayMetricsObservation](../src/main/kotlin/io/screenstream/capture/internal/metrics/DisplayMetricsObservation.kt) |
| Shared workers | Start the session threads, run startup checks, serialize metrics attachment through [one slot per attachment](metrics.md#worker-slots) and handle normal sink close. | [AndroidCaptureRuntime](../src/main/kotlin/io/screenstream/capture/internal/runtime/AndroidCaptureRuntime.kt) dispatches work for each owner. |
| Shared timer | Hand [deadline checks](session.md#startup-deadline) to workers so a blocked check leaves the timer available. | [AndroidCaptureRuntime](../src/main/kotlin/io/screenstream/capture/internal/runtime/AndroidCaptureRuntime.kt) |

Callers and callbacks can change session decisions on their own threads.
Before Control takes over, cutoff and terminal publication can run inline.

## What the lock protects

The coordinator uses `sessionGate` to combine lifecycle, configuration and
frame decisions. A callback can arrive before its initiating call returns.

| Rule | What breaks |
| --- | --- |
| Hold `sessionGate` for shared decisions, publication reservations, sink bookkeeping and all `FrameProduction` calls. Read the immutable metrics snapshot directly. | A stale readiness decision could authorize a read after a pause. |
| Nest only the Bootstrap lock for ownership decisions or the Capture lock for projection adoption, one at a time. Release owner locks before calling the coordinator. | Inverted lock order can deadlock a callback against Control. |
| Keep platform calls, sink hooks, clocks, dispatch, waits, payload copies, cleanup and Flow assignments outside the gate. | A sink holding its own lock can wait for the gate while Control waits for that sink. |
| Match each operation and recheck admission, configuration and owner health before committing dependent work. An obsolete result can still settle a loan or reveal an owner failure. | The engine could submit stale pixels or lose track of a loan. |
| Distinguish queue acceptance, entry, result and release. Require the resource owner to confirm that use has ended. | Reusing a loan too early can let a running read overwrite its next user's pixels. |

## Verify a change

[Choose a check](testing.md#choose-a-check) and follow the [contract-test rules](testing.md#contract-test-rules).
Before using a device, review the [device requirements](testing.md#device-requirements).
For pixel changes, [compare every pixel](image-oracles.md#compare-every-pixel)
with [RawPixelOracle](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/RawPixelOracle.kt).
Use [real projection](image-oracles.md#real-projection-rgba) to check freshness.

For example, [SessionReadCurrentnessTest](../src/test/kotlin/io/screenstream/capture/internal/session/SessionReadCurrentnessTest.kt)
changes the output during a read at 10 fps. In
`outputUpdateDuringReadDiscardsTheFillAndPreservesCadence`, expect one discard of the original
loan and no submission of its pixels. The next grant comes exactly 100 ms after the first.
An earlier borrow would violate the rate limit.
