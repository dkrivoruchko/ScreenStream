# Maintaining MJPEG mode

[Mode](../README.md) · [Settings](../docs/settings.md) · [Architecture](../docs/architecture.md) · [HTTP server](../docs/server.md) · [Testing](testing.md)

## Find the owner of a change

| Symptom or task | Where to look | First check |
| --- | --- | --- |
| A late Stop affects another attempt or shutdown stalls | [Command admission](controller.md#capture-availability-and-command-admission) and [shutdown](controller.md#module-shutdown) | [Send an old Stop](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt) or [hold a save across shutdown](../src/test/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleControllerTest.kt) |
| A capture error persists or **Restart mode** appears | [Error recovery](controller.md#error-recovery) | [Delay cleanup after a failed attempt](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerCaptureTest.kt) |
| FPS or traffic looks wrong | [Sampling](controller.md#statistics-and-native-state-projection) and [rate calculations](../src/main/kotlin/io/screenstream/mjpeg/MjpegStatistics.kt) | [Compare FPS across attempts](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerCaptureTest.kt) and [check traffic history](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerSettingsTest.kt) |
| An address disappears, a listed endpoint stops responding or the countdown starts | [Selection and permission](listeners.md#select-addresses), [listener plans](listeners.md#apply-a-plan) and [loss deadline](listeners.md#network-loss-deadline) | [Compare current and processed interfaces](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt), then [connect from a LAN peer](testing.md#lan-peer-runner) |
| Retry targets the wrong address | [Socket identities](listeners.md#three-identities) and [retries](listeners.md#listener-states-and-retries) | [Replace a planned server while Retry is queued](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt) |
| A saved value appears late or Start races a PIN edit | [Edit policy](settings.md#edit-policy-and-effective-settings) and [pending saves](controller.md#effective-settings-and-saves) | [Delay a save or the HTTP configuration update](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerSettingsTest.kt) |
| A picture arrives before startup confirmation or after Stop | [Capture generations](capture.md#publication-generations) | [Delay startup or stop during a copy](../src/test/kotlin/io/screenstream/mjpeg/MjpegCaptureSessionTest.kt) |
| A viewer stays connected after a PIN change with protection on | [HTTP cutoff](http.md#cutoff) | [Rotate credentials during a write](../src/test/kotlin/io/screenstream/mjpeg/http/KtorHttpDeliveryTest.kt) |
| The server rejects a request or a WebSocket hangs | [Routes](http.md#routes-and-response-headers) and [WebSocket shutdown](http.md#limits-and-settlement) | [Check admission and WebSocket closure](../src/test/kotlin/io/screenstream/mjpeg/http/web/WebRoutesTest.kt) |
| Bytes change during a write or a viewer skips frames | [JPEG leases](jpeg-delivery.md#reader-pinning-and-leases) and [slow readers](jpeg-delivery.md#slow-reader-observations) | [Hold a frame across replacement](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegStoreTest.kt) or [skip publications](../src/test/kotlin/io/screenstream/mjpeg/http/media/JpegResponseTest.kt) |
| The browser shows a stale picture, a PIN prompt or a frozen floating window | [Web client](web-client.md) and [application state](../tools/web-client/src/application.js) | [Recheck access after denial](../tools/web-client/test/application.test.cjs), then [check the browser](../tools/web-client/README.md#browser-checks) |

## Lifetimes and identities

1. Each opening gets a [controller](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt)
   and [HTTP delivery](../src/main/kotlin/io/screenstream/mjpeg/http/KtorHttpDelivery.kt).
   An old instance can still be releasing resources after its replacement opens. Use the original
   Service and manager handle throughout cleanup.
2. Stop targets one [capture attempt](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureSession.kt).
   A capture generation marks a period when the attempt can publish JPEGs. Recovery after suspension
   starts a new generation within the same attempt.
3. A server UUID can span several physical listeners. A credential generation can span several attempts.
   Before sending a state snapshot, recheck the exact listener and credential generation.
4. Closing a reader prevents another acquisition. A writer that already holds an image keeps its
   bytes until it releases the lease, even after cutoff.

## Lock order

When nesting locks on the media path, acquire them in this order.

1. The [capture state gate](capture.md#canonical-capture-state) commits status and publication authority together.
2. The [HTTP control monitor](http.md#locks-and-where-work-runs) serializes configuration, admission and cutoff.
3. The [JPEG store monitor](jpeg-delivery.md#copying-and-publication-authority) protects image selection, buffers and leases.

Never call back up this chain while holding a lower lock. Doing so can deadlock a status update
against a reader or a publication. Keep JPEG copying, socket I/O, binding, job cancellation and
waits outside these locks.

Recheck identity when committing a callback’s result. For example,
[the store](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegStore.kt) checks the generation
again after copying, so a copy that finishes after Stop cannot publish.

## Where this module ends

[Core](../../core/internal/README.md) manages module lifetimes, consent and address discovery.
MJPEG groups [interfaces by scoped IP](../src/main/kotlin/io/screenstream/mjpeg/network/AddressGroup.kt)
and decides which addresses to serve. After projection handoff, [Capture Engine](../../../capture/engine/README.md)
owns the projection and transforms the pixels. The [JPEG encoder](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame)
lends each JPEG for one callback. MJPEG copies eligible frames, chooses the picture to serve and owns the browser viewer.

## Verify the change

Update the owning guide and any affected public contract, including the [HTTP routes](../docs/server.md#routes).
For state protocol changes, compare
[WebState](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebState.kt) with
[viewer validation](../tools/web-client/src/connection.js). After editing the viewer,
[regenerate and check the packaged asset](../tools/web-client/README.md#commands) and include it with the source.

[Choose a check](testing.md#choose-a-check) that can expose the failure. To verify delivery, confirm
a [fresh picture](testing.md#live-picture) at the viewer. Report [what ran and what remains unverified](testing.md#inspect-results).
