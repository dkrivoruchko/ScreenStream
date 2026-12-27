# VNC settings and statistics

[Mode](../README.md) · Settings · [Architecture](architecture.md) · [VNC server](server.md)

[Change settings](#change-settings) · [Image](#image) · [Automation](#automation) · [Connection](#connection) · [Access](#access) · [Statistics](#statistics)

## Change settings

Scroll past **Statistics** or look in the adjacent pane on a wide screen.
Tap a group to expand it or use **Search settings** to find a control by name, description or option.
Switches and menus on the settings list save changes immediately. Close an editor to save valid changes.

You can change the picture, automation, network filter, stream name and password visibility while sharing.
Wait until the stream has fully stopped to change **TCP port**, **Authentication method**, **Viewer password**,
**Limit sign-in attempts** or the server certificate.

## Image

| Setting | What it does |
| --- | --- |
| **Capture area** | Selects the **Full area** (default), **Left half** or **Right half** of the shared screen or app. |
| **Crop** | Trims a nonnegative whole number of pixels from each edge of the selected area. Leave at least one pixel in each dimension. The switch is off by default and preserves the values when turned off. |
| **Image size** | **Scale** accepts 0.01% to 200% and defaults to 50% of each dimension. **Size** fits the picture within a width and height of 1–8192 pixels each. **Stretch image** fills both dimensions exactly and can distort the picture. The estimate can differ for a shared app. |
| **Rotation** | Turns the cropped picture clockwise by 90°, 180° or 270°. The default is 0°. |
| **Mirror** | Flips the rotated picture. **Horizontal** swaps left and right. **Vertical** swaps top and bottom. The default is **None**. |
| **Grayscale** | Removes color. Off by default. |
| **Frame rate** | **Auto** (default) aims for the highest available rate. **FPS limit** caps capture at 1–120 frames per second. **Interval** limits how often new frames are captured. Choose 1–3600 seconds. Longer intervals make motion less smooth. |

ScreenStream applies the crop before rotation and sizes the result after rotation and mirroring.
Scaling can reveal traces of cropped content. Keep private information out of the shared area.
If the image size changes, viewers without [DesktopSize support](../README.md#choose-a-vnc-viewer) need to reconnect.

## Automation

| Setting | What it does |
| --- | --- |
| **Automatic stream stop** | Ends sharing if no stream address is ready for the selected delay. Choose 10–1800 seconds. The default is 60 seconds. |
| **Keep screen awake** | Asks Android to keep the screen on while sharing. It can still dim and uses more battery. Off by default. |
| **Stop when the device sleeps** | Ends sharing when the device sleeps. Tap **Start stream** again after waking it. Android can also end sharing when the device locks, even with this option off (the default). |
| **Warn about viewer disconnects** | Can show a message if a transfer stalls or a viewer requests an unsupported pixel format. On by default. Normal disconnects are silent. |

The countdown starts once address discovery has finished and no address is ready.
It can run while you approve sharing. **Stop now** shows the time left when available.
Changing **Network filter** resets the countdown. Changing the delay keeps the original start time.
Sharing continues if any address recovers in time.
Losing the last viewer alone doesn’t start the countdown.

## Connection

| Setting | What it does |
| --- | --- |
| **Network filter** | Selects which device addresses can accept connections. The default is private IPv4 on Wi-Fi and Ethernet. Removing an address can disconnect viewers. |
| **TCP port** | Sets the port on all addresses, from 1024 to 65535. The default is 5900. Changing it disconnects everyone and invalidates old links. |
| **Stream name** | Sets the name viewers see on their next connection, up to 64 characters on one line. Some emoji count as two or more characters. The default can reveal the device manufacturer and model. Leave the name blank to omit it. |

In **Network filter**, select at least one option in each group. An address must match all three groups.

| Filter | Choices |
| --- | --- |
| **IP version** | Choose **IPv4**, **IPv6** or both. |
| **Network type** | Choose **Wi-Fi**, **Ethernet**, **Mobile data** or **VPN**. **Other** covers remaining connections, including some hotspots and USB tethering connections. |
| **Address type** | **Private** includes typical home network addresses. **Non-private** includes public addresses. **IPv4 link-local** works only on the same local network. **Loopback** works only on this device and requires **Other** under **Network type**. |

Adding options can make the server reachable from more places. If two interfaces share an IP address,
the filter can’t isolate them. Removing one can disconnect viewers even if the other keeps that address.

## Access

| Setting | What it does |
| --- | --- |
| **Authentication method** | Selects [VncAuth or X509Plain (TLS)](../README.md#control-access) for all viewers. The default, **VncAuth**, leaves images unencrypted. Switching methods disconnects everyone. |
| **Viewer password** | Sets the password and when it changes for the selected method. Viewers disconnect when the server applies a new active password. |
| **Limit sign-in attempts** | By default, five failed attempts from one IP address block new sign-ins from that address for three minutes. Choose 1–60 minutes for future blocks. Turning the limit off clears current blocks. Existing connections stay open. |
| **Hide password when starting a stream** | Hides the password on the Android screen when sharing begins. On by default. The password stays the same. Hide it yourself before starting to keep it out of the first picture. |
| **Server certificate** | Shows the TLS certificate’s validity dates when available and lets you verify or replace it. |

**Viewer password.** Each method has its own password and policy. **New on open** (default) generates
a fresh password each time you open VNC mode. **Permanent** keeps the current password or lets you enter
your own using A–Z, a–z and 0–9. Use exactly 8 characters for VncAuth or 8–16 for X509Plain.
Clearing a permanent password generates a replacement. **Generate new password** works with either policy.

Closing the editor submits the change. The old password can still work while the save is pending or if it fails.
Before [changing audiences](../README.md#change-audiences), wait for **Viewer password** to unlock.
Check the active password under **Stream addresses** even if you see “Couldn’t save access settings”.

### Server certificate

For **X509Plain (TLS)**, open **Server certificate** and check **Valid from** and **Valid until**.
Before signing in, use the tab that matches what the viewer shows or requests.

- **Fingerprint**. Compare the full SHA-256 certificate fingerprint.
- **Public key pin**. Compare the viewer’s quoted `pin-sha256` value with the text after `sha256/` in ScreenStream.
  Capitalization matters.
- **PEM**. Copy the entire certificate, including the BEGIN and END lines.

Cancel sign-in if the fingerprint or pin differs. Some viewers require a matching host name
and can reject this [self-signed certificate](server.md#choose-a-profile) even after import.

An expired certificate doesn’t renew automatically. To replace the certificate and key in standby,
tap **Generate new certificate** and confirm **Replace certificate**. This disconnects X509Plain viewers.
Verify the new fingerprint or pin before signing in again.

## Statistics

The **Statistics** card under **Stream addresses** shows frame rate, active connections and outgoing traffic.
Tap it to see the last 60 seconds of activity and up to three connections.
Active connections appear first, followed by recent disconnects if there’s room.
Tap **View all** for the full list when available.
Recent disconnects normally stay listed for about five seconds. Changes to access settings can clear these rows sooner.

| What you see | How to read it |
| --- | --- |
| **Viewer connections** | Active connections include viewers waiting in standby. Each row shows the sign-in method and total sent in MB. Active connections also show the current rate in Mbps. A dash for a new viewer’s rate means ScreenStream needs another measurement. Recent disconnects can show **Transfer stalled** or **Unsupported pixel format**. |
| **Outgoing traffic** | Shows megabits per second written to viewer connections in standby and during sharing, including partial writes and TLS overhead for encrypted connections. |
| **Frame rate** | Measures how many frames the Android device captures per second. |
| **Engine statistics** (when available) | Compare **Captured** frames with **Updates encoded** across all viewers. One frame can produce several updates or none. Totals remain visible after Stop until the next start attempt. |

In **Engine statistics**, **Raw / ZRLE** breaks down screen updates by encoding.
An update can cover only part of the picture. The totals exclude standby and resize messages.
**Average encoding time** excludes delivery. **Average update size** includes protocol headers and excludes TLS.

Under **Drops and errors**, one frame can have more than one reason for being discarded.
Check **Encoding failures** for problems preparing updates. These [measurements](architecture.md#what-the-numbers-measure)
can’t confirm what a viewer displayed.
