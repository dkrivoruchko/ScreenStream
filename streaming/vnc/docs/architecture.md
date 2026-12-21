# VNC architecture

[Mode](../README.md) · [Settings](settings.md) · Architecture · [VNC server](server.md)

Opening VNC mode starts a server on the Android device. **Start stream** gives that server a live picture.
A viewer can sign in, request a standby logo and watch several captures over one connection.
**Stop stream** ends the current capture. Closing the mode disconnects viewers.
Reopening it generates a fresh password under **New on open** and keeps a **Permanent** password.
To prevent viewers from signing in again with the old password, [change the active password](../README.md#change-audiences).

[Components](#components-and-lifetimes) · [Readiness](#when-an-address-is-ready) · [Picture flow](#from-start-to-a-picture) · [Statistics](#what-the-numbers-measure) · [Settings](#when-changes-take-effect) · [Recovery](#stop-recovery-and-close)

## Components and lifetimes

[Core](../../core/README.md) calls one opening of the mode a **module instance**.
Core coordinates Android permissions, consent and notifications.
An Android foreground service hosts the instance even in standby.
The controller processes commands, settings and server events in sequence. Capture can run
independently of the server’s work on viewer connections.

```mermaid
flowchart TB
    accTitle: How VNC serves a screen or standby picture
    accDescr: One controller manages capture and the server. Each viewer requests updates from the server. The encoder uses the latest screen image or a standby logo to prepare each reply.
    Core["Core and Android service"] --> C["VNC controller"]
    C -->|listeners and access| S["VNC server"]
    C -->|one attempt at a time| A["Capture attempt"]
    A -->|projection and settings| E["Capture Engine"]
    E -->|screen pixels| V["VNC encoder"]
    L["Standby logo"] --> V
    S -->|viewer requests| V
    V -->|framebuffer updates| S
    S <-->|RFB with optional TLS| P["Viewers"]
```

| Lifetime | Responsibility |
| --- | --- |
| Across visits | The settings store keeps preferences for both sign-in methods. Android Keystore holds the TLS identity. Changing the password leaves the certificate intact. |
| One open mode | [Core](../../core/internal/module-lifecycle.md) manages the service and decides which instance can accept commands. The [VNC controller](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleController.kt) coordinates settings, addresses, access, capture and shutdown. The server and [VNC encoder](../../../capture/encoder-vnc/README.md) stay available between captures. |
| One listening endpoint | The controller selects an address. The [server](../src/main/kotlin/io/screenstream/vnc/server/VncServer.kt) binds a socket on it and reports the result. Losing the endpoint closes connections accepted there. |
| One viewer connection | The server authenticates the viewer and handles the [RFB exchange](server.md). The encoder tracks framebuffer size, pixel format, encoding preferences, compression history and outstanding requests separately for each viewer. |
| One capture attempt | The [attempt](../src/main/kotlin/io/screenstream/vnc/VncCaptureAttempt.kt) owns one encoder run from acceptance of Start through consent, projection and cleanup. It can end before the first frame. |

## When an address is ready

A discovered address, a listening socket and a usable sign-in method answer different questions.
Check them in order when diagnosing a disabled **Start stream** button.

1. **Which addresses qualify?** The controller [tracks network addresses](../../core/internal/network-addresses.md)
   and groups selected interfaces by IP address, including the IPv6 scope.
   All selected interfaces sharing an address must satisfy the local network permission policy.
2. **Where is the server listening?** The server binds each eligible address separately and reports the applied
   configuration and listening endpoints. It allows up to three bind attempts per address, including the
   first, with a 250 ms retry delay. A manual retry for the current failure resets the attempt count.
   Other addresses can still work. A successful bind cannot guarantee a route from another device.
3. **Can a new viewer sign in?** All listeners require the same [access profile](server.md#choose-a-profile).
   X509Plain also needs the TLS signing key. A temporary key problem can block new sign-ins
   while established viewers remain connected.
4. **Can capture start?** With no attempt or setup edit in progress, the controller waits for settings
   to settle and the server to acknowledge the requested configuration. For X509Plain it checks the
   current signing key again. One usable listener is enough, even during discovery or if another bind failed.
   No viewer needs to be connected.

The UI shows a snapshot. The controller checks commands against the current state so a stale action
cannot bypass a permission change or stop a later attempt.

## From Start to a picture

### Capture on Android

1. The controller reserves an attempt ID and an encoder run, locks setup and clears the previous attempt’s totals.
2. The attempt requests [screen capture through Core](../../core/internal/screen-capture.md).
   With fresh or reused consent, the service requests a switch from waiting foreground to capture foreground
   before the attempt acquires a projection. If consent fails or the attempt loses permission to proceed,
   the attempt stops and cleans up.
3. The attempt acquires a projection and creates a [Capture Engine session](../../../capture/engine/docs/architecture.md).
   It must release the projection if creation fails. Successful creation transfers ownership to the engine.
4. The engine applies the [image and timing settings](../../../capture/engine/docs/settings.md)
   and supplies screen pixels to the encoder run. Startup can succeed before the first image is available.

### Delivery to each viewer

The encoder keeps the latest published picture even with no viewers. Each viewer requests a region
of its framebuffer. The encoder can prepare one update at a time for that viewer. A slow connection
can skip changes that another viewer receives.

| Picture available to the encoder | What happens to a viewer request |
| --- | --- |
| Before the first frame, after loss of image continuity or after Stop | The encoder can serve the standby logo in the viewer’s current framebuffer. |
| Live picture at the current size | A full refresh returns the requested pixels. An incremental request can wait for changes in that region. |
| Live picture at a different size | The server sends a [resize](server.md#handle-a-size-change) or closes the connection if the viewer cannot resize. This can happen on the first frame when a shared app differs from the initial size estimate. |
| Capture suspended with the last image preserved | New requests wait until compatible capture resumes or the encoder removes the old image. |

Once the encoder commits an update, the server must finish sending it or disconnect that viewer.
For Raw and DesktopSize this happens when `beginWrite()` returns `Ready`. For ZRLE it happens
before compression of the first tile because later updates share the compression history.
See [how the encoder handles pauses and backpressure](../../../capture/encoder-vnc/docs/architecture.md).

## What the numbers measure

A single captured frame can produce no updates, one update or several partial updates.
[Statistics](settings.md#statistics) follow three stages of this path.

| Stage | Measurement |
| --- | --- |
| Capture | FPS measures engine activity. While the engine is active, two seconds without a fresh sample count as zero FPS. |
| Encoding | The encoder counts prepared screen updates across viewers, including updates that later fail in transit. Capture and encoding totals remain visible after Stop until the next Start is accepted. |
| Transport | Traffic counts bytes accepted by viewer sockets after ServerInit, including partial writes and TLS overhead. History spans standby and captures. Each connection needs two samples for a rate. |

None of these measurements confirms that a viewer displayed a picture.

## When changes take effect

| Setting | When it takes effect |
| --- | --- |
| Image and frame timing | During capture. The engine may need to reconfigure before a new picture appears. |
| Automation | During the current attempt. Changing the [automatic stop delay](settings.md#automation) keeps the original countdown start time. |
| Network filter | While the mode is open. Removing one selected interface can replace a shared endpoint and disconnect its viewers even if the address stays the same. |
| Stream name | In ServerInit on the next connection. |
| TCP port, sign-in method, passwords, sign-in limit and certificate replacement | In standby. Setup stays locked from acceptance of Start through attempt cleanup. Another Start must wait for the server to apply setup changes. |
| Hide password when starting a stream | Editable during capture. Controls visibility on the Android screen. |

Some [setup changes disconnect viewers](server.md#handle-interruptions).
Starting another capture in the same mode keeps the current credentials.

## Stop, recovery and close

| Event | What can continue |
| --- | --- |
| Capture suspended | The same attempt can resume when the source returns or the crop fits again. Stop remains available. |
| No usable listener after discovery settles | The automatic stop countdown can run during consent or with a TLS viewer still connected. Any usable listener returning in time keeps the attempt alive. Losing the last viewer alone has no effect. |
| Stop accepted | The attempt stops the engine and encoder run. The server tracks [committed updates with a separate deadline](server.md#errors-and-limits). A viewer can retain the last picture until it receives another update. |
| Capture failed | Successful cleanup permits a new Start after the cause is corrected. If cleanup stalls, the UI can offer **Restart mode**. |
| Required cleanup failed, address monitor stopped or server encountered a fatal error | The mode instance ends. Viewers must reconnect to a new instance. |

The controller retains the attempt through cleanup, even if the caller stops waiting.
It rejects Stop commands for a different attempt ID. Repeated requests cannot extend the original write deadline.

Closing the mode blocks new work and shuts down capture, listeners, viewer connections and the encoder.
Core’s bounded wait can expire while the original owners are still releasing resources.
A replacement instance has its own controller and connections.
