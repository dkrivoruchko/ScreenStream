# VNC streaming

VNC is available in the FDroid and PlayStore builds of ScreenStream. It serves a view-only stream to native VNC viewers over matching device addresses.

1. Select **VNC** in the streaming method chooser. ScreenStream automatically prepares listeners on matching device addresses. In **Connection settings**, use **Network filter** to choose IP versions, network types, and address types. An address must match all three groups. The default selects private IPv4 addresses on Wi-Fi and Ethernet. Select **Other** under **Network type** and **Loopback** under **Address type** to connect from the device or through a tunnel. The default **Port** is `5900`.
2. In **Access settings**, choose **TLS** under **Encryption** if your viewer supports VeNCrypt and can explicitly trust the device certificate. Turn on **Password protection** to require a password. Encryption is set to **None** and password protection is off by default.
3. Grant local network access if prompted in **Stream addresses**. Each listed address shows its host and port and offers copy, share, and QR code actions for its VNC link. With password protection on, use **Show** or **Copy password** below the addresses to get the current password separately. For TLS, **Verify certificate** lets you view and copy the fingerprint and public key pin. **Copy certificate (PEM)** makes the certificate available for viewers with explicit trust configuration.
4. When at least one address is ready, choose **Start sharing** and grant Android screen-sharing permission. Connect the viewer to a ready address. TigerVNC uses `host::port` for an explicit port, for example `192.168.1.20::5900`. For TLS, compare the viewer's SHA-256 certificate fingerprint or `pin-sha256` public key pin with the value in the app before trusting the certificate.
5. **Stop sharing** shows the ScreenStream logo as the idle image. Viewers can stay connected while you are in VNC mode. Leaving VNC mode closes its listeners and disconnects viewers.

**New password on open** generates a fresh password each time you open VNC mode. Starting or stopping screen sharing keeps the current password. **Permanent password** saves the current password in ScreenStream's private settings and lets you enter one to eight printable ASCII characters. **Generate new password** works with either policy. Switching back to **New password on open** clears the saved password and keeps the current password for this module opening unless you regenerate it.

**Limit password attempts** is on by default. Five wrong passwords from an IP address block further attempts from that address for three minutes by default. You can set a duration from one to sixty minutes. Viewers already watching stay connected. **Hide password when starting a stream** masks the password in the overview when sharing starts. It is on by default and **Show** can reveal the password again.

Use **Search settings** to find a control. The port, network filter, access preferences, and Automation settings are saved across openings. Discovered addresses and bound endpoints belong to the current module instance. Changes to the port or listener access settings while idle reconfigure the listener and can disconnect viewers. Starting sharing locks those settings through consent, capture, and cleanup. If a port save races with Start, the capture keeps its active port and the saved port applies after successful cleanup. The network filter, **Hide password when starting a stream**, and Automation settings stay editable while sharing.

**Keep screen awake** requests that the display stay on after screen sharing starts. **Stop when screen turns off** stops the current attempt, including during consent or startup. When enabled, it also prevents Start while the screen is off. Turning the screen back on lets you start again. Both switches are off by default.

Image settings are saved and apply during sharing. You can change the capture area, crop, output size, rotation, mirroring, color mode, and frame rate.

**Stream name** is below **Port** in **Connection settings**. Its single-line editor accepts up to 64 characters and uses **ScreenStream** by default or when left blank. You can save changes while sharing. The running listener sends the saved name when a viewer initializes a new connection.

When a matching address is lost, its endpoint closes and other active endpoints continue serving. **Stop stream after address loss** stops the attempt when a complete address observation shows that none match the Network filter for the configured delay. The default is 60 seconds and the range is 10–1800 seconds. A matching address returning cancels the timer. Editing the delay uses the original time of loss. Changing the filter reevaluates the selection with a new timer if there are still no matches. The listener stays open and can bind matching addresses as they become available. Revoking local network access closes endpoints that require that permission immediately. If a local-network endpoint was active, sharing stops and any remaining permitted endpoints stay open.

If a viewer connects before capture has produced its first frame, the handshake can wait up to 10 seconds for the real dimensions. Viewers without resize support must reconnect after a geometry change. During a live resize, an already compressed ZRLE reply can finish at the previous dimensions. If capture stops before that reply is admitted to the transport, the viewer reconnects to reset its compression stream.

The listener uses the system TCP backlog. Each requested update rectangle is limited to 32 MiB before compression, measured in the viewer's pixel format after clipping to the framebuffer. An oversized update closes that viewer's connection. Capture Engine determines the framebuffer dimensions. A viewer can request smaller regions when a full-screen update exceeds the limit.

On normal exit or when idle settings replace a TLS listener, the server attempts to send `close_notify` to established viewers between updates. It gives those peers 750 ms to finish before closing any remaining sockets. Address loss and permission revocation close affected sockets immediately.

The Service and controller follow the [Core module contract](../core/docs/module-contract-and-manager.md). A module instance owns the listener lifecycle. The active sockets share one port and security configuration. One capture session belongs to a capture attempt. The listener survives normal capture Stop. Each new Start creates a fresh [VNC capture encoder](../../capture/encoder-vnc/README.md) and Capture Engine session. When live pixels become unavailable, viewers see the ScreenStream logo at the last submitted dimensions. Stop admission switches publication to this [static idle image](../../capture/encoder-vnc/docs/usage.md#encode-an-idle-rectangle). Encoded updates already submitted to the transport can finish independently of capture teardown.

Each idle viewer can occupy one blocking reader worker. The listener uses separate I/O capacity for accept and allows up to four ordinary writes to block at once, independently of reads. Waiting writers suspend before entering I/O. One listener worker handles deadlines and forced close, and a shared frame-change signal wakes writers waiting for new pixels. At most two rectangles encode concurrently. A shared 80 MiB budget covers live application payload arrays, including temporary ZRLE chunks during consolidation. A writer holds only the final payload's byte allowance while it sends it. Socket and TLS buffers, per-viewer codec state, and capture pixels have separate lifetimes.

## Protocol compatibility

ScreenStream advertises RFB 3.8 and accepts the listed standard version banners for the configured access mode. Viewers can use different supported versions on the same listener.

| Encryption | Password protection | Security type | Accepted RFB versions |
| --- | --- | --- | --- |
| None | Off | None | 3.3, 3.7, 3.8 |
| None | On | VncAuth | 3.3, 3.7, 3.8 |
| TLS | Off | VeNCrypt X509None | 3.8 |
| TLS | On | VeNCrypt X509Vnc | 3.8 |

A TLS listener refuses 3.3 and 3.7 connections with a protocol error explaining that TLS requires RFB 3.8.

ScreenStream uses three-byte ZRLE pixels for padded RGB888 when an RFB 3.3 viewer advertises the Apple Screen Sharing encoding signature.

ScreenStream discards standard clipboard messages from viewers up to 1 MiB. A larger clipboard message closes that viewer's connection.

## Source layout

- [Module root](src/main/kotlin/io/screenstream/vnc) holds the Koin registration, Streaming Core integration, and module state.
- [Network addresses](src/main/kotlin/io/screenstream/vnc/networkaddress) supplies bind candidates from Android network changes and defines address classification and filter criteria.
- [RFB server and sessions](src/main/kotlin/io/screenstream/vnc/rfb) manage listener and client lifecycles.
- [RFB protocol](src/main/kotlin/io/screenstream/vnc/rfb/protocol) handles the handshake and reads and writes wire messages.
- [RFB security](src/main/kotlin/io/screenstream/vnc/rfb/security) holds the authentication configuration and TLS identity.
- [Framebuffer updates](src/main/kotlin/io/screenstream/vnc/rfb/framebuffer) track requests, frame changes, and the shared payload budget.
- The VNC settings store owns saved Image, Automation, Connection and Access preferences. Editors submit field changes to the store, and the controller applies them according to the capture phase. A corrupt Preferences file or invalid settings JSON is replaced using the defaults. [Settings](src/main/kotlin/io/screenstream/vnc/settings)
- The stream address card, settings groups, and screen-sharing controls live in the module UI. [UI](src/main/kotlin/io/screenstream/vnc/ui)
