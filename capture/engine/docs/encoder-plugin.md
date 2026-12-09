[Usage](usage.md) · [Architecture](architecture.md) · Encoder plugin

# Implement a capture encoder

Implement `CaptureEncoder` and `EncoderSession` from `io.screenstream.capture.encoder`. The engine obtains
pixels from the authorized projection, transforms them, and writes them into the plugin's lent RGBA8888
buffers. The plugin owns input storage, processing and its results, scheduling, and physical retirement. The
engine observes only settlement and effects on capture.

## Attach one session

The host passes a `CaptureEncoder` to `ScreenCaptureEngine.createSession()`. The factory calls
`CaptureEncoder.createSession(isAdmissionOpen)` to attach one idle `EncoderSession` for the run. Allocate
physical input resources in `prepare()`. Settle any state the plugin created if its factory throws. A concrete
encoder may restrict an instance to one run.

`isAdmissionOpen()` is a live, synchronous, read-only check of ordinary run admission. It can be true before
capture starts or while capture is paused. Use the exact [revision status](#observe-capture-revisions) to
authorize work that needs a current frame. Plugin calls can arrive on different threads. Return promptly from
the hooks. The plugin schedules and bounds its deferred work and controls its cleanup.

## Observe capture revisions

The optional `onCaptureInputChanged(change)` hook runs on the engine's Control lane outside its locks. An
`Exception` thrown by this hook is offered as `InternalFailure` through terminal arbitration.
`Active(revision)` supplies the exact applied `CaptureRevision`, potentially before the first frame. Its
`outputInfo` is immutable. Sample its live `status` while reserving work. `Active` can authorize an exact
reservation. `Obsolete` means the revision is no longer current. `Closed` means ordinary run admission has
closed. A revision can already be obsolete when shutdown begins, and status can change before a notification
arrives. An operation that entered while authorized can still need to finish or settle after that change.

`Paused(imageContinuityLost, frameRateChanged)` can repeat before the next `Active`. The flags are independent.
An adopted change to source region, crop, rotation, mirror, output size, or color mode can break image continuity
even if the resulting dimensions or pixels match. Source or target invalidation can also break continuity.
The rate flag compares consecutive rates adopted on Control, including requests that never become active.
Any reuse of prior pixels requires its own currentness and image compatibility checks.

## Prepare an input layout

`prepare(layout, events)` starts one preparation. Return promptly and report `events.prepared()` for readiness
or `events.prepared(EncoderInputFailure(problem, cause))` for failure exactly once, inline or later. The engine
uses readiness only after the invocation returns normally and it receives the matching success report. If
`prepare()` throws, the engine ignores its `prepared()` reports. A caught `Exception` fails that preparation with
`InternalFailure` and retains the original cause.

The engine checks readiness for the exact definitive plan's layout, even when dimensions match a previous plan.
Be prepared for another `prepare()` with the same dimensions. The plugin can reuse compatible physical
resources. Before reporting readiness, physically settle any incompatible old resources and make the requested
layout ready to lend. A failed replacement or a preparation that completes after cutoff can leave resources for
the plugin to retire.

`Rgba8888Layout` describes positive pixel dimensions and an opaque, top-down image in R, G, B, A byte order.
Rows are unpadded. `rowByteCount` is `widthPx × BYTES_PER_PIXEL`, where `BYTES_PER_PIXEL` is `4`, and `byteCount`
is `rowByteCount × heightPx`. Both counts must fit in `Int`. `Rgba8888Layout.create()` throws
`IllegalArgumentException` for nonpositive dimensions and `ArithmeticException` for out-of-range byte counts.
`hasSameDimensionsAs()` compares width and height. Different shapes can have the same byte count. See
[color assumptions and limits](usage.md#color-assumptions-and-limits) for the pixels written by the engine.

Each `EncoderInputEvents` applies to its exact preparation or prepared layout and can be called from any thread.
Use `inputAvailable()` when that prepared layout can lend again. The engine accepts an availability signal only
while its preparation is the ready layout. Accepted signals can coalesce and prompt the engine to recheck current
capture and input readiness. Use `failed(cause)` to offer a failure of that preparation or layout.
It is separate from the required `prepared` result.

## Lend and return an input buffer

The engine decides to call `prepare()` or `tryBorrow()` while ordinary admission is open. Borrowing also
requires the exact layout to be ready. Admission can close before either call enters. Return promptly with an
`EncoderInputResult.Borrowed`, `Busy` when input is temporarily unavailable, or `EncoderInputFailure` when
borrowing fails. After `Busy`, signal the matching prepared layout's `inputAvailable()` when it can lend
again. The engine can reconsider the latest source opportunity on that wake. Newer source images can replace it.

Pass the exact `ByteBuffer` to the protected `EncoderInputResult.Borrowed` constructor. At lending, the buffer
must be direct and writable, with position zero and limit and capacity both equal to `layout.byteCount`.
The plugin keeps the buffer and its backing storage accessible and gives the engine exclusive access until
handback. Keep the buffer's contents, position, and limit untouched during the loan. A duplicate, slice, or
read-only view can share the same backing storage and is subject to the same exclusive access rule.

The engine uses `submit(revision, presentationTimeNs, onComplete)` for a filled read that is current at the
settlement decision. It calls `submit` outside its session lock, so the revision can become obsolete or
ordinary admission can close between that decision and entry to `submit`. Check `revision.status` while
reserving new work for those pixels. If the status is no longer `Active`, the plugin can return `Settled`
without processing the pixels.

`revision.outputInfo` describes those pixels. `presentationTimeNs` is the elapsed-realtime nanosecond sample
used to grant the installed read. The engine samples it before borrowing and latches the source image later.
Elapsed realtime includes deep sleep. Read or copy the pixels while you own their storage. If processing keeps
pixels beyond reuse of the carrier, copy them into owned storage together with the applied descriptor and
timestamp. See
[Android's elapsed realtime clock](https://developer.android.com/reference/android/os/SystemClock#elapsedRealtimeNanos()).

The engine calls `discard()` for a loan it is returning unused, including when the read failed or became
obsolete. Once a read is installed, the matching physical return or definite rejection before entry permits
handback. A replacement request, cancellation, or stop alone leaves the loan outstanding. A late discard can
run on the thread that reports the read return.

| Handback | Result and responsibility |
| --- | --- |
| `submit` or `discard` returns `EncodingInputSettlement.Settled` | Successful synchronous handback. The plugin can consume filled pixels synchronously inside `submit`. No deferred work or callback remains for this loan. |
| `submit` or `discard` returns `EncoderInputFailure` | Immediate handback failure. A normal return releases the engine's loan slot. The plugin still owns any resources whose release is unproved. |
| `submit` returns `EncodingInputSettlement.Transferred` | The engine's loan ends. The plugin owns deferred work and its exact settlement. When the work settles or its failure is known, invoke the supplied `onComplete` once with `Settled`, `TargetReadinessInvalidated`, or `EncoderInputFailure`. The callback can run before `submit` returns `Transferred`. |

`discard()` returns an `EncodingInputSettlement.Immediate` and has no asynchronous result callback. A throwing
`submit` or `discard` leaves the engine's loan slot reserved. Transfer alone gives no progress or callback
delivery guarantee. During an ordinary run, until the engine consumes the exact deferred result it starts no new
borrow and no physical capture or encoder-layout reconfiguration, including another `prepare()`. The plugin
remains responsible for the work and carrier even if the engine ends the run before consuming that result. Make
any state required by the reported outcome visible before invoking `prepared()` or `onComplete`. Once the
corresponding method has returned, the engine can act on the report before the callback returns. Keep calls and
callbacks safe across the engine's calling lanes, including late cleanup on the read-returning thread.
[Production internals](../internal/01-session/03-production.md#read-bridge-and-production-progression)
explain the exact handback rules.

## Report failures and diagnostics

- Use `EncoderInputFailure(problem, cause)` for preparation, borrowing, immediate handback, or deferred processing failure. The `problem` is stable and the optional cause supplies diagnostic context. A current failure can enter [terminal selection](usage.md#lifecycle-states). An obsolete per-frame failure can be ignored. A failed result alone supplies no evidence that retained resources were released.
- `TransferredInputResult.TargetReadinessInvalidated` reports that the transferred work finished and input readiness must be reestablished before another borrow. That result can affect the live layout even when the frame that reported it has become obsolete.
- `EncoderInputEvents.failed(cause: Exception)` offers `InternalFailure` while its exact preparation is pending or is the current prepared layout and ordinary admission is open. Availability and failure signals from retired preparations cannot change current readiness.
- `CaptureRevision.reportFailure(problem, cause)` offers a **session-wide** terminal failure. It can enter terminal selection even if the revision is obsolete. Use the preparation event or exact loan result for scoped failures.
- `CaptureRevision.reportDiagnostic(source, eventName, message, cause)` adds best-effort context to the [diagnostic flow](usage.md#diagnostics). Use the stable `ScreenCaptureProblem` and operation results to interpret outcomes.

Use explicit results for expected failures. The engine handles thrown `Exception`s at the operation boundaries described above. If `CaptureEncoder.createSession()` throws, the failure propagates to the factory caller. When the engine invokes a session or loan hook, an `Error` or other throwable outside `Exception` escapes that boundary and supplies no session result or cleanup receipt. If it reaches Android’s default uncaught-exception handler on an engine thread, the host process can terminate. A cause supplied in a failure report is diagnostic data. See [session failure boundaries](../internal/01-session/01-session.md#exception-and-cancellation-boundaries).

## Cut off and close the encoder session

The engine closes admission to new preparation and loans when the run begins ending. `requestCutoff()` must
promptly fence entry to new plugin work, including queued processing, later preparation setup, and queued
downstream delivery. The default no-op suits synchronous implementations driven entirely by engine calls.
Override it if your work can enter independently. Entered work can finish. Report the exact result for every
transferred input, including when cutoff prevents queued work from entering. If cancellation settles the input
successfully, report `Settled` after releasing it.
After settling a displaced layout, recheck cutoff before entering successor setup. Any resources created by
already entered setup remain with the plugin.

The engine attempts cutoff before the terminal claim. The hook can run on the stopping caller's thread before
Control takes over. A caught `Exception` ends the attempt and allows logical termination to proceed, but normal
close dispatch requires cutoff to return normally. If a required invocation never returns, logical stop can
remain pending.

Normal shutdown dispatches `requestClose()` off Control after cutoff returns normally, pending preparation
settles, and any engine-held loan returns. This also applies to a session whose capture never started. If engine
factory construction fails after creating the idle encoder session, the engine can instead close admission and
call `requestClose()` directly.

Return promptly from `requestClose()`. Retain displaced resources and transferred work until their actual
settlement and release. A pending preparation or unreturned loan can defer close dispatch indefinitely. The
engine makes at most one close request, and it may make none, for example after a throwing cutoff or a rejected
close dispatch. A failed attempt supplies no release evidence. Successful
[logical stop](usage.md#stop-a-capture-run) confirms the run's completion boundary and the projection-stop
return. The plugin uses its own settlement evidence for physical release. See
[session retirement](../internal/01-session/01-session.md#retirement-and-later-sessions).
