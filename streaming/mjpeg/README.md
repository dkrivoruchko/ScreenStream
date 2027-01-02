# ScreenStream MJPEG

Share your Android screen with several people through a browser link. You can show a drawing
on a projector while others follow along on their own screens and adjust the zoom independently.
Viewers don’t need a separate app, an account or internet access.

MJPEG sends pictures without audio. Viewers connect directly to your Android device,
so they need a network that lets them reach it. Each viewer uses additional bandwidth.
For encrypted viewing with a compatible client, see [VNC with X509Plain (TLS)](../vnc/README.md#control-access).

[Share](#share-your-screen) · [Connect](#connect-viewers) · [Access](#control-access) · [Browser](#watch-in-a-browser) · [Other apps](#use-a-player-or-save-an-image) · [Picture](#adjust-the-picture) · [Stop](#stop-sharing) · [Troubleshooting](#troubleshooting) · [More documentation](#more-documentation)

## Share your screen

> [!WARNING]
> Use a trusted network. By default, anyone who can reach the stream can watch.
> Even with **PIN protection**, HTTP carries the pictures, links and PIN without encryption.
> Keep shared links and QR codes private. They can grant access without a PIN prompt.

1. Connect your Android device and the viewing device to the same trusted Wi-Fi.
2. In ScreenStream, tap the current streaming method or **Choose a streaming method**.
   Select **Direct browser sharing (MJPEG)**. Allow local network access if asked.
3. To [limit access](#control-access), turn on **PIN protection** in **Access settings**.
   If protection is on, wait for the PIN row under **Stream addresses** before sharing.
4. Under **Stream addresses**, choose a [ready Wi-Fi address](#connect-viewers).
   Scan its QR code on the viewing device or share the page link and open it in a browser.
   If the browser asks for a PIN, tap **Show** in ScreenStream. Enter the six digits in the browser
   and select **Connect**. The ScreenStream logo is normal before the first stream.
5. Tap **Hide** if the PIN is visible. Sharing the whole screen can expose notifications and the PIN.
   On Android 7–13, sharing can start immediately without another prompt. Tap **Start stream**.
   If ScreenStream explains screen sharing, tap **Continue**. If Android asks, choose a single app
   when available before approving.
6. Draw a line or scroll in the shared app. Check that the browser shows the change.
   On a projector, try **Fit to window**.

**Stop stream** ends live sharing. Viewers can stay connected and watch when you start again.
[Stop sharing](#stop-sharing) explains how to hide the last picture or disconnect everyone.

## Connect viewers

The viewer page is available as soon as an address is ready. You can start sharing before anyone connects.
Under **Stream addresses**, look for an address you can tap, without **Preparing…** or an error.
If prompted, use **Request permission** or **Open settings** to allow local network access.

Send the page link, show its QR code or ask the viewer to enter the full address, including
the port, for example `http://192.168.1.23:8080/`. After any PIN prompt, open **More** in the
browser and check that **Status** says **Connected**. A ready address on the Android device
doesn’t guarantee a connection. Guest Wi-Fi can block devices from reaching each other.

For other networks, open **Connection settings** → **Network filter**.

- **Hotspot or USB tethering.** Try **Other** under **Network type**.
- **Shared VPN.** Include **VPN** under **Network type**.
- **Preview on this device.** Include **Other** and select only **Loopback** under **Address type**.
  A **This device only** address cannot serve another device.

Changing the filter can disconnect viewers or make the stream reachable from more places.
Check the addresses again before sharing.

## Control access

With **PIN protection** on, choose how to invite viewers.

| What you want | What to share |
| --- | --- |
| Ask for a PIN | Give viewers the plain address shown under **Stream addresses**. Tapping it opens that address on your device. A browser that already has access can go straight in. A different address may ask again. |
| Let viewers open a link directly | Use the copy, share or QR button beside a ready address. These normally include access. Anyone with that link can watch. Until access is ready, and for some IPv6 addresses, the buttons give the plain address instead. |

Tap **Show** to read the six-digit PIN or **Copy** to share it privately.
Tap **Hide** before starting. Automatic hiding can take effect after the first picture.
Links can remain in browser, clipboard or chat history.

### Change audiences

Stopping the stream leaves viewer access in place. Hide the previous picture and change the PIN before inviting a new group.

1. Tap **Stop stream** and wait for **Access settings** to unlock.
2. In **Automation settings**, set **Inactive stream image** to **App logo**.
   To discard the server’s copy of the picture, [close the mode](#stop-sharing) and reopen it.
3. Turn on **PIN protection** if needed. Open **PIN**, tap **Generate new PIN**, then tap **Show**
   to read it privately. Close the editor.
4. Under **Stream addresses**, tap **Show** and check that the PIN matches the one you generated.
   Tap **Hide**. If the PIN is missing or different, repeat step 3 before sharing.
5. Open a fresh link in a trusted browser. Check that **Status** under **More** says **Connected**
   and the page shows the logo. Share fresh links only with the new group.

Turning protection on, or changing the PIN while it is on, signs browsers out and invalidates old access links.
Reopening the mode also invalidates those links, even with a **Permanent PIN**. By default, the PIN
changes each time you open MJPEG mode with protection on. Anyone who knows the current PIN can still sign in.
Turning protection off opens access to everyone who can reach the device.

## Watch in a browser

Each viewer can adjust the picture independently. Use ScreenStream on Android to start or stop sharing.

| What you want | What to try |
| --- | --- |
| See the whole screen | Choose **Fit to window**. Try **Full screen** if available. |
| Read a tall page | Choose **Fit to width** and scroll down. **Original size** shows the picture at the dimensions the browser received. |
| Move controls out of the way | On a touchscreen, tap the image to hide or reveal controls set to auto-hide. The person sharing can choose **Web page settings** → **Controls placement** → **Separate bar** for everyone. |
| Watch while using another app | Choose **Picture in picture** if available. Select it again if prompted. The floating window can update less often. |
| Check the connection or picture size | Open **More** for **Status**, **Dimensions** and any notice from the Android device. |

The page tries to reconnect after interruptions. If the picture keeps freezing during a live stream,
choose **Retry connection** when offered. Under **More**, change **Streaming method** to **JPEG**
to load one picture at a time. Reloading the page restores **MJPEG**.

## Use a player or save an image

Under **Stream addresses**, open the menu beside the copy button.

- Choose **Copy stream link (MJPEG)** and paste the entire link into a compatible player.
- Choose **Copy image link (JPEG)**. Paste the entire link into a browser and save the picture.
  While sharing is inactive, the image can be the logo or a previous picture.

With PIN protection on, a player that can’t enter a PIN needs a link that includes access.
If you get a plain address, wait for access to be ready and copy again, or try another address.
See [link examples and how to save a JPEG with curl](docs/server.md#links-the-app-shares).

## Adjust the picture

Open **Image settings** or use **Search settings** while sharing. Close an editor to save valid changes.

| What you want | What to try |
| --- | --- |
| Read small text | Try **Original size** in the browser. On Android, open **Image size** and raise **Scale** from 50% toward 100%, or increase **JPEG quality** from 80. Both can increase traffic. |
| Reduce traffic or skipped frames | Lower the image size or quality. Under **Frame rate**, choose **FPS limit** or **Interval** to capture less often. Check **Statistics** for **Outgoing traffic** and connections marked **Falling behind**. |
| Show part of the screen | Choose a half under **Capture area**. To trim edges, enter pixels under **Crop**, leave part of the picture visible and turn on the switch beside **Crop**. |
| Fit a particular display | Under **Image size**, choose **Size** and enter a width and height. Turn on **Stretch image** only if distortion is acceptable. |

**Never rely on cropping to hide private information.** Scaling can mix pixels across crop edges.

To change **JPEG encoder**, **HTTP port** or [access settings](docs/settings.md#access),
wait for the stream to stop fully. **Hide PIN when starting a stream** stays available.

## Stop sharing

Tap **Stop stream** in ScreenStream or **Stop** in the notification.
Viewers can leave the page open and watch again the next time you tap **Start stream**.

- **Take a break.** Under **Automation settings**, choose **App logo** for **Inactive stream image**.
  Switching back to **Last frame** can reveal an earlier picture, even after a PIN change.
- **Check connections.** Expand **Statistics** under **Stream addresses** and tap **View all** if available.
  One person can have several connections. A browser showing only the built-in logo or PIN form
  requests no pictures, so an empty list doesn’t mean access has ended. If you see an unfamiliar
  connection, [change the PIN](#change-audiences) before restarting.
- **Disconnect everyone.** Switch streaming methods or tap the power icon in the header and confirm **Exit**.
  This also discards the server’s copy. Buffered pictures can still arrive after Stop.
  A disconnected browser can keep its last picture. You can’t erase what viewers already received.

**Use Quick Settings.** On Android 13 or later, tap the gear in the header to open **App settings**, then select
**Add Quick Settings tile**. Tap **Stop stream** in Quick Settings while sharing.
In standby, **Open ScreenStream** opens the app without starting capture.

On [Android 15 QPR1 and later](https://developer.android.com/media/grow/media-projection#status_bar_chip_auto_stop),
you can also stop sharing from the status bar. Locking the device ends sharing automatically.

## Troubleshooting

| What you see | What to try |
| --- | --- |
| **Background activity restricted** | The warning itself doesn’t block sharing. If you plan to switch apps, tap **Open settings** and allow background activity in ScreenStream’s battery settings. |
| **MJPEG mode is unavailable** or **MJPEG isn’t responding** | Tap **Restart mode**. If the issue recurs, check that ScreenStream can run in the background. This message alone does not identify the cause. |
| No stream address or **Start stream** unavailable | Check Wi-Fi, allow [local network access](#connect-viewers) and review **Network filter**. Wait for an address to become ready and PIN changes to save. |
| **Address or port unavailable** | Tap the error to retry. If the port is in use, stop sharing, choose another **HTTP port** in **Connection settings** and send fresh links. |
| **Permission denied**, **Server unavailable** or **Server failed** | Tap the error to retry. |
| **Local network permission required** | Tap **Request permission** or **Open settings** to allow local network access. |
| The page won’t open | Check the address, including `http://` and the port. Try a network that lets devices reach each other. If the page says the browser can’t connect, try another browser. |
| The browser blocks an unsafe or restricted port | Stop sharing. In **Connection settings**, try **HTTP port** 8080 and send fresh links. |
| A link stops working after a network change | Tap the address error to retry. If the address still looks ready, reopen MJPEG mode and share a fresh link. |
| A PIN prompt or an expired link | Ask for the current PIN or a fresh link. If the prompt returns after a correct PIN, allow cookies for the device address. By default, five wrong entries from one IP address block PIN entry for three minutes. Wait for the countdown to end. |
| The logo or a permission notice | Tap **Start stream** if needed and finish the Android sharing prompt. |
| “Image unavailable” or a frozen picture | Check access and confirm the device is sharing. Try **Retry connection** or [switch to JPEG](#watch-in-a-browser). |
| “Screen capture failed. Try starting the stream again.” | Tap **Start stream** again. If the app offers **Restart mode**, use it. Share fresh links after restarting. |
| You suspect a JPEG encoding problem | Once sharing has fully stopped, open **Image settings**, set **JPEG encoder** to **Standard** and try again. |
| “The image settings don’t fit the selected area…” | Adjust **Capture area**, **Crop** or **Image size**, then tap **Start stream**. |
| “Streaming is paused” | Check the message above the addresses. Adjust the crop or image size, try a smaller picture if resources are low, or wait for capture to return. You can stop even before the first picture arrives. |
| Black or missing areas | Check which app or screen you shared. Android can hide protected content. Colors can differ, especially with HDR video. |
| Sharing stops unexpectedly | Check whether the device locked or all stream addresses became unavailable. [Automatic stream stop](docs/settings.md#automation) defaults to 60 seconds without a ready address. Losing the last viewer alone won’t stop sharing. Tap **Start stream** to resume. |
| Choppy picture or “Frames skipped” | [Reduce image size, JPEG quality or frame rate](#adjust-the-picture). Check the viewer’s Wi-Fi signal. |
| A previous picture is visible after Stop | Choose **App logo** under **Inactive stream image**. Disconnected browsers can keep their last picture. |
| “Still stopping the stream…” persists | Wait a little longer. If the app offers **Restart mode**, use it and start sharing again. Share fresh links after restarting. |

## More documentation

- [Settings](docs/settings.md) covers defaults, limits, when changes take effect and [statistics](docs/settings.md#statistics).
- [Architecture](docs/architecture.md) explains how ScreenStream delivers one picture to multiple viewers.
- [HTTP server](docs/server.md) describes the HTTP and WebSocket protocol for custom clients.
