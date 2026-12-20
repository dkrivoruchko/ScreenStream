# Implement an RGBA sink

Use an `RgbaSink` to inspect, encode or deliver transformed screen pixels. Your sink lends the engine a
buffer, then gets it back with a frame to process or a request to discard it. You own the storage and
decide how long to keep the pixels.

## Consume a frame synchronously

To sample the red channel of the top-left pixel, supply a positive per-frame byte limit
(`maxFrameBytes`) and a fast, nonblocking callback (`onSample`). Create the sink before acquiring
the projection.

```kotlin
val sink = redSampleSink(
    maxFrameBytes,
    onSample,
)
```

Pass `sink` to `ScreenCaptureSession.create` when you [run a capture session](usage.md#run-a-capture-session).
The callback receives the red value from 0 to 255, the applied output description and the read grant
time. It can keep all three without retaining the buffer.

**Choose a limit that fits the requested output.** This sink rejects layouts larger than
`maxFrameBytes`. Rejecting the current preparation with `ResourceExhausted` can fail startup or end
the run. A graphics limit can instead suspend capture with the same problem. Only a
[suspended session](settings.md#resume-a-suspended-session) can accept a retry.
For a temporary shortage after preparation, return [`BorrowResult.Busy`](#lend-a-buffer-or-signal-backpressure)
from the lender.

The implementation below uses `java.nio.ByteBuffer` and the public types in `io.screenstream.capture`
and `io.screenstream.capture.sink`. It allocates one buffer during preparation and lends it for each
read until the engine requests a new preparation.

```kotlin
public fun redSampleSink(
    maxFrameBytes: Int,
    onSample: (red: Int, output: CaptureOutputInfo, readGrantTimeNs: Long) -> Unit,
): RgbaSink = RgbaSink { _ ->
    object : RgbaSession {
        override fun prepare(input: RgbaPreparation) {
            val bytes = input.layout.byteCount
            if (bytes > maxFrameBytes) {
                input.reject(InputFailure(ScreenCaptureProblem.ResourceExhausted))
                return
            }

            val storage = ByteBuffer.allocateDirect(bytes)
            input.ready {
                storage.clear()
                object : RgbaLoan(storage) {
                    override fun discard(): Handback.Immediate = Handback.Done

                    override fun submit(frame: FrameSubmission): Handback {
                        val revision = frame.revision
                        if (revision.status != CaptureRevision.Status.Active) {
                            return Handback.Done
                        }
                        return try {
                            val red = buffer.get(0).toInt() and 0xff
                            onSample(red, revision.outputInfo, frame.readGrantTimeNs)
                            Handback.Done
                        } catch (cause: Exception) {
                            InputFailure(ScreenCaptureProblem.InternalFailure, cause)
                        }
                    }
                }
            }
        }

        override fun requestClose() = Unit
    }
}
```

One buffer per preparation works because the engine borrows at most one at a time and the callback
finishes inside `submit`. The sink skips processing if the status check finds an inactive revision.
Only the lender and its loans retain the buffer. The sink has no independent work to cut off or
external resources to close.

Keep synchronous setup small. The limit applies to each allocation. Old buffers can still await
reclamation, and memory for a new one may be unavailable. For expensive setup, prepare asynchronously
and reuse compatible storage.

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

| Hook result | What the sink owes |
| --- | --- |
| `Handback.Done` or `InputFailure` from either hook | Final result. Never report a completion. |
| `Handback.Deferred` from `submit` | [Report exactly once](#settle-deferred-work) on that `FrameSubmission`, even after cutoff or close. |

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
Before reusing earlier pixels, verify uninterrupted continuity, an active destination revision and permission under
your own processing and delivery settings. Compare the plans with `hasSameImageConfigurationAs`,
which ignores only frame rate.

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

Give each queued frame one owner responsible for its completion. One way to enforce this is to guard
queue admission, worker entry and cutoff with the same lock. Send completion reports outside that lock.

1. **Scheduling failure.** Return an immediate `InputFailure` only after withdrawing any queued item
   and confirming that nobody else has claimed it or can still process or report it. Otherwise return
   `Deferred` and ensure the owner reports exactly once.
2. **Cancellation before processing.** Block new work at cutoff and remove queued items. End the
   queue's use of the buffer and call `frame.complete()` for each successfully cancelled deferred frame.
3. **Work in progress.** Only the worker that claimed the frame reports the result. Check revision
   status when claiming work. Skip obsolete processing and still settle the frame. Check cutoff and
   revision status again before starting separately queued delivery. Finish using the pixels before
   reporting success. A failure report can precede cleanup. Keep storage out of circulation while
   anyone still uses it.

## Report failures and diagnostics

Use `InputFailure(problem, cause)` for one operation or layout. The diagnostic cause is optional.

1. **One operation.** If only the preparation attempt failed, call `input.reject(failure)`. For a
   borrow, handback or deferred frame, report the failure as that operation's result. A current
   failure can end the run. The engine can ignore failures from obsolete operations.
2. **One layout.** Call `input.reportLayoutFailure(failure)`. The engine accepts the report only
   while admission is open and this preparation is pending or installed. It can end the run with
   the reported problem even after a newer request. A pending preparation still requires
   `ready` or `reject`.
3. **Entire run.** Pass the problem and optional cause directly to
   `revision.reportSessionFailure(problem, cause)`. This can end the run even through an obsolete revision.

For example, if an installed layout can no longer obtain required storage, call
`input.reportLayoutFailure(InputFailure(ScreenCaptureProblem.ResourceExhausted))`.
This can fail startup or end the run. It does not suspend capture.

An `Exception` from preparation or borrowing becomes an `InternalFailure` for that operation.
An `Exception` from `onCaptureInputChanged` can fail the run with `InternalFailure`. The same applies
to `submit` and `discard` even for an obsolete frame. An early completion cannot resolve a
[loan](#return-a-loan) if `submit` throws. An eligible read failure or selected read dispatch rejection
takes priority over the associated discard failure.

Throwables outside `Exception` escape hook handling with no assurance of cleanup. An uncaught throwable
on an engine thread can [terminate the app process](https://developer.android.com/topic/performance/issues/crash).

Use `ScreenCaptureProblem` for decisions. Causes and `revision.reportDiagnostic` provide best-effort
context. Diagnostics can be lost or arrive after shutdown.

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
creation fails after attachment, the factory can close admission and call `requestClose()` directly.

Close is attempted at most once. A pending preparation or unresolved loan can delay it indefinitely.
If dispatch fails or close throws, the engine cannot confirm release and never retries. Both close
and a successful `awaitStopped()` can precede deferred completion. Keep each resource until its users
have actually finished.
