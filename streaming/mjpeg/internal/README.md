# Maintaining MJPEG

[MJPEG mode](../README.md) · [Architecture](../docs/architecture.md) · [HTTP server](../docs/server.md)

The [architecture guide](../docs/architecture.md) explains how the Android device serves the viewer and images. Start here to find the code responsible for a change and the lifetimes it must respect.

## Find the owner of a change

| Question | Guide and source |
| --- | --- |
| How does Core open and host the mode? | [Module integration](01-module-integration.md) · [Descriptor](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModule.kt) · [Service](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleService.kt) · [Koin](../src/main/kotlin/io/screenstream/mjpeg/MjpegKoinModule.kt) |
| What decides readiness, automation and statistics? | [Controller coordination](02-coordination.md) · [Controller](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt) · [Mode screen](../src/main/kotlin/io/screenstream/mjpeg/ui/MjpegUiController.kt) · [Screen-off observer](../src/main/kotlin/io/screenstream/mjpeg/screenoff/AndroidScreenOffObserver.kt) |
| When do edits take effect? | [Settings](03-settings.md) · [Store and policy](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettings.kt) |
| Which addresses can the server use? | [Network addresses](04-network-addresses.md) · [Monitor](../src/main/kotlin/io/screenstream/mjpeg/networkaddress/NetworkAddressMonitor.kt) |
| Who owns the projection, the encoder and cleanup? | [Capture lifecycle](05-capture-lifecycle.md) · [Session](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureSession.kt) · [Engine adapter](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureEngineAdapter.kt) |
| What must a custom viewer send and handle? | [HTTP and WebSocket protocol](06-http-protocol.md) · [Routes](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebRoutes.kt) · [State messages](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebState.kt) |
| Who owns listeners, access and client history? | [HTTP delivery](07-http-delivery.md) · [Delivery contract](../src/main/kotlin/io/screenstream/mjpeg/http/HttpDelivery.kt) · [Ktor implementation](../src/main/kotlin/io/screenstream/mjpeg/http/KtorHttpDelivery.kt) |
| How long can a reader hold an image? | [JPEG delivery](08-jpeg-delivery.md) · [Store](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegStore.kt) · [Response writer](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegResponse.kt) |
| How does the viewer recover? | [Web client](09-web-client.md) · [Routes](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebRoutes.kt) · [Viewer sources and tools](../tools/web-client/README.md) |

## Components and responsibilities

[Core](../../core/docs/module-contract-and-manager.md) opens one module instance and hosts it in a Service. The Service creates the controller. Its event loop applies settings and selects addresses from discovery. A reachable listener can serve the viewer page before Start. The same event loop decides whether to accept Start or Stop when it handles each request. The screen can still show a snapshot from an earlier turn.

Each accepted Start creates a capture attempt. Its session uses [Core's consent and projection API](../../core/docs/screen-capture.md) and passes the projection to [Capture Engine](../../../capture/engine/docs/usage.md). The [JPEG encoder](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) lends each selected image to a callback. The callback copies it into HTTP-owned storage before returning. Viewers read from that storage independently.

When locks nest, the order is capture session state, HTTP control, then JPEG store. Copying pixels or JPEG bytes, writing to sockets, binding and waiting for jobs happen outside these locks. See [session state](05-capture-lifecycle.md#canonical-capture-state), [HTTP control](07-http-delivery.md#locks-and-where-work-runs) and [reader leases](08-jpeg-delivery.md#reader-pinning-and-leases).

## Lifetimes and identities

Late work must still belong to the current owner before it can change state.

- The **instance** keeps its original Service and `ManagerHandle`. An old instance can finish closing after a replacement opens.
- A **capture attempt** has its own `CaptureAttemptId`. A delayed Stop cannot stop a later attempt.
- A **capture generation** controls publication within an attempt. Pause, recovery and Stop can invalidate an outstanding copy.
- A **server UUID** identifies one planned listener for a scoped address and port. Retries keep the UUID. Removing and re-adding the address gives it a new one.
- A **credential generation** ties protected requests to the applied token and cookie. Changing a protected PIN or toggling protection invalidates the old generation. A ready link uses the applied settings and token even when a new value is already saved.

### Requests, completion and release

Start can publish a picture before Engine startup is confirmed. Startup can also finish before the first JPEG arrives. Observe each boundary independently.

An accepted Stop revokes publication immediately. [Capture cleanup](05-capture-lifecycle.md#stop-and-capture-cleanup) settles the attempt. After successful cleanup the controller can apply deferred setup and admit another Start. The open instance retains its server, credentials and statistics across Stop, subject to any settings changes.

[Module shutdown](05-capture-lifecycle.md#controller-shutdown-and-complete-module-cleanup) closes admission and retires the whole instance. Core waits for a [bounded time](../../core/docs/module-contract-and-manager.md#close-and-replace-an-instance). Physical resource release can continue afterward.

## Choose a check

Keep user-facing behavior in [MJPEG mode](../README.md) and [HTTP server](../docs/server.md). Document requests, responses and state messages in the [HTTP and WebSocket protocol](06-http-protocol.md). Update the internal guide that explains the ownership or ordering behind the change. Use [Testing MJPEG](10-testing.md#choose-a-check) to select a check. Record the command, environment, outcome and limits with the change.
