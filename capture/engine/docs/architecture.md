# How capture works

Android supplies images through a virtual display. The capture session combines the app’s settings with capture metrics and Android’s resize notifications to choose the output. It paces reads and reports state and statistics to the app. The app can request a stop, and Android can end projection independently.

The app’s RGBA sink owns the storage. When an image is available and the timing policy permits a read, the session asks to borrow a buffer **before acquiring the latest image**. If the sink returns `Busy`, the engine skips acquisition and drawing for that attempt. A loan gives the engine exclusive access to the buffer for readback.

The diagram follows an ordinary read. A fill is eligible for `submit` only if the read succeeded, the run is still open and the output revision is active when the engine makes the decision. Otherwise the engine returns the buffer through `discard`.

```mermaid
flowchart TB
    accTitle: From projection to a borrowed buffer
    accDescr: A virtual display feeds a Surface backed by a SurfaceTexture. Once the sink lends a buffer, the engine can acquire the latest image, draw it and read pixels into the loan. The session checks the result and revision before choosing submit or discard.
    Source["MediaProjection"] --> Display["Virtual display and Surface"]
    Display --> Texture["SurfaceTexture"]
    Texture --> Image["Acquire latest image"]
    Loan["RGBA sink lends a buffer"] --> Image
    Image --> Draw["GPU transforms"]
    Draw --> Read["Read pixels into buffer"]
    Read --> Check["Check result and revision"]
    Check -->|eligible fill| Submit["submit"]
    Check -->|otherwise| Discard["discard"]
```

## How the session becomes ready

`ScreenCaptureSession.create` attaches one idle sink session synchronously. The capture session takes ownership of the projection only if creation succeeds. Calling `start` asks it to prepare the first usable output.

1. The app supplies the desired [image and timing settings](settings.md). Android consent determines which content the projection can supply.
2. Capture metrics provide availability and density throughout the run. Through API 33 they also determine the source dimensions. On API 34 and later the engine can start preparing graphics from provisional dimensions, but it waits for Android’s first valid captured-content resize to determine the actual width and height. An app window can differ from the display.
3. With authoritative geometry, the engine resolves the requested selection, crop and transforms into a `CaptureOutputInfo`. It configures the capture path and asks the sink to prepare the corresponding pixel layout. Even an unchanged layout can require a fresh readiness report.

The session publishes `Active` to describe the applied output. Publication can run app code inline, so the engine checks that the settings, metrics and resources still agree afterward. Only a successful recheck enables frame production and lets `start` return `ScreenCaptureStart.Ready`. If readiness changes, startup can stay pending until a later successful check or termination.

The first submission also requires an actual image and a buffer. It can reach the sink before or after the caller resumes from `start`.

The session uses a control thread to reconcile changes, pace reads and coordinate with the sink. A separate capture thread serializes virtual display operations, graphics work and readback so the graphics context stays on its owning thread. Workers handle startup and metrics observation.

The app’s main Looper receives projection callbacks, including the resize required for readiness on API 34 and later. Blocking it can stall startup. Keep sink hooks and flow collectors short. They can delay capture or shutdown, and some can run on a caller or callback thread.

## From projection to pixels

Android sends the projected content through a [virtual display](https://developer.android.com/media/grow/media-projection) to a `Surface` backed by a [`SurfaceTexture`](https://developer.android.com/reference/android/graphics/SurfaceTexture). An image notification tells the engine it can try to acquire the latest image. Several notifications can lead to a single read.

The engine allows one read at a time per session. It checks that the run is open, the applied settings are current and the sink can accept a borrow request. It samples elapsed realtime and checks the [frame rate policy](settings.md#set-frame-timing) before asking for a buffer.

Only committing a loan to a read advances pacing. If the engine can no longer start the read after borrowing, it returns the unused loan through `discard`. For a submitted frame, `readGrantTimeNs` records the earlier sample. It cannot tell you when Android produced the pixels or when the sink delivered them.

The capture thread acquires the latest image as an external texture. The GPU combines selection, cropping, rotation, mirroring, sizing and color processing in one draw at the final output dimensions. The engine reads the transformed pixels directly into the loan, avoiding an intermediate full-frame CPU copy.

Three sizes matter. The logical source defines crop coordinates. The capture surface receives the whole projection and can be smaller than the source when reducing both output axes on API 32 and later. The engine can also keep a larger compatible surface to avoid replacing it. Android may resample the image before the engine draws it. The final output dimensions define the sink’s buffer layout regardless of which surface the engine used.

The graphics path requires a conformant OpenGL ES 2.0 pbuffer configuration with at least eight bits per RGBA channel, external OES texture sampling and a renderable framebuffer with at least eight bits per RGB channel.

## How the sink controls throughput

**Before a read**, the sink can return [`BorrowResult.Busy`](encoder-plugin.md#lend-a-buffer-or-signal-backpressure) when no buffer is free. The engine retains the opportunity to read without polling or advancing pacing. A newer image can replace the waiting one. The sink calls `inputAvailable()` on the same preparation when it can lend again.

**At submission**, the sink can return [`Handback.Deferred`](encoder-plugin.md#settle-deferred-work) to accept the frame and report its result separately. It must report exactly once on that frame, even if capture ends first. During normal capture, further borrowing and physical reconfiguration wait until the engine consumes that report. The app can still request new settings.

The sink regains access to the storage when its [`submit` or `discard` hook](encoder-plugin.md#return-a-loan) begins. A normal return ends the loan. If the hook throws, the loan remains unresolved and the engine cannot request close. To retain submitted pixels, keep their storage out of circulation or copy them.

## Reconfiguration and recovery

Accepting a different request immediately prevents new submission decisions for older settings. The session can combine pending changes and skip intermediate requests. Android resize notifications affect submission eligibility when the session adopts the new dimensions.

A submission the engine already authorized can still reach the sink. In `submit`, check the live `frame.revision.status` when reserving new work. Use the frame’s immutable `revision.outputInfo` to interpret the pixels.

A successful read discarded because its configuration was already obsolete can count as both a captured frame and a stale drop. Only the sink can report what it delivered downstream.

The session pauses new reads while it prepares a changed output. In `Reconfiguring` it publishes the adopted request and retains the last applied output as history. The engine reuses the virtual display and can keep a compatible capture surface in place. Any new sink preparation still has to match the current request before capture can resume.

After initial activation, temporary metrics loss, an invalid crop, an oversized packed RGBA layout or a recoverable graphics limit can leave the session `Suspended`. A geometry change or corrected settings can make the requested output usable again. During a metrics outage, capture must wait for metrics to return. Android’s resize callback supplies dimensions but cannot supply the missing density.

The app can [retry a settled suspension](settings.md#resume-a-suspended-session) with the same settings. Repeating an equal update has no effect. The engine has no retry timer.

If the sink rejects preparation for the current output with `ResourceExhausted`, that rejection can end the run. A failure that invalidates the graphics context can end the run even if the frame that exposed it is obsolete.

## When Android stops projection

Android can end projection without an app request. The session learns of the stop through `MediaProjection.Callback.onStop()`. The first stop request or terminal failure blocks new requests and reservations. The engine calls `requestCutoff()` so the sink can prevent queued work from starting. Until the engine fixes the outcome after cutoff, projection stop takes priority over an app stop, which takes priority over the first failure.

The terminal state records the chosen outcome. The engine freezes capture statistics and attempts to publish them before terminal state. The two flows are independent, so collectors can observe them separately.

When [`awaitStopped()`](usage.md#check-shutdown) returns normally, the engine has assigned both final values, settled startup and successfully called `stop()` on the projection. A shutdown failure can reach the caller before any outcome has been chosen. Neither a failure nor a cancelled wait gives projection ownership back to the app.

An outstanding read can still write to its buffer. Once the engine commits the buffer to a read, it must wait for that exact read to return or for proof that the read never started and can no longer start. A dispatch error can leave the read queued. A late return can trigger `discard()` without changing the frozen outcome or statistics.

The sink can receive a close request while deferred work is still settling. Outstanding reads, sink processing and graphics cleanup can all outlive logical shutdown.
