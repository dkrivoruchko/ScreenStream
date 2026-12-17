# MJPEG architecture

[Overview](../README.md) · [Usage](usage.md) · Architecture · [HTTP server](server.md)

MJPEG mode turns the streaming device into a small web server. While the mode is open, the app serves a viewer page and images over direct HTTP on the device's network addresses. **Start stream** begins screen capture. The screen, or an app window approved in Android's consent dialog, becomes a sequence of JPEG images. Each viewer receives images from that sequence over a separate HTTP transfer.

This guide explains which component owns each kind of work, how long each one lives, and how the components cooperate when capture starts, stops or fails. [Usage](usage.md) describes sharing and each setting, and [HTTP server](server.md) defines the requests and responses that clients use.

## Contents

- [Components](#components)
- [Two lifetimes: the open mode and each capture](#two-lifetimes-the-open-mode-and-each-capture)
- [Hosting and coordination](#hosting-and-coordination)
  - [The Service](#the-service)
  - [The Controller](#the-controller)
- [Settings](#settings)
- [Addresses, listeners and readiness](#addresses-listeners-and-readiness)
- [Starting capture](#starting-capture)
- [Delivering images](#delivering-images)
  - [From Engine frame to shared image](#from-engine-frame-to-shared-image)
  - [What viewers receive](#what-viewers-receive)
  - [The viewer page and image clients](#the-viewer-page-and-image-clients)
- [Viewing access](#viewing-access)
- [Stopping, closing and recovery](#stopping-closing-and-recovery)
  - [Stop](#stop)
  - [Pauses and failures](#pauses-and-failures)
  - [Closing the mode](#closing-the-mode)
- [Status and statistics](#status-and-statistics)

## Components

MJPEG mode is built from three parts:

- [Core](../../core/README.md) opens the mode and hosts it in an Android Service. It also coordinates screen-sharing consent, runtime permissions and notifications.
- [Capture Engine](../../../capture/engine/README.md) captures and transforms pixels. The same per-run [JPEG encoder](../../../capture/encoder-jpeg/README.md) supplies the Engine input and caches the latest compatible JPEG.
- MJPEG mode supplies everything needed to serve those images over HTTP from the device's own network addresses.

| Component | Responsibility | Lifetime |
| --- | --- | --- |
| Mode manager (Core) | Opens and closes the mode, forwards Stop, handles app-wide Exit and watches control progress | The app process |
| MJPEG Service | The Android foreground Service that hosts one opening of the mode and creates its Controller | One opening of the mode |
| Controller | Coordinates settings, addresses, capture, HTTP delivery and the mode's screen, and reports to the manager | One opening of the mode |
| Capture attempt | Obtains screen-sharing consent, runs a Capture Engine session with a JPEG encoder, and copies borrowed JPEGs to HTTP delivery | One accepted Start, through its cleanup |
| Capture Engine session | Projects the shared screen or app, applies capture settings, and fills the encoder's RGBA input | One capture attempt |
| JPEG encoder | Encodes inputs, publishes JPEGs, and delivers borrowed frames to the capture attempt | One capture attempt |
| HTTP delivery | Owns the planned servers and their HTTP listeners, one per selected and permitted device address on the configured port. It also enforces viewing access, holds the shared current image, and serves the viewer page and its state | One opening of the mode |
| Address discovery | Watches the device's network interfaces and addresses | One opening of the mode |
| Settings | Saved image, connection, access, web page and automation preferences | Kept across openings |
| Viewers | The packaged browser page, or any client that reads MJPEG or JPEG over HTTP | Independent of the app |

```mermaid
flowchart TB
    Manager["Mode manager (Core)"] -->|starts| Service["MJPEG Service"]
    Service -->|creates| Controller
    Manager <-->|commands, status| Controller
    Controller -->|one per Start| Attempt["Capture attempt"]
    Controller -->|settings, addresses| HTTP["HTTP delivery"]
    Attempt <-->|projection, capture state| Engine["Capture Engine session"]
    Engine -->|filled RGBA input| JPEG["JPEG encoder"]
    JPEG -->|borrowed JPEGs| Attempt
    Attempt -->|copied JPEGs| HTTP
    HTTP <-->|HTTP| Viewers
```

The Controller supplies the packaged logo when HTTP delivery starts. Captured JPEGs go directly from the capture attempt to HTTP delivery.

## Two lifetimes: the open mode and each capture

Core calls one opening of a mode a **module instance**. Selecting MJPEG mode creates an instance, which lasts until Exit, **Restart mode**, the selection of a different mode, or a failure that closes it. HTTP delivery, address discovery and the viewing credentials belong to the instance. Viewers can therefore open the page as soon as a listener is ready, before any capture starts.

A **capture attempt** is one accepted Start inside the instance. It lasts from the consent request through capture until its cleanup completes. An instance runs one attempt at a time. A new Start is accepted only after the previous attempt has cleaned up successfully.

| Event | Module instance | Capture attempt | Viewers |
| --- | --- | --- | --- |
| Select MJPEG mode | Created. HTTP delivery and address discovery start. | None | Can open the page once a listener is listening, and see the inactive stream image |
| Start stream | Unchanged | Created: consent, then capture | Receive live images once the first JPEG arrives |
| Stop stream | Unchanged. Listeners and credentials stay. | Cleaned up | Stay connected and see the inactive stream image |
| Exit, Restart mode or another mode | Closed to new work. Cleanup can continue after the manager stops waiting. | Stop and cleanup requested | Disconnected when HTTP delivery shuts down. Old access links and viewing cookies then stop working. |

```mermaid
flowchart LR
    Ready["Mode open<br/>capture idle"] -->|Start, consent| Capturing
    Capturing -->|Stop, cleanup succeeds| Ready
    Ready -->|Exit or restart| Closed["Instance closed"]
    Capturing -->|Exit or restart| Closed
    Capturing -->|cleanup fails| Closed
```

## Hosting and coordination

### The Service

When Core opens MJPEG mode, it starts the Android Service. The Service requests waiting foreground before creating the Controller. The manager installs and [starts the Controller](../../core/docs/module-contract-and-manager.md#start-the-controller) while the instance is admitted. Start comes from MJPEG’s own controls. A late report or Stop cannot affect a replacement. [Exit](../../core/docs/usage.md#exit-the-app) applies to the whole app at delivery, even after a switch or fresh entry.

The Service manages two [foreground phases](../../core/docs/module-contract-and-manager.md#manage-capture-foreground).

- **Waiting.** The foreground Service keeps the web server available and uses the `specialUse` type on Android 14 and later. Its notification content offers Exit.
- **Capture.** After consent, the same Service enters capture foreground before acquiring the projection. Its notification content switches from Exit to Stop once the Controller processes confirmed capture. It can return to Exit while cleanup is still running. After successful cleanup, the Service returns to waiting while the mode remains open.

Core defines the [foreground content](../../core/docs/notifications.md#foreground-presentation) and routes [notification actions](../../core/docs/notifications.md#notification-actions).

### The Controller

The Controller is the single coordinator for the instance. It handles commands, saved settings, address changes and capture updates one at a time. As a result, each decision, such as whether to accept Start, sees one consistent picture of the mode. From that picture it publishes two things:

- **The mode's screen.** The screen shows the Start or Stop control, the stream addresses and their listener status, the PIN, and statistics. Actions on the screen go back to the Controller as requests, and the Controller decides whether they still apply.
- **Status reports to the manager.** Each report states whether capture is active, whether viewers are connected, which capture attempt is current, and any operation error. The Controller also sends a regular heartbeat, so the manager sees control progress even while capture is idle.

## Settings

Settings screens save directly to the mode's preference store. The Controller watches the saved values and decides when each one takes effect. Saving makes a value persistent; it becomes visible in the stream only when its owner applies it.

Settings fall into two groups:

- **Live settings** apply while you share. Image settings reach the running capture without restarting it. The Network filter changes the address selection, and with it the listeners. Web page settings update open viewer pages. The inactive-image setting changes what the server offers while there is no live image. Automation settings change what the Controller and the capture do next. **Hide PIN when starting a stream** controls whether the app screen masks the PIN when a capture starts.
- **Setup settings** are the JPEG encoder, the HTTP port and the access settings other than **Hide PIN when starting a stream**. They stay fixed from an accepted Start until that capture's cleanup succeeds, and the app disables their editors meanwhile. A Capture Engine session uses one encoder for its whole run, and a running capture keeps the port and the viewing credentials it started with. The Network filter stays live, so addresses can still appear or disappear during a capture. A setup value saved during a capture takes effect after cleanup succeeds.

When PIN protection is on and the PIN option is **New PIN on open**, the instance generates a fresh PIN while opening, before HTTP delivery applies the access settings. [Choosing settings](usage.md#choosing-settings) lists every setting with its choices and default.

## Addresses, listeners and readiness

Address discovery publishes the device's current network addresses. The Controller applies the **Network filter** to choose the stream addresses. Some addresses can be served only while Android's local-network permission is granted. The Controller checks that permission through Core's [Runtime Permissions](../../core/docs/runtime-permissions.md) and leaves such addresses out of the listener plan until the grant is present. The address row offers the permission request.

HTTP delivery applies the plan and opens the listeners. Each planned server is independently Pending, Listening or Failed. A failed server can be retried from its address row. HTTP delivery updates individual listeners during capture. [Stop](#stop) describes what happens if all matching addresses disappear.

Each address row offers actions to open, copy, share or show a QR code for the address:

- Opening an address uses the **plain address**. A browser that hasn't signed in to that address asks for the PIN when protection is on.
- Copy, share and QR use the **ready link** when available and fall back to the plain address. A ready link becomes available only after the row's listener is listening and the current access settings have been applied, and some addresses don't get one even then. With PIN protection on, the ready link carries the token, so it admits the viewer directly.

The Controller enables **Start stream** when all of these hold:

- the module instance is current and open, and the Controller has applied its settings;
- no capture attempt is in progress or awaiting successful cleanup;
- at least one server is Listening on the configured port, and its address is selected and permitted both in the latest discovery result and in the last selection the Controller processed.

The Controller checks these conditions again when it handles the request, so a tap can have no effect if conditions changed in between. A listening socket doesn't prove that a viewer can reach it; see [Make sure viewers can reach you](usage.md#make-sure-viewers-can-reach-you).

## Starting capture

A Start is a request. When the Controller handles it, the mode must still be ready. With **Stop when screen turns off** enabled, the screen must also be on and the Controller must register for screen-off events. Capture work begins once HTTP delivery registers the new attempt. From there, each resource has one owner at a time:

- **Consent.** Core obtains screen-sharing approval. If it needs a new approval, the app may show an explanation before Android's screen-sharing dialog, and viewers see that the device is waiting for permission. The original Service enters its capture phase before Core delivers the grant.
- **Screen access.** The attempt uses the grant to acquire a `MediaProjection` through Core. The attempt holds the projection until Capture Engine session creation succeeds. If creation fails, the attempt stops the projection itself.
- **Engine session.** The attempt subscribes to JPEGs and starts the Engine with the latest image settings it has received, including changes made while consent was pending. Only `Ready` from the Engine's `start()` confirms startup. A `Stopped` result ends the attempt before confirmation. The Controller uses that confirmation to offer Stop in the app and notification until it processes an accepted Stop. The first JPEG can arrive before or after confirmation.

If the user declines, the attempt ends without a capture error. A capture startup failure ends the attempt with an error. After successful cleanup, the same readiness rules govern Start. If Android refuses to let the Service enter its capture phase, the whole mode closes because its foreground host has failed. On Android 13 and earlier, Core can reuse the approval from a normally stopped capture, so the dialog may not appear ([consent reuse](../../core/docs/screen-capture.md#reuse-and-invalidation)). Core's [projection handoff](../../core/docs/screen-capture.md#projection-creation-and-handoff) and the [Engine session contract](../../../capture/engine/docs/usage.md#run-a-capture-session) define the shared rules.

## Delivering images

### From Engine frame to shared image

The JPEG encoder lends each JPEG for the duration of one callback. On the callback thread, the attempt offers a synchronous copy into storage owned by HTTP delivery. The encoder can publish more JPEGs during a callback. When the callback returns, the subscriber can skip intermediate images and receive the latest compatible one. HTTP delivery keeps the latest accepted JPEG. It can publish before startup confirmation. A pause or Stop revokes the current publication generation, so an in-flight copy from that generation is discarded when it finishes. [Handle JPEG frames](../../../capture/encoder-jpeg/docs/usage.md#keep-a-frame) defines the borrowing rules.

HTTP delivery holds one selected image for all viewers. Each response keeps the image it is writing valid until that write completes, so replacing the image never disturbs a transfer in progress. MJPEG readers always advance to the newest image and skip any images they missed. When capture is quiet, the unchanged image is repeated periodically. The server keeps no backlog of old frames for a slow reader; each client handles its own buffering and display. Each viewer receives its own HTTP transfer, so outgoing data grows with the number of viewers.

### What viewers receive

| Situation | Image served |
| --- | --- |
| The current capture generation has published a JPEG | The latest JPEG from that generation |
| No current frame, including before Start, while consent is pending, before the first JPEG on startup or after a pause, and when capture is paused, stopped or failed | The **Inactive stream image**: the app logo (default) or **Last frame**, the last captured JPEG accepted for publication (the logo if there is none) |

Reconfiguring an active capture can keep its existing live image selected. Resuming after a pause opens a new generation, and the inactive image stays selected until that generation publishes a JPEG. The last published capture JPEG survives Stop and later Starts until a newer JPEG replaces it or the mode closes. With **Last frame**, the server can keep offering that picture after Stop.

### The viewer page and image clients

The packaged browser page loads from the root URL. It requests images as MJPEG (the default) or as repeated single JPEGs, and receives state over a read-only WebSocket. Each state snapshot is complete. It carries the access result, a capture notice (waiting for permission, paused, stopped or failed), the kind of image currently selected and the shared appearance.

State and images travel separately and can arrive in either order; the page combines them. Other clients can read the MJPEG or JPEG URLs directly. [HTTP server](server.md) defines the routes, media framing and state schema. [Watching in the browser](usage.md#watching-in-the-browser) describes the page's controls and automatic recovery.

## Viewing access

Viewing credentials belong to HTTP delivery for the whole instance, and all listeners share them. Access is open by default. With PIN protection enabled:

- the six-digit PIN is a saved setting;
- HTTP delivery generates a random **token**, which ready links and their QR codes carry, and a **viewing cookie**, which a browser receives after presenting a valid ready link or the PIN. Neither is saved;
- a viewer who opens the plain address enters the PIN.

Wrong-PIN limiting blocks further PIN checks from one peer IP address across all listeners. Viewers who are already authorized keep their access.

| Change | Effect on credentials |
| --- | --- |
| Start or Stop | Kept |
| Reopening the mode or Restart mode | New token and cookie. With protection on and **New PIN on open**, also a new PIN. |
| Turning protection on or off, or changing the PIN while protection is on | Replaced. Connected viewers are disconnected and reconnect under the new rules. |

Access changes are setup settings ([Settings](#settings)). Hiding the PIN on the mode's screen doesn't affect HTTP enforcement. [Decide who can watch](usage.md#decide-who-can-watch) explains the user-facing choices, and [HTTP server](server.md) defines token exchange, the cookie and PIN submission.

## Stopping, closing and recovery

### Stop

A Stop can come from **Stop stream** in the app, Stop in the notification, Android ending screen sharing (for example from its status-bar control), or an automation setting:

- **Stop when screen turns off** stops capture when the screen turns off.
- **Stop stream after address loss** stops capture when the Network filter has selected no address for the configured delay. A selected address counts even if it lacks permission or its listener failed to open.

Each Stop targets one capture attempt, so a delayed Stop for an earlier attempt cannot end a newer one.

When Stop is accepted, the attempt revokes publication at once and HTTP selects the inactive stream image with the stopped notice. Cleanup stops the Engine session or, if the Engine never acquired it, any raw projection the attempt still holds. It independently cancels and joins the JPEG subscription and settles the projection handoff with Core. A successful `awaitStopped()` confirms logical shutdown and a normally returned projection-stop call. Subscription completion confirms that any selected callback has returned. When every step succeeds and the mode remains open, the Service returns to its waiting phase. The [Engine stop contract](../../../capture/engine/docs/usage.md#check-shutdown) and [JPEG subscription cancellation](../../../capture/encoder-jpeg/docs/usage.md#replace-a-subscriber) define these waits and the remaining boundaries for physical resource release.

After successful cleanup, setup settings saved in the meantime take effect, and Start can become available under the same readiness rules. If cleanup is slow, the app reports "Still stopping the stream…" and offers **Restart mode**. If cleanup fails, the whole mode closes ([Pauses and failures](#pauses-and-failures)).

### Pauses and failures

MJPEG mode distinguishes problems that a capture attempt can survive from problems that end the attempt or the whole instance.

| Situation | Capture attempt | Module instance | What users see |
| --- | --- | --- | --- |
| The Engine pauses output because the settings don't fit the capture area, the capture source is unavailable, or resources are insufficient | Continues, paused | Unchanged | The app shows the pause reason. Stop stays available after startup is confirmed. The button can still show progress while startup is pending. Viewers see the paused notice and the inactive stream image. |
| Capture startup fails, the Engine fails, or a frame copy fails | Ends and cleans up | Stays open unless another failure or Exit closes it. Start returns after successful cleanup. | The app reports an error and offers **Restart mode**. A later successful Start clears it. |
| Capture cleanup fails | Ends | Reports failure and shuts down | The app shows a mode failure and offers **Restart mode** |
| HTTP delivery, address discovery or settings fail, Android refuses the Service's capture phase, or Android unexpectedly destroys the Service | Stopped | Reports failure and shuts down | Same as above |

A paused capture can resume when capture conditions change or changed capture parameters reach the Engine. A change to JPEG quality alone leaves capture paused. The app does not retry on a timer. [Handle errors and recovery](../../../capture/engine/docs/settings.md#change-settings-and-recover) defines the Engine's pause categories, and [Streaming Module Notifications](../../core/docs/notifications.md#error-presentation) describes how Core presents operation errors and failures.

### Closing the mode

Exit (from the app or the notification), **Restart mode** and selecting a different mode all ask the manager to close the instance. The instance stops accepting work, stops any capture attempt, shuts down HTTP delivery (ending every viewer connection and discarding the token and viewing cookie) and closes address discovery. After capture cleanup, it stops the Service.

The manager waits only for a limited time, so a replacement instance can open while the old one is still releasing resources. **Restart mode** opens a replacement that waits for a new Start, with a new token and viewing cookie when protection is on. [Closing and replacing an instance](../../core/docs/module-contract-and-manager.md#close-and-replace-an-instance) describes the manager's side.

## Status and statistics

Core's manager tracks whether the instance's control work keeps making progress. Capture and network readiness are separate facts. When the instance is unresponsive or has failed, the app offers **Restart mode**. See [manager state](../../core/docs/usage.md#read-manager-state) for the meaning of each state.

The mode's statistics use measurements from Capture Engine, JPEG and HTTP delivery.

| Figure | Source | Meaning |
| --- | --- | --- |
| Frame rate | JPEG statistics sampled about once a second | Estimated rate of JPEG publications between samples. Shown while capture is Active |
| Outgoing traffic and per-client rate | HTTP delivery samples | Rate of completed JPEG payload bytes written between samples, including repeated images |
| Clients | HTTP delivery samples | One row per server and peer IP/port pair, kept briefly after the last media response ends |
| Slow reader | HTTP delivery | An MJPEG response marked slow after skipping enough JPEGs published by HTTP in the current capture generation |
| Capture and JPEG statistics | Separate Capture Engine and JPEG snapshots | Readback and input drops from Capture Engine, encoding time, last JPEG size, publication counts, stale frames and failures from JPEG |

The one-minute history belongs to the instance. It survives Stop and Start and resets when the mode reopens. With **Warn about skipped frames** enabled, a sampled slow MJPEG connection can trigger a "Frames skipped" warning during confirmed Active capture. The figures describe production and completed writes on the device. [Reading the statistics](usage.md#reading-the-statistics) explains how to use them, and [Statistics and native state projection](../internal/01-module/03-coordination.md#statistics-and-native-state-projection) defines the calculations.
