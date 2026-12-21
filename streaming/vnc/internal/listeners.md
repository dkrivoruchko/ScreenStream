# VNC listeners

[Maintainer guide](README.md) · [Architecture](../docs/architecture.md) · [Controller](controller.md) · [Settings](settings.md) · [VNC server](rfb.md) · [Testing](testing.md)

[Addresses](#select-addresses) · [Readiness](#check-listener-readiness) · [Binding and retry](#bind-and-retry) · [Countdown](#network-loss-deadline) · [Verification](#verify-a-change)

If an address appears but Start stays disabled, compare the revision requested by
[VncListenerCoordinator](../src/main/kotlin/io/screenstream/vnc/VncListenerCoordinator.kt) with
`appliedRevision` in the [VncServer snapshot](../src/main/kotlin/io/screenstream/vnc/server/VncServer.kt).
Then look for the selected endpoint in `listening` and `failures`. Each listener can fail or
recover without a new revision.

## Select addresses

1. Check [Core’s filtered addresses](../../core/internal/network-addresses.md#address-selection).
   VNC defaults to private IPv4 on Wi-Fi or Ethernet. The family, interface type and category
   must all match. Each [saved group](../src/main/kotlin/io/screenstream/vnc/settings/VncSettingsModels.kt)
   needs at least one choice. A live filter edit calls `updateFilter` on the existing monitor,
   which immediately filters its current addresses. The port stays fixed through capture cleanup.
2. In `onAddresses`, group rows by `ipKey`. IPv6 zones distinguish endpoints even when the viewer
   URLs look identical. Keep the representative interface name if possible. Adding an alias can
   preserve the endpoint. Losing **any** selected name in the group retires the endpoint, even if
   the IP returns immediately. A surviving row can hide a stale socket.
3. Process observed snapshots in order. Collectors can skip intermediate states, so VNC can act
   only on withdrawals it observes. If the latest snapshot is ahead of the queue, recheck that
   every selected name still belongs to that scoped IP. An unexpectedly closed monitor blocks Start
   and Retry and [ends the mode](controller.md#close-an-instance).

### Local network permission

Check the [local network grant](../../core/internal/runtime-permissions.md#permission-meanings) for
the whole group. Loopback and mobile-only groups are exempt. Elsewhere, any selected Wi-Fi,
Ethernet, VPN or Other interface requires the grant. Without it, a mobile address loses eligibility
as soon as the latest snapshot shows a Wi-Fi alias, even before the controller processes that change.

The [controller](../src/main/kotlin/io/screenstream/vnc/VncStreamingModuleController.kt) refreshes
the cached grant on monitor creation and each heartbeat. The coordinator uses it for configuration
and rows. Start, Retry and the loss check read the live grant. A stale row cannot authorize a retry.

## Check listener readiness

| Check | Required state |
| --- | --- |
| Request a bind | The endpoint is current and permitted. The active profile has a password. X509Plain also has an identity object. |
| Confirm the configuration | The selector reports the requested revision. It can acknowledge a configuration even when every bind fails. |
| Count a usable listener | The server has no fatal failure. The same selected endpoint is permitted, listening and still current under the live grant. X509Plain requires an available key. |
| Enable Start | Require the applied revision, one usable listener and the [controller’s admission checks](controller.md#admit-a-command). Other binds and discovery may still be pending. |
| Keep an attempt running | An unchanged usable listener still counts while a name or size revision is pending. Viewer count is irrelevant. |

For X509Plain, a listener can stay open after the key handle retires. Established viewers can
continue, but new logins are blocked. The configuration records key availability so a change on
the same handle can trigger a revision. Check the live handle again for usability. Even with a
listening row, a pending save or key check can disable Start.
[Start verifies the signing key](controller.md#from-start-through-cleanup)
before consent. [RFB admission](rfb.md#listeners-and-admission) checks each new connection separately.

### Address rows

In `addressRows`, a missing required grant or excluded endpoint takes precedence over a pending revision.
After acknowledgement, check listener failure, then TLS availability, then the listening set.
An eligible row stays pending between automatic bind attempts. Explain blocked access in the
credentials section.

[StreamAddressesContent](../src/main/kotlin/io/screenstream/vnc/ui/main/StreamAddresses.kt) enables
opening a viewer only for a listening row. A live grant can hide the permission prompt before bind
acknowledgement. Show pending in that gap. Key the row by endpoint ID, interface name and URL.
Key Retry separately by failure ID so a new failure replaces the button without closing an unchanged
link’s menu or QR code.

[`Selection.toUiAddress`](../src/main/kotlin/io/screenstream/vnc/VncListenerCoordinator.kt)
strips the server’s IPv6 zone before `UiController.Address` builds
[viewer URLs](../src/main/kotlin/io/screenstream/vnc/ui/UiController.kt).
In copied, shared and QR-encoded addresses, keep the brackets around IPv6 hosts and omit credentials.

## Bind and retry

The selector owns each listener channel. A new listener gets three bind attempts, including the first.
After failure, schedule the next available attempt 250 ms later using elapsed realtime. A successful
bind consumes an attempt too. Unrelated revisions and successful accepts do not refill the budget.

Tolerate one accept I/O error while the channel remains open. A successful accept or rebind restores
that tolerance. If the listener fails, close its channel and disconnect its pending and admitted
connections. Other endpoints continue independently. A setup failure on one accepted socket closes
that socket alone. If the listener fails with no attempts left, publish a failure with a new ID
and the reason.

### Manual Retry

1. In `retryListener`, require a healthy server with the requested revision applied. Match the entire
   failed row, including the endpoint ID, port, failure ID and reason. Recheck the monitor and permission.
2. On the selector, reject the retry if shutdown has begun, the listener is gone, the revision
   differs or the failure has changed.
   Only the first matching tap resets the budget and attempts a bind. The acceptance callback can
   run even when that bind fails. Read the next snapshot for the outcome.
3. On `ListenerRetried`, request a [key check](tls-identity.md#retry-without-blocking-shutdown) only
   if the accepted revision is still both requested and applied. Retry never starts capture.

### Replacement and shutdown

Apply changed configurations in order even when observers skip published revisions. A port change
retires every listener. Removing an endpoint retires its listener even if the next configuration
restores the same IP. Disconnect affected clients before closing the retired listener channels.
Call `selectNow()` before rebinding so cancelled selection keys release the old sockets.
Check both selector queues again because immediate selection can consume a wakeup.

Capture Stop leaves the server open. [Mode shutdown](controller.md#close-an-instance) sets the
server’s stopping flag and wakes the selector. On exit, the selector disconnects connections, closes
listener channels and closes the selector. An empty final snapshot can precede worker termination.
Wait for [transport cleanup](rfb.md#terminal-cleanup) before treating the server as released.

## Network-loss deadline

Once discovery settles, start the timer if an active attempt has no usable listener, even during consent.
A pending bind, a failed bind or a connected viewer with an unavailable TLS key cannot sustain
capture. Requiring full revision acknowledgement here could stop a healthy stream during a live edit.

- Tie the loss time to the attempt. A new attempt or a filter change resets it. Editing the
  [timeout](../docs/settings.md#automation) keeps the original loss time. Use elapsed realtime.
  After 12 seconds asleep, shortening the timeout to 20 seconds leaves eight seconds.
- Check overdue loss before taking another queued command. At expiry, read the server snapshot
  and recheck usability once more before requesting Stop. Clear the countdown on recovery or
  when the attempt accepts Stop.
- Show remaining seconds only with the Stop action. A pending consent request can expire without
  displaying a countdown. Restoring access afterwards does not replay Start.

## Verify a change

Use the [local tests](testing.md#run-local-tests) and [timing guidance](testing.md#control-clocks-and-callbacks).
Wake the selector after advancing its clock and wait for the relevant snapshot.

| Check | Expected result |
| --- | --- |
| [Withdraw an alias or add a Wi-Fi alias to a mobile address](../src/test/kotlin/io/screenstream/vnc/VncListenerCoordinatorTest.kt) | Withdrawal replaces only the shared endpoint. Without permission, the new alias disqualifies that address even before the queued update. |
| [Replace a failure or grant permission](../src/test/kotlin/io/screenstream/vnc/ui/main/StreamAddressesTest.kt) | Retry targets the latest failure. The prompt can disappear while opening the viewer remains disabled. |
| [Occupy the port, then submit the same Retry twice](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) | Three failed binds exhaust the budget. Only one tap for that failure is accepted. |
| [Remove and immediately restore an address](../src/test/kotlin/io/screenstream/vnc/server/VncServerTest.kt) | The listener returns but its old viewer stays disconnected. A new viewer can sign in. |
| [Hold key verification after Retry](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerIdentityTest.kt) | The TLS row can show listening while Start remains disabled. No consent request appears. |
| [Restore a listener at expiry](../src/test/kotlin/io/screenstream/vnc/VncListenerCoordinatorLossTest.kt) | The final read sees recovery and keeps the same attempt running without viewers. |
| [Filter out the last address during consent](../src/test/kotlin/io/screenstream/vnc/VncStreamingModuleControllerGatesTest.kt) | The attempt expires across sleep. Restoring the filter enables a fresh Start. |

In the [VNC library test APK](testing.md#run-device-tests), check
[loopback removal and occupied-port retry](../src/androidTest/kotlin/io/screenstream/vnc/VncListenerCoordinatorDeviceTest.kt).
Retry can restore the RFB banner without changing the revision. Removing loopback closes the client.

For [TLS recovery](../src/androidTest/kotlin/io/screenstream/vnc/server/VncServerTlsDeviceTest.kt),
follow the [Keystore safeguards](testing.md#keystore-safeguards-for-identity-and-tls-tests).
Verify that a retired key handle blocks new logins while an existing viewer can still request updates.

A local bind cannot establish LAN reachability. Check the [packaged app](testing.md#check-the-packaged-app)
from a second device on a trusted network. Restore the previous filter, permissions and network state.
