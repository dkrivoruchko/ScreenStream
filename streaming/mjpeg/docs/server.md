# MJPEG server reference

[Mode](../README.md) · [Settings](settings.md) · [Architecture](architecture.md) · HTTP server

Use HTTP/1.1 to read a single JPEG or a continuous MJPEG stream from the Android device.
Use a separate WebSocket if your client also needs capture status and page settings.
A listener can serve requests before capture starts. No route starts, stops or configures capture.

[Connect](#connect-to-the-server) · [Links](#links-the-app-shares) · [Routes](#routes) · [Host and Origin](#host-and-origin-checks) · [Access](#access-and-credentials) · [PIN](#pin-verification) · [Images](#images) · [CORS](#external-media-clients-and-cors) · [State](#state-connection) · [Interruptions](#handle-interruptions) · [Errors and limits](#errors-and-limits)

## Connect to the server

> [!WARNING]
> Use a trusted network. Plain HTTP exposes the PIN, links, cookies and pictures to anyone
> who can observe the traffic. On shared networks, turn on **PIN protection**.
> With protection off, anyone who can reach the server can watch.
> A site a viewer visits could also read open-stream images if the browser allows the request.

Each listener accepts connections at one selected device address. All use the same port,
8080 by default. Connect directly to a [ready address](../README.md#connect-viewers).

| Client | Request | On a protected stream |
| --- | --- | --- |
| Browser | Open the [viewer page](#how-a-browser-views-a-stream). | Use a page link with access or enter the PIN. |
| Player or snapshot tool | Request [`/mjpeg` or `/jpeg`](#images). | Supply the token in the copied URL or a valid viewing cookie. |
| Script on another site | Request an [image with CORS](#external-media-clients-and-cors). | Use a token. The server ignores cross-origin media cookies. |
| Custom viewer with status | Connect to [`/ws`](#state-connection) with a matching `Origin`. | First exchange the token or submit the PIN to obtain a cookie. |

## Links the app shares

Under **Stream addresses**, use **Copy page link**, **Copy stream link (MJPEG)** or
**Copy image link (JPEG)**. Keep the port and the entire query string. Treat `<token>`
as a placeholder for the opaque value in the copied link.

| Link | Plain address | Access link (protected stream) |
| --- | --- | --- |
| Viewer page | `http://192.168.1.23:8080/` | `http://192.168.1.23:8080/?token=<token>` |
| MJPEG stream | `http://192.168.1.23:8080/mjpeg` | `http://192.168.1.23:8080/mjpeg?token=<token>` |
| Single JPEG | `http://192.168.1.23:8080/jpeg` | `http://192.168.1.23:8080/jpeg?token=<token>` |

Open streams use plain addresses. With protection on, copy, share and QR include the same token
across listeners once the selected address is listening with the current access settings.
Until then the app shares a plain address. It also falls back to plain addresses for some IPv6
addresses, including deprecated site-local addresses (`fec0::/10`). A viewer opening a plain page
address on a protected stream needs the PIN unless the browser already has a valid viewing cookie.

Enclose IPv6 addresses in brackets, as in `http://[2001:db8::23]:8080/`. If the plain address
includes a zone suffix such as `%7`, choose another address. The server rejects zones in `Host`.

To save a picture from an open stream, substitute the device’s image link in this command.

```sh
curl --fail --output screen.jpg "http://192.168.1.23:8080/jpeg"
```

A successful response can contain the logo or a previous picture. The [state connection](#authorized-snapshots)
reports which kind of image is available, independently of the JPEG request.

### How a browser views a stream

The built-in [browser viewer](../README.md#watch-in-a-browser) runs locally with JavaScript
and uses the browser’s language when a translation is available. This exchange assumes a valid
access link and an active stream with a picture.

```mermaid
sequenceDiagram
    accTitle: Watching a live stream with a protected link
    accDescr: The browser exchanges a token for a viewing cookie, loads the page, receives a state snapshot and requests MJPEG with the cookie.
    participant B as Browser
    participant S as Android device
    B->>S: GET / with token
    S-->>B: 303 to / and Set-Cookie
    B->>S: GET /
    S-->>B: 200 HTML viewer with embedded logo
    B->>S: Upgrade /ws with Origin and cookie
    S-->>B: 101 Switching Protocols
    S-->>B: JSON snapshot with live image
    B->>S: GET /mjpeg with cookie
    S-->>B: 200 and successive JPEG parts
```

If the page needs a PIN, it [submits the form](#pin-verification) and reconnects to `/ws`.
It waits for an authorized snapshot before requesting pictures. It requests media only for
`live` or `retained`, so **Last frame** can trigger a request before a new capture starts.
When the page switches to its embedded logo it ends its own image request.
Viewers can switch from MJPEG to separate JPEGs.

## Routes

| Request | Purpose | Success |
| --- | --- | --- |
| `GET /` | Viewer page, which is public. It’s gzip-compressed when the browser accepts it. | `200`, `text/html` |
| `GET /?token=<token>` | Exchanges an access link for a viewing cookie. | `303 See Other` to `/` |
| `GET /favicon.ico` | Browser icon, which is public. | `200`, `image/x-icon` |
| `POST /pin` | Verifies a PIN. | `204 No Content` |
| `GET /jpeg` | Returns one JPEG image. | `200`, `image/jpeg` |
| `GET /mjpeg` | Returns a continuous MJPEG stream. | `200`, `multipart/x-mixed-replace` |
| `OPTIONS /jpeg`, `OPTIONS /mjpeg` | CORS preflight. | `204 No Content` |
| `GET /ws` with a WebSocket upgrade | Read-only state snapshots. | `101 Switching Protocols` |

After the [Host and listener checks](#host-and-origin-checks), unknown paths return `404`.
Unsupported methods, including `HEAD`, return `405` with the following `Allow` values.

| Path | `Allow` |
| --- | --- |
| `/`, `/favicon.ico`, `/ws` | `GET` |
| `/pin` | `POST` |
| `/jpeg`, `/mjpeg` | `GET, OPTIONS` |

Only the `token` query parameter is read. Image routes ignore `Range` and never return
`206` partial content. A transfer can still [end mid-image](#handle-interruptions).

The application sets the following headers. The HTTP engine can reject a request before they apply.

| Header | Value |
| --- | --- |
| `Cache-Control` | `no-store` |
| `X-Content-Type-Options` | `nosniff` |
| `Referrer-Policy` | `no-referrer` when the request URL contains `token`, otherwise `same-origin` |
| `Server` | `ScreenStream` |
| `Date` | The response time |

## Host and Origin checks

1. Send one `Host` containing the listener’s numeric IP address and port, for example
   `192.168.1.23:8080` or `[2001:db8::23]:8080`. The port is required because the app
   never uses port 80.
2. A missing, repeated or malformed `Host` returns `400`. Omit user information, path and
   query. Use a numeric port. A valid authority for a different endpoint returns `403`.
   A valid `Host` with a DNS name returns `403`, except for `localhost` with the correct port
   on a loopback listener.
   Proxy aliases and forwarded ports can fail this check. The server ignores `Forwarded`
   and `X-Forwarded-*`.
3. If the listener has stopped serving that address, the connection can close without a
   response. A rejection here returns `503` without CORS headers or `Retry-After`.

The server derives its origin from `http` and the accepted `Host`. When supplying `Origin`,
send only scheme, host and port, for example `http://192.168.1.23:8080`, with no trailing slash.
Listener matching compares numeric address bytes. Origin matching compares lowercased host
text and effective port. Keep the same IPv6 spelling across both headers.

| Route | Required origin evidence |
| --- | --- |
| `POST /pin` | An `Origin` header that equals the server’s own origin. If `Origin` is absent, a `Referer` from the same origin is accepted, path included. Anything else returns `403`. |
| `/ws` | An `Origin` header that equals the server’s own origin. `Referer` isn’t accepted. A missing or different origin closes the connection with code `1008` after the upgrade. |

Native clients should send a matching `Origin` on both routes. Image requests follow
[separate cross-origin rules](#external-media-clients-and-cors).

## Access and credentials

An **open** stream requires no credentials. With **PIN protection** on, the viewer page and
icon stay public. The server checks access separately on every image request and state connection.

| Credential | How a client sends it | Accepted by |
| --- | --- | --- |
| Token | `token` query parameter | `/jpeg` and `/mjpeg`. `/` exchanges it for the viewing cookie. |
| Viewing cookie | `Cookie: screenstream_access=<value>` | `/ws` with a matching `Origin`, plus `/jpeg` and `/mjpeg` unless [cross-origin headers](#external-media-clients-and-cors) suppress the cookie. |
| PIN | `pin` field in `POST /pin` | `/pin` only. A correct PIN returns the viewing cookie. |

A token alone cannot authorize `/ws`. Exchange it at `/` or submit the PIN first.

### Exchanging an access link

Any `GET /` with a `token` parameter redirects to `/`, even with an empty or invalid value.
On a protected stream, a valid token sets the cookie. An invalid token leaves any existing cookie untouched.
Store the cookie before following `Location`. The relevant response fields look like this.

```http
HTTP/1.1 303 See Other
Location: /
Set-Cookie: screenstream_access=<value>; Path=/; HttpOnly; SameSite=Lax
```

This session cookie has no expiry, `Domain` or `Secure` attribute. A browser needs separate
authorization for each device address. Another valid exchange or correct PIN returns the same
cookie, preserving access in other tabs.

### When credentials change

The token and the cookie change together. Whether they stay valid depends on what changes on the device.

| Event on the device | Credentials | Open image streams and state connections |
| --- | --- | --- |
| Start or Stop capture | Unchanged | Continue |
| Change appearance, inactive image or PIN-attempt settings | Unchanged | Continue |
| Change **HTTP port** | Unchanged | Connections end. Reconnect on the new port. |
| Change the PIN while protection is on, or turn protection on | New token and cookie | Image streams end. An image already being sent may finish. State connections end. |
| Turn protection off | Removed, so access is open | Same as above. Reconnecting clients need no credentials. |
| Close and reopen the mode, or restart it | New token and cookie only when protection is on, even if the PIN stays the same | The old server shuts down with all its connections. |

A PIN block restricts PIN entry only. Valid links and cookies still work. Keep links private
and out of shared scripts and logs. The app marks copied links as sensitive. The server limits
caching and referrers. Copies can still persist in chat or clipboard history. To revoke protected
links, [change the PIN](../README.md#change-audiences).

## PIN verification

Send one `pin` form field with six ASCII digits. Preserve leading zeros.

```http
POST /pin HTTP/1.1
Host: 192.168.1.23:8080
Origin: http://192.168.1.23:8080
Content-Type: application/x-www-form-urlencoded
Content-Length: 10

pin=048213
```

The server accepts other fields. A bare `pin` counts as empty. Spaces matter and `+` decodes
to a space. Send the entire encoded form within five seconds and 256 bytes. On a protected
stream, a missing or repeated `pin`, malformed value, wrong content type or oversized body
counts as a wrong PIN. A body read failure has no guaranteed HTTP status.

| Status | Meaning |
| --- | --- |
| `204` | The PIN is correct and the response sets the viewing cookie. On an open stream, a submission that reaches PIN verification returns `204` without a cookie. |
| `403` | The PIN is wrong, or the `Origin`/`Referer` check failed. |
| `429` with `Retry-After` | PIN entry from this IP address must wait. `Retry-After` gives the remaining wait in whole seconds, rounded up. |
| `503` | The listener stopped serving this address before the server could verify the PIN. The response sets no cookie and includes no `Retry-After`. |

### PIN attempt limits

| Condition | Result with **Limit PIN attempts** on (default) |
| --- | --- |
| Fewer than five wrong entries | A correct PIN clears the count. A partial count expires after 15 minutes without a wrong entry. |
| Fifth wrong entry from the same IP | `429` starts a block across all listeners. Devices sharing that IP share the wait, three minutes by default. Even a correct PIN must wait. |
| Requests during a block | Requests cannot shorten or extend the block. Follow `Retry-After`. |
| All 1,024 peer records in use | A new IP receives `429` before PIN comparison. The wait reflects the earliest expiry. A slot could open sooner. |
| Settings change | A new duration affects future blocks. Changing a protected PIN preserves counts and blocks. Disabling protection or the limiter clears them. |

## Images

Both image routes select the same picture for all readers. A `200` status alone says nothing about freshness.

| `imageKind` in [state](#state-connection) | Picture |
| --- | --- |
| `live` | Latest accepted JPEG for the current capture generation. |
| `retained` | Earlier picture selected by [**Last frame**](settings.md#automation), even after a PIN change. |
| `logo` | App logo, returned as an ordinary JPEG. |
| `none` | No picture available. This is a defensive case because the server installs the logo before accepting requests. |

After a pause, the inactive picture stays selected until a fresh JPEG arrives. Once the initial
[listener checks](#host-and-origin-checks) pass, the image route checks credentials before
availability. A protected request without access returns `403` even if the listener has since
stopped. With access, an inactive listener, inactive request or missing picture can yield
`503` with `Retry-After: 1`.

### Single JPEG

`GET /jpeg` returns one `image/jpeg` with a `Content-Length`. Consecutive requests can
return the same picture. Read the full length before using it.

### MJPEG stream

`GET /mjpeg` responds with `Content-Type: multipart/x-mixed-replace; boundary=screenstream-jpeg`.
There is no overall `Content-Length`. If the response uses `Transfer-Encoding: chunked`, decode
the HTTP chunks before parsing multipart boundaries. Most HTTP libraries do this for you.

The example shows two parts of the decoded response body.
Each line break represents CR LF. The payload placeholders stand for binary JPEG bytes.

```text
--screenstream-jpeg
Content-Type: image/jpeg
Content-Length: 48213

<48213 bytes of JPEG data>
--screenstream-jpeg
Content-Type: image/jpeg
Content-Length: 47980

<47980 bytes of JPEG data>
--screenstream-jpeg
…
```

1. Read the boundary parameter from `Content-Type`. Expect a delimiter line with two leading
   hyphens, then the part headers and a blank line.
2. Read exactly the part’s `Content-Length` bytes across as many network reads as necessary.
3. Consume CR LF and the next delimiter line. The server sends that line before it waits for
   another image. Continue with the next set of headers. There is no final `--screenstream-jpeg--`.

The first part carries the picture selected when the server accepted the request.
Later parts take the latest picture as each part begins.
A slow client skips intervening pictures. An unchanged picture repeats about one second
after the previous part flushes. A new picture can arrive sooner.

## External media clients and CORS

[Cross-Origin Resource Sharing (CORS)](https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/CORS) decides whether a script on another website may read a response. Both image routes use the same policy.

| Header | `GET /jpeg`, `GET /mjpeg` | `OPTIONS /jpeg`, `OPTIONS /mjpeg` |
| --- | --- | --- |
| `Access-Control-Allow-Origin` | `*` | `*` |
| `Access-Control-Expose-Headers` | `Content-Length, Content-Range, Retry-After` | — |
| `Access-Control-Allow-Methods` | — | `GET, OPTIONS` |
| `Access-Control-Allow-Headers` | — | `Content-Type, Range` |
| `Allow` | — | `GET, OPTIONS` |

After the [Host and listener checks](#host-and-origin-checks), the image routes include CORS headers
even when a `GET` returns `403` or `503`. A script can read the status and `Retry-After`.
`OPTIONS` returns `204` regardless of the requested preflight method or headers.
The server doesn’t send `Access-Control-Allow-Credentials`.

On a protected stream, any of these conditions makes the server ignore the viewing cookie
for the image request. It still checks a supplied token independently.

- an `Origin` header fails the same-origin check, including `null`
- `Sec-Fetch-Site` is something other than `same-origin` or `none`
- `Referer` is malformed or comes from another origin
- any of those headers is repeated

Requests without these headers, such as those from native clients or a link typed into the
address bar, can use the cookie. External web pages should use the token in the copied link.

### Embed a stream or read a snapshot

Replace the example URL with the full copied stream link. Anyone who can read the HTML can use it.

```html
<img src="http://192.168.1.23:8080/mjpeg?token=REPLACE_WITH_COPIED_TOKEN" alt="Shared screen">
```

For a JPEG, pass the copied image link to this JavaScript function.

```javascript
async function readJpeg(copiedJpegLink) {
  const response = await fetch(copiedJpegLink, { credentials: "omit" });
  if (!response.ok) {
    const delay = response.headers.get("Retry-After");
    throw new Error(`JPEG request failed: ${response.status}, Retry-After: ${delay ?? "absent"}`);
  }
  return response.blob();
}
```

Avoid `credentials: "include"`. Browsers block credentialed reads under a wildcard CORS policy.

Browser network permissions and mixed-content rules can still block an HTTP image or a request to a local device, especially from an HTTPS site. Chrome can ask for permission when a public site contacts a private or loopback address. Its [Local Network Access guide](https://developer.chrome.com/docs/modern-web-guidance/guides/security/local-network-access) explains when a grant can also allow a local HTTP request from HTTPS. Check the target browser on the intended network.

## State connection

Upgrade `GET /ws` at `ws://<address>:<port>/ws` with a matching HTTP `Origin`.
A protected connection also needs the viewing cookie. After the upgrade, read JSON text
messages. Send no application data. Answer WebSocket pings if your library does not.
A page on another site cannot satisfy the same-origin check, even with a valid media token.

### Access denied

For an active request without access, the server sends one of these messages and closes
with normal code `1000`. An inactive request or listener can end before any message.

```json
{ "access": "pin_required" }
```

```json
{ "access": "blocked", "retryAfterMs": 154000 }
```

`blocked` means that PIN entry from this IP address must wait for `retryAfterMs` milliseconds. That covers a PIN block and a wait for room in the attempt history.

### Authorized snapshots

The first snapshot arrives immediately. Changes trigger further snapshots. With no changes,
the server repeats the current state about every two seconds. Apply each complete snapshot
as a replacement. Intermediate changes can be skipped. The schema has no version number.
Tolerate new fields because a client can outlive the server instance it first connected to.

```json
{
  "access": "open",
  "notice": null,
  "hasImage": true,
  "imageKind": "live",
  "display": {
    "background": "#101418",
    "title": "Android device",
    "titleEnabled": true,
    "titleLayout": { "position": "top", "presentation": "overlay", "autoHide": true },
    "controlsLayout": { "position": "bottom", "presentation": "overlay", "autoHide": true }
  }
}
```

| Field | Values |
| --- | --- |
| `access` | `open` when no PIN is required, `authorized` when the cookie was accepted |
| `notice` | `null`, `permission_required`, `stopped`, `paused` or `failed` (see below) |
| `hasImage` | `true` unless `imageKind` is `none` |
| `imageKind` | `live`, `retained`, `logo` or `none` (see [Images](#images)) |
| `display.background` | Page background as `#RRGGBB` |
| `display.title`, `display.titleEnabled` | Stream name text and whether it’s shown |
| `display.titleLayout`, `display.controlsLayout` | `position` (`top` or `bottom`), `presentation` (`overlay` or `bar`), `autoHide` (Boolean) |

| `notice` | Meaning |
| --- | --- |
| `null` | Capture is starting, running or reconfiguring. |
| `permission_required` | The device is preparing access to screen capture. Android may show a confirmation prompt. |
| `stopped` | Capture isn’t running. It hasn’t started since the mode opened, is stopping, or has stopped. |
| `paused` | Capture is paused on the device, for example because the image settings leave nothing to capture. |
| `failed` | The last capture attempt failed. The notice stays until the next Start or until the mode closes. A failed cleanup closes the mode by itself. |

State and images travel on independent connections in no fixed order. A `stopped` notice can
come with `logo` or `retained`. A state snapshot cannot identify the exact JPEG on screen.

## Handle interruptions

| Event | What to do |
| --- | --- |
| Capture stops or starts | Keep reading an existing MJPEG response while the listener and credentials remain valid. The picture can switch among live, retained and logo images. |
| A JPEG or a multipart part ends early | Discard the incomplete picture, even on `/jpeg` with a declared length. Start a new request. |
| The WebSocket goes silent or closes | Reconnect and read the first snapshot or denial. A new connection may need authorization. Never send data to probe the state channel. |
| Credentials change, the address disappears or the mode closes | Expect image and state connections to end. Check the current address and access link before reconnecting. An image already being written can finish. |

## Errors and limits

| Response | Typical cause | What a client should do |
| --- | --- | --- |
| `400` | Missing, repeated or malformed `Host` | Use a ready address and port from the app. |
| `400` on `/ws` | A plain GET with a valid `Host` but no WebSocket upgrade | Connect with a WebSocket client that sends `Connection: Upgrade` and `Upgrade: websocket`. |
| `403` on any path | `Host` doesn’t name this listener (DNS name, proxy, other port) | Connect directly to a numeric address and port that the app currently lists. |
| `403` on `/jpeg` or `/mjpeg` | Missing or outdated token or cookie | Get a fresh link, or authorize with the PIN. |
| `403` on `/pin` | Wrong PIN, or `Origin`/`Referer` check failed | Check the PIN and the `Origin` header. |
| `404` | Unknown path | Use a route from [Routes](#routes). |
| `405` | Unsupported method, including `HEAD` | Use a method from the `Allow` header. |
| `429` on `/pin` | PIN entry blocked or waiting for capacity | Wait for `Retry-After` seconds. |
| `503` without `Retry-After` on any path | This listener stopped serving requests | Check the addresses listed in the app and reconnect. |
| `503` with `Retry-After` on `/jpeg` or `/mjpeg` | The image route cannot serve this request right now | Retry after 1 second. |
| WebSocket close `1000` after a denial message | Authorization needed or PIN entry blocked | Authorize, or wait for `retryAfterMs`. |
| WebSocket close `1008` | Missing or mismatched `Origin`, or the handler received a text or binary message on an admitted connection | Send the matching `Origin` and never send data. |
| WebSocket close `1011` with `Page settings exceed snapshot limit` | Encoded viewer state exceeded 256 KiB | Check the stored stream name on the device and shorten it if necessary. Names entered in the app fit this limit. |

### WebSocket limits

| Condition | Current behavior |
| --- | --- |
| 15-second ping interval and 15-second timeout | Clients that do not answer pings are disconnected. |
| 4,096-byte incoming frame limit | The transport can close before the handler sees an oversized message. Smaller text and binary messages still violate the read-only policy. |
| 256 KiB per outgoing state snapshot | The limit applies to the serialized JSON in UTF-8, including escapes. |
| Five seconds for a snapshot send and flush | A stalled writer can end the connection. Closing also has a five-second timeout. |
