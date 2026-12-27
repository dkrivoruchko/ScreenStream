# MJPEG web client

[Maintainer guide](README.md) · [Public server guide](../docs/server.md#state-connection) · [Settings](../docs/settings.md#web-page) · [HTTP server](http.md#websocket-snapshots-and-transport) · [JPEG delivery](jpeg-delivery.md) · [Build and preview](../tools/web-client/README.md) · [Testing](testing.md)

[State](#application-state-and-transactions) · [Access](#connection-and-explicit-pin-submission) · [Media](#media-replacement-and-polling) · [Lifecycle](#page-suspension-and-visibility-return) · [Presentation](#presentation-and-browser-local-choices) · [Fullscreen and picture in picture](#fullscreen-and-picture-in-picture) · [Verification](#verify-a-change)

When a picture stops changing, check the last accepted state, the current WebSocket and the
displayed image separately. A viewer can keep a picture through a disconnect. A denial must
remove it. Even a healthy state connection cannot prove that the browser is showing fresh frames.

## Application state and transactions

[Page](../tools/web-client/src/page.js) wires the owners together and forwards lifecycle events.
It starts the access panel, presentation and viewport, then starts the application. The first
render precedes the first connection attempt.

| Owner | Responsibility |
| --- | --- |
| [Application](../tools/web-client/src/application.js) | Lifecycle, revalidation, latest snapshot, transport status, PIN state, block and notice timers, media method, eligibility, phase, dimensions and view model |
| [Connection](../tools/web-client/src/connection.js) | Socket, snapshot validation, timeouts, reconnects, admission probes and the pending PIN request |
| [Access panel](../tools/web-client/src/access.js) | PIN draft, field feedback, focus and panel layout |
| [Media](../tools/web-client/src/media.js) | Displayed image, one replacement candidate at most, attempt number, polling and retry timers |
| [Presentation](../tools/web-client/src/presentation.js) | Appearance, sizing, status, controls, menu, fullscreen and the borrowed image |
| [Viewport](../tools/web-client/src/viewport.js) | Usable bounds, resize and scroll events, keeping focused fields in view |
| [Picture in picture](../tools/web-client/src/picture-in-picture.js) | Canvas, video, tracks, timers and serialized native operations for presentation |
| [Strings](../tools/web-client/src/strings.js) | Browser language selection, document direction and localized labels |

Only the application changes shared state. Other owners take commands and report results through
callbacks. Keep selectors free of DOM and timer work. Follow the order in `dispatch` for new actions.

1. Queue the action with user input, timer events and callback results. Drain the queue, including
   any synchronous reports from commands. Otherwise a render can pair an access denial with the
   previous frame size.
2. Select the primary status. In order, prefer the access panel, unsupported browser or connection
   progress, media failure or retry, capture notice, then waiting for the first image. A primary
   status clears temporary notices. Otherwise they expire after ten seconds.
3. Derive one view model. Render access first, then presentation. If rendering queued more actions,
   drain them before the next render.

## Connection and explicit PIN submission

Keep transport state separate from admission. Initial load, denial and page suspension require
revalidation. Only a new `open` or `authorized` snapshot accepted while resumed clears it.
Connecting or detecting a missing WebSocket API sets `pin.checking` so an old denial cannot mask
transport status. Scheduled retries and probes skip that transition. A snapshot or block expiry
clears the flag.

### State connection

When changing a field, update [WebState](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebState.kt),
the [wire format](../docs/server.md#state-connection), `decodeSnapshot` and the affected selectors
and controls together. A page can stay open across server changes.

1. Open `/ws` on the page host. Allow ten seconds for the first accepted snapshot. Without a
   WebSocket API, report an unsupported browser and stop retrying.
2. For `open` and `authorized`, check required types, notice and layout values, and agreement
   between `hasImage` and `imageKind`. Accept extra fields. Accept `pin_required` and `blocked`
   by access value alone. Reconnect on malformed or unrecognized messages without publishing
   partial state.
3. Only `open` and `authorized` start or reset the five-second liveness timer. The
   [server repeats unchanged state](http.md#connection-flow) after two seconds. On expiry,
   reconnect if visible. If hidden, leave the timer disarmed for the
   [visibility check](#page-suspension-and-visibility-return).
4. On failure, retry after 0, 1, 2 and 4 seconds, then every 5 seconds. An accepted snapshot or
   manual retry resets the delay. Clear timers and handlers before closing a replaced socket.
   Check socket identity in handlers and timer identity for scheduled opens and initial deadlines
   so a late callback cannot replace a newer connection.

### Denial and login

On denial, close the socket, revoke the picture and open the access panel. Probe again after
five seconds or at block expiry, whichever comes first, with a minimum delay of 100 ms.
For `blocked`, if `retryAfterMs` is missing or cannot be converted to a finite number, show a
one-second block and schedule the probe for five seconds. Expiry reopens input without granting
access. Skip probes while hidden, paused or submitting a PIN.

The panel converts supported localized digits to ASCII on input and paste. Forward a submission
only from the open, unblocked form while resumed. Require six ASCII digits, preserving leading
zeros. On local validation failure, mark the field invalid and focus it. Dispose of the probe
**before** sending `POST /pin` so an older reply cannot overtake the login. Lock the draft
and allow only one pending `XMLHttpRequest`, with a ten-second timeout.

| Result | Viewer response |
| --- | --- |
| `204` | Close the panel and reconnect. Wait for the new socket to confirm access before loading media. |
| `403` | Mark the field invalid, select the rejected PIN and focus the field. |
| `429` | Read the leading decimal integer in `Retry-After` as seconds. Use one second for a missing, nonpositive or nonfinite result. |
| Other status, network error or timeout | Show a network failure and offer a retry. |

Resume probing if access remains denied. Ignore callbacks for a request that is no longer current.
A repeated PIN prompt clears a network error but preserves field feedback. Editing clears the
field error. Announce a block and the return to PIN entry once each. Keep per-second countdown
updates outside the live region. Cancel deferred focus restoration if the user has moved on.

## Media replacement and polling

`desiredMedia` permits requests only on a resumed, validated page whose last `open` or `authorized`
snapshot says `live` or `retained`. Media owns the displayed element. Presentation borrows it.
Compare the [server’s selection](jpeg-delivery.md#the-selection-rule) with the browser’s response.

| Event | What happens to the picture |
| --- | --- |
| Disconnect or **Retry connection** | Keep a usable image. The first authorized snapshot after reconnect forces a refresh even if unchanged. |
| Stop with a retained picture, then Start | The same element can stay visible through `live` → `retained` → `live`. |
| Denial, `logo`, `none` or page suspension | Revoke the frame and picture in picture. Discard the displayed image and candidate. Use the embedded logo for `logo`. |
| Newly eligible media or a method change | Start a fresh attempt with a full retry budget. Switching methods leaves the socket alone. |
| Repeated eligible state on the same connection | Leave healthy, retrying and exhausted attempts alone. A return to live JPEG can shorten the polling wait. |

### Replace an image

1. Advance the attempt number, cancel pending loads and polls, and discard the old candidate.
   Load a hidden `<img>` from `/mjpeg` or `/jpeg` with a disposable `requestSequence` query.
   Check both the attempt number and the candidate on load, decode, error and timeout.
2. Allow ten seconds for the first usable image, including decode. Both methods need positive
   intrinsic dimensions. JPEG also requires a complete image and a successful `decode()`.
   Apply the final layout before removing the previous element. Promotion resets the retry budget.
3. Check displayed dimensions every 500 ms to catch rotation and lost data. On a displayed image
   error or size loss, clear that image. A replacement already loading or scheduled keeps its
   deadline. Conversely, a failed replacement leaves the previous usable image in place.
4. After failure, retry after 0, 1, 2, 4 and 8 seconds. Once exhausted, offer **Retry connection**
   and the other method. Repeated state messages must neither spend nor reset the budget.

MJPEG is the default. JPEG polling allows one request at a time. After promotion, wait 30 ms
for `live` or 500 ms for `retained` before the next request. A switch back to `live` during
the retained wait starts that request immediately. Browser timers can run late.

The first-image deadline ends at promotion. The viewer keeps the element itself without a
separate pixel copy. [Image events](https://html.spec.whatwg.org/multipage/images.html#updating-the-image-data)
cannot establish HTTP status, the transport cause of an error, delivery of each MJPEG part
or repaint progress. Check [freshness in a browser](testing.md#live-picture).

## Page suspension and visibility return

On `pagehide` or `freeze`, mark the page paused and require revalidation. Revoke the frame,
close the socket, cancel timers, abort the PIN request and release media and picture in picture.
Clear transient notices. Ignore late connection and PIN results and reject ineligible frames.
On `pageshow` or `resume` after a pause, reconnect and recheck the block deadline. Wait for a
fresh authorized snapshot.

Hiding the page alone records a timestamp and leaves work running. Background throttling can
delay callbacks. On visibility return, apply these checks in order.

1. Resume a paused page.
2. Otherwise reconnect after more than 30 seconds hidden or if the socket is unhealthy.
   A healthy socket must be open with an armed liveness timer and a snapshot age of at least
   zero and less than five seconds. A backward clock adjustment can make the age negative.
3. Otherwise resume missing eligible media directly, even after exhausted retries. Leave a
   pending decode or a usable displayed image alone.

## Presentation and browser-local choices

Authorized snapshots supply [shared appearance](../docs/settings.md#web-page). Sizing, the
media method and the **More** menu belong to the page. The method survives reconnects and
resets on reload.

### Display and layout

Accept a `#RRGGBB` background or fall back to `#101418`. Choose black or white bar text for
the stronger contrast. Write the stream name as text. Even with the caption hidden, use the
name for the tab title, falling back to the app name if empty. Keep it during reconnect.
Either denial restores the app title and hides the controls and caption.

The first authorized snapshot after reconnect reapplies the display and restarts the idle
timer. Identical updates on that connection leave the timer alone. Reserve the measured height
of visible bars. Overlays cover the image. Only overlays with auto-hide enabled disappear after
four seconds of inactivity. Keep them visible during a press, while hovering over controls,
while the menu is open or while controls or the menu hold keyboard focus.

Intersect the layout bounds with CSS safe-area insets and keep a small vertical margin.
When unzoomed, also intersect with the visual viewport or use window dimensions if unavailable.
At zoom, preserve the layout instead of following the smaller visual viewport. Floating
keyboards and older browsers can obscure content without reporting it. An embedded page cannot
detect what covers its outer frame.

### Taps during JPEG polling

A short, single-finger tap on the image hides all eligible overlays if any are visible.
Otherwise it reveals them and restarts the idle timer. Polling can detach the element under
the finger. Listen on the starting image as well as the document, settle the gesture once
and check the release against the **current** image.

Suppress the follow-up click on a qualifying stationary release before controls can appear
under the finger. A hold over 350 ms counts as activity. It reveals hidden overlays, keeps
visible ones on screen and restarts the idle timer. Preserve scrolling,
pinching, dragging, native context menus and control actions.

## Fullscreen and picture in picture

### Fullscreen

Show the control only if the page shell can request fullscreen and the document can exit it.
Use the standard or WebKit API. Update the button from actual browser state on standard or
WebKit `fullscreenchange` events. Each press replaces the current attempt. A pause clears it.

Report an exception or promise rejection only for the current attempt. For a method returning
nothing, handle the standard or WebKit `fullscreenerror` event once. Normal viewing remains
available on failure. See the [Fullscreen standard](https://fullscreen.spec.whatwg.org/).

### Picture in picture

Presentation passes the borrowed frame to its private picture-in-picture owner. Show the
control only with canvas `captureStream`, video `requestPictureInPicture`, `srcObject` and
`document.pictureInPictureEnabled`. Enable it only with a frame and no pending native operation.
Feature detection alone cannot establish device support, a secure context, permission under
the page’s policy or [user activation](https://www.w3.org/TR/picture-in-picture/).

1. On a press, paint the current image onto a canvas and repeat every 100 ms. Feed
   `captureStream(10)` to a hidden video. Wait for metadata, call `play()`, then request entry.
   Keep one ten-second preparation deadline across all three steps.
2. If the native request promise rejects with `NotAllowedError`, keep the prepared stream for
   30 seconds. Once the video has current data, a second press dismisses the prompt and retries
   immediately with a fresh ten-second deadline. Other preparation errors release resources and
   report failure. Check the attempt and, where applicable, stream or window on each callback.
3. A press while active, frame revocation, denial or page suspension releases the attempt and
   requests exit. Accept `leavepictureinpicture` only for the matching active window after the
   video has left it.

On release, clear timers, detach the stream from the video, stop its tracks and drop references
to the canvas, context, stream and window immediately. A pending browser promise can retain the
attempt. Serialize native entry and exit calls because they cannot be cancelled. An unresolved
call can delay the next attempt even after cleanup. If a released attempt enters late and the
video still owns the window, request exit before allowing another operation.

## Verify a change

Use the [viewer commands](../tools/web-client/README.md#commands). The following tests exercise
the authored scripts with browser doubles and controlled timers.

| Check | Expected result |
| --- | --- |
| [Start and suspend the page](../tools/web-client/test/page.test.cjs) | The first render precedes connection. Both suspension paths disconnect and stop media. |
| [Report media synchronously](../tools/web-client/test/application.test.cjs) | Both views render settled state. Denial clears the previous dimensions in the same update. |
| [Submit a PIN during a probe](../tools/web-client/test/connection.test.cjs) | Late replies cannot overwrite the result. After `204`, only a new authorized snapshot admits frames. |
| [Edit a rejected PIN or update a block countdown](../tools/web-client/test/access.test.cjs) | Editing clears the field error. Countdown ticks do not repeat the initial announcement. |
| [Switch to MJPEG during JPEG decode](../tools/web-client/test/media.test.cjs) | A late success or failure leaves the new image in place and starts no extra poll. |
| [Return after 30,000 or 30,001 ms hidden](../tools/web-client/test/application.test.cjs) | With a healthy connection, the first case resumes media and the second reconnects. |
| [Change the zoom and safe insets](../tools/web-client/test/viewport.test.cjs) | The smaller visual viewport constrains layout only when unzoomed. |
| [Replace an image mid-tap or reject a stale fullscreen request](../tools/web-client/test/presentation.test.cjs) | The tap toggles overlays once. A superseded rejection produces no notice. |
| [Revoke a frame during native entry](../tools/web-client/test/picture-in-picture.test.cjs) | Tracks stop immediately. A late entry exits before another attempt can start. |
| [Try unsupported language and script combinations](../tools/web-client/test/strings.test.cjs) | The viewer tries the next preference, then falls back to English. |

### Check the packaged viewer

1. After changing viewer sources, regenerate the [Android asset](../src/main/assets/mjpeg/index.html)
   and include it with the sources. `npm run check` compares the file with fresh output from
   [build.cjs](../tools/web-client/build.cjs) without writing it. The
   [preview](../tools/web-client/README.md#preview) serves the last successful in-memory build,
   which can differ from the asset [Android serves](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebRoutes.kt).
2. Follow the [browser checks](../tools/web-client/README.md#browser-checks) for real decoding,
   cookies, focus, announcements, touch and native activation. Use the standalone viewer to
   observe access changes without a panel-triggered reload.
3. In the [packaged app](testing.md#check-the-packaged-app-in-a-browser), check the affected
   method with a safe, changing marker. Confirm the first live marker and a later change.
   Repeat after the relevant interruption. For picture in picture, verify continued updates
   inside the floating window.
