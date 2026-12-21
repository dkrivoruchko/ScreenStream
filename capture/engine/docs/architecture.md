# How capture works

Your app supplies an authorized projection, [capture settings](settings.md) and an
[RGBA sink](encoder-plugin.md). The engine turns Android’s latest image into pixels in a
buffer owned by the sink. The sink decides what to do with those pixels.

## How the session becomes ready

`ScreenCaptureSession.create` attaches one idle sink session synchronously. Only a successful
call transfers the projection to the session. When the app calls `start`, the engine needs three
things before it can produce frames.

1. **Source geometry.** Consent determines what Android can share.
   [Capture metrics](settings.md#choose-capture-metrics) supply availability and density throughout
   the run. Through API 33 they also supply width and height. On API 34 and later the engine can
   prepare graphics with provisional dimensions. Android’s first valid captured-content resize
   supplies the actual dimensions, which can differ from the display’s for an app window.
2. **A usable output.** The engine resolves the requested transforms into `CaptureOutputInfo`,
   configures capture and asks the sink to prepare the pixel layout. Even an unchanged layout can
   require a new readiness report.
3. **A readiness check after publication.** Publishing `Active` can run app code inline.
   The engine rechecks settings, metrics and resources before enabling reads and confirming
   `ScreenCaptureStart.Ready`. If anything changed, [startup can keep waiting](usage.md#why-startup-can-keep-waiting)
   until a later check succeeds or the run ends.

The first submission also needs an image and a buffer. It can arrive before or after the caller
resumes from `start`.

## From projection to pixels

A [virtual display](https://developer.android.com/media/grow/media-projection) feeds a `Surface`
backed by a [`SurfaceTexture`](https://developer.android.com/reference/android/graphics/SurfaceTexture).
Several image notifications can lead to one read. Each session allows one read at a time.

Before borrowing, the engine checks that the run is open, the applied settings are current
and the sink is ready.

**How the engine reads one image**

```mermaid
flowchart TD
    accTitle: How the engine reads one image
    accDescr: An early read waits for the pacing timer. A busy sink delays borrowing. The engine borrows before acquiring the image and can discard the loan before a read or after checking the result and revision.
    Image["Image available on SurfaceTexture"] --> Timing["Check frame timing"]
    Timing -->|Too early| Timer["Wait for pacing timer"]
    Timing -->|Read allowed| Borrow["Ask the sink for a buffer"]
    Borrow -->|Busy| Wait["Wait to retry"]
    Borrow -->|Loan| Ready{"Still ready?"}
    Ready -->|No| Discard["discard"]
    Ready -->|Yes| Acquire["Acquire latest image"]
    Acquire --> Draw["Transform on GPU and read into buffer"]
    Draw --> Check{"Eligible to submit?"}
    Check -->|Yes| Submit["submit"]
    Check -->|No| Discard
```

The engine chooses `submit` only if the read succeeded, the session is still open and the
output revision is active when it checks the result. Otherwise it chooses `discard`.

The engine samples elapsed realtime for [frame timing](settings.md#set-frame-timing) before
borrowing. Only committing a loan to a read advances pacing. A submitted frame’s
`readGrantTimeNs` records that earlier sample. Android can produce the image at a different time,
and delivery can happen much later.

| Size | What it controls |
| --- | --- |
| Logical source | Selection and crop coordinates within the projected content. |
| Capture surface | Receives the whole projection. On API 32 and later, reducing both output axes can allow a smaller surface. The engine can reuse a larger compatible one. Android may resample the image. |
| Final output | Dimensions of the GPU draw and the sink’s packed RGBA buffer. |

The GPU samples the external texture and applies selection, crop, rotation, mirroring, sizing
and color processing in one draw. Readback goes directly into the loan without an intermediate
full-frame CPU copy. On API 33 and later, detecting Display P3 after acquisition skips both
drawing and readback, even for grayscale.

The graphics path requires a conformant OpenGL ES 2.0 pbuffer configuration with at least eight
bits per RGBA channel, external OES texture sampling and a renderable framebuffer with at least
eight bits per RGB channel.

## How the sink controls throughput

The engine borrows a buffer **before acquiring the latest image**. It has exclusive access
until the sink’s [`submit` or `discard` hook](encoder-plugin.md#return-a-loan) begins.

| Sink response | What the engine does | What the sink must do |
| --- | --- | --- |
| [`Busy`](encoder-plugin.md#lend-a-buffer-or-signal-backpressure) on borrow | Keeps the read opportunity without polling or advancing pacing. A newer image can replace the waiting one. | Signal `inputAvailable()` on the same preparation when a buffer is available. |
| `Done` from `submit` or `discard` | Ends the loan on normal return. | Keep retained storage out of circulation or copy the pixels before reuse. |
| [`Deferred`](encoder-plugin.md#settle-deferred-work) from `submit` | Ends the loan. During capture, further borrowing and physical reconfiguration wait for the result. Settings can still change. | Report the result exactly once on that submission, even after stop. |
| `InputFailure` on borrow, `submit` or `discard` | Can fail the run if the operation is current. A normal hook return ends any loan. | Treat the result as final. Do not report a later completion. |

If either return hook throws, the loan remains unresolved and prevents close.

## Reconfiguration and recovery

Accepting changed settings immediately pauses new reads and blocks new submission decisions
for older settings. The engine adopts the latest request and can skip intermediate ones.
A resize affects eligibility when the engine adopts the dimensions.

**How session states change**

```mermaid
flowchart TD
    accTitle: How session states change
    accDescr: After the first Active state, capture can pause for reconfiguration or a recoverable problem. It can resume directly from suspension or reconfigure first.
    Idle["NotStarted"] -->|Start accepted| Start["Starting"]
    Start -->|First output applied| Live["Active"]
    Live -->|Settings or geometry change| Change["Reconfiguring"]
    Change -->|Output applied| Live
    Live -->|Metrics unavailable| Pause["Suspended"]
    Change -->|Recoverable problem| Pause
    Pause -->|Settings change or retry| Change
    Pause -->|Output restored| Live
```

These are typical transitions. Collectors can miss intermediate states. When metrics
disappear, the engine can briefly publish `Reconfiguring` before `Suspended`. If metrics
are already unavailable, a change or retry can go straight to `Suspended`.
A stop or failure can end the session with `Stopped` or `Failed`.

In `Reconfiguring`, the adopted request appears alongside the last applied output.
Physical changes wait for any outstanding read or `Deferred` result. The engine reuses the
virtual display and can keep a compatible surface. Once the output and sink are ready for
the new revision, the engine publishes `Active` and rechecks readiness before allowing reads.
An unchanged screen can still delay the first new frame indefinitely.

Suppose the output changes from 1280 × 720 to 640 × 360. After `tryUpdate` accepts the change,
an already authorized 1280 × 720 submission can still arrive. If the engine checks the
old read after acceptance, it discards the stale result. Use the frame’s immutable
`revision.outputInfo` to interpret its pixels. Check `frame.revision.status` when reserving
new work.

| What happened | Effect on capture |
| --- | --- |
| Metrics disappear | Before the first `Active` reservation, startup waits within its original deadline. If the source completes without metrics during that wait, startup can fail with `CaptureUnavailable`. After the first reservation, capture can enter `Suspended`. Resize cannot replace missing density. |
| Invalid crop, oversized packed RGBA layout or recoverable graphics limit | A current request can fail startup before the first `Active` reservation or suspend capture afterward. |
| Sink rejects the current preparation | Even `ResourceExhausted` can end the run. |
| Display P3 detected | A current read can end the run with `UnsupportedColorSpace`. An obsolete read can be discarded without ending capture. |
| Graphics context lost | Even an obsolete read can expose a failure that ends the run. |

New geometry or corrected settings can restore a usable output. Metrics must return after an
outage. The app can [retry a settled suspension](settings.md#resume-a-suspended-session).
An equal update does not retry it. There is no retry timer.

A successful read that became obsolete can count as both a captured frame and a stale drop.
[Capture counters](settings.md#monitor-capture) do not measure downstream delivery.
Check the sink and your app’s transport separately.

## How capture stops

<a name="when-android-stops-projection"></a>Android reports the end of projection through
`MediaProjection.Callback.onStop()`. The first stop request or terminal failure blocks new
requests and reservations. The engine calls [`requestCutoff()`](encoder-plugin.md#cut-off-and-close)
to prevent queued sink work from starting. Until the engine fixes the outcome after cutoff,
projection stop takes priority over an app stop, which takes priority over the first failure.

The engine freezes statistics and attempts to publish them before terminal state. Collectors
observe the two flows independently. A normal [`awaitStopped()`](usage.md#check-shutdown)
return confirms both assignments, settled startup and a successful local projection stop.
Shutdown can fail before the engine chooses an outcome. Failure or cancellation of the wait
leaves the session in charge of the projection.

An outstanding read can still write after shutdown. Even a dispatch error can leave it queued.
The engine must wait for that exact read to return or for proof it never started and cannot
start. A late `discard` leaves the outcome and statistics unchanged.

An `Exception` from cutoff allows logical shutdown but prevents `requestClose()`. A blocked
cutoff can stall shutdown. Sink processing and graphics cleanup can outlast shutdown, and the
sink can receive a close request before deferred work finishes.

## Threads and callbacks

| Where it runs | What it does |
| --- | --- |
| Main Looper | Receives projection callbacks, including the resize needed for startup on API 34 and later. Blocking it can stall startup. |
| Workers | Handle startup, observe metrics and call `requestClose()` during normal shutdown. |
| Control thread | Reconciles changes, paces reads and coordinates with the sink. |
| Capture thread | Serializes virtual display operations, graphics work and readback on the thread that owns the graphics context. |

Before the control thread takes over, cutoff and terminal publication can run inline on a
caller or startup thread. A late `discard` can run on the thread reporting the read result.
Keep sink hooks and flow collectors short to avoid stalling capture or shutdown.
