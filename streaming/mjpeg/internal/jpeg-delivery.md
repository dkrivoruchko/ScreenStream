# JPEG delivery in MJPEG mode

[Maintainer guide](README.md) · [Architecture](../docs/architecture.md) · [Public server guide](../docs/server.md#images) · [Capture](capture.md) · [HTTP server](http.md) · [Web client](web-client.md) · [Testing](testing.md)

[Copying](#copying-and-publication-authority) · [Selection](#the-selection-rule) · [Leases](#reader-pinning-and-leases) · [Buffers](#pooling-and-memory-limits) · [Writers](#writing-jpeg-and-mjpeg) · [Slow readers](#slow-reader-observations) · [Verification](#verify-a-change)

[JpegStore](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegStore.kt) holds pictures for
one HTTP delivery across capture attempts. Each attempt that reaches `consumeFrames` owns one
encoder subscription, which supplies serialized callbacks.
Each admitted media request has a [JpegResponse](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegResponse.kt)
writer. Several writers can read the same array or hold different pictures at once.

When a viewer shows an old picture, check what the store selected, what the writer already acquired
and what the [browser](web-client.md#media-replacement-and-polling) kept on screen.

## Copying and publication authority

Follow the [lock order](README.md#lock-order) from the capture state gate to the HTTP control
monitor to the store monitor. Copy outside all three. Never call back into HTTP under the store
monitor. A resumed writer can reenter HTTP, so wake readers after releasing the store monitor,
even when a caller still holds an outer lock.

1. In the [frame callback](capture.md#frame-callbacks), refresh Engine state and read the committed
   capture generation under the session gate. Drop the frame if the generation is null.
2. Outside the gate, call `offerJpeg(generation, byteCount, copyTo)`.
   [HTTP delivery](../src/main/kotlin/io/screenstream/mjpeg/http/KtorHttpDelivery.kt) forwards
   the offer directly to the store without taking its control monitor.
3. Under the store monitor, reject a closed store or a generation that differs by identity.
   Otherwise remove the spare buffer from the pool if available.
4. Outside the locks, require positive `byteCount`, [choose a buffer](#pooling-and-memory-limits)
   and invoke the copier once. Read the [borrowed `JpegFrame`](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame)
   synchronously on the callback thread before returning. Write exactly `byteCount` bytes from
   offset zero. The session checks the returned count. The copier must never retain the array.
5. Under the store monitor, check the **original generation** again. If it still matches, replace
   the latest real frame and advance the publication version. Otherwise leave the picture and
   version unchanged and recycle the copy if eligible.
6. Wake writers even when the commit check discarded the copy. Return whether the selected image
   kind changed. Only a change such as logo to live triggers a web state refresh on this path.

A generation identity is never reused, so the offer needs no attempt ID. A copy spanning Stop,
an observed suspension or a new attempt cannot publish, even if capture is Active again by commit.
`JpegStore.offerJpeg` can also return false when a new live JPEG replaces another live JPEG.

On invalid size, allocation failure or copier exception, return available storage to the empty
spare slot if the store is still open. Rethrow so the callback fails capture. After disposal,
late copies can neither publish nor refill the pool.

## Capture generation and image selection

Registration preserves readers and the last real frame. Accept status and generation together
only for the registered attempt. The [session](capture.md#publication-generations) owns revocation
and recovery. A pause skipped by state observation leaves publication authority unchanged.
After Stop, a late Active observation cannot restore it.

| Value | When it changes |
| --- | --- |
| `publicationVersion` | Advance on logo installation and each accepted JPEG, including one from the [encoder cache](../../../capture/encoder-jpeg/docs/architecture.md#where-frames-can-be-skipped). Reselection, discarded copies and multipart repeats keep the version. |
| `changeRevision` | Wake writers on registration, status or generation updates, fallback edits, external reader closure, disposal and copies reaching the commit check. This signal queues no pictures. |

### The selection rule

Check the latest real frame’s generation before consulting **Inactive stream image**.
Selection is independent of capture status.

| Condition | Selected picture |
| --- | --- |
| Latest real frame belongs to the current non-null generation | That frame (`live`) |
| Otherwise, **Last frame** (`LastAvailableFrame`) and a real frame exists | Latest real frame (`retained`) |
| Otherwise, including **App logo** (`Placeholder`) | Logo (`logo`) if installed, else no picture (`none`) |

Use this rule before Start, during consent, before the first frame, during suspension and after
Stop or failure. A failed attempt with successful cleanup keeps the `failed` notice until the next
registration. [Failed capture cleanup](capture.md#stop-and-capture-cleanup) closes the module.

**Switching to the logo keeps the previous real picture.** Apply a fallback edit immediately
when no live picture is available. **Last frame** can reveal an image from an earlier attempt after a
listener change or credential rotation. Only a newer publication or disposal replaces it.

The server installs the logo before admission. In normal operation `none` can occur only before
activation or after disposal, when web state is null. If an authorized request reaches admission
without a picture, return [`503`](http.md#request-admission-and-cutoff). An open MJPEG response can wait for
the next selection. Ordinary capture Stop and generation changes keep responses alive.

## Reader pinning and leases

A lease keeps the selected bytes valid until release. During HTTP admission, `openReader()` pins
the first picture under the store monitor before headers go out. This fixes the first MJPEG part
and the `/jpeg` response length even if selection changes before writing begins.

| Operation | Lease ownership |
| --- | --- |
| First successful `acquireFrame()` | Transfer the initial lease from reader to writer. |
| Later successful `acquireFrame()` | Give the writer a lease on the current selection. |
| External `Reader.close()` | Prevent further acquisitions, release any unclaimed initial lease and wake waiting writers on the shared revision. |
| `finishWriting()` | Close the reader and release any unclaimed initial lease without waking other writers. |
| `releaseFrame(frame)` | End exactly one acquisition after the writer’s last read, including on failure. |

Release each acquired frame in the body writer’s `finally`. A reader closing after handoff cannot
invalidate the writer’s bytes. Interrupting active I/O requires [HTTP call cancellation](http.md#cutoff).
Credential rotation alone can let an acquired image finish.

### Disposal

At [HTTP shutdown](http.md#terminal-cleanup), delivery closes readers and disposes the store.
Disposal prevents new readers and publications, clears the attempt and generation, drops the
logo, latest real frame and spare buffer, and wakes waiting writers. Existing writer leases stay
valid until released. Delivery cancels outstanding call jobs separately.

## Pooling and memory limits

Treat the logo array as immutable after its one-time transfer. For a JPEG of `n` bytes, use the
single spare slot as follows.

| Spare capacity | Buffer for this copy |
| --- | --- |
| No spare or more than `2n` | Allocate exactly `n` bytes. |
| `n` through `2n`, inclusive | Reuse the array. |
| Less than `n` | Allocate `n + floor(n / 8)` bytes, or exactly `n` if the larger capacity exceeds `Int.MAX_VALUE`. |

Send only the prefix `[0, byteCount)`. Never modify a leased array. A replaced real frame can
return to the spare slot only after its final lease ends, while the store is open and the slot
is empty. A frame still held as the latest real picture is ineligible even when hidden.

The store queues no backlog and imposes no connection or lease count limit. Budget for the logo,
latest real picture, spare, in-flight copy and older arrays held by slow writers. Ktor, CIO and
chunked multipart encoding can buffer or copy payloads too. A [stalled write](http.md#cio-transport-and-limits)
can keep a lease indefinitely.

## Writing JPEG and MJPEG

### Single JPEG

Set `Content-Length` from `initialByteCount`. Check cancellation, acquire the pinned picture, write
its valid prefix, release and flush. Revocation before handoff cancels the write. The client can
receive headers without a body.

### MJPEG

Write the first [multipart boundary](../docs/server.md#mjpeg-stream) once, then repeat these steps.

1. Check cancellation. Read `changeRevision` **before** acquiring the picture so a publication
   or cutoff between acquisition and waiting cannot be missed.
2. If acquisition returns null, end when the reader is closed. Otherwise wait without a timeout
   for a revision change. Cancellation interrupts this wait.
3. If this is the last written version and its repeat deadline is still ahead, release the lease.
   Wait for a revision change or the remaining interval, then reselect. A wakeup from another
   reader closing cannot force an early repeat.
4. Otherwise [observe skips](#slow-reader-observations) before the part headers. Write the headers
   and payload. Release the lease in `finally` before writing CR LF and the next boundary line.
5. Flush, record the version and set the next repeat deadline to one second after flush using
   elapsed realtime. Apply this interval to live, retained and logo pictures alike. A different
   version can go out sooner.

A writer waiting for a revision or repeat deadline holds no lease. If cutoff precedes the initial
handoff, the opening delimiter can be the only output.

### Progress and cleanup

Count each complete JPEG payload as soon as the response channel accepts it. Count repeats
separately. Exclude framing and partial writes. A later boundary or flush failure cannot undo
a completed payload. These counters cannot establish what reached the viewer.

`respond` calls `finishWriting()` in `finally`, even if the engine failed before invoking the
body writer. [HTTP accounting](http.md#client-history-and-statistics) transfers final progress
to retired totals only when the exact call job completes.

## Slow-reader observations

Measure skipped store publications per MJPEG response. Use only the acquired frame’s generation
and version. The writer never asks which generation is current. Observe before writing part headers,
so even a part that later fails can affect slow status. Single JPEG responses make no observations.

| Acquired picture | Effect on the writer |
| --- | --- |
| Logo or repeat of the same publication | Leave the baseline, count and flag unchanged. |
| First real frame or different generation | Set a new baseline, reset skips to zero and clear slow status. |
| Next consecutive version in the same generation | Reset skips to zero and clear slow status. |
| Gap in the same generation | Add `max(current version − previous version − 1, 0)`, capped at five accumulated skips. Mark slow at five. |

For example, observing versions 2, 5, 8 and 10 in one generation accumulates two, four and then
five skips. Repeating 10 keeps the flag. Observing 11 clears it. The flag cannot tell you the
network rate, latency or viewer decoding speed.

Keep the baseline version and count private to the writer. Only that writer publishes immutable
`Progress` through a volatile field with the observed generation, slow flag and completed payload
counters. Never retain a leased array in `Progress`. A retained picture can reset the baseline
for a revoked generation without the reader catching up to live capture.
[HTTP sampling](http.md#consumer-presence-and-slow-readers) filters obsolete
observations. The [controller](controller.md#slow-viewer-warnings) decides whether to warn.

## Verify a change

Choose the declared class for [local tests](testing.md#run-local-tests). Hold copies or writes
at the point where ownership changes.

| Check | Expected result |
| --- | --- |
| [Hold a copy across suspension and recovery](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegStoreTest.kt) | A new generation can take effect while copying. The stale copy cannot advance the version or replace the retained image. |
| [Reject an invalid size or fail a copy](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegStoreTest.kt) | The previous publication survives. An eligible buffer returns to the spare slot. |
| [Switch the fallback after Stop](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegStoreTest.kt) | The reader can switch from logo to retained picture without a new publication. |
| [Hold two leases during replacement](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegStoreTest.kt) | Original bytes survive reader closure and disposal. An open store can reuse the array only after both releases. |
| [Stop during a copy](../src/test/kotlin/io/screenstream/mjpeg/MjpegCaptureSessionTest.kt) | Stop revokes publication without waiting. Cleanup waits for the callback. |
| [Revoke after headers](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegResponseTest.kt) | In `JpegResponseCioTest`, the declared length survives but the body is empty. No payload counts. |
| [Fail a write at different stages](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegResponseTest.kt) | In `JpegResponseTest`, a partial payload adds nothing. A failed footer or flush preserves the count. The writer has already released the lease. |
| [Delay the first flush](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegResponseTest.kt) | The same version waits a full second after flush. A wakeup alone cannot shorten the interval. |
| [Skip five publications](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegResponseTest.kt) | Repeats preserve the slow flag. A consecutive publication clears it. Obsolete generations cannot mark a current client slow. |

For [viewer freshness](testing.md#live-picture), change a visible marker and confirm the new picture
in the browser.
