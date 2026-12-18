# MJPEG architecture

[MJPEG mode](../README.md) · Architecture · [HTTP server](server.md)

Opening MJPEG mode makes the viewer page available as soon as an address is ready. Starting a stream adds live pictures to that page. If you stop and start again, viewers can keep the page open. Closing the mode ends those connections.

## Contents

1. [One mode, many captures](#one-mode-many-captures)
2. [Components](#components)
   1. [Hosting and coordination](#hosting-and-coordination)
3. [Addresses, listeners and readiness](#addresses-listeners-and-readiness)
4. [Starting capture](#starting-capture)
5. [Delivering images](#delivering-images)
   1. [From Engine frame to shared image](#from-engine-frame-to-shared-image)
   2. [What viewers receive](#what-viewers-receive)
6. [Settings](#settings)
7. [Stopping, closing and recovery](#stopping-closing-and-recovery)

## One mode, many captures

[Core](../../core/README.md) calls one opening of the mode a **module instance**. The web server, address discovery and viewer access belong to that instance. They can stay active while capture is idle.

Each accepted **Start stream** begins a **capture attempt**. It includes the time spent waiting for screen-sharing consent and ends when cleanup finishes. The same instance can accept another Start after successful cleanup if it still has a ready address.

```mermaid
flowchart TB
    accTitle: Sharing more than once in MJPEG mode
    accDescr: Start begins one capture attempt. A successful stop returns to idle. Closing the mode or a failure during cleanup ends the instance.
    Idle["Mode open, capture idle"] -->|Start accepted| Attempt["Capture attempt"]
    Attempt -->|Stop and successful cleanup| Idle
    Idle -->|Exit, switch or restart| Closed["Instance closed"]
    Attempt -->|Exit, switch or restart| Closed
    Attempt -->|Cleanup fails| Closed
```

## Components

Core opens the mode and coordinates Android permissions, consent and notifications. [Capture Engine](../../../capture/engine/README.md) captures and transforms pixels. The [JPEG encoder](../../../capture/encoder-jpeg/README.md) compresses those pixels. MJPEG mode connects these parts to the server on the device.

```mermaid
flowchart TB
    accTitle: From Android screen capture to the viewer
    accDescr: Core starts the Service. Its Controller coordinates each capture attempt and HTTP delivery. The attempt runs Capture Engine with a JPEG encoder and passes images to HTTP delivery for viewers.
    Manager["Mode manager (Core)"] -->|starts| Service["MJPEG Service"]
    Service -->|creates| Controller
    Controller -->|one per Start| Attempt["Capture attempt"]
    Controller -->|settings and addresses| HTTP["HTTP delivery"]
    Attempt -->|starts| Engine["Capture Engine session"]
    Engine -->|pixels| Encoder["JPEG encoder"]
    Encoder -->|JPEGs| Attempt
    Attempt -->|pictures| HTTP
    HTTP <-->|page, state and images| Viewers
```

### Hosting and coordination

An Android foreground Service hosts the mode while it waits for a stream and during capture. Its Controller handles commands, settings, address changes and capture updates one at a time. It updates the screen and reports progress to Core. Pictures go directly from the capture attempt to HTTP delivery.

Core monitors the Controller even while capture is idle. The [module integration guide](../internal/01-module-integration.md) explains the Service and its notifications. [Controller coordination](../internal/02-coordination.md) covers commands, status reports and statistics.

## Addresses, listeners and readiness

The Controller applies the **Network filter** to addresses found on the device. It checks [local network permission](../../core/docs/runtime-permissions.md#permission-meanings) where required. The server tries to open a listener on each allowed address, all on the same port. A listener accepts connections at one address. If one fails, the others can still work.

Start requires an open instance with settings applied and successful cleanup of any previous attempt. The Controller also checks that at least one selected, permitted address has a working listener on the configured port. Whether a viewer can [reach that address](../README.md#make-sure-viewers-can-reach-you) depends on the network.

Addresses can come and go during a stream. Removing one disconnects viewers using it. If no address matches the filter for the chosen delay, capture stops. An address that still matches prevents that automatic stop even if the listener failed or permission is missing. See [address discovery](../internal/04-network-addresses.md) and [Start readiness](../internal/02-coordination.md#discovery-plan-and-start-readiness).

## Starting capture

Core [obtains consent](../../core/docs/screen-capture.md) for access to the screen or an app window. If the user declines, the attempt ends without a capture error. After approval, the Service enters its capture phase. The attempt acquires Android’s screen projection and passes it to a new Engine session with its own JPEG encoder.

The attempt subscribes to JPEGs before starting the Engine. Startup confirmation and the first picture can arrive in either order. A viewer can see a picture before the notification offers Stop, or still see the logo after capture has started. [Capture lifecycle](../internal/05-capture-lifecycle.md) describes the handoffs and what happens if a step fails.

## Delivering images

### From Engine frame to shared image

The encoder [lends a JPEG](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) to the capture attempt for one callback. The attempt copies the bytes into server storage before returning. If capture pauses or stops during the copy, the server discards that copy.

The server selects one picture for everyone. Each transfer can finish writing its current picture while newer ones arrive. A slow MJPEG reader skips ahead to the latest picture. When the picture stays the same, the server repeats it periodically. Each viewer uses a separate transfer, so adding viewers increases outgoing traffic.

### What viewers receive

| When | Picture available |
| --- | --- |
| The current capture has a live picture | The latest JPEG accepted by the server. It can stay visible during a settings change. |
| Before the first live picture, during a pause, after Stop or after a capture failure | The app logo by default. With **Last frame**, the most recent picture the server accepted, or the logo if there is none. |
| Capture resumes after a pause | The inactive picture until a fresh JPEG arrives. |

The built-in page receives status and appearance updates separately from images. A notice and the picture beside it can describe different moments. Direct image clients can use the same server without loading the page. See [how a browser views a stream](server.md#how-a-browser-views-a-stream) for the exchange. The [HTTP and WebSocket protocol](../internal/06-http-protocol.md) defines the exact formats.

[Statistics](../README.md#reading-the-statistics) measure JPEG production and outgoing data on the device. A repeated picture adds to traffic without increasing the encoder’s frame rate. Only the viewer can confirm what appeared on their screen.

## Settings

[Saved settings](../internal/03-settings.md) persist across openings. The Controller applies changes to their owners. During a stream, the Engine and encoder can adjust the picture, the server can update open pages, and the Controller can change the selected addresses and automation.

The JPEG encoder choice, HTTP port and access settings stay fixed from an accepted Start through cleanup. **Hide PIN when starting a stream** stays editable because it changes only the device’s display. After successful cleanup the Controller applies any deferred choices.

All listeners use the same access settings. Stop preserves viewer access. With protection on, reopening the mode or changing the PIN invalidates old protected links and signs browsers out, even at the same address. See [how access changes affect viewers](../README.md#how-access-changes-affect-viewers).

## Stopping, closing and recovery

A pause keeps the attempt alive. Capture can resume if conditions improve or you correct the capture settings. Changing JPEG quality alone won’t fix a pause. The app offers Stop even if startup paused before confirmation.

**Stop stream**, a notification action, Android ending screen sharing or [automation](../README.md#automation) can end the attempt. On Stop, the server switches to the inactive picture while capture resources are released. A failed capture can also leave the mode available for another Start after successful cleanup. A cleanup failure closes the mode.

Exit, a mode switch or **Restart mode** closes the instance and shuts down its server. Core [limits how long it waits](../../core/docs/module-contract-and-manager.md#close-and-replace-an-instance) for cleanup. A replacement can open while old resources are still being released. After a restart, sharing waits for another Start.
