# VNC server reference

[Mode](../README.md) · [Settings](settings.md) · [Architecture](architecture.md) · VNC server

ScreenStream serves the Remote Framebuffer protocol (RFB) over TCP. A viewer can authenticate in standby,
request the logo and stay connected across captures. Every connection is view-only.
No client message starts capture or changes Android settings.

[Connect](#connect-to-the-server) · [Profiles](#choose-a-profile) · [Handshake](#negotiate-a-connection) · [Images](#request-an-image) · [Resize](#handle-a-size-change) · [Interruptions](#handle-interruptions) · [Errors and limits](#errors-and-limits)

## Connect to the server

Open a TCP connection to the device address and explicit port shown in ScreenStream.
The default port is 5900. The link and QR code carry a URI such as `vnc://192.168.1.23:5900`
or `vnc://[2001:db8::23]:5901`. The device omits its local IPv6 zone.
The URI includes neither credentials nor a security type.

For a minimal viewer, negotiate RFB 3.8, authenticate, read ServerInit and keep its pixel format.
Request a full image, then request changes after each reply. Advertise DesktopSize if you can resize.
Without it, be prepared to reconnect when the first live picture replaces the logo.

## Choose a profile

The Android user selects one profile for all listeners. The server offers only that profile.
There is no anonymous login or fallback to another security type.

| Profile | Client version | Security exchange | Credentials |
| --- | --- | --- | --- |
| VncAuth (default) | RFB 3.8 or 3.3 | Type 2, challenge and response, unencrypted screen data | Exactly 8 ASCII letters or digits |
| X509Plain | RFB 3.8 | Type 19, VeNCrypt 0.2, subtype 262, TLS | Username `screenstream`, password of 8–16 ASCII letters or digits |

> [!WARNING]
> Use VncAuth only on a trusted network. Its [authentication is weak](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.2.2)
> and the screen data travels in clear text. For encrypted viewing use X509Plain.
> Verify the server identity against the Android device before sending credentials.

ScreenStream generates a self-signed certificate with a P-256 EC public key, subject `CN=ScreenStream VNC`
and no DNS name or IP address. A viewer that requires a host name match can reject it even after import.
The 365-day validity period starts one day before generation. Expiry alone does not trigger renewal.

[Server certificate](settings.md#server-certificate) shows the dates, PEM certificate, SHA-256 fingerprint of the
DER certificate and a `sha256/` pin for the encoded public key. These hashes cover different bytes.
If a trusted value changes, confirm the replacement with the device owner before reconnecting.

## Negotiate a connection

Examples show hexadecimal bytes. RFB integers use network byte order. The pixel format determines
byte order within a pixel. Buffer complete fields across TCP reads and keep any bytes from the next message.

1. Read the 12-byte ASCII banner `RFB 003.008\n`. Send your version in the same format,
   ending with a single line feed.
2. Read the security offer and complete the exchange for the selected profile.

   | Version and profile | Server sends | Viewer sends next |
   | --- | --- | --- |
   | 3.8, VncAuth | `01 02` (one type, 2) | `02` and then waits for the challenge |
   | 3.8, X509Plain | `01 13` (one type, 19) | `13` and then waits for the VeNCrypt version |
   | 3.3, VncAuth | `00 00 00 02` followed by the challenge | The challenge response, without a type selection |

3. After [VncAuth](#vncauth) or [X509Plain](#x509plain), read SecurityResult.
   On success (`00 00 00 00`), send the one-byte ClientInit. The server ignores the shared flag.
   Other viewers stay connected.
4. Read the 24-byte fixed part of ServerInit, then the stream name.
   A successful login alone cannot guarantee ServerInit. For example, the server rechecks
   access to the TLS key after ClientInit for X509Plain.

| ServerInit field | Size | Meaning |
| --- | --- | --- |
| Width, height | 2 bytes each | Initial framebuffer dimensions in pixels |
| Pixel format | 16 bytes | The [initial format](#request-an-image), including three padding bytes |
| Name length | 4 bytes | Number of bytes that follow |
| Stream name | Variable | UTF-8, possibly empty |

The server rejects RFB 3.7 for both profiles. For other well-formed banners besides 3.8,
VncAuth uses the 3.3 exchange and X509Plain rejects the version. This compatibility rule
does not implement additional RFB versions. See [failure replies](#errors-and-limits).

### VncAuth

Read the 16-byte challenge. With a conventional DES implementation, reverse the bit order
within each ASCII password byte to obtain the eight-byte key. Encrypt the two eight-byte
challenge blocks independently with DES in ECB mode without padding. Return the 16 result
bytes in order. See “VNC Authentication” in the [RFB specification](https://github.com/rfbproto/rfbproto/blob/master/rfbproto.rst).

### X509Plain

After selecting type 19, upgrade the same TCP connection.

| Direction | Bytes | Meaning |
| --- | --- | --- |
| Server → viewer | `00 02` | VeNCrypt 0.2 |
| Viewer → server | `00 02` | Accept version |
| Server → viewer | `00 01 00 00 01 06` | Version accepted, one subtype, X509Plain |
| Viewer → server | `00 00 01 06` | Select subtype 262 |
| Server → viewer | `01` | Subtype accepted. Begin TLS here. |

Negotiate TLS 1.3 or 1.2. The server enables both versions in one negotiation where available
on the device. Keep all subsequent traffic inside TLS, including SecurityResult and image updates.

After verifying the certificate, send two consecutive 32-bit byte counts for username and password,
then the username bytes and password bytes, without terminators. Comparisons are case-sensitive.
For `screenstream` and an eight-byte password the length prefix is `00 00 00 0C 00 00 00 08`.

## Request an image

The initial format uses 32 bits per pixel, depth 24, little-endian true color, channel maxima of 255
and RGB shifts of 0, 8 and 16. For Raw, read red, green, blue and one unused byte per pixel.

| Client message | Size including type | Server behavior |
| --- | --- | --- |
| 0 · SetPixelFormat | 20 bytes | Requires a [supported true-color format](#pixel-formats-and-encodings). |
| 2 · SetEncodings | 4 bytes plus 4 per ID | Replaces the previous list. The first Raw (0) or ZRLE (16) wins. Raw is the fallback even for an empty list. Include DesktopSize (−223) on every list if supported. |
| 3 · FramebufferUpdateRequest | 10 bytes | Reads the incremental flag, then x, y, width and height as unsigned 16-bit values. A zero flag forces a refresh. A nonzero flag permits waiting for changes. |
| 4 · KeyEvent | 8 bytes | Discards the key event. |
| 5 · PointerEvent | 6 bytes | Discards the pointer event. |
| 6 · ClientCutText | 8 bytes plus text length | Discards the clipboard content. |

### Example for an 800 × 600 framebuffer

If ServerInit reports this size, send the first two messages. After processing a pixel update,
send the incremental request. On a resize, [refresh at the new size](#handle-a-size-change) instead.

| Operation | Bytes from the viewer |
| --- | --- |
| SetEncodings with ZRLE, Raw and DesktopSize | `02 00 00 03 00 00 00 10 00 00 00 00 FF FF FF 21` |
| Full refresh at (0, 0) | `03 00 00 00 00 00 03 20 02 58` |
| Incremental refresh | `03 01 00 00 00 00 03 20 02 58` |

Read the FramebufferUpdate header (type 0, one padding byte and a 16-bit rectangle count).
For each rectangle read x, y, width and height as 16-bit integers and the signed 32-bit encoding ID.

| Encoding | How to read the payload |
| --- | --- |
| Raw (0) | Read rows in order. For each row, multiply its width by the number of bytes per pixel. |
| ZRLE (16) | Read a 32-bit compressed length, then that many bytes for [ZRLE tiles](https://www.rfc-editor.org/rfc/rfc6143.html#section-7.7.6). Keep one decompression stream per connection across rectangles, Raw updates and capture restarts. |
| DesktopSize (−223) | Use the new dimensions. There are no pixel bytes. |

The server only sends updates in response to requests. It clips each request to the framebuffer.
An empty intersection adds no demand.
One reply can cover multiple requests and include unchanged neighbors. An incremental request
with no relevant changes can wait indefinitely. If capture pauses with the published image preserved,
even a full refresh can wait until compatible capture resumes or the encoder removes the image.
Continue requesting updates after each reply.

### Pixel formats and encodings

Wait for outstanding requests to finish before changing pixel format. A [committed update](architecture.md#delivery-to-each-viewer)
can still use the previous negotiation.

SetPixelFormat accepts 8-, 16- or 32-bit true color with depth from 1 through the pixel width.
Each channel maximum must be in the range 1–65535 and one less than a power of two.
Shifted channel masks must fit in the pixel without overlapping.

For macOS Screen Sharing, a compatibility rule applies when ZRLE wins and the latest list includes
both 1011 and 1002. It changes four-byte CPIXELs to three bytes only for 32-bit little-endian true color
at depth 32, channel maxima of 255 and RGB shifts of 16, 8 and 0. Raw still uses four bytes per pixel.
Standard depth-24 packing is unchanged. Other unrecognized IDs are ignored.

## Handle a size change

ServerInit uses the latest screen dimensions published in the current capture or an estimate
before the first frame. A shared app can differ from the display used for that estimate.
In standby the logo is centered at its own size and clipped to the framebuffer.

When a request encounters a different image size, the server sends a standalone DesktopSize rectangle
if the viewer advertised support. For example, this complete update announces 600 × 800 pixels.

```text
00 00 00 01 00 00 00 00 02 58 03 20 FF FF FF 21
```

Resize the local framebuffer and request a full refresh using the new bounds.
Without DesktopSize the server closes the connection. Reconnect to obtain a new ServerInit.

While a resize is pending, the server clips each incoming request separately to the old
and proposed bounds. A region outside the old framebuffer can fall inside the new one.
Successful delivery selects the new bounds. Cancellation keeps the old bounds.

## Handle interruptions

| Event | What to do |
| --- | --- |
| Stop on Android | A committed update can still arrive. Continue requesting updates to receive standby content and later captures. A viewer can miss intermediate frames. |
| Port, profile or active password changed | Existing sessions end. Check the current address and access method before reconnecting. A changed stream name alone appears on the next connection. |
| Certificate changed | X509Plain sessions end. Verify the replacement before signing in again. Reloading the same certificate can preserve established sessions while new sign-ins are unavailable. |
| Address removed or replaced | Reconnect even if the address returns with the same text. Losing a listening endpoint closes its connections. |

## Errors and limits

A socket can close at any step, including when access changes during login.
Handle a disconnect even if no failure reason arrives.

| Failure | Reply before close |
| --- | --- |
| Version or sign-in refused before the security offer | A zero count for 3.8 or 3.7, or a four-byte zero security type for the legacy exchange. A 32-bit byte count and ASCII reason follow. `Login unavailable` means the IP address is blocked or the sign-in limiter’s table is full and cannot accept a new peer. |
| VeNCrypt version or subtype rejected | `01` rejects the version. `00` rejects the subtype. |
| Incorrect login | SecurityResult `00 00 00 01`, followed in 3.8 by a 32-bit byte count and ASCII reason. |
| Malformed banner, unoffered security type, unsupported pixel format or unknown client message | Connection closes without a protocol error reply. |

These implementation limits can change.

| Condition | Current behavior |
| --- | --- |
| Pending logins | Up to eight simultaneous handshakes across listeners through ServerInit. An excess connection can close before the banner. |
| Handshake | 60 seconds from TCP acceptance through sending ServerInit. |
| Plain login fields | Each declared length must fit within 1024 bytes. A larger value counts as a failed sign-in. The profile still requires the exact credentials above. |
| Failed sign-ins | By default, five failures from one IP trigger a three-minute block. Earlier failures expire after 15 minutes of inactivity or a successful login. Attempts share a limit across addresses and profiles. A full table of 1024 active records can prevent new peers from signing in. |
| Stalled output | After 10 seconds without socket write progress during output, a final write attempt must make progress or the connection closes. An idle incremental request alone does not start this timer. |
| Pending output at Stop | The server gives an outstanding committed update a deadline three seconds from the first accepted Stop. If still unfinished at expiry, its viewer disconnects. This is separate from the normal write timeout. |
