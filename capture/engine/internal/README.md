# Maintaining Capture Engine

[Find the code for a change](#find-the-code-for-a-change) or start with [execution and ownership](#execution-and-ownership) for a first read. The [architecture overview](../docs/architecture.md) shows how the components fit together.

## Find the code for a change

1. **[Session](01-session.md)** — Why is `start()` still pending after `Active`? Check [publication and readiness](01-session.md#publication-and-readiness) in [`SessionCoordinator`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt). For a failed `awaitStopped()`, check [shutdown and retirement](01-session.md#shutdown-and-retirement).

2. **[Configuration](02-configuration.md)** — Why did the session accept new settings without changing the output? Trace [request adoption](02-configuration.md#request-adoption), geometry and [recovery](02-configuration.md#suspension-and-recovery) in [`SessionConfiguration`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionConfiguration.kt).

3. **[Metrics](03-metrics.md)** — Why did measurements disappear? Check [display observation](03-metrics.md#display-observation) and how [`MetricsAttachment`](../src/main/kotlin/io/screenstream/capture/internal/metrics/MetricsAttachment.kt) handles [completion and failure](03-metrics.md#completion-and-failure). For a subscription that stays open, trace [close and resource release](03-metrics.md#close-and-resource-release).

4. **[Frames](04-frames.md)** — Why was a successful read discarded? [`selectReturnedReadLocked`](../src/main/kotlin/io/screenstream/capture/internal/session/SessionCoordinator.kt) matches the read to its loan before choosing [submit or discard](04-frames.md#choosing-submit-or-discard). For pacing and statistics, see [`FrameProduction`](../src/main/kotlin/io/screenstream/capture/internal/session/frame/FrameProduction.kt). If the next frame stalls, check [deferred completion](04-frames.md#deferred-completion-and-shutdown).

5. **[Capture](05-capture.md)** — Which resources can Capture release safely? Follow [`CaptureOwner`](../src/main/kotlin/io/screenstream/capture/internal/capture/CaptureOwner.kt) through [target replacement](05-capture.md#target-replacement) and [physical retirement](05-capture.md#physical-retirement) of the projection and EGL resources.

6. **[Image pipeline](06-image-pipeline.md)** — Where did the image diverge from the request? Check [output sizing](../src/main/kotlin/io/screenstream/capture/internal/session/SessionPlanResolution.kt), [target reuse](../src/main/kotlin/io/screenstream/capture/internal/capture/CapturePlan.kt) or [sampling and color](../src/main/kotlin/io/screenstream/capture/internal/capture/GlesRenderer.kt).

7. **[Testing](07-testing.md)** — Which checks establish the behavior? [Choose a check](07-testing.md#choose-a-check), follow the [contract-test rules](07-testing.md#contract-test-rules) for deterministic scheduling and review [device requirements](07-testing.md#device-requirements).

8. **[Image oracles](08-image-oracles.md)** — Why does a correctly sized frame fail a checkpoint? For [raw pixels](../src/androidTest/kotlin/io/screenstream/capture/internal/capture/RawPixelOracle.kt), [compare every pixel](08-image-oracles.md#compare-every-pixel). For [projected content](../src/androidTest/kotlin/io/screenstream/capture/ProjectionImageOracle.kt), check [freshness and tolerances](08-image-oracles.md#check-a-projected-frame).

## Execution and ownership

[Bootstrap](../src/main/kotlin/io/screenstream/capture/internal/session/SessionBootstrap.kt) starts two `Handler` threads per session on a shared worker.

1. **Control** runs coordinator turns. Each turn processes pending requests and results, checks readiness and decides which work to start. Control paces reads and calls the sink for input changes, preparation, borrowing and ordinary loan return.
2. **Capture** serializes projection and graphics operations. It handles four commands. **Open** sets up the initial capture path. **Apply** installs a changed plan. **Read** attempts to fill the borrowed buffer. **Retire** requests cleanup, which may already have run on Capture after a failure.

The app’s **main Looper** receives projection callbacks and built-in display notifications. The [shared runtime](../src/main/kotlin/io/screenstream/capture/internal/runtime/AndroidCaptureRuntime.kt) supplies workers for metrics and normal sink close. Metrics serializes attachment work through a [single task slot](../src/main/kotlin/io/screenstream/capture/internal/runtime/SerialTaskSlot.kt). A shared timer hands startup checks to workers so a blocked check leaves the timer available.

Callers and callbacks can change session decisions on their own threads. Before Control takes ownership, cutoff and terminal publication can run inline. A late read can trigger `discard` on the thread reporting the result.

### What the session gate protects

The coordinator combines decisions from `SessionLifecycle`, `SessionConfiguration` and `FrameProduction`. [`CaptureLink`](../src/main/kotlin/io/screenstream/capture/internal/session/CaptureLink.kt) correlates capture results and [`SinkBinding`](../src/main/kotlin/io/screenstream/capture/internal/session/SinkBinding.kt) tracks the attached sink. Only the resource owner can establish when use has ended.

1. Hold `sessionGate` for shared decisions, publication reservations, sink bookkeeping and all `FrameProduction` calls. Read the immutable metrics snapshot directly. Nest only the bootstrap lock for ownership decisions or the capture lock for projection adoption, one at a time. Release owner locks before calling back into the coordinator.
2. Keep platform calls, sink hooks, clocks, dispatch, waits, payload copies, cleanup and Flow assignments outside the gate. A callback may arrive before its initiating call returns.
3. Match the exact operation and recheck admission, configuration and owner health before committing dependent work. A successful post proves queue acceptance. Entry, a recorded result and resource release each require separate evidence. An obsolete result can still reveal an owner failure or settle a loan.

### Follow a frame through the engine

Start with [a Control turn](01-session.md#control-turns-and-dispatch). Follow how [Capture and the sink converge on a plan](02-configuration.md#physical-convergence), then see why Control [rechecks readiness](01-session.md#publication-and-readiness) after publishing `Active`. Continue with [when a frame can start](04-frames.md#when-a-frame-can-start) and [who returns the loan](04-frames.md#returning-the-loan).

## Check the public API

External Kotlin callers create a [`ScreenCaptureSession`](../src/main/kotlin/io/screenstream/capture/ScreenCaptureSession.kt) through `create` with a context or metrics source, a projection and a sink. Keep the constructor private and the coordinator factory internal.

Review the [SDK overview](../README.md), [host guide](../docs/usage.md) and [sink contract](../docs/encoder-plugin.md) alongside the declarations. Host and [sink](../src/main/kotlin/io/screenstream/capture/sink/) signatures must expose only public types from `io.screenstream.capture`, `io.screenstream.capture.sink`, the platform and dependencies.

Inspect the [library build](../build.gradle.kts) and declarations. Check both overloads and inaccessible construction paths from a separate Kotlin consumer. [Module tests can see internal declarations](https://kotlinlang.org/docs/visibility-modifiers.html#modules).
