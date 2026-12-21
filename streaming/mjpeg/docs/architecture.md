# MJPEG architecture

[Mode](../README.md) · [Settings](settings.md) · Architecture · [HTTP server](server.md)

Opening MJPEG mode starts the HTTP server. A viewer can connect as soon as an address is
ready. **Start stream** adds live pictures. **Stop stream** ends capture. The same browser page can stay
open across several captures because the server belongs to the mode.

[Components](#components-and-lifetimes) · [Readiness](#when-an-address-is-ready) · [Picture flow](#from-start-to-a-picture) · [Statistics](#what-the-numbers-measure) · [Settings](#when-changes-take-effect) · [Recovery](#stop-recovery-and-close)

## Components and lifetimes

[Core](../../core/README.md) calls one opening of the mode a **module instance**.
Core coordinates Android permissions, consent and notifications.
An Android foreground service hosts that instance, including the time it spends waiting for Start.
The controller handles commands, settings, address changes and capture updates one at a time.
It updates the UI and reports progress to Core, which monitors it even while capture is idle.
Pictures bypass the controller’s command queue.

```mermaid
flowchart TB
    accTitle: MJPEG control and picture delivery
    accDescr: A service hosts the controller. Each capture session sends JPEGs and capture state to shared HTTP delivery, which also serves the viewer page and state while capture is idle.
    Core["Core mode manager"] -->|starts| Service["MJPEG service"]
    Service -->|creates| Controller["Mode controller"]
    Controller -->|each accepted Start| Session["Capture session"]
    Controller -->|addresses and settings| HTTP["HTTP delivery"]
    Session -->|starts| Engine["Capture Engine"]
    Engine -->|pixels| Encoder["JPEG encoder"]
    Encoder -->|borrowed JPEG| Session
    Session -->|JPEG copies and capture state| HTTP
    HTTP -->|page, state and images| Viewers["Viewers"]
```

| Lifetime | Responsibility |
| --- | --- |
| Module instance | [`MjpegStreamingModuleController`](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt) coordinates discovery and capture. [`KtorHttpDelivery`](../src/main/kotlin/io/screenstream/mjpeg/http/KtorHttpDelivery.kt) owns listeners, viewer access and the shared picture store. |
| Listener | One Ktor CIO engine serves a single IP address, IPv6 zone if applicable, and port. Each bind attempt has its own engine. |
| Capture attempt | One [`MjpegCaptureSession`](../src/main/kotlin/io/screenstream/mjpeg/MjpegCaptureSession.kt) per accepted Start handles consent, projection, encoding and cleanup. A Stop names its attempt so a delayed command cannot stop a later one. |
| Media response | One [`JpegResponse`](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegResponse.kt) per admitted image request holds a picture while writing it. Several responses can read the same JPEG. |

## When an address is ready

The controller gives Core the **Network filter**, groups [matching interfaces](../../core/internal/network-addresses.md)
by IP address and IPv6 zone, and checks [local network permission](../../core/internal/runtime-permissions.md#permission-meanings)
where required. HTTP delivery opens a listener on each permitted address, all on the same port.

| Listener state | Effect on Start |
| --- | --- |
| `Pending` | Waiting for activation, cleanup of a previous listener on that socket, or a bind result. This address cannot enable Start yet. |
| `Listening` | One listener suffices if the address is still selected and permitted on the configured port. A viewer’s [network path](../README.md#connect-viewers) can still fail. |
| `Failed` | Other addresses can still work. The server allows three bind attempts, including the first. A manual retry resets that budget for the current failure and still waits for cleanup. |

Adding an interface to an existing address keeps its connections only if the address remains
permitted. For example, if the filter starts matching a Wi-Fi interface on the same IP address
and the required local network permission is missing, viewers on that address disconnect.
Losing any selected interface also closes the listener at that address and disconnects its
viewers. If the address remains permitted and selected, the server tries to open a replacement
listener. A port change replaces all listeners.
An old listener cannot admit new requests once it leaves the address plan.

The controller rechecks Start when it handles the command. The instance must still be open
with settings applied and [access changes settled](#when-changes-take-effect). Capture must
be idle and any previous cleanup must have succeeded. At least one address must be ready. No viewer needs to be connected.

## From Start to a picture

### Capture on Android

1. The controller registers a fresh attempt and its initial capture generation with HTTP delivery
   before starting the session. The generation identifies which JPEGs the server can publish.
2. Core [obtains consent](../../core/internal/screen-capture.md) to share the screen or an app window.
   Declining ends the attempt without a capture error. After approval, the service enters its
   capture foreground phase before the session acquires Android’s screen projection.
3. The session passes the projection to a new [Capture Engine](../../../capture/engine/README.md)
   session with its own [JPEG encoder](../../../capture/encoder-jpeg/README.md). It subscribes
   to JPEGs before starting the Engine.
4. The first picture and startup confirmation can arrive in either order. The notification offers
   Stop after confirmation. A viewer can already have a picture by then, or still see the logo.

### Copy once and share the bytes

The encoder [lends a JPEG](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) for one callback.
[`JpegStore`](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegStore.kt) checks the generation, copies the bytes synchronously outside its lock and checks
the generation again before publishing. Applying a pause or Stop during the copy invalidates it.
A brief pause that the session never observes can leave the generation unchanged.

A reader holds a reference to its selected JPEG until it finishes reading the bytes. Until then the
store cannot reuse the buffer. A slow MJPEG reader skips ahead to the latest picture when
it is ready for another. An unchanged picture repeats periodically. Each reader has its own
transfer, so adding viewers increases outgoing traffic.

### What viewers receive

| When | Picture available |
| --- | --- |
| A live JPEG has arrived | The latest picture accepted for this generation. It can remain visible while the Engine reconfigures. |
| Before the first picture, during a pause, after Stop or after capture failure | The app logo by default. **Last frame** selects the most recent accepted picture, even from a previous attempt, or the logo if none exists. |
| Capture resumes after a pause | The inactive picture until a fresh JPEG arrives for the new generation. |

The [browser viewer](server.md#how-a-browser-views-a-stream) receives state separately from pictures.
A notice and the picture beside it can describe different moments. Direct clients can use the
[image routes](server.md#routes) without loading the page.

**Changing the PIN or showing the logo leaves the stored picture intact.** Choosing **Last frame**
can reveal it again. Closing the instance discards the server’s copy. See [Change audiences](../README.md#change-audiences).

## What the numbers measure

The [statistics](settings.md#statistics) combine independent measurements on the device.

| Stage | Measurement |
| --- | --- |
| Encoding | Frame rate measures new [JPEG publications](../../../capture/encoder-jpeg/docs/monitoring.md#understand-encoder-metrics) during active capture. Repeats do not increase it. |
| Connections | Each row groups image requests for the same planned listener, remote IP and remote port. State WebSockets never create or prolong a row. |
| Transport | Traffic counts complete JPEG payloads, including repeats, before flushing. Partial writes and multipart headers are excluded. Only the viewer can confirm display. |

## When changes take effect

Saved settings persist across openings. Saving and applying a value are separate steps.

| Setting | When it takes effect |
| --- | --- |
| Picture settings except **JPEG encoder** | The session can apply updates during capture. |
| **Network filter**, automation and web page settings | The controller updates the address plan, behavior or HTTP presentation while the mode is open. |
| **JPEG encoder**, **HTTP port** and access settings except PIN visibility | Fixed from an accepted Start through cleanup. The controller applies deferred changes after successful cleanup. |
| **Hide PIN when starting a stream** | Affects only the device UI. Automatic hiding can follow the first picture. |

A save request for protection, PIN or PIN policy blocks Start until all such saves finish and
the controller applies the current settings, even after a failed save. A blocked Start is never replayed.
All listeners share [viewer credentials](server.md#when-credentials-change). Stop preserves them.
Turning protection on, changing the PIN while protection is on or reopening a protected mode
invalidates old tokens and viewing cookies. Browsers are signed out. The plain address still
opens the public viewer page while the listener is available. Protected image requests require
a current token or viewing cookie.

## Stop, recovery and close

| Event | What can continue |
| --- | --- |
| Capture pauses | The attempt stays alive. Correct the capture settings or wait for conditions to improve. JPEG quality alone cannot resolve a pause. The app offers Stop even before startup confirmation. |
| No ready address after discovery settles | The [automatic stop countdown](settings.md#automation) can run even during consent. Pending or failed listeners cannot cancel it. Recovery preserves the attempt. At expiry the controller checks permission and readiness again before stopping. |
| User Stop, notification Stop, Android ending projection or an automation rule | The server switches to the inactive picture. An image already being written can still arrive. The session waits separately for media shutdown and completion of JPEG callbacks. |
| Capture fails | Successful cleanup allows another Start once an address is ready. The viewer’s failure notice remains until a new attempt or close. |
| Capture cleanup fails, address monitoring stops or HTTP delivery reports a fatal error | The instance shuts down. A single failed bind is recoverable. |

Exit, switching modes or **Restart mode** closes the instance and shuts down its server.
Core [limits how long it waits for cleanup](../../core/internal/module-lifecycle.md#close-and-replace-an-instance).
A replacement can open while old resources are still being released. Sharing requires another Start.
