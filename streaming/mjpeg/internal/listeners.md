# MJPEG listeners

[Maintainer guide](README.md) · [Architecture](../docs/architecture.md) · [Controller](controller.md) · [Settings](settings.md) · [HTTP server](http.md) · [Testing](testing.md)

[Addresses](#select-addresses) · [Readiness](#check-listener-readiness) · [Binding and retry](#bind-and-retry) · [Countdown](#network-loss-deadline) · [Verification](#verify-a-change)

A selected address can appear before its socket opens. For a disabled Start, compare the address
group, the current permission and the server state. If Start works but a viewer cannot connect,
check the route from that viewer.

## Select addresses

[Core’s monitor](../../core/internal/network-addresses.md#address-selection) discovers and classifies
addresses. The [saved filter](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsModels.kt)
requires at least one IP family, interface type and address category. Each address must match all
three groups. Use nonempty results immediately. An empty list means Preparing during discovery and
no matching address once discovery settles.

[AddressGroup.groupByIp](../src/main/kotlin/io/screenstream/mjpeg/network/AddressGroup.kt) groups
selected interfaces by `NetworkAddress.ipKey` before checking permission. The key compares address
bytes and the IPv6 zone. A nonzero scope ID takes precedence over the scoped interface name.
Keep the previous representative interface if still present. Otherwise use the first row.
Display one row per group and plan at most one listener for that IP and port.

**An IP bind cannot isolate interfaces sharing that IP.** An excluded interface does not take part
in selection, but traffic on it may still reach the listener, depending on Android and routing.

### Local network permission

Check [local network access](../../core/internal/runtime-permissions.md#permission-meanings) on the
original Service at construction, on heartbeats, Start, Retry and loss expiry. Core requires a grant
when both the device API and target SDK are 37 or higher. Except on loopback, any selected
Wi-Fi, Ethernet, VPN or Other interface subjects the entire group to that check.
A VPN can have a restricted local prefix. Mobile-only groups bypass this check. Android can still
restrict traffic.

A missing grant removes affected listeners but keeps the filter and [address rows](../src/main/kotlin/io/screenstream/mjpeg/ui/AddressServers.kt).
A row awaiting permission has no server UUID. [StreamAddresses](../src/main/kotlin/io/screenstream/mjpeg/ui/main/StreamAddresses.kt)
uses the host’s state for the request or settings label, disables duplicate requests and hides the
button if a fresh check finds a grant. The [host finishes an accepted request](../../core/internal/runtime-permissions.md#request-lifetime-and-outcomes)
even after navigation. A bind denied after admission has a UUID and offers Retry instead.

### Compare processed and current addresses

The [controller](../src/main/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleController.kt) processes
delivered snapshots in order. An interface can disappear before its event reaches the loop.
In `updateServerPlan`, Start and Retry, also read `monitor.state.value`.

1. Find the same scoped IP in both snapshots. Require every processed interface name to remain in
   the latest group. Check permission for both groups. A newly selected local interface can block
   the entire address before the controller processes the change.
2. Send only eligible groups and the effective port to `configureServers`. Replace the whole plan on
   a port change before publishing rows or handling another command. All servers use one port, so
   the controller can match rows by `IpKey` alone.
3. On each permission refresh, reapply the plan if the grant changed **or** the number of servers
   differs from the permitted group count. A newer snapshot can veto a bind and disappear before
   the collector sees it. Replanning lets HTTP try the missing address again.

## Check listener readiness

| Check | Required state |
| --- | --- |
| Can the controller enable Start? | The instance is admitted, capture is idle and [access saves have settled](controller.md#effective-settings-and-saves). HTTP has no fatal error. At least one current, permitted endpoint is Listening on the effective port. |
| Can a queued Start proceed? | Refresh permission and repeat the [admission checks](controller.md#capture-availability-and-command-admission). Other endpoints can still be pending, denied or failed. |
| What prevents the countdown after discovery settles? | One eligible listener remains Listening. Viewer count has no effect. |
| Can a viewer connect? | Verify a fresh request from the intended network. A local Listening state alone cannot establish reachability. |

If the controller allows Start but the button stays disabled, check the
[host’s heartbeat state](controller.md#statistics-and-native-state-projection).

`StateFlow` can skip a temporary owner loss. Android can invalidate a socket while the IP remains
assigned, and CIO can retry accepts without terminating the engine. MJPEG does no reachability
probing. A stale Listening row can suppress both Retry and the countdown. Compare a new connection
with an existing stream, then reopen the mode to recreate listeners.

## Bind and retry

[KtorHttpDelivery](../src/main/kotlin/io/screenstream/mjpeg/http/KtorHttpDelivery.kt) turns the
controller’s plan into listening sockets. [HTTP activation](http.md#activation-and-capture-registration)
can finish before any bind. Plans received before activation remain Pending without socket work.
Terminal stop ignores later plans.

### Three identities

| Identity | Lifetime |
| --- | --- |
| Socket key | One scoped IP and port. Changing address bytes, zone or port changes the key. |
| Server UUID | One `PlannedServer` for that key. Metadata changes, added interfaces and physical retries can preserve it. |
| [HttpListener](../src/main/kotlin/io/screenstream/mjpeg/http/HttpListener.kt) | One physical bind attempt. Match the exact object for request admission. |

### Apply a plan

[HttpDelivery](../src/main/kotlin/io/screenstream/mjpeg/http/HttpDelivery.kt) accepts ports 1–65535
and requires unique socket keys. [Saved ports](../docs/settings.md#connection) start at 1024.
Invalid plans throw before replacing the current plan. The controller treats that as a module failure.

Under the [HTTP control monitor](http.md#locks-and-where-work-runs), replace the plan atomically.

1. Keep a server if its key remains and the group retains every previously selected interface name.
   Update its metadata without disturbing responses or state connections.
2. Losing even a secondary interface, including through filtering, retires the server. Replace it
   if the endpoint remains eligible. Give each new server a fresh UUID, a full attempt budget and
   no retry deadline.
   Viewers on a surviving interface may need to reconnect. Unaffected endpoints keep their clients.
3. [Cut off](http.md#cutoff) retiring listeners. Close their media readers, end Active grace for
   their client rows and collect listeners and call jobs for cancellation.
4. Wake existing socket owners, create any missing owners and publish the new server list.

Outside the monitor, launch new owners **before** requesting listener stops and cancelling jobs.
Accepted work survives caller cancellation. If a cutoff action throws, record a cleanup failure,
request terminal stop and rethrow. `configureServers` waits for neither binding nor cleanup.

### Listener states and retries

`runSocketOwner` serializes attempts for one socket key. Pending covers a wait for activation,
release of the socket or a bind result. In `runBindAttempt`, install the fresh listener as current
before starting CIO so an early request can pass admission. Each engine binds one explicit connector
with address reuse disabled. Publish Listening only if both the planned server and listener still match.

A Failed state carries the reason and attempts spent. The previous listener may still be closing.
Check for cancellation of the owner before mapping the exception. Owner cancellation propagates.
If only the engine was cancelled, classify the exception itself, even if it wraps a bind error.

| Outcome | Reported failure |
| --- | --- |
| `SecurityException` | `PermissionDenied` |
| `BindException` | `AddressUnavailable` |
| Other `IOException`, including a plain `SocketException`, or engine termination on its own | `IoFailure` |
| Other exception, including engine cancellation while the owner remains active | `Unknown` |

Each server has **three attempts**, including the first. A successful bind spends an attempt.
If the engine later ends, the same budget applies. With attempts left, schedule the next bind
250 ms after cleanup finishes, using elapsed realtime. The row can briefly show Failed before
Pending. A failure on the last attempt leaves the server Failed until Retry or replacement.

Manual Retry must pass the controller’s address checks. `retryServer(uuid)` then requires active
delivery and a current Failed server with that UUID. Ignore other requests. Reset the attempt count
to zero, set Pending and wake the owner. Retry preserves the UUID and waits for cleanup and any
applicable retry deadline.

### Replacement and shutdown

On termination, detach the matching listener and cut off its requests under the monitor. Publish
failure only for a server still in the plan. An unexpected non-cancellation failure escaping the
attempt requests [terminal stop](http.md#terminal-cleanup) before cleanup can block.

Outside the monitor, in `NonCancellable`, cancel the collected jobs and always call
`stopAndAwaitCleanup()` on any constructed listener, even when the plan changed during construction.
`CioHttpListener` requests engine cancellation and joins the engine job. In `finally` it calls
Ktor’s public stop with zero grace and zero timeout to dispose of the application and plugins.
A cleanup failure stops delivery and prevents another bind.

Keep the key until cleanup finishes. Wakeups conflate. Reread the latest plan before the next bind.
If B is replaced by C while A retires, skip B. Remove the owner when its key leaves the plan.
Other keys proceed independently. A [replacement module](controller.md#module-shutdown) has its
own workers and can still contend with the old instance for the same port.

## Network-loss deadline

After discovery settles, the first turn without a usable listener starts the attempt’s
[automatic stop delay](../docs/settings.md#automation), even during consent, startup or suspension.
The default is 60 seconds, adjustable from 10 to 1800 seconds. Pending, failed and denied endpoints
cannot keep capture running.

- Recovery cancels the countdown and keeps the attempt. Stop clears the countdown too.
  Failed binds and Retry never extend the deadline.
- A live filter change starts a fresh interval if loss persists. A delay edit keeps the original onset.
- Use elapsed realtime, including deep sleep. At the first check at or after expiry, reread the grant,
  current addresses and listeners before requesting System Stop for that attempt.
  Once Stop is accepted, later recovery requires a fresh Start.

## Verify a change

Use the [local test guide](testing.md#run-local-tests) to select the relevant class in each file.
Control [elapsed time and callbacks](testing.md#control-clocks-and-callbacks) independently.

| Check | Expected result |
| --- | --- |
| [Group addresses by zone and interface](../src/test/kotlin/io/screenstream/mjpeg/network/AddressGroupTest.kt) | Identical IPv6 bytes in different zones stay separate. One selected local owner gates the shared IP. |
| [Change permission before the row refreshes](../src/test/kotlin/io/screenstream/mjpeg/ui/main/StreamAddressesTest.kt) | A fresh grant hides the request button. A denied bind offers Retry for the displayed server. |
| [Withdraw a secondary owner while Retry is queued](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt) | The latest selection blocks Retry before the controller processes the withdrawal. |
| [Retry while a failed listener is closing](../src/test/kotlin/io/screenstream/mjpeg/http/KtorHttpDeliveryTest.kt) | The UUID stays the same. The next bind waits for cleanup and the 250 ms delay. |
| [Replace a listener during cleanup or construction](../src/test/kotlin/io/screenstream/mjpeg/http/KtorHttpDeliveryTest.kt) | Only the latest plan can bind next. A late result cannot replace the current server state. Failed cleanup prevents rebinding. |
| [Stop a CIO listener](../src/test/kotlin/io/screenstream/mjpeg/http/HttpListenerTest.kt) | The parent job can finish and a fresh socket can bind the same port. |
| [Recover at expiry](../src/test/kotlin/io/screenstream/mjpeg/MjpegControllerNetworkTest.kt) | A usable listener can cancel loss before its queued refresh runs. A newly listed address without a listener cannot. |

For the [LAN permission check](testing.md#lan-peer-runner), compare denied and granted requests from
the peer while loopback stays available. The [device test](../src/androidTest/kotlin/io/screenstream/mjpeg/MjpegStreamingModuleControllerTest.kt)
uses the logo. Verify a
[fresh live picture](testing.md#live-picture) separately and [restore the device](testing.md#restore-the-device).
