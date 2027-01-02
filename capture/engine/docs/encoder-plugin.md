# Implement an RGBA sink

Use an `RgbaSink` to inspect, encode or deliver transformed screen pixels. Your sink lends the engine a
buffer, then gets it back with a frame to process or a request to discard it. You own the storage and
decide how long to keep the pixels.

## Consume a frame synchronously

Start with `redSampleSink` in the [capture example](usage.md#run-a-capture-session).
Create the sink before acquiring the projection and pass it to `ScreenCaptureSession.create`.
Supply a positive `maxFrameBytes` that covers the largest expected output and a fast,
nonblocking `onSample` callback that never throws.

The example allocates one direct buffer per preparation. The engine borrows at most one
buffer at a time per session. The callback finishes inside `submit`, so the sink can lend
the same buffer again. If the status check finds an inactive revision, the sink skips the callback.
It has no independent work to cut off or external resources to close.

To sample the center of the transformed image instead of the top-left pixel, add
`import io.screenstream.capture.sink.Rgba8888Layout` to the example. In `redSampleSink`,
inside `submit`, replace only `val red = buffer.get(0).toInt() and 0xff` with these lines.

```kotlin
val layout = input.layout
val x = layout.widthPx / 2
val y = layout.heightPx / 2
val offset = y * layout.rowByteCount + x * Rgba8888Layout.BYTES_PER_PIXEL
val red = buffer.get(offset).toInt() and 0xff
```

For a 1280 × 720 output this reads pixel (640, 360), counting from zero.
The absolute read leaves the buffer position unchanged. The callback can keep the
red value (0–255), applied output description and read grant time without retaining the buffer.

The example rejects layouts larger than `maxFrameBytes`. Rejecting the current preparation
with `ResourceExhausted` can fail startup or end the run. A graphics limit can instead
[suspend capture](settings.md#respond-to-a-capture-problem) with the same problem.
Only a suspended session can accept a retry.

Keep synchronous setup small. The limit applies per buffer. Old buffers can still await
reclamation, and allocation can fail even within the limit. For expensive setup, prepare
asynchronously and reuse compatible storage.

## Attach a sink session

`ScreenCaptureSession.create` calls `sink.attach(isAdmissionOpen)` synchronously. Return one idle
`RgbaSession` for the run. A sink may restrict an instance to a single run. If attachment throws, clean
up any state you created before letting the failure propagate to the factory caller.

Hooks can run on different threads. Return promptly and bound any work you schedule. The
`isAdmissionOpen` function tells you whether the run still accepts new work. It can return true before
startup or during a pause. For a particular frame, check its [revision](#return-a-loan). The engine can
reserve a preparation or borrow while admission is open and invoke the hook after it closes.

You can call `isAdmissionOpen()` and read `CaptureRevision.status` while briefly holding your sink's
private lock. Both checks can wait for the session lock. Neither calls into the sink. Each check
gives a separate snapshot that can become stale immediately. Release your lock before
[reporting completion](#settle-deferred-work).

## Prepare and lend storage

The engine calls `prepare(input)` with the layout it needs. The function you pass to `input.ready` is
the lender. The engine calls it later, when it needs a buffer for a read.

Within one capture run, `prepare` calls never overlap. If a call returns normally, the engine waits
for that input's `ready` or `reject` report before calling `prepare` again, even if a newer request
supersedes the old one. The next `prepare` can begin before the reporting call returns.

1. Inspect `input.layout`. An `Rgba8888Layout` describes opaque pixels in top-down, unpadded rows with
   four bytes per pixel in R, G, B, A order. Use `rowByteCount` and `byteCount` for storage. Compare both
   dimensions for shape because different images can occupy the same byte count. See
   [output settings and color limits](settings.md#size-and-transform-the-image).
2. Retire incompatible resources and make the requested layout ready to lend. Even identical dimensions
   can require a fresh preparation. Replacement or invalidation revokes the old lender for new borrows.
   Closing admission also revokes it before `requestCutoff()` runs. The engine can still invoke the
   lender for a borrow it already reserved. The sink remains responsible for displaced resources if
   replacement fails.
3. Report `input.ready(lender)` or `input.reject(failure)` exactly once, inline or later, even if shutdown
   intervenes. Borrowing requires both a normal return from `prepare` and readiness from this exact
   preparation. If `prepare` throws, the engine ignores its readiness and rejection reports. Duplicate
   reports can fail the run.

### Lend a buffer or signal backpressure

Return an `RgbaLoan` with the exact writable direct `ByteBuffer` at position zero and both limit and
capacity equal to `layout.byteCount`. Keep that buffer and its backing storage accessible. The engine
has exclusive access until it calls `submit` or `discard`. Leave the pixels, position and limit untouched.
This rule extends to [duplicates, slices and read-only views](https://developer.android.com/reference/java/nio/ByteBuffer)
that share the storage.

If the buffer fails validation before the engine commits to a read, the engine calls `discard()`
without reading, advancing cadence or counting a frame or drop. The invalid buffer can end the run
with `InternalFailure`. An `InputFailure` returned by that discard takes priority. The engine ignores
both failures if the operation is obsolete or admission has closed by the time it checks the result.

If [`discard()` throws an `Exception`](#report-failures-and-diagnostics), the loan remains unresolved
and the run can fail even for obsolete work. Changing the buffer's position or limit during a read
can cause the read to fail even after the engine has written pixels.

If borrowing fails, return `InputFailure`. For a temporary shortage, return `BorrowResult.Busy`.
The engine retains the opportunity to read without polling or advancing capture cadence. It can use a
newer image when it retries.

Call the same preparation's `inputAvailable()` when you can lend again. Only the installed preparation
can prompt a retry this way. Signals can coalesce, and other session activity can also prompt a borrow
attempt. An availability signal cannot [complete a deferred frame](#settle-deferred-work).

## Return a loan

> [!IMPORTANT]
> Your sink regains access to the buffer when `submit` or `discard` begins. The engine's loan ends
> when the hook returns normally, even if it returns `InputFailure` or `Handback.Deferred`. Throwing
> leaves the loan unresolved and prevents [`requestClose()`](#cut-off-and-close).

Once the engine commits to a read, it must wait for that exact read to return or for proof that
the read never started and can no longer start. A settings change, cancellation or stop can leave
the read outstanding.

1. The engine calls `discard()` for an unused loan, including after a failed or obsolete read. Skip
   processing and settle the loan synchronously. A late discard can run on the thread reporting the
   read return, even after logical shutdown. The engine's EGL context may still be current on that
   thread. Leave the context and binding untouched. Use your sink's own thread and context for
   graphics cleanup.
2. The engine calls `submit(frame)` for a successful fill it selected while the run was open and the
   revision was current. It releases its lock before calling the hook, so a settings change or stop
   can take effect first. Check `frame.revision.status` when reserving new processing. Only `Active`
   permits it.

For `Obsolete` or `Closed`, you can return `Handback.Done` without using the pixels. `Obsolete` means
the revision is no longer eligible. `Closed` means the run stopped admitting work without superseding
this configuration.

| Result | When storage can be reused | Required action |
| --- | --- | --- |
| `BorrowResult.Busy` when borrowing | No loan was made. | Call [`inputAvailable()`](#lend-a-buffer-or-signal-backpressure) on the same preparation when you can lend again. |
| `Handback.Done` after synchronous processing or discard | On return if no one still uses the storage. | No completion report. |
| `Handback.Done` with pixels retained after `submit` | Only after the last user releases the storage or switches to a copy. | Withhold that buffer from lending. No completion report. |
| `Handback.Deferred` from `submit` | Keep storage unavailable while in use. The engine waits for completion before borrowing again. | [Report exactly once](#settle-deferred-work) on that `FrameSubmission`, even after cutoff or close. |
| `InputFailure` from the lender, `submit` or `discard` | A failed borrow makes no loan. After handback, wait for all users to finish. | Final result. No completion report. |

A sink can finish a loan before encoding finishes. For example, the
[JPEG](../../encoder-jpeg/docs/architecture.md#where-frames-can-be-skipped) and
[VNC](../../encoder-vnc/docs/architecture.md#where-frames-can-be-skipped) encoders
return `Done` and can respond to the next borrow with `Busy`. This lets each sink
control its own queue without making capture wait for a deferred result.

Keep the pixels paired with their immutable `frame.revision.outputInfo` and `frame.readGrantTimeNs`.
The engine samples [elapsed realtime](https://developer.android.com/reference/kotlin/android/os/SystemClock)
in nanoseconds, including deep sleep, before borrowing. It latches the source image later. To retain
pixels, keep their storage out of circulation while in use or copy them before lending it again.

### Reuse across changes

The optional `onCaptureInputChanged` hook runs on the session's control thread outside engine locks.
`CaptureInputChange.Active` can arrive before the first frame. Status can change before the next
notification. A superseded configuration stays obsolete after stop. Work already admitted still needs
to finish or be cancelled and settled.

`Paused` can repeat. For settings changes, its independent flags compare consecutive adopted requests,
even ones that never became active. A rate change sets `frameRateChanged`. A change to image settings
or a loss of continuity at the source or target sets `imageContinuityLost` even if dimensions and pixels match.
Track continuity across **every** pause. A later pause with `imageContinuityLost` set to
false cannot restore continuity lost earlier. Before reusing pixels, check that continuity
held throughout, the destination revision is active and your delivery and processing
settings allow reuse. Compare plans with `hasSameImageConfigurationAs`, which ignores
only frame rate.

If you discard a compatible image during a pause, a static screen can leave you
[waiting indefinitely for a new frame](settings.md#check-which-settings-took-effect).

## Settle deferred work

During capture, `Handback.Deferred` blocks new borrows and physical reconfiguration until the engine
consumes the matching completion. Keep the worker independent of the next loan or preparation so it can
finish while the engine waits.

Call `frame.complete()` on success or `frame.complete(failure)` as soon as failure is known.
If work finished but the layout must be prepared again, call `frame.completeAndInvalidateReadiness()`
instead. Even an obsolete frame can invalidate readiness for the current layout.

Preparation and completion reports can come from any thread. An early completion counts only after
`submit` returns `Deferred` normally. Duplicate completions or a report paired with an immediate result
can fail the run. Make the reported state visible first. Once the corresponding hook has returned,
the engine can act before your reporting call returns.

### Cancel queued work

Suppose `submit` queues a frame for a worker. Admit it only if cutoff has not begun and
`frame.revision.status` is `Active`. Check cutoff again when the worker claims the frame.
One approach is to guard admission, the claim and cutoff with the same lock. Give each
frame a single owner.
**Report completion outside the lock.**

1. **Dispatch fails.** If `submit` withdraws the item and proves no one has claimed it
   or can still process or report it, return `InputFailure` without calling `complete`.
   Otherwise return `Handback.Deferred`. The owner reports exactly once.
2. **Cutoff wins before the claim.** Block new work and remove the item without waiting
   for the worker. The cancelling code ends the queue’s use of the buffer and calls
   `frame.complete()` once. Return `Handback.Deferred` even if cancellation has already
   completed the frame.
3. **The worker claims the frame.** Return `Handback.Deferred` from `submit`. Only the
   worker reports the result. If cutoff has begun or `isAdmissionOpen()` returns false at the claim,
   skip processing and call `frame.complete()`. Otherwise, admitted work can finish with
   its original `outputInfo` and `readGrantTimeNs` even if the revision is now `Obsolete`.
   Skipping a frame after only a rate change can leave a static screen without another
   update. If you skip it, still call `frame.complete()`.

   On success, call `frame.complete()` after the last pixel access. On failure, call
   `frame.complete(failure)` promptly and withhold storage until cleanup finishes.
   Do not wait for a new revision before completing the frame. Before starting separately
   queued delivery, recheck cutoff and the [reuse conditions](#reuse-across-changes),
   including an `Active` destination revision.

## Report failures and diagnostics

Use `InputFailure(problem, cause)` for one operation or layout. The diagnostic cause is optional.
Sinks must not report `VirtualDisplayUnavailable`.

| Scope | Report with | Possible effect |
| --- | --- | --- |
| One operation | `input.reject(failure)` for preparation, `InputFailure` as the borrow or return result, or `frame.complete(failure)` for deferred work. | A current failure can end the run. The engine can ignore obsolete failures. |
| One layout | `input.reportLayoutFailure(failure)`. A pending preparation still requires `ready` or `reject`. | While admission is open and the preparation is pending or installed, the report can end the run even after a newer request. |
| Entire run | `revision.reportSessionFailure(problem, cause)` | Even an obsolete revision can report a failure that ends the run. |

If storage allocation fails during preparation and you can report it safely, call
`input.reject(InputFailure(ScreenCaptureProblem.ResourceExhausted))` and return normally.
If an installed layout can no longer obtain required storage, call
`input.reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted))`.
Either can fail startup or end the run without suspending capture.

An `Exception` from preparation or borrowing becomes an `InternalFailure` for that operation.
An `Exception` from `onCaptureInputChanged` can fail the run with `InternalFailure`. The same applies
to `submit` and `discard` even for an obsolete frame. An early completion cannot resolve a
[loan](#return-a-loan) if `submit` throws. An eligible read failure or selected read dispatch rejection
takes priority over the associated discard failure.

An `Error`, including an uncaught `OutOfMemoryError` from allocation, escapes hook handling.
The engine cannot guarantee cleanup for throwables outside `Exception`. An uncaught throwable
on an engine thread can [terminate the app process](https://developer.android.com/topic/performance/issues/crash).

Use `ScreenCaptureProblem` for decisions. Causes and `revision.reportDiagnostic` provide
best-effort context. The engine drops a report if the source, event name or message is
empty, or the message exceeds 224 UTF-16 code units. [Diagnostic events](settings.md#monitor-capture)
can be lost or arrive after shutdown.

## Cut off and close

The engine calls `requestCutoff()` before fixing the terminal outcome. Once the control thread takes
over, cutoff runs there. Earlier it can run inline on a caller or startup thread, or in the first
control task if that task cannot take over.

Override the default no-op whenever work can start independently. Prevent new processing, delivery and
setup without waiting for work in progress. A replacement can finish retiring the old layout after
cutoff. Recheck cutoff before starting its successor and reject the pending preparation if setup
must be skipped.

If cutoff blocks or a throwable outside `Exception` escapes it, logical shutdown can stall indefinitely.
An `Exception` lets logical shutdown proceed but prevents close and cutoff retry, even if preparation
settled inside the throwing hook.

Normal shutdown dispatches `requestClose()` off the control thread only after cutoff returns normally,
preparation settles and the engine's loan returns. This applies even to an unstarted run. If session
creation fails after attachment, the factory closes admission and calls `requestClose()` directly
on the creating thread without calling `requestCutoff()`.

Close is attempted at most once. A pending preparation or unresolved loan can delay it indefinitely.
If dispatch fails or close throws, the engine cannot confirm release and never retries. Both close
and a successful `awaitStopped()` can precede deferred completion. Keep each resource until its users
have actually finished.
