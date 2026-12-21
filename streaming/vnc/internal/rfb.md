# VNC RFB server

[Maintainer guide](README.md) · [Public server guide](../docs/server.md) · [Controller](controller.md) · [Listeners](listeners.md) · [Settings](settings.md) · [Capture](capture.md) · [TLS identity](tls-identity.md) · [Testing](testing.md)

[Admission](#listeners-and-admission) · [Login](#login-and-parsing) · [Selector](#keep-the-selector-responsive) · [TLS](#tls-ownership) · [Writes](#finish-each-claim-once) · [Statistics](#client-history-and-statistics) · [Cleanup](#terminal-cleanup) · [Verification](#verify-a-change)

Trace a viewer from socket acceptance through ServerInit to its last socket write.
[VncServer](../src/main/kotlin/io/screenstream/vnc/server/VncServer.kt) owns the listeners, selector,
login limiter and worker pools for one open mode. [RfbConnection](../src/main/kotlin/io/screenstream/vnc/server/RfbConnection.kt)
owns one channel, handshake, viewer and outstanding update. Use the connection object as the lifetime
token. A late wakeup for a retired connection must leave a new one at the same address alone.

## Listeners and admission

Follow the [listener guide](listeners.md#bind-and-retry) for selection, binds, Retry and replacement.
On the selector, distinguish three points in a connection’s lifetime.

1. **Accept a socket.** Check the shared limit of eight pending handshakes, a valid active password
   and, for X509Plain, the live key handle. The configuration’s `keyAvailable` records an observation.
   Check `identity.available` again. Set nonblocking mode and `TCP_NODELAY`. Keepalive is optional.
   A socket setup failure closes that socket and leaves the listener available.
2. **Open the encoder viewer.** After ClientInit and any required key check, open a viewer with the
   current fallback size. Build ServerInit from its initial size and pixel format and the current
   stream name. Count the UTF-8 bytes of the name. This viewer still occupies a pending slot.
3. **Admit the viewer.** Drain ServerInit through the socket, including any TLS ciphertext. Recheck
   the connection, install the message reader and counter, clear the handshake deadline and return
   the pending slot. An earlier disconnect returns the slot without creating a viewer row.

### Reconfigure access

Apply every configuration in order even if the published snapshot skips revisions. A removal
followed by restoration at the same IP must still disconnect the original connections.

| Change | Effect on pending and admitted connections |
| --- | --- |
| [Active password or profile](settings.md#password-generation-and-edits), or certificate value under X509Plain | Disconnect both groups and clear disconnected history. Keep aggregate traffic. A certificate change alone leaves VncAuth connections intact. |
| Retire the TLS handle | Refuse new TLS logins and close pending handshakes using that handle. A new handle for the same certificate can keep admitted viewers. It cannot revive the old handshakes. |
| Remove an endpoint or change the port | Disconnect both groups on the retired endpoint or old port. A port change affects every listener. |
| Change the stream name | Use it for future ServerInit messages. Leave existing viewers connected. |
| Stop capture | Keep connections available for standby and the next attempt. Enforce [pending write deadlines](#write-deadlines). |

## Login and parsing

[RfbHandshake](../src/main/kotlin/io/screenstream/vnc/server/RfbHandshake.kt) sets `step` to the
**next** action. Drain the current reply and its ciphertext before advancing. Keep incomplete
input for the next turn. Follow the [wire examples](../docs/server.md#negotiate-a-connection)
and check the [failure replies](../docs/server.md#errors-and-limits) for version-specific
rejection formats.

- **VncAuth.** Create a fresh challenge on a setup worker. Check admission before submission and
  again before sending the result. Keep randomness and provider setup off the selector.
- **X509Plain.** Drain the VeNCrypt acceptance byte in plaintext. Transfer every unread byte to
  the TLS transport. The first TLS record can start in the same read. Bound each login field to
  1024 bytes before allocating. An out-of-range length takes the failed login path.
  Compare [credentials](../src/main/kotlin/io/screenstream/vnc/access/RfbAuthentication.kt)
  as exact bytes. Clear temporary password bytes and the consumed login bytes left behind after
  compacting decrypted input. After ClientInit, require a successful
  [signing check](tls-identity.md#check-a-live-handle) even for
  a resumed TLS session.

### Limit failed logins

[LoginLimiter](../src/main/kotlin/io/screenstream/vnc/access/LoginLimiter.kt) keys records by peer
IP across all listeners and both profiles. `allows` reserves no capacity. In `verify`, recheck the
peer and table capacity, compare credentials and record the result under one lock. A newly blocked
peer must fail even if an earlier check passed. Keep the comparison bounded and local.

Use elapsed realtime. Success clears the peer’s record. The first four failures expire after
15 minutes without another failure. The fifth starts the configured block. A full table of 1024
live records refuses new peers without evicting an existing one. Changing the duration preserves
existing deadlines. Disabling the limit clears records and still requires valid credentials.

### Read viewer messages

[RfbClientMessageReader](../src/main/kotlin/io/screenstream/vnc/server/RfbClientMessageReader.kt)
applies complete fields in wire order. Feed encoding IDs incrementally and publish the replacement
list once, including an empty list. Skip key and pointer input. Track the unsigned 32-bit clipboard
length across reads and skip that many bytes, even if they resemble requests. Avoid allocation
proportional to the advertised list or clipboard length. Pass each framebuffer request’s unsigned
coordinates, dimensions and incremental flag to [the viewer](../../../capture/encoder-vnc/docs/rfb.md#handle-client-messages).

A successful parsing step can consume only a payload fragment. A rejected pixel format consumes
the message and stops parsing. An unknown type throws. Isolate either failure to that connection.

## Keep the selector responsive

Only the selector operates the socket and owns claimed output. Treat worker and encoder wakeups as
hints. Clear `queued` before polling so a notification racing a `Wait` result schedules another
turn. Check both commands and runnable connections after `select()` and `selectNow()`. Either can
consume a wakeup. When no interest remains, cancel the key so a reset cannot keep waking an idle
selector. If the channel needs a new key before deregistration completes, schedule another turn.

| Limit | Effect |
| --- | --- |
| 8 accepts per listener dispatch | Yield to shutdown or a queued command between accepts. |
| 32 runnable connections per batch | Sample the queue length once. A connection that reschedules itself cannot extend the batch. |
| 64 protocol steps per turn | Allow one parsing pass of up to 64 successful steps. Reschedule buffered work left by either budget without waiting for another socket event. |
| 256 KiB written per turn | Preserve pending output. Yield between partial writes for commands, shutdown or a due capture Stop deadline. |

Before API 35, Android can copy a heap buffer even when a write makes no progress. After a blocked
plain update, limit just the first retry driven by a read-only wakeup with new input to 4 KiB.
Writable readiness wins if both signals share a turn. Keep the full budget for direct buffers.

### TLS ownership

[TlsTransport](../src/main/kotlin/io/screenstream/vnc/server/TlsTransport.kt) has one engine owner
at a time. Separate the two setup workers from the two established-session workers so slow key
operations cannot occupy the pool serving admitted viewers. Workers handle delegated tasks, control
records and unwrap, which can trigger signing. Only the selector wraps application data. Workers
must never retain an encoder lease.

1. **Transfer ownership.** Allow one outstanding task per connection. The worker publishes its
   result under `workerGate`, relinquishing the engine before scheduling the selector. A successor
   can already be running when that signal arrives. On retirement the selector releases the engine
   only if idle, handed back or successfully removed from the queue. Otherwise the worker releases it.
2. **Preserve input.** An unwrap can run alongside a partial socket write because it leaves pending
   ciphertext untouched. Preserve fragmented plaintext when growing a buffer. On underflow wait for
   more bytes. On overflow or a full plaintext destination, retry without a new read because the
   provider may still hold plaintext. Reject an OK result with no progress or state transition.
3. **Protect output.** Drain ciphertext before wrapping more. Offer at most 16 KiB of plaintext
   per wrap to bound copies on API 24. Restore the source limit even on failure. Never expose
   partial ciphertext from a failed wrap. Reject buffer growth beyond 128 KiB.
4. **Handle failure.** Pass worker exceptions and retained TLS errors to
   [VncTlsIdentity](../src/main/kotlin/io/screenstream/vnc/access/VncTlsIdentity.kt) for classification.
   A peer alert or malformed record must leave other connections’ key access intact.
5. **Close.** Drain the login rejection before graceful TLS close. On API 28–29, probe for a
   queued close alert if inbound is still open even when outbound reports completion. Abrupt
   retirement releases the provider without more socket I/O. On API 28 close inbound first.
   Elsewhere, allow up to four empty wraps into transport storage before closing inbound.

## Finish each claim once

Follow the [encoder writer contract](../../../capture/encoder-vnc/docs/rfb.md#write-an-update).
Poll only when the previous claim has finished. Yield on `Wait` and disconnect on `Closed`.
Record `PollResult.Prepared` **before** calling `beginWrite()`. A throw there must still leave a
claim for retirement to fail. Preserve buffer positions across turns. For a plain gathered write,
offer up to four buffers. Restore the last limit before checking exhaustion and drop gathered
references in `finally`. Clear borrowed references before returning the lease.

| Outcome | Release condition |
| --- | --- |
| Cancelled | Finish the cancelled claim before polling again so reserved requests can return to the viewer. |
| Sent | All output buffers and the final TLS ciphertext have reached the socket. Consuming plaintext alone cannot establish this. |
| Failed | Retirement finishes any outstanding claim even if closing the viewer throws. Late wakeups cannot finish it again. |

### Write deadlines

Compare deadlines in elapsed realtime. At capture Stop, `trackStop` queues the run’s pending
writes with the original Stop timestamp. Keep the following timers independent.

| Limit | Effect |
| --- | --- |
| Handshake, 60 seconds from acceptance | Progress never extends admission. Keep the deadline through ServerInit. |
| Output stall, 10 seconds | Only a positive socket write renews the timer. On expiry apply a pending worker result and give output one final probe. Disconnect if there is no progress. An idle request alone starts no timer. |
| TLS close, 1 second | Start when the protocol loop first observes a closing transport. An earlier handshake deadline still applies. |
| Committed update, 3 seconds from the first accepted [capture Stop](capture.md#stop-and-release) | Include time spent stopping the run. Preserve older deadlines across attempts and process them by expiry even when posted out of order. |

Raw and DesktopSize commit when `beginWrite()` returns `Ready`.
ZRLE can [commit](../../../capture/encoder-vnc/internal/delivery.md#commit-or-restore) before
the writer polls because compression history has advanced. Dropping the update would break that
viewer’s later updates. [Expiry](../../../capture/encoder-vnc/internal/delivery.md#stop-and-expiry)
closes the viewer only if that write is still current and unfinished. The selector still owns
any claim. Wait for [terminal cleanup](#terminal-cleanup) to establish transport release.

## Client history and statistics

Count accepted socket bytes once per write after ServerInit, including partial writes and TLS
overhead. Publish the last encoding only after a complete pixel update, including standby.
DesktopSize leaves it unchanged. In `ViewerCounter.sample`, read the encoding before the byte count
so the count includes that update.

On disconnect, transfer the final byte count to retired totals exactly once. Publish active
counters, retired totals and disconnected rows together in `trafficSources`. Sample one such
snapshot without touching channels or buffers. Adding the disconnected rows’ bytes again would
double count them. Keep at most 128 disconnected rows for up to five seconds. The totals survive
row expiry and access changes.

Send [disconnect warnings](controller.md#viewer-disconnect-warnings) only for admitted viewers
outside shutdown. Unsupported pixel format takes precedence over a write stall. Keep the callback
brief on the selector. The [controller](controller.md#status-and-statistics) owns rates and history.

## Terminal cleanup

`requestStop()` closes admission and wakes the selector. Disconnect remaining connections, close
listeners and the selector, clear queues and publish empty membership with retired totals intact.
The final snapshot can expose an operational failure in `fatalCause` before either worker pool exits.

Continue releasing resources after an error. Report the first release failure and retain it for
`stop()` even if other viewers can still connect. Shut down both pools and wait for termination
before completing the shared result. Cancelling a waiter leaves cleanup running. The
[controller](controller.md#close-an-instance) owns encoder closure and checks capture and server
cleanup separately.

## Verify a change

Use the [local tests](testing.md#run-local-tests) and [timing guidance](testing.md#control-clocks-and-callbacks).
Run TLS device tests only in the [standalone VNC library test APK](testing.md#keystore-safeguards-for-identity-and-tls-tests).
Never run the identity fixture against a user’s installed app or remove an existing key to pass its guards.
When changing provider cleanup, check the API 28 and 29 close paths as well as later versions.

| Check | Expected result |
| --- | --- |
| [Change access or retire a listener](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) | Replacing an endpoint at the same IP drops pending and admitted sockets. A password change clears viewer history and preserves total bytes. |
| [Race failed logins](../src/test/kotlin/io/screenstream/vnc/access/LoginLimiterTest.kt) and [continue a pending handshake](../src/test/kotlin/io/screenstream/vnc/server/RfbHandshakeTest.kt) | A block prevents a previously eligible attempt from completing authentication. |
| [Compare credential bytes](../src/test/kotlin/io/screenstream/vnc/access/RfbAuthenticationTest.kt) | A fresh challenge rejects a replay. Both Plain fields must match exactly. |
| [Fragment messages](../src/test/kotlin/io/screenstream/vnc/server/RfbClientMessageReaderTest.kt) and [pipeline requests](../src/test/kotlin/io/screenstream/vnc/server/RfbConnectionTest.kt) | Clipboard bytes stay hidden from the parser. Buffered requests progress across turns. A malformed message disconnects only its sender. |
| [Interrupt a write](../src/test/kotlin/io/screenstream/vnc/server/RfbConnectionWriteTest.kt) | Partial progress preserves the tail. A final probe can renew the timer. A thrown `beginWrite()` leaves exactly one failed claim on retirement. |
| [Simulate TLS transitions](../src/test/kotlin/io/screenstream/vnc/server/TlsTransportTest.kt) | Buffered plaintext drains without another read. A failed wrap leaves no partial ciphertext to send. |
| [Check device close ordering](../src/androidTest/kotlin/io/screenstream/vnc/server/TlsTransportDeviceTest.kt) and [TLS login failures](../src/androidTest/kotlin/io/screenstream/vnc/server/VncServerTlsDeviceTest.kt) | A rejection arrives before TLS closure. Reloading the same certificate can preserve viewers. Replacing it disconnects them. |
| [Expire a pending write and cancel a shutdown waiter](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) | Expiry leaves the claim with its writer. Worker cleanup continues and a later waiter receives the shared result. |
| [Fail viewer release](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) | Another viewer can connect. The first release failure still makes server shutdown fail. |

In the [packaged app](testing.md#check-the-packaged-app), connect before capture, request a full
update after rotation and check standby across Stop and Start. Keep requesting updates after a
[resize](../docs/server.md#handle-a-size-change). A viewer that advertises DesktopSize should
remain connected on a stable endpoint with unchanged access.
