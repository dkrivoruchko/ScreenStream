# ScreenStream VNC

Show your Android screen to one or more people using the VNC viewers they already have.
Viewers can sign in and check the connection before you start a live demo.
You can stop sharing for a break and start again with the same viewers connected.

Sharing is **view-only**. Viewers can’t control the device, hear audio, transfer files or share the clipboard.
Each person needs a [compatible VNC viewer](#choose-a-vnc-viewer) and a network that lets it reach your Android device.
For direct viewing in a browser without a VNC client, try [MJPEG mode](../mjpeg/README.md).

[Share](#share-your-screen) · [Connect](#connect-viewers) · [Access](#control-access) · [Viewers](#choose-a-vnc-viewer) · [Picture](#adjust-the-picture) · [Stop](#stop-sharing) · [Troubleshooting](#troubleshooting) · [More documentation](#more-documentation)

## Share your screen

> [!WARNING]
> Use the default **VncAuth** only on a trusted network. Its [authentication is weak](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.2.2).
> Anyone who intercepts the traffic can see your screen. For encrypted viewing,
> [set up X509Plain (TLS)](#control-access) and verify the certificate before signing in.

1. Connect your Android device and the viewing device to the same trusted Wi-Fi.
2. In ScreenStream, tap the current streaming method or **Choose a streaming method**.
   Select **Sharing via a viewer app (VNC)**. Allow local network access if asked.
3. Under **Stream addresses**, choose a [ready Wi-Fi address](#connect-viewers).
   For example, if the link is `vnc://192.168.1.23:5900`, enter host `192.168.1.23` and TCP port `5900` in the viewer.
4. For **VncAuth**, tap **Show** beside the password in ScreenStream and enter it in the viewer.
   Check that the viewer displays the ScreenStream logo.
5. Tap **Hide** if the password is visible. Sharing the whole screen can expose notifications and the password.
   On Android 7–13, sharing can start immediately without another prompt.
   Tap **Start stream**. If ScreenStream explains screen sharing, tap **Continue**.
   If Android asks, choose a single app when available before approving.
6. Scroll in the shared app and check that the picture moves in the viewer.
   If the viewer disconnects when the picture changes size, reconnect while the stream is running.

**Stop stream** ends live sharing. Viewers can stay signed in and watch when you start again.
You can also [check connections or disconnect everyone](#stop-sharing).

## Connect viewers

Opening VNC mode starts the server. You can start sharing with one ready address, even before anyone connects.
Under **Stream addresses**, choose an address you can tap, without **Preparing…** or an error.
If prompted, use **Request permission** or **Open settings** to allow local network access.

Copy or share the VNC link, or show its QR code. Neither includes the password.
Tell viewers which sign-in method to use and share the password privately.
Tapping the link on Android tries to open a viewer on that same device.

If the viewer can’t open a VNC link, enter the host and port separately or use the menu beside the copy button.

| Viewer expects | What to use |
| --- | --- |
| Address with a port | **Copy host:port**, for example `192.168.1.23:5900` |
| A double colon before an explicit TCP port | **Copy host::port**, for example `192.168.1.23::5900` |

Keep the brackets around an IPv6 address in a link, for example `vnc://[2001:db8::9]:5901`.

Guest Wi-Fi can block connections even with a ready address.
For other networks, open **Connection settings** → **Network filter**.

- **Hotspot or USB tethering.** Try **Other** under **Network type**.
- **Shared VPN.** Include **VPN** under **Network type**.
- **Preview on this device.** Include **Other** and select only **Loopback** under **Address type**.
  A **This device only** address cannot serve another device.

Changing the filter can disconnect viewers or make the stream reachable from more places.
Check the addresses again before sharing.

## Control access

Check the current method and credentials under **Stream addresses**.
When you share the whole screen, viewers can see any password you reveal.
Use the copy button beside the hidden password to avoid displaying it in ScreenStream.
Tap **Hide** before starting if the password is visible. Automatic hiding can take effect after the first picture.

To change methods, stop sharing and open **Access settings** → **Authentication method**.
Each method has its own password. Switching methods disconnects everyone.

| Method | Viewer requirements | Sign-in details |
| --- | --- | --- |
| **VncAuth** (default) | RFB 3.3 or 3.8 with VNC authentication | Password of exactly 8 characters. Screen images are unencrypted. |
| **X509Plain (TLS)** | RFB 3.8 with VeNCrypt 0.2, X509Plain and TLS 1.2 or 1.3 | Username `screenstream` and a password of 8–16 characters. TLS encrypts the stream. |

### Set up encrypted viewing

1. Select **X509Plain (TLS)** in ScreenStream and connect from the viewer.
2. Before sending credentials, compare the viewer’s full SHA-256 certificate fingerprint with the one in ScreenStream.
   If they differ, cancel the connection. If the viewer needs a public key pin or a PEM certificate,
   see [Server certificate](docs/settings.md#server-certificate).
3. Once you’ve verified the certificate, enter the username and password exactly as shown.

### Change audiences

The password stays the same when you start or stop sharing. Reopening VNC mode generates a new one
unless you choose **Permanent** in **Viewer password**. To change the password without closing the mode,
follow these steps.

1. Tap **Stop stream** and wait for **Access settings** to unlock.
2. Open **Viewer password**, tap **Generate new password** and close the editor.
   Viewers disconnect when the server applies the new password. The old password can still work while the save is pending.
3. Wait for **Viewer password** to unlock. Check the active password under **Stream addresses**, even if you see
   “Couldn’t save access settings”. If the password hasn’t changed, repeat step 2.
4. Once you’ve confirmed the change, share the password only with the new group.
   Tap **Hide** if the password is visible, then restart the stream. The address can stay the same.

## Choose a VNC viewer

Check that your version supports the [selected sign-in method](#control-access) over TCP.
Look for **DesktopSize** support so the viewer can follow changes in picture size,
for example when you rotate the device or start sharing a single app. Otherwise, reconnect after a resize.

| Platform | Tested viewers |
| --- | --- |
| Windows | TigerVNC, TightVNC Viewer |
| macOS | Screen Sharing, TigerVNC |
| Android | AVNC, bVNC |
| iOS | minimalVNC, Mocha VNC Lite |

For **X509Plain (TLS)**, one viewer to try is TigerVNC. Its [viewer manual](https://tigervnc.org/doc/vncviewer.html)
lists X509Plain under **SecurityTypes**. Check that your version can [verify the certificate](docs/settings.md#server-certificate).

Viewers can request the full picture or just the changes. ScreenStream supports Raw and ZRLE in 8-, 16- or 32-bit true color.

For [noVNC](https://github.com/novnc/noVNC#server-requirements) in a browser such as Chrome, Firefox, Edge or Safari,
select **VncAuth** in ScreenStream and use a separate WebSocket-to-TCP bridge.
Use a trusted network. Images travel unencrypted between the bridge and ScreenStream.

## Adjust the picture

Open **Image settings** or use **Search settings**. You can make these changes while sharing.
Close an editor to save valid changes.

| What you want | What to try |
| --- | --- |
| Make small text clearer | Under **Image size**, raise **Scale** from the default 50% toward 100%. This can increase traffic. Enlarging beyond the original adds no detail. |
| Show part of a screen | Choose **Left half** or **Right half** in **Capture area**. Under **Crop**, set the pixels to trim from each edge of the selected area and turn on the switch. Leave part of the picture visible. |
| Fit a display | Under **Image size**, choose **Size** and enter the width and height. Leave **Stretch image** off to keep the original proportions. |
| Reduce traffic | Lower **Scale** or choose **FPS limit** under **Frame rate**. For occasional updates, choose **Interval** to capture less often. Check **Outgoing traffic** in **Statistics** as you adjust. |

**Never rely on cropping to hide private information.** Scaling can mix pixels across crop edges.
Wait until the stream fully stops to change **TCP port** or [access settings](docs/settings.md#access).
**Hide password when starting a stream** stays available.

## Stop sharing

Tap **Stop stream** in ScreenStream or **Stop** in the notification.
The last picture may remain visible until the viewer receives the standby logo.
You can’t erase pictures a viewer has already received.

- **Take a break.** Leave VNC mode open. Viewers who stay connected can watch the next stream without entering the password again.
- **Check connections.** Before restarting, expand **Statistics** under **Stream addresses** to check active connections, including viewers in standby.
  Tap **View all** when available. If you see an unfamiliar connection, [change the password](#change-audiences).
- **Disconnect everyone.** Switch streaming methods or tap the power icon in the header and confirm **Exit**.

On Android 13 or later, tap the gear in the header to open **App settings**, then select
**Add Quick Settings tile**. Tap **Stop stream** in Quick Settings while sharing.
In standby, **Open ScreenStream** opens the app without starting capture.

On [Android 15 QPR1 and later](https://developer.android.com/media/grow/media-projection#status_bar_chip_auto_stop),
you can also stop sharing from the status bar. Locking the device ends sharing automatically.

## Troubleshooting

| What you see | What to try |
| --- | --- |
| **Background activity restricted** | The warning itself doesn’t block sharing. If you plan to switch apps, tap **Open settings** and allow background activity in ScreenStream’s battery settings. |
| **VNC mode is unavailable** or **VNC isn’t responding** | Tap **Restart mode**. If the issue recurs, check that ScreenStream can run in the background. This message alone does not identify the cause. |
| No stream address or **Start stream** unavailable | Check Wi-Fi, allow [local network access](#connect-viewers) if prompted and review **Network filter**. Wait for a ready address and check for password or certificate warnings. |
| **Address or port unavailable** | Tap the error to retry. If the port is in use, stop sharing, change **TCP port** under **Connection settings** and share the new link. |
| **Permission denied**, **Server unavailable** or **Server failed** | Tap the error to retry. |
| **Local network permission required** | Tap **Request permission** or **Open settings** to allow local network access. |
| A ready address but no connection | Check the current host and port. Try a network that lets devices reach each other. |
| The viewer shows the logo | The logo is normal in standby. Tap **Start stream** if needed and finish the Android sharing prompt. Check for a pause or error on the Android device. |
| Sign-in fails | Check the [sign-in method](#control-access) and current password. Reopening VNC mode can change it. By default, five failed attempts from one IP address block new sign-ins from that address for three minutes. Wait for the block to expire. |
| “New TLS connections are unavailable…” in ScreenStream | Wait for recovery. The stream can stop even with viewers connected. If the warning persists, stop sharing and check the [server certificate](docs/settings.md#server-certificate). Replacing it disconnects TLS viewers. |
| A certificate warning in the viewer | Cancel sign-in if the fingerprint differs. Check the [certificate](docs/settings.md#server-certificate) and its dates on the Android device. Some viewers require a matching host name and can reject the self-signed certificate even after import. |
| The viewer disconnects when sharing starts or the screen rotates | Reconnect at the new size or use a viewer with [DesktopSize support](#choose-a-vnc-viewer). |
| “Screen capture failed. Try starting the stream again.” | Tap **Start stream** again. If the app offers **Restart mode**, use it. After a restart, reconnect with the current password. |
| “The image settings don’t fit the selected area…” | Adjust **Capture area**, **Crop** or **Image size**, then tap **Start stream**. |
| **Streaming is paused** | Check that the selected area and crop leave a visible picture. Try a smaller image or restore the shared app. Sharing can resume without restarting. |
| Black or missing areas | Check which app or screen you shared. Android can hide protected content. Colors can differ, especially with HDR video. |
| Sharing stopped unexpectedly | Check whether the device locked or all addresses became unavailable. [Automatic stream stop](docs/settings.md#automation) defaults to 60 seconds without a ready address. Losing the last viewer alone won’t stop sharing. Tap **Start stream** to resume. |
| “Still stopping the stream…” persists | Wait a little longer. If the app offers **Restart mode**, use it and start sharing again. Viewers need to reconnect with the current password. |

## More documentation

- [Settings](docs/settings.md) lists options, defaults, [certificate controls](docs/settings.md#server-certificate) and [statistics](docs/settings.md#statistics).
- [Architecture](docs/architecture.md) explains how the server and viewers stay connected across captures.
- [VNC server](docs/server.md) describes RFB, authentication, TLS and framebuffer updates for client developers.
