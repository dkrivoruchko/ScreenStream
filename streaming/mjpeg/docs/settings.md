# MJPEG settings and statistics

[Mode](../README.md) · Settings · [Architecture](architecture.md) · [HTTP server](server.md)

[Change settings](#change-settings) · [Image](#image) · [Automation](#automation) · [Connection](#connection) · [Web page](#web-page) · [Access](#access) · [Statistics](#statistics)

## Change settings

Scroll past **Statistics** or look in the adjacent pane on a wide screen.
Tap a group to expand it or use **Search settings** to find controls across all five groups.
Switches and menu choices on the settings list save immediately.
Close an editor, including the **JPEG quality** slider, to save valid changes.
Correct any errors before closing it.

You can change most settings while sharing. Wait until the stream has fully stopped to change
**JPEG encoder**, **HTTP port** or access settings other than **Hide PIN when starting a stream**.

## Image

| Setting | What it does |
| --- | --- |
| **Capture area** | Selects the **Full area** (default), **Left half** or **Right half** of the shared screen or app. |
| **Crop** | Trims a nonnegative whole number of pixels from each edge of the selected area. Leave at least one pixel in each dimension. The switch is off by default and preserves the values when turned off. |
| **Image size** | **Scale** accepts 0.01% to 200% and defaults to 50% of each dimension. **Size** fits the picture within a width and height of 1–8192 pixels each. **Stretch image** fills both dimensions exactly and can distort the picture. The estimate can differ for a shared app. |
| **Rotation** | Turns the cropped picture clockwise by 90°, 180° or 270°. The default is 0°. |
| **Mirror** | Flips the rotated picture. **Horizontal** swaps left and right. **Vertical** swaps top and bottom. The default is **None**. |
| **Grayscale** | Removes color. Off by default. |
| **JPEG quality** | Balances detail against data use. Choose 0–100. The default is 80. |
| **Frame rate** | **Auto** (default) follows available pictures and processing capacity. **FPS limit** caps capture at 1–120 frames per second. **Interval** limits how often new frames are captured. Choose 1–3600 seconds. Actual updates can be slower. |
| **JPEG encoder** | **Auto** (default) uses optimized encoding when available. **Standard** disables that optimization. |

ScreenStream applies the crop before rotation and sizes the result after rotation and mirroring.
Scaling can reveal traces of cropped content. Keep private information out of the shared area.

## Automation

| Setting | What it does |
| --- | --- |
| **Automatic stream stop** | Ends sharing for everyone if no address is ready for the selected delay. Choose 10–1800 seconds. The default is 60 seconds. |
| **Inactive stream image** | Shows **App logo** by default during pauses and after Stop. **Last frame** shows the most recent available picture, even from an earlier stream. Both show the logo until the first picture is available. |
| **Keep screen awake** | Asks Android to keep the screen on while sharing. It can still dim and uses more battery. Off by default. |
| **Stop when the device sleeps** | Ends sharing when the device sleeps. Tap **Start stream** again after waking it. Android can also end sharing when the device locks, even with this option off (the default). |
| **Warn about skipped frames** | Can show “Frames skipped” when an MJPEG connection falls behind. Sharing continues. On by default. |

After **Start stream**, the countdown can run even while you approve sharing. It starts once
address discovery has finished and no address is ready. **Stop now** shows the time left when available.
Changing **Network filter** restarts the countdown. Changing the delay keeps the original start time.
Sharing continues if an address becomes ready in time. The number of viewers has no effect.

## Connection

| Setting | What it does |
| --- | --- |
| **Network filter** | Selects which device addresses can accept connections. The default is private IPv4 on Wi-Fi and Ethernet. |
| **HTTP port** | Sets the port in every link, from 1024 to 65535. The default is 8080. Changing it disconnects viewers. Share links with the new port. This doesn’t revoke access. To do that, [change the PIN](../README.md#change-audiences) with protection on. |

In **Network filter**, select at least one option in each group. An address must match all three groups.

| Filter | Choices |
| --- | --- |
| **IP version** | Choose **IPv4**, **IPv6** or both. |
| **Network type** | Choose **Wi-Fi**, **Ethernet**, **Mobile data** or **VPN**. **Other** covers remaining connections, including some hotspots and USB tethering connections. |
| **Address type** | **Private** includes typical home network addresses. **Non-private** includes public addresses. **IPv4 link-local** works only on the same local network. **Loopback** works only on this device and requires **Other** under **Network type**. |

Adding an option can make the stream reachable from more places. Removing one can disconnect viewers.
If two networks share an IP address, the filter can’t isolate them. Viewers may need to reconnect
when either network changes.

## Web page

These settings affect everyone watching in a browser, including during a stream.
[Browser controls](../README.md#watch-in-a-browser) let each viewer adjust their own view.

| Setting | What it does |
| --- | --- |
| **Background** | Sets the page color around the picture. The default is `#101418`. |
| **Stream name** | Sets the page label and browser tab title, up to 64 characters on one line. Some emoji count as two or more characters. The label is on by default and usually includes the device’s make and model. Turning off the switch beside **Stream name** hides only the page label. Clear or change the name for privacy. |
| **Stream name placement** | Places the name at the top (default) or bottom. |
| **Controls placement** | Places the controls at the bottom (default) or top. |

The name and controls both default to **Over image** with **Auto-hide**.
Each overlay can hide after four seconds of inactivity. Turn off **Auto-hide** to keep it visible
or select **Separate bar** to reserve space outside the picture.

## Access

Wait for protection, PIN and policy changes to save and take effect. If a save fails,
check the settings before starting. ScreenStream waits for you to tap **Start stream**.

| Setting | What it does |
| --- | --- |
| **PIN protection** | Requires a PIN or an [access link](../README.md#control-access). Off by default. ScreenStream prepares a PIN on first opening even with protection off. Turning protection on or off disconnects all viewers. Turning it off keeps the PIN but lets anyone who can reach the stream watch. |
| **PIN** | With protection on, **New on open** (default) generates a fresh PIN each time you open MJPEG mode. **Permanent** keeps the PIN and lets you enter six digits (0–9). The PIN stays the same across starts and stops. With protection on, changing the PIN disconnects all viewers and invalidates old access links. |
| **Limit PIN attempts** | By default, five wrong entries from one IP address block PIN entry from that address for three minutes. Tap the row to set 1–60 minutes or turn off its switch. People already watching keep access. |
| **Hide PIN when starting a stream** | Hides the PIN on the Android device by default. Hide it yourself before starting to keep it out of the first picture. |

**Generate new PIN** works with either policy. Closing the editor saves the PIN and policy together.
An empty field generates a new PIN, even with protection off. An invalid entry saves neither change.

The PIN attempt limit applies across all addresses. Changing the PIN leaves existing blocks in place.
A new duration affects future blocks. Turning off protection or the limit clears the counts and blocks.
See [Change audiences](../README.md#change-audiences) to revoke old links and protect the previous picture.

## Statistics

The **Statistics** card under **Stream addresses** shows frame rate, active connections and outgoing traffic.
Tap it to see the last 60 seconds of activity and up to three connections.
Active connections appear first, followed by recent disconnects if there’s room.
Tap **View all** for the full list when available.

| What you see | How to read it |
| --- | --- |
| **Viewer connections** | One person can have several connections. After the last image request ends, a connection normally counts as active for two seconds, then as disconnected for five seconds. A browser showing only the built-in logo or PIN form requests no pictures. |
| **Falling behind** | An MJPEG connection has skipped at least five pictures since it last kept up. Repeats and the logo don’t count. |
| **Outgoing traffic** | Shows megabits per second across viewers. Only complete JPEGs written to output buffers count, including repeats. A dash for a new connection’s rate means ScreenStream needs another measurement. |
| **Frame rate** | Estimates the number of new JPEGs produced each second on the Android device. Repeating a picture adds traffic without increasing this rate. |
| **Engine statistics** (when available) | Shows details of the current or last capture attempt. Totals remain visible after Stop until the next attempt. |

In **Engine statistics**, compare **Last JPEG size**, **Average frame read time** and
**Average encoding time** as you adjust image settings.

- **Encoded** counts successful encodes, including pictures later discarded.
  **Produced** counts JPEGs made available for delivery, even without a viewer.
- **Production · all reasons** adds outdated and failed input or encoding counts.
  One picture can contribute more than one reason.
- **Delivery · errors** counts failures handing JPEGs to the app’s delivery code.
  A successful handoff cannot confirm that a viewer received the picture.

Buffered pictures can arrive after Stop. Check the viewer’s screen to confirm delivery.
