# MJPEG mode

Show a sketch from your Android tablet on a laptop, or let everyone follow along in their own browser. Viewers connect directly to your device. They need no extra app or account. On a Wi-Fi network that lets the devices reach each other, you can present without internet access. MJPEG shares pictures without sound.

## Contents

1. [What you can do](#what-you-can-do)
2. [Share your screen](#share-your-screen)
3. [Watching in the browser](#watching-in-the-browser)
4. [Using the stream in other apps](#using-the-stream-in-other-apps)
5. [Choosing settings](#choosing-settings)
6. [Reading the statistics](#reading-the-statistics)
7. [Troubleshooting](#troubleshooting)
8. [Learn more](#learn-more)

## What you can do

- **Choose what to show.** Share the whole screen or a single app when Android offers that choice. Crop the edges, rotate the picture or adjust the image size and quality as you go.
- **Give everyone a view that fits.** One viewer can see the whole sketch with **Fit to window** while another uses **Fit to width** to read the labels on a tall drawing. Each person chooses their own view. You can put the controls in a **Separate bar** for everyone so they leave the edges of the drawing clear.
- **Get set up before the demo.** Check the viewer page on the big screen before you start sharing. Take a break, then pick up where you left off with the same page open.

## Share your screen

[Start and stop](#start-and-stop) · [Network setup](#make-sure-viewers-can-reach-you) · [Who can watch](#who-can-watch) · [Projector example](#show-a-drawing-app-on-a-projector) · [Stop sharing](#stop-sharing)

### Start and stop

> [!WARNING]
> Use a network you trust. By default, anyone who can reach your device at a stream address can watch. Even with **PIN protection**, HTTP carries the pictures, links and PIN without encryption. Keep protected links and QR codes private. They can let someone in without typing the PIN.

1. In ScreenStream, tap the current streaming method or **Choose a streaming method** and select **MJPEG: Direct browser viewing**.
2. Connect both devices to the same trusted Wi-Fi. Follow any local network permission prompt. Under **Stream addresses**, choose a ready address on that network.
3. Decide who can watch before sending the link. To limit access, turn on **PIN protection** in **Access settings**.
4. Share the page link or let viewers scan the QR code next to the address. Open the page on the viewing device to check the connection before you start.
5. Hide the PIN and tap **Start stream**. Approve sharing if Android asks. If you have a choice, share a single app to keep other apps and notifications out of view. On the whole screen, viewers can see incoming notifications and any PIN you reveal.
6. Check the picture on the viewer’s screen. Tap **Stop stream** for a break. Viewers can stay connected and see the app logo by default, or the last picture if you chose **Last frame**. Exit ScreenStream or switch modes to disconnect them.

### Make sure viewers can reach you

The viewer connects straight to your phone. The devices can use Wi-Fi or a wired network without internet access. Guest networks often prevent devices from reaching one another.

- **Waiting for an address?** Follow **Request permission** or **Open settings** to allow local network access if asked. Wait for **Preparing…** to clear. If an address shows an error, try the retry button beside it. **Start stream** needs at least one ready address.
- **No shared Wi-Fi?** Try your phone’s hotspot. Some phones list hotspots and USB tethering under **Other** in the [Network filter](#connection). For a shared VPN, include **VPN** in that filter.
- **Several addresses?** Pick one on the viewer’s network. An address marked **This device only** works for a preview on the phone itself.

Try the address from the viewing device before a presentation. Type the whole address, including `http://` and the port number, for example `http://192.168.1.23:8080/`. If the page asks for a PIN or shows the app logo, it reached your phone.

### Who can watch

With **PIN protection** on, you can invite viewers in two ways.

1. **Ask viewers to enter the PIN.** Give them the address printed under **Stream addresses**. A browser that already has access to that address may go straight in. Tap **Show** to read the six-digit PIN or **Copy PIN** to send it privately.
2. **Send a protected link.** When one is ready, the copy, share and QR buttons include access. Anyone with that link can watch. Links can remain in browser, clipboard or chat history. Until a protected link is ready, and for some IPv6 addresses, those buttons give out the plain address and viewers may need the PIN.

Tapping the address on your phone opens the plain address. Your browser may ask for the PIN again at a different address. If you reveal the PIN, tap **Hide** before you start sharing. Automatic hiding can take effect after the first picture.

#### How access changes affect viewers

| What you do | What viewers can do |
| --- | --- |
| Stop and start again | Keep watching on the same page if the address and access settings stay the same. |
| Reopen or restart MJPEG mode | With protection on, use a fresh link or enter the current PIN. Protected links change even with **Permanent PIN**. |
| Turn on protection or change the PIN while protection is on | Sign in again with the current PIN or a new link. |
| Turn off protection | Anyone who can reach an address can watch. Open pages try to reconnect. |

**Changing your audience?** Stop the stream and wait for [Access settings](#access) to unlock. Turn on protection if it’s off. If it’s already on, choose **Generate new PIN**. Choose **App logo** if a previous picture should stay private. Send new links only to the people you want to invite.

### Show a drawing app on a projector

Open the page on the laptop connected to the projector. When you start sharing, choose the drawing app if Android offers that option. Choose **Fit to window** on the laptop. If the controls cover your tools, set **Controls placement** to **Separate bar** on the phone.

### Stop sharing

Tap **Stop stream** or use Stop in the ScreenStream notification. Viewers can leave their page open. Once you start again, the live picture returns automatically.

**Stop stream** keeps access in place. The [inactive picture](#automation) also applies while sharing is paused and before the next live picture arrives. **Last frame** can keep an earlier picture available even after you change the PIN. Exit ScreenStream or switch modes to disconnect viewers and close the server.

On [Android 15 QPR1 and later](https://developer.android.com/media/grow/media-projection#status_bar_chip_auto_stop), you can also stop sharing from the status bar. Locking the device ends sharing automatically.

## Watching in the browser

Open the page link and enter the PIN if asked. You can change how the picture looks in your own browser while everyone else keeps their view.

| What you want | What to try |
| --- | --- |
| See the whole screen | Choose **Fit to window**. Try **Full screen** if your browser offers it. |
| Read a tall page | Choose **Fit to width** and scroll down. **Original size** shows the picture at the size your browser received. |
| Move the controls out of the way | On a touchscreen, tap the image to hide or reveal controls set to auto-hide. |
| Watch while using another app | Choose **Picture in picture** if available. Select it again if prompted. The floating window can update less often. |
| Check what’s happening | Open **More** for connection status, picture dimensions and notices from the phone. |

The page tries to reconnect after interruptions. If the phone is sharing and you have access but the picture keeps freezing, try **Retry connection** when offered. Under **More**, change **Streaming method** to **JPEG** to load one picture at a time. This choice lasts until you reload the page.

## Using the stream in other apps

In **Stream addresses**, open the menu beside the copy button. Choose **Copy stream link (MJPEG)** for a compatible player or **Copy image link (JPEG)** for one picture. Paste the entire link into the other app.

With PIN protection on, a player that can’t enter a PIN needs a protected media link. If you only get a plain address, wait for it to be ready and copy again, or try another address. See [Links the app shares](docs/server.md#links-the-app-shares) for examples.

## Choosing settings

[Image](#image) · [Automation](#automation) · [Connection](#connection) · [Web page](#web-page) · [Access](#access)

Type in **Search settings** to find a control across all five groups. Most changes work while you share. To change the **JPEG encoder**, **HTTP port** or access settings, wait until the stream has fully stopped. You can still change **Hide PIN when starting a stream** while sharing.

### Image

Open **Image settings** and check the result on the viewing device.

- **Make small text clearer.** Try **Original size** in the browser first. **Image size** defaults to 50%. Raise the scale toward 100% to keep more detail. Increasing **JPEG quality** from its default of 80 can also help. Larger, sharper pictures use more data.
- **Fit another display.** Set a width and height under **Image size** to fit the picture inside those bounds. **Stretch image** fills the exact size and can distort the picture. The size estimate can differ when you share one app.
- **Frame a split screen.** Choose the left or right half in **Capture area**. Use **Crop** to trim the edges before rotation. Leave some of the picture visible. Cropping can still show pixels from the edges, so keep sensitive content out of the shared area.
- **Change the orientation or color.** **Rotation** turns the picture clockwise. **Mirror** flips it after rotation. **Grayscale** removes color.
- **Use less data.** Reduce size or quality. Under **Frame rate**, choose **FPS limit** for a maximum rate or **Interval** for occasional updates. **Auto** follows the available pictures and the phone’s processing speed. Actual updates can be slower than the limit.
- **Try another encoder.** If you suspect a problem with the optimized **Auto** setting, stop sharing and try **Standard** under **JPEG encoder**.

### Automation

- **When sharing stops or pauses.** Under **Inactive stream image**, choose **App logo** (the default) or **Last frame**. Until the first picture is available, both show the logo.
- **During a presentation.** **Keep screen awake** asks Android to leave the screen on. It can still dim and uses more battery. **Stop the stream when the device goes to sleep** ends sharing when the phone sleeps. After waking the phone, tap **Start stream** to share again.
- **After a network change.** **Stop stream after address loss** always runs. Choose how long to wait when no address matches your filter, from 10 seconds to 30 minutes. The default is one minute. Any matching address cancels the countdown, even if viewers can’t use it. The number of viewers has no effect.
- **When the picture skips.** **Warn about skipped frames** can show “Frames skipped” when an MJPEG connection falls behind. Sharing continues.

### Connection

- **Network filter** starts with private IPv4 addresses on Wi-Fi and Ethernet. Each address must match a choice in every group. Adding a network type, IP version or address type can make the stream reachable from more places. Removing one can disconnect viewers. Some hotspots and USB connections appear under **Other**.
- **HTTP port** defaults to 8080. If another app is using it, stop sharing and try another port. Send fresh links after changing the port.

### Web page

These choices affect everyone viewing the page. You can change them while sharing.

- Set **Background** and **Stream name** for your presentation. The default name usually shows your device’s make and model. Turning off **Show stream name** hides the label on the page. The browser tab still uses the name, so clear it or choose a new one for privacy.
- Use **Stream name placement** and **Controls placement** to place each at the top or bottom. **Over image** can auto-hide. **Separate bar** reserves space outside the picture, which helps when a toolbar sits at the edge.

### Access

- With **PIN protection** on, **New PIN on open** creates a fresh code each time you open MJPEG mode. Starting another stream in the same mode keeps the code. **Permanent PIN** keeps the same code for regular viewers and lets you type your own. **Generate new PIN** works with either choice.
- **Limit PIN attempts** is on by default. After five wrong entries from the same network address, PIN entry from that address is blocked for three minutes by default. Wait for the countdown. People already watching keep their access.
- **Hide PIN when starting a stream** is on by default. Hide the PIN yourself before Start to keep it out of the first picture.

## Reading the statistics

Tap **Statistics** under **Stream addresses**. These measurements come from the phone. Check a viewer’s screen to see the result.

- **Viewer connections** lists connections receiving images. One person can appear more than once, and a connection can linger briefly after it ends. A page showing the built-in logo or PIN form requests no pictures. If you see an unfamiliar address, [review access](#who-can-watch).
- **Outgoing traffic** shows how much picture data the phone sends each second across all viewers. Each viewer uses a separate connection. Watch the last minute of traffic while changing image size or quality.
- **Frame rate** estimates how often the phone produces JPEGs. **Falling behind** means an MJPEG connection has been skipping pictures. **Engine statistics** shows the last JPEG size and average processing times to help compare settings.

## Troubleshooting

| What you see | What to try |
| --- | --- |
| **Start stream** unavailable or no addresses | Check Wi-Fi, [permissions](#make-sure-viewers-can-reach-you) and the [Network filter](#connection). For **Address unavailable**, retry or try another port. |
| The page won’t open | Check the full address, including `http://` and the port. Try a network that allows devices to reach one another. If the page says the browser can’t connect, try another browser. |
| A PIN prompt or an expired link | Ask for a new link or the current PIN. Wait out any countdown. |
| The logo or a permission notice | Check **Start stream** and finish the Android sharing prompt on the phone. |
| “Image unavailable” or a frozen picture | Check access and confirm the phone is sharing. Try **Retry connection** or switch to **JPEG** under **More**. |
| “Check image settings and start the stream again.” | Adjust the crop, capture area or image size, then tap **Start stream**. |
| “Streaming is paused…” | Check the reason on the phone. Adjust the crop or image size, use a smaller image if resources are low, or wait for screen capture to return. You can stop even if the first picture hasn’t arrived. |
| Black or missing areas | Check which app or screen you shared. Android can hide protected content. Colors can also differ, especially with HDR video. |
| Sharing stopped on its own | Check [Automation](#automation) and whether the device locked. Tap **Start stream** to resume. |
| Choppy picture or “Frames skipped” | Reduce image size, JPEG quality or frame rate. Check the viewer’s Wi-Fi signal. |
| The last picture is still visible after Stop | Set **Inactive stream image** to **App logo**. |
| “Still stopping the stream…” persists | Wait a little longer. If the app offers **Restart mode**, use it and start sharing again. |

## Learn more

- [Architecture](docs/architecture.md) follows a picture from your screen to each viewer.
- [HTTP server](docs/server.md#links-the-app-shares) helps you choose a link for a browser, a player or a single picture.

For work on the implementation, start with the [maintainer guide](internal/README.md).
