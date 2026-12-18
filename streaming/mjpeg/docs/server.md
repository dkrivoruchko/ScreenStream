# MJPEG HTTP server and browser viewer

[MJPEG mode](../README.md) · [Architecture](architecture.md) · HTTP server

Your Android device hosts the viewer page and the pictures it shows. The server can check a PIN and tell the page when sharing starts or stops. You can open the page before sharing and keep it open during a break.

## Contents

1. [Links the app shares](#links-the-app-shares)
2. [How a browser views a stream](#how-a-browser-views-a-stream)
3. [Images](#images)
4. [Access and credentials](#access-and-credentials)
5. [Errors at a glance](#errors-at-a-glance)

## Links the app shares

Use a network you trust. Viewers connect directly to your device over unencrypted HTTP. Anyone who can observe the traffic can read the pictures, links and PIN.

Under **Stream addresses**, open the menu beside the copy button.

| In the app | Path | What opens |
| --- | --- | --- |
| **Copy page link** | `/` | The browser viewer with [controls and status](../README.md#watching-in-the-browser) |
| **Copy stream link (MJPEG)** | `/mjpeg` | A continuous stream for a compatible player |
| **Copy image link (JPEG)** | `/jpeg` | One picture, current at the time of the request |

Copy the full URL, including `http://`, the port and everything after the question mark. Keep protected links private.

## How a browser views a stream

A viewer opens a valid protected link and starts watching a live stream.

```mermaid
sequenceDiagram
    accTitle: Watching a live stream with a protected link
    accDescr: The browser exchanges the link for a viewing cookie, loads the page, receives status updates and opens the image stream.
    participant B as Browser
    participant S as Server on the device
    B->>S: Open protected link
    S-->>B: Set viewing cookie and redirect to /
    B->>S: Load viewer page
    S-->>B: Page with controls and logo
    B->>S: Connect to /ws
    S-->>B: Live picture available
    B->>S: Request /mjpeg
    S-->>B: Continuous JPEG images
```

The page receives status updates separately from pictures. Before **Start stream**, it can show its built-in logo without requesting images. With **Last frame**, it can request a previous picture even before a new stream starts.

Viewers can switch from MJPEG to separate JPEGs. Capture controls stay on the Android device.

## Images

A slow player can skip pictures. An unchanged picture can repeat. An MJPEG connection can stay open across Stop and Start, showing the [inactive picture](../README.md#automation) in between.

Each JPEG request gets the picture available at that moment. Save it if you want to keep it. For an open stream, replace this example URL with the image link from your device.

```sh
curl --fail --output screen.jpg "http://192.168.1.23:8080/jpeg"
```

Another web page can display an open stream if the browser permits the connection. A protected stream needs the full media link on that page. Anyone who can read the link can use it. Browser rules can restrict access to local addresses or block HTTP images on HTTPS pages.

## Access and credentials

Access is open by default. With [PIN protection](../README.md#who-can-watch) on, the plain address prompts for a PIN unless the browser already has access. A valid protected page link or a correct PIN gives the browser a viewing cookie for that address.

With PIN protection on, a player that can’t enter a PIN needs a protected media link. If only a plain link is available, wait for the address to be ready and copy again, or try another address. Copy fresh protected links after changing the PIN or reopening MJPEG mode.

## Errors at a glance

| Problem | What to try |
| --- | --- |
| Can’t connect | Check the [network](../README.md#make-sure-viewers-can-reach-you) and copy a current address. |
| Access denied | Get a fresh link or enter the current PIN on the viewer page. Wait out any PIN countdown. |
| Logo or frozen picture | Check access and confirm the phone is sharing. If the live image won’t load, try **Retry connection** or **More** → **Streaming method** → **JPEG**. |
| Image temporarily unavailable | Wait briefly and request it again. If the address changed, reconnect using the new link. |

Building a viewer? See the [HTTP protocol](../internal/06-http-protocol.md) for requests, response formats and state messages.
