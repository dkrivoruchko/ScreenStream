# MJPEG HTTP server

[Maintainer guide](README.md) · [Public server guide](../docs/server.md) · [Controller](controller.md) · [Listeners](listeners.md) · [Settings](settings.md) · [Capture](capture.md) · [JPEG delivery](jpeg-delivery.md) · [Web client](web-client.md) · [Testing](testing.md)

[Admission](#request-admission-and-cutoff) · [Access](#access-generations-and-pin-blocks) · [Routes](#routes-and-response-headers) · [Cutoff](#cutoff) · [WebSocket](#websocket-snapshots-and-transport) · [Statistics](#client-history-and-statistics) · [Cleanup](#terminal-cleanup) · [Verification](#verify-a-change)

[KtorHttpDelivery](../src/main/kotlin/io/screenstream/mjpeg/http/KtorHttpDelivery.kt) implements
[HttpDelivery](../src/main/kotlin/io/screenstream/mjpeg/http/HttpDelivery.kt) for one open module
instance. When a viewer keeps receiving data after a change, check which listener admitted the
request, which credentials it used and whether the writer already holds an image.

## Locks and where work runs

Use the control monitor for configuration, the [listener plan](listeners.md#apply-a-plan),
admission, cutoff and statistics sampling. [HttpAccess](../src/main/kotlin/io/screenstream/mjpeg/http/HttpAccess.kt) and
[HttpRequests](../src/main/kotlin/io/screenstream/mjpeg/http/HttpRequests.kt) require it for every
shared decision. Follow the [lock order](README.md#lock-order) from the capture state gate to
HTTP control to the JPEG store. Keep copying, socket I/O, job cancellation and waits outside.

Socket owners, the sampler and listener engines belong to the IO runtime’s supervisor job.
An uncaught runtime worker failure or an exception applying capture status initiates
[terminal stop](#terminal-cleanup). A listener engine has its own exception handler.
Handle ordinary bind failures and individual engine termination [per listener](listeners.md#listener-states-and-retries).

## Activation and capture registration

1. Activate once. Under the monitor, take exclusive ownership of immutable logo bytes, apply
   configuration, publish web state and create socket owners for any pending plan. Launch owners
   and sampling outside. If shutdown wins the final check, the logo still belongs to delivery.
   The controller treats rejection as failure. Admission can open before any bind completes.
2. While active, register each fresh attempt and its initial generation before capture starts.
   Apply the [session’s status and generation](capture.md#publication-generations) together to the
   store and refresh web state. Ignore stale attempts. Ordinary capture transitions keep requests open.
3. Send JPEGs directly to [storage](jpeg-delivery.md#copying-and-publication-authority).
   Reenter the control monitor only when the selected image kind changes. This keeps routine
   frame publication from competing with request admission.

## Access generations and PIN blocks

### Viewing credentials

[Settings](settings.md#pin-generation-and-edits) owns the PIN. Require a prepared PIN before
applying protected access. Generate a temporary token and cookie from independent random bytes.
Compare equal-length credentials with `MessageDigest.isEqual`. Successful token exchange and PIN
entry return the same cookie across tabs. A PIN block leaves existing viewing credentials valid.

### What rotation does to open requests

Turning protection on or off, or changing a protected PIN, [rotates credentials](../docs/server.md#when-credentials-change).
A policy-only edit keeps the generation. Capture generation changes affect pictures independently.

1. Under the monitor, close media readers **before** replacing credentials. Advance the credential
   generation, clear client rows and collect admitted WebSocket request jobs.
2. Cancel those jobs outside the monitor. Leave media call jobs running. A writer can finish an
   acquired [lease](jpeg-delivery.md#reader-pinning-and-leases) but cannot acquire another.
   Before handover, cutoff can leave the client with just the response headers.
3. Include retiring writes in global totals. Clearing rows on rotation leaves the previous sample
   timestamp intact.

### Wrong-PIN limiting

Share [attempt records](../docs/server.md#pin-attempt-limits) across listeners by CIO’s immediate
peer IP. Ignore forwarded addresses. Prune expired records on verification and denied WebSocket
admission. Use elapsed realtime and saturate deadline addition.

Check for a peer block or a capacity wait **before** comparing the PIN. A full table
returns the earliest expiry to a new peer without creating a record or evicting a live one.
Attempts during either wait leave deadlines unchanged. Otherwise a wrong entry refreshes the
record and a correct PIN clears it. Exchanging a link leaves the count intact.

Changing a protected PIN preserves counts and blocks. A duration edit affects future blocks.
Disabling protection or limiting clears the records.

## Routes and response headers

One [WebRoutes](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebRoutes.kt) installs the same
pipeline in every listener’s application. Keep observable requests, headers and examples in the
[route reference](../docs/server.md#routes).

1. Apply common headers before routing. Set `no-store` and `nosniff`. Any `token` parameter,
   even empty, selects `no-referrer` instead of `same-origin`. CIO can reject a request earlier.
2. Check Host syntax, authority and the exact current listener in order. An early listener
   rejection returns `503` without CORS or `Retry-After`. A [server UUID](listeners.md#three-identities)
   can outlive a physical bind. Match the listener object, including during startup before the
   Listening state is published.
3. Static assets and media preflight need no second listener check. Recheck under the control
   monitor for token exchange, PIN verification, media and state. Add media CORS headers before
   media admission. A late rejection on an image route keeps those headers.
4. The send hook adds `Allow` to `405` responses for known paths. Update that mapping with the routes.

Share the lazily loaded favicon and [generated viewer HTML](../tools/web-client/README.md).
Inject no secrets or page settings. Enable gzip only for successful HTML. On `GET /`, a token parameter
always redirects to the clean path. Set the existing cookie only on successful exchange.

### Request authority, origin and credentials

Compare [Host](../docs/server.md#host-and-origin-checks) to the listener by numeric address bytes
and port. Strip the listener’s scope suffix. Accept `localhost` only on loopback. Ignore forwarded
authority. A missing port implies 80, outside the app’s settings range. An IPvFuture literal can
pass syntax without naming a listener.

Compare Origin to the parsed HTTP request authority by lowercased host text and effective port.
Equivalent IPv6 spellings can pass the listener check and fail the origin check.

| Route | Credential check |
| --- | --- |
| `/pin` | Require same origin before reading. Use Referer only if Origin is absent. |
| `/ws` | Require matching Origin after upgrade. Only the cookie can authorize a protected connection. |
| `/jpeg`, `/mjpeg` | Check Origin, `Sec-Fetch-Site` and Referer. Any [cross-origin signal](../docs/server.md#external-media-clients-and-cors), including repeated fields, suppresses the cookie. A token remains eligible. |

### PIN body parser

Read at most one byte beyond the [encoded form limit](../docs/server.md#pin-verification) to detect
overflow. Decode every name and value without trimming. Count bare fields when detecting duplicates.
Generic query parsing loses that distinction. Invalid UTF-8 produces replacement characters.
Invalid escapes, malformed forms or unsupported content types can yield no PIN.

Pass a missing PIN to verification as a wrong entry on a protected stream. Read failures, timeout
and cancellation propagate before verification and spend no attempt. If verification finds that
the listener has retired, return `503` without charging the peer or setting a cookie.

## Request admission and cutoff

For media, keep the following decisions together under the control monitor.

1. Check access first. On a protected stream, missing or invalid credentials return `403` even if
   the listener retired after the initial check.
2. Require a current listener, active call job and available reader. A failure here returns
   [`503` with `Retry-After: 1`](../docs/server.md#errors-and-limits). Opening the reader pins
   the selected picture before headers go out. Missing-image rejection is defensive because
   activation installs the logo.
3. Create the [JpegResponse](../src/main/kotlin/io/screenstream/mjpeg/http/media/JpegResponse.kt)
   and register it with the listener, call job and client row.

Outside the monitor, install the completion handler on the exact call job before writing.
Returning from the route or `respond` does not retire the response. On completion, reacquire the
monitor, close the reader and transfer final progress to retired totals exactly once. Credit the
row only if the same endpoint object still owns that key. Late completion cannot credit a successor.

For state, cancel admission if the listener or request is stale. A credential denial includes any
PIN wait. On acceptance, register the exact request job against the listener and return the current
credential generation to the writer. Remove the registration at job completion. WebSockets never
create client rows.

### Cutoff

| Event | Media responses | State connections | Client rows |
| --- | --- | --- | --- |
| Capture Start, Stop or generation change | Continue with the selected image | Continue with current state | Unchanged |
| Credential rotation | Close readers. An acquired image may finish. Keep call jobs running. | Cancel admitted jobs | Clear all |
| Server removed or listener ends | Close readers and cancel calls for that listener | Cancel its admitted jobs | Skip Active grace for that server |
| Terminal stop | Close readers and store. Cancel calls. | Cancel admitted jobs | Clear all. Keep totals. |

Close readers under the monitor to prevent another acquisition. Cancel jobs outside it to interrupt
transport waits. A reader can close while a writer is still blocked on I/O.

## WebSocket snapshots and transport

Rebuild immutable [WebState](../src/main/kotlin/io/screenstream/mjpeg/http/web/WebState.kt) under
the monitor. It is null before activation and during shutdown. The credential generation participates
in equality and admission checks but stays out of JSON. New frames of the same kind alone do not
wake subscribers. Update the [schema](../docs/server.md#state-connection) and
[viewer validation](web-client.md#connection-and-explicit-pin-submission) together.

### Connection flow

1. Reject a bad origin before admission with `1008`. For denied credentials, send one denial and
   close normally. No authorized writer starts.
2. After admission, prioritize queued input over starting the lazy writer. A text or binary message
   reaching the handler cancels the writer and triggers a read-only policy close (`1008`).
   Ktor handles control frames.
3. Cancel the writer on null state or credential generation mismatch. Encode the snapshot, then
   recheck the exact listener and credential generation immediately before sending. Wait for a
   different state or repeat after two seconds. The [browser’s liveness timer](web-client.md#connection-and-explicit-pin-submission)
   relies on repeats. Intermediate snapshots can be skipped.
4. When the writer ends, stop waiting for input. When input ends, cancel the writer. On normal
   input completion, check for a peer Close and let its automatic reply flush. EOF alone needs
   no reply. Revocation, listener removal and shutdown cancel calls without guaranteeing a handshake.

### Limits and settlement

| Limit | Effect |
| --- | --- |
| Ping period and timeout | 15 seconds each. |
| Incoming frame or reassembled data message | 4,096 bytes. Ktor can reject input before the handler sees it. |
| Incoming queue | 4 frames. `CLOSE` closes the queue on overflow. Buffered frames can still reach the handler. |
| Outgoing queue | 8 frames. `SUSPEND` suspends the sender when full. |
| Encoded snapshot | Exactly 256 KiB of UTF-8 is allowed. Larger snapshots trigger `1011` with `Page settings exceed snapshot limit`. |
| Send and flush | Both share five seconds. |
| Voluntary close and default-session join | Both share five seconds. |
| Peer Close after input ends | Detecting Close, joining the session and flushing the reply share five seconds. |

Queue and message limits do not bound total transport memory. Overflow does not guarantee closure
before admission finishes or before the handler reads buffered data. See Ktor 3.6.3
[ChannelOverflow](https://github.com/ktorio/ktor/blob/3.6.3/ktor-shared/ktor-websockets/common/src/io/ktor/websocket/WebSocketChannelsConfig.kt)
and [default session](https://github.com/ktorio/ktor/blob/3.6.3/ktor-shared/ktor-websockets/common/src/io/ktor/websocket/DefaultWebSocketSession.kt).
A flush reaches the raw writer. A frame can still be in the default session’s outgoing queue.

Capture Ktor’s detached default-session job before entering a close timeout, which introduces
another coroutine context. On every handler exit, cancel the raw request job first to interrupt
any final upgrade flush. Cancel the default-session job and join it in `NonCancellable`.
Never join the handler’s own request job. It cannot finish until the handler returns.
Joining the detached session lets [terminal cleanup](#terminal-cleanup) rely on call completion.
The close budgets do not bound this join or establish physical socket release.

## CIO transport and limits

[HttpListener](../src/main/kotlin/io/screenstream/mjpeg/http/HttpListener.kt) enables
`cancelCallOnClose`. When CIO detects a disconnect it interrupts a waiting writer.
Silent network loss can remain invisible. Delivery adds no media watchdog, write timeout or
connection cap. A stalled payload can retain a [lease](jpeg-delivery.md#pooling-and-memory-limits).
Check [WebSocket options](https://ktor.io/docs/server-websockets.html) separately from media limits.

## Client history and statistics

### Client rows

Group media requests by server UUID, direct peer IP and peer port. Assign the next row ID at
first admission. Overlapping or successive requests reuse its ID and counters until expiry. Show the
last admitted format. HTML, PIN and state connections never extend the row’s lifetime.
Keep only metadata and counters in history, with no requests, readers or JPEG arrays.

A row stays Active while any response for it is open on a current listener. When the last one
retires, allow two seconds of Active grace for `/jpeg` polling, then five seconds Disconnected
before removal. Use absolute deadlines. A late sample cannot extend either period.

Listener cutoff skips grace and preserves an earlier deadline. A late completion on the old
listener cannot restart grace even if a new physical listener has the same server UUID.

### Publication

Publish server changes and the first fatal cause immediately with the previous statistics.
The controller supplies interface metadata. Sample open progress plus retired totals every second,
at protected activation and after cleanup. Include repeated
[completed JPEG payloads](jpeg-delivery.md#progress-and-cleanup). Exclude framing and partial
payloads. Counts cannot establish receipt or decoding. The [controller](controller.md#rates-and-history)
derives rates from distinct sample timestamps.

### Consumer presence and slow readers

`hasConsumer` includes sampled Active grace. A short active period can pass between samples.
Count a [slow response](jpeg-delivery.md#slow-reader-observations) only on a current listener
with the current non-null capture generation. The writer’s observation and the store snapshot
can come from different times. Slowness alone never triggers cutoff.

## Terminal cleanup

Only the first `requestStop()` initiates shutdown.

1. Under the monitor, close admission and readers, dispose the store, clear rows and plans and
   publish null web state and empty server and client lists.
2. Outside the monitor, request stop on each engine, cancel admitted jobs and cancel the runtime.
   Continue after individual failures. Runtime cancellation reaches child engines even during
   startup or after a failed direct stop.
3. Start shared cleanup even without a waiter. Each socket owner
   [retires its listener](listeners.md#replacement-and-shutdown) before releasing the socket key.
   Listener cleanup failure also fails shared cleanup.

### Shared cleanup

`stop()` initiates shutdown if necessary and awaits shared cleanup. Cancelling a waiter leaves
cleanup running. Join the runtime job, including socket owners, sampler, engines and calls.
[WebSocket handlers](#limits-and-settlement) join detached sessions before returning.
Clear remaining owners and take the final sample with totals intact.

Keep the first fatal cause in `fatalCause`. A cleanup failure also takes the fatal path and
independently makes `stop()` throw. An operational failure can still be followed by successful cleanup.
[Module shutdown](controller.md#module-shutdown) also needs the independent capture result.
A successful wait confirms managed job completion and Ktor stop. CIO can still be closing client
sockets. Verify physical release separately.

## Verify a change

Choose the declared class for [local tests](testing.md#run-local-tests). Use controlled
calls for ordering and real CIO sockets for repeated headers, disconnects and port reuse.

| Check | Expected result |
| --- | --- |
| [Fill the PIN table](../src/test/kotlin/io/screenstream/mjpeg/http/HttpAccessTest.kt) | A new peer waits for the earliest expiry. Successful login by an existing peer can free a slot sooner. |
| [Interrupt a PIN read or retire its listener](../src/test/kotlin/io/screenstream/mjpeg/http/web/WebRoutesTest.kt) | In `WebRoutesTest`, neither consumes an attempt. Retirement returns `503` without a cookie or `Retry-After`. |
| [Retire a listener after the initial check but before media admission](../src/test/kotlin/io/screenstream/mjpeg/http/web/WebRoutesTest.kt) | In `WebRoutesDeliveryTest`, missing or invalid credentials yield `403`. Valid credentials yield `503` with `Retry-After: 1`. Both responses keep CORS headers. |
| [Change policy, then replace the PIN](../src/test/kotlin/io/screenstream/mjpeg/http/KtorHttpDeliveryTest.kt) | Policy preserves the stream. Rotation closes readers and revokes both credentials. An acquired frame may finish once. |
| [Change the snapshot schema](../src/test/kotlin/io/screenstream/mjpeg/http/web/WebStateTest.kt) | Image availability and capture notice stay independent. The credential generation stays private. |
| [Hold a WebSocket send or close](../src/test/kotlin/io/screenstream/mjpeg/http/web/WebRoutesTest.kt) | In `WebSocketOutputTest`, a slow first step reduces the time available for flush or join. |
| [Queue peer Close during admission](../src/test/kotlin/io/screenstream/mjpeg/http/web/WebRoutesTest.kt) | In `WebSocketTransportTest`, the peer gets a reply without the writer starting. |
| [Complete an obsolete call after rebind](../src/test/kotlin/io/screenstream/mjpeg/http/HttpRequestsTest.kt) | It cannot restart grace or credit a replacement row. Its bytes count once globally. |
| [Fail a worker and then cleanup](../src/test/kotlin/io/screenstream/mjpeg/http/KtorHttpDeliveryTest.kt) | The original failure stays visible. The cleanup failure reaches `stop()`. |
| [Stop a real CIO listener](../src/test/kotlin/io/screenstream/mjpeg/http/HttpListenerTest.kt) | The parent can finish and the loopback port can bind again. |
