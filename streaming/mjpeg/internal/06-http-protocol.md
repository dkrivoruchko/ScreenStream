# HTTP and WebSocket protocol

[Internals](README.md) · [HTTP server](../docs/server.md) · [HTTP delivery](07-http-delivery.md) · [JPEG delivery](08-jpeg-delivery.md) · [Web client](09-web-client.md)

Use this reference to implement a viewer or image client for the server on the Android device. Each **listener** accepts plain HTTP/1.1 on one selected device address. All listeners use the same port, 8080 by default. A listener can serve clients before capture starts. No route starts, stops or configures capture.

[Routes](#routes) · [Host and Origin](#host-and-origin-checks) · [Access](#access-and-credentials) · [PIN](#pin-verification) · [Images](#images) · [CORS](#external-media-clients-and-cors) · [State](#state-connection) · [Errors](#errors-at-a-glance) · [Security](#security-considerations)

## Links the app shares

The app builds links from each listed address and the shared port. It also offers direct MJPEG and JPEG variants of each link.

| Link | Plain address | Access link (protected stream) |
| --- | --- | --- |
| Viewer page | `http://192.168.1.23:8080/` | `http://192.168.1.23:8080/?token=<token>` |
| MJPEG stream | `http://192.168.1.23:8080/mjpeg` | `http://192.168.1.23:8080/mjpeg?token=<token>` |
| Single JPEG | `http://192.168.1.23:8080/jpeg` | `http://192.168.1.23:8080/jpeg?token=<token>` |

On an open stream, every link is the plain address. On a protected stream, an address offers a [ready access link](02-coordination.md#statistics-and-native-state-projection) once it is listening with the current protection in effect. Copy, share and QR then carry the token. Until then, and for addresses that can't be written portably in a link, such as deprecated IPv6 site-local addresses (`fec0::/10`), those actions use the plain address. Viewers who haven't signed in at that address will need the PIN.

IPv6 addresses appear in brackets, as in `http://[2001:db8::23]:8080/`. Treat the token as an opaque value and copy it exactly as given.

The [browser flow](../docs/server.md#how-a-browser-views-a-stream) shows a valid access link. The page uses a viewing cookie after the exchange. A browser without access can submit a PIN, obtain the cookie and reconnect to `/ws`. Image clients can use a token directly.

## Routes

| Request | Purpose | Success |
| --- | --- | --- |
| `GET /` | Viewer page, which is public. It's gzip-compressed when the browser accepts it. | `200`, `text/html` |
| `GET /?token=<token>` | Exchanges an access link for a viewing cookie. | `303 See Other` to `/` |
| `GET /favicon.ico` | Browser icon, which is public. | `200`, `image/x-icon` |
| `POST /pin` | Verifies a PIN. | `204 No Content` |
| `GET /jpeg` | Returns one JPEG image. | `200`, `image/jpeg` |
| `GET /mjpeg` | Returns a continuous MJPEG stream. | `200`, `multipart/x-mixed-replace` |
| `OPTIONS /jpeg`, `OPTIONS /mjpeg` | CORS preflight. | `204 No Content` |
| `GET /ws` with a WebSocket upgrade | Read-only state snapshots. | `101 Switching Protocols` |

Routing begins after the [Host and listener checks](#host-and-origin-checks). Unknown paths return `404`. A known path called with an unsupported method returns `405` with an `Allow` header listing the available methods.

| Path | `Allow` |
| --- | --- |
| `/`, `/favicon.ico`, `/ws` | `GET` |
| `/pin` | `POST` |
| `/jpeg`, `/mjpeg` | `GET, OPTIONS` |

`HEAD` falls under this rule and isn't supported. Image routes ignore `Range` and never return `206` partial content. A connection can still end [mid-image](#what-clients-receive). The server reads only the `token` query parameter and ignores all others.

The application adds these **common response headers**. Requests rejected earlier by the HTTP engine may receive a response without them.

| Header | Value |
| --- | --- |
| `Cache-Control` | `no-store` |
| `X-Content-Type-Options` | `nosniff` |
| `Referrer-Policy` | `no-referrer` when the request URL contains `token`, otherwise `same-origin` |
| `Server` | `ScreenStream` |
| `Date` | The response time |

## Host and Origin checks

The **request authority** is the host and port in `Host`. The server checks it before routing any request. The [route adapter](09-web-client.md#host-and-listener) applies these checks to every path.

- Send exactly one `Host` header containing the listener's numeric IP address and port, as in `192.168.1.23:8080` or `[2001:db8::23]:8080`. The port is always required because the app never uses port 80.
- A listener on a loopback address also accepts `localhost` with the port.
- A missing, repeated or malformed `Host` returns `400`. Malformed values include those with userinfo, a path, a query or a non-numeric port.
- A well-formed `Host` that names something else returns `403`. Examples are a DNS name, another address, another port, or the authority used by a proxy or port forward.
- `Forwarded` and `X-Forwarded-*` headers are ignored.

After checking `Host`, the server checks whether the listener still serves this address. If the listener is no longer active, the connection may close without a response. If the server can still respond, it returns `503` without CORS headers or `Retry-After`.

A page’s **origin** combines its scheme, host and port. Two routes check the origin of the request.

| Route | Required origin evidence |
| --- | --- |
| `POST /pin` | An `Origin` header that equals the server's own origin. If `Origin` is absent, a `Referer` from the same origin is accepted, path included. Anything else returns `403`. |
| `/ws` | An `Origin` header that equals the server's own origin. `Referer` isn't accepted. A missing or different origin closes the connection with code `1008` after the upgrade. |

The server derives its own origin from the `Host` header and the `http` scheme. The listener check compares numeric addresses by their bytes. The origin check compares the lowercased host text and the effective port. Use the same IPv6 spelling in `Host` and `Origin` because equivalent addresses can have different text. Native clients that call `/pin` or `/ws` must add a matching `Origin` header themselves. Image routes follow the separate [cross-origin rules](#external-media-clients-and-cors).

## Access and credentials

A stream is either **open**, with PIN protection off, or **protected**, with PIN protection on in the app. On an open stream, image and state requests need no credential. A [PIN submission](#pin-verification) that passes the [origin check](#host-and-origin-checks) and reaches verification returns `204` without setting a cookie.

**Credentials for protected streams**

| Credential | How a client sends it | Accepted by |
| --- | --- | --- |
| Token | `token` query parameter | `/jpeg` and `/mjpeg`. `/` exchanges it for the viewing cookie. |
| Viewing cookie | `Cookie: screenstream_access=<value>` | `/ws`, and `/jpeg` and `/mjpeg` for same-origin or non-browser requests |
| PIN | `pin` field in `POST /pin` | `/pin` only. A correct PIN returns the viewing cookie. |

`/ws` doesn't accept the token. A client must first exchange the token or verify the PIN to get the cookie.

### Exchanging an access link

Any `GET /` request that contains `token` receives a `303` redirect to `/`, even when the token is empty or wrong. A valid token also sets the viewing cookie. An invalid token sets nothing and leaves any cookie the browser already has in place. A successful exchange includes this cookie header.

```text
Set-Cookie: screenstream_access=<value>; Path=/; HttpOnly; SameSite=Lax
```

The cookie belongs to the browser session and to one host. It has no expiry, `Domain` or `Secure` attribute. A browser therefore needs a separate authorization for each device address it uses. Repeating a valid exchange or a correct PIN returns the same cookie, so other tabs stay authorized.

### When credentials change

The token and the cookie change together. Whether they stay valid depends on what changes on the device.

| Event on the device | Credentials | Open image streams and state connections |
| --- | --- | --- |
| Start or Stop capture | Unchanged | Continue |
| Change appearance, inactive image or PIN-attempt settings | Unchanged | Continue |
| Change the PIN while protection is on, or turn protection on | New token and cookie | Image streams end. An image already being sent may finish. State connections end. |
| Turn protection off | Removed, so access is open | Same as above. Reconnecting clients need no credentials. |
| Close and reopen the mode, or restart it | New token and cookie only when protection is on, even if the PIN stays the same | The old server shuts down with all its connections. |

A PIN block applies only to PIN entry. A cookie or token that is already valid keeps working during a block.

## PIN verification

To verify a PIN, send one form field named `pin` that holds exactly six ASCII digits. Preserve leading zeros.

```http
POST /pin HTTP/1.1
Host: 192.168.1.23:8080
Origin: http://192.168.1.23:8080
Content-Type: application/x-www-form-urlencoded
Content-Length: 10

pin=048213
```

Other form fields are allowed. Keep the encoded body within 256 bytes. On a protected stream, a body with another content type, a missing or repeated `pin`, a malformed value or too many bytes counts as a wrong PIN. If the request body can't be read, the connection fails without a defined status.

| Status | Meaning |
| --- | --- |
| `204` | The PIN is correct and the response sets the viewing cookie. On an open stream, a submission that reaches PIN verification returns `204` without a cookie. |
| `403` | The PIN is wrong, or the `Origin`/`Referer` check failed. |
| `429` with `Retry-After` | PIN entry from this IP address must wait. `Retry-After` gives the remaining wait in whole seconds, rounded up. |
| `503` | The listener stopped serving this address before the server could verify the PIN. The response sets no cookie and includes no `Retry-After`. |

When **Limit PIN attempts** is on (the default), the fifth wrong entry from one IP address returns `429`. PIN entry from that IP must wait across all listeners, even with a correct PIN. The default wait is three minutes. Devices sharing an IP share the wait. A new peer can also receive `429` when the attempt history is full. In both cases, follow `Retry-After`. See [wrong-PIN limiting](07-http-delivery.md#wrong-pin-limiting) for record capacity, deadlines and resets.

## Images

The server selects one image for all readers. Its kind is `live` for the current capture, `retained` for a previous picture offered under **Last frame**, `logo` for the app logo or `none` when no image is available. [Image selection](08-jpeg-delivery.md#the-selection-rule) determines which kind applies.

### Single JPEG

`GET /jpeg` returns the selected image as one `image/jpeg` response with a `Content-Length`. Back-to-back requests can return the same image when nothing new has been captured.

### MJPEG stream

`GET /mjpeg` returns `Content-Type: multipart/x-mixed-replace; boundary=screenstream-jpeg` and keeps the response open without an overall `Content-Length`. Every part is a complete JPEG with its own length. Each boundary and header line ends in CR LF. After exactly the advertised number of JPEG bytes, expect CR LF and a complete boundary line, even when the next image is still pending.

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

Read the boundary from the response `Content-Type`, and read each payload using its `Content-Length`, across as many network reads as needed. The server never sends a closing boundary (`--screenstream-jpeg--`). The stream simply ends.

### What clients receive

- **Latest image.** The first part carries the image selected when the request was admitted, and each later part the image selected when that part begins. A reader that falls behind skips to the newest image.
- **Repeats.** For an unchanged image the server waits about one second after flushing the previous part before repeating it. A new image can arrive sooner.
- **Across Stop and Start.** The server keeps an MJPEG response open across Stop and Start while the listener and credentials remain unchanged. Its content switches between `live`, `retained` and `logo` images as the selection changes. Image clients receive the logo as an ordinary JPEG. The [built-in page](09-web-client.md#media-replacement-and-polling) ends its own image request when it switches to the logo.
- **When a stream ends.** A stream ends when the client disconnects, when credentials change, when its address stops being served, or when the mode closes. A response can also end partway through an image, including a `/jpeg` response that ends before its announced `Content-Length`. Start a new request to get a complete image.

### Availability

After the [Host and listener checks](#host-and-origin-checks), the image route checks credentials first. On a protected stream, a request without valid credentials receives `403` even if the listener has since stopped or no image is available. With access granted, the route may still return `503` with `Retry-After: 1` if the listener or request is no longer active or no image is available.

[Inactive stream image](../README.md#automation) chooses between the logo and the last frame when no live image exists.

## External media clients and CORS

[Cross-Origin Resource Sharing (CORS)](https://developer.mozilla.org/en-US/docs/Web/HTTP/Guides/CORS) decides whether a script on another website may read a response. Both image routes use the same policy.

| Header | `GET /jpeg`, `GET /mjpeg` | `OPTIONS /jpeg`, `OPTIONS /mjpeg` |
| --- | --- | --- |
| `Access-Control-Allow-Origin` | `*` | `*` |
| `Access-Control-Expose-Headers` | `Content-Length, Content-Range, Retry-After` | — |
| `Access-Control-Allow-Methods` | — | `GET, OPTIONS` |
| `Access-Control-Allow-Headers` | — | `Content-Type, Range` |
| `Allow` | — | `GET, OPTIONS` |

After the [Host](#host-and-origin-checks) and current-listener checks, the image routes include these headers on `GET` `403` and `503` responses, so a script can read the status and `Retry-After`. `OPTIONS` returns `204` regardless of the requested preflight method or headers. The server doesn't send `Access-Control-Allow-Credentials`.

On a protected stream, the server ignores the viewing cookie on any image request that looks cross-origin. Any one of the following conditions is sufficient.

- an `Origin` header fails the same-origin check, including `null`
- `Sec-Fetch-Site` is something other than `same-origin` or `none`
- `Referer` is malformed or comes from another origin
- any of those headers is repeated

Requests without these headers, such as those from native clients or a link typed into the address bar, can use the cookie. External web pages should rely on the token in the copied link instead.

**Embed the stream on a web page**

```html
<img src="http://192.168.1.23:8080/mjpeg?token=<token>" alt="Shared screen">
```

**Read a JPEG from JavaScript**

```javascript
const response = await fetch(copiedJpegLink);
if (!response.ok) {
  // On 503, check Retry-After before retrying.
  throw new Error(`JPEG request failed: ${response.status}`);
}
const jpeg = await response.blob();
```

Don't set `credentials: "include"`. The wildcard CORS policy doesn't allow credentialed requests, so the browser would block the response.

For a command-line example, see [Save a JPEG](../docs/server.md#images). Keep protected links out of shared scripts and logs.

Browser network policies also apply to these requests.

- **HTTPS pages.** A page served over HTTPS generally can't use these plain-HTTP links because of mixed-content blocking.
- **Public sites and private addresses.** Chrome can require a Local Network Access permission before a public website contacts a private or loopback address. After that permission is granted, some local requests are exempt from mixed-content blocking.

Chrome's [Local Network Access guide](https://developer.chrome.com/docs/modern-web-guidance/guides/security/local-network-access) describes the current rules. Test in the browsers and networks you target.

## State connection

The viewer page learns about access, capture and appearance through a WebSocket at `ws://<address>:<port>/ws`. Each snapshot is a JSON message. A custom viewer can use the same connection.

**Connecting.** The request needs a matching `Origin` header. On a protected stream it also needs the viewing cookie. The connection is read-only. After admission, the server closes it with code `1008` when its handler receives a text or binary message. The server sends WebSocket pings, which browsers and common WebSocket libraries answer automatically. A client that stops answering pings is disconnected.

If the listener stops serving the address or the request ends before admission, the connection can close without an access message.

**Denied access.** If an active request lacks the required credentials, the server sends one message and then closes the connection with normal closure code `1000`.

```json
{ "access": "pin_required" }
```

```json
{ "access": "blocked", "retryAfterMs": 154000 }
```

`blocked` means that PIN entry from this IP address must wait for `retryAfterMs` milliseconds. That covers a PIN block and a wait for room in the attempt history.

**Authorized snapshots.** Once a client is admitted, the server sends a snapshot immediately, then another after each change. While nothing changes, it repeats the current snapshot about every two seconds, so a silent connection points to a problem. Every snapshot is complete. Intermediate changes can be skipped, so apply the latest snapshot as the whole state.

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
| `display.title`, `display.titleEnabled` | Stream name text and whether it's shown |
| `display.titleLayout`, `display.controlsLayout` | `position` (`top` or `bottom`), `presentation` (`overlay` or `bar`), `autoHide` (Boolean) |

| `notice` | Meaning |
| --- | --- |
| `null` | Capture is starting, running or reconfiguring. |
| `permission_required` | The device is preparing access to screen capture. Android may show a confirmation prompt. |
| `stopped` | Capture isn't running. It hasn't started since the mode opened, is stopping, or has stopped. |
| `paused` | Capture is paused on the device, for example because the image settings leave nothing to capture. |
| `failed` | The last capture attempt failed. The notice stays until the next Start or until the mode closes. A failed cleanup closes the mode by itself. |

The notice and the image kind are independent. A `stopped` notice can come with a `logo` or `retained` image.

**When the connection ends.** The server ends the connection when credentials change, when its address stops being served, or when the mode closes. Reconnect and read the first message to find out whether the client must authorize again. The schema has no version number, and the viewer page is always served by the same app version as the server. Custom clients should tolerate fields they don't recognize.

The [built-in page](09-web-client.md#media-replacement-and-polling) runs locally with JavaScript and uses the browser’s language when a translation is available. It requests images only for `live` and `retained`. Its embedded logo needs no media request. State and images arrive on independent connections in no fixed order, so a notice can describe a different moment from the picture on screen.

## Errors at a glance

| Response | Typical cause | What a client should do |
| --- | --- | --- |
| `400` | Missing, repeated or malformed `Host` | Use the address exactly as the app shows it. |
| `403` on any path | `Host` doesn't name this listener (DNS name, proxy, other port) | Connect directly to a numeric address and port that the app currently lists. |
| `403` on `/jpeg` or `/mjpeg` | Missing or outdated token or cookie | Get a fresh link, or authorize with the PIN. |
| `403` on `/pin` | Wrong PIN, or `Origin`/`Referer` check failed | Check the PIN and the `Origin` header. |
| `404` | Unknown path | Use a route from [Routes](#routes). |
| `405` | Unsupported method, including `HEAD` | Use a method from the `Allow` header. |
| `429` on `/pin` | PIN entry blocked or waiting for capacity | Wait for `Retry-After` seconds. |
| `503` without `Retry-After` on any path | This listener stopped serving requests | Check the addresses listed in the app and reconnect. |
| `503` with `Retry-After` on `/jpeg` or `/mjpeg` | The image route cannot serve this request right now | Retry after 1 second. |
| WebSocket close `1000` after a denial message | Authorization needed or PIN entry blocked | Authorize, or wait for `retryAfterMs`. |
| WebSocket close `1008` | Missing or mismatched `Origin`, or the handler received a text or binary message on an admitted connection | Send the matching `Origin` and never send data. |
| WebSocket close `1011` with `Page settings exceed snapshot limit` | Encoded viewer state exceeded 256 KiB | Shorten the stream name on the device before reconnecting. |

## Security considerations

- **Unencrypted traffic.** Plain HTTP exposes the screen images, the PIN, the token and the viewing cookie to anyone who can observe the network path between viewer and device. Use the server on networks you trust.
- **Access links are keys.** Anyone with an access link can watch until the credentials change. Links can persist in chat history, clipboards and client logs. The app marks copied links as sensitive, and the server's `no-store` and referrer headers limit browser caching and leaking. To revoke access on a protected stream, change the PIN.
- **Open streams.** With no PIN, anyone who can reach the address can watch. Because of the wildcard CORS policy, a website that a viewer visits could also read open-stream images through that viewer's browser, if the browser permits the request to the device's address. Turn on PIN protection on shared networks.
- **Other websites.** A page on another site can show or read protected images only with the token from a link, and can't open the state connection ([External media clients and CORS](#external-media-clients-and-cors), [State connection](#state-connection)).
