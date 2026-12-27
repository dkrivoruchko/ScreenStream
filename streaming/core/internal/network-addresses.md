# Network address monitor

[Maintainer guide](README.md) · [Local network permission](runtime-permissions.md#permission-meanings) · [Testing](testing.md)

[NetworkAddressMonitor](../src/main/kotlin/io/screenstream/core/networkaddress/NetworkAddressMonitor.kt)
observes named local interfaces and their assigned IP addresses. The merged app manifest must declare
`ACCESS_NETWORK_STATE`. Each monitor starts immediately and continues without collectors.
Modes own their listeners and check local network access separately.

In a suspending caller, `render` below represents the mode’s handling of each snapshot.
Close the monitor when observation ends, even if the collecting coroutine is cancelled.

```kotlin
val filter = NetworkAddressFilter(interfaceTypes = setOf(InterfaceType.Wifi, InterfaceType.Vpn))
val monitor = NetworkAddressMonitor.create(context, filter)
try {
    monitor.state.takeWhile { !it.isClosed }.collect { state ->
        render(state.addresses, state.isDiscovering)
    }
} finally {
    withContext(NonCancellable) { monitor.close() }
}
```

`monitor.updateFilter(newFilter)` immediately filters current and future observations.
`monitor.state.value` returns the latest snapshot. Collectors may skip intermediate snapshots.

1. Addresses are available during initial discovery. `isDiscovering` becomes false on the first accepted
   complete native scan (even an empty one), four seconds after the first incomplete scan, or on closure,
   whichever comes first. Even a superseded incomplete scan starts that deadline. Later read failures
   do not restart discovery.
2. An empty settled list means no matching address is currently known. The list may be incomplete
   or lag behind system changes. Local assignment does not establish reachability.
3. `isClosed` is terminal. Call `close()` even after unexpected closure to receive any failure. Cleanup
   continues independently of a cancelled waiter. A blocking native read can delay completion.

## Address selection

[NetworkAddressFilter](../src/main/kotlin/io/screenstream/core/networkaddress/NetworkAddress.kt)
defaults to private IPv4 on Wi-Fi and Ethernet. Values within one group are alternatives.
Family, interface type and category must all match. An empty group matches nothing.
Native scans read addresses only from interfaces for which `NetworkInterface.isUp` is true.
The monitor excludes unspecified, multicast and IPv6 link-local addresses. It also excludes
CLAT addresses in `192.0.0.0/29` on `v4-*` interfaces.

The same IP can appear on several interfaces. `NetworkAddress` equality includes the
interface name and type. Use `NetworkAddress.ipKey` to group observations by IP alone.
The [key](../src/main/kotlin/io/screenstream/core/networkaddress/IpKey.kt) compares
address bytes and the IPv6 zone. A nonzero scope ID takes precedence over the scoped
interface name. Distinct zones remain separate.

A conclusive native read determines the published form. Otherwise, an unscoped report
preserves a single known zone on the same interface.

## Evidence and timing

[AndroidNetworkAddressMonitor](../src/main/kotlin/io/screenstream/core/networkaddress/impl/AndroidNetworkAddressMonitor.kt)
schedules reads from [AndroidAddressSource](../src/main/kotlin/io/screenstream/core/networkaddress/impl/AndroidAddressSource.kt).
[AddressReconciler](../src/main/kotlin/io/screenstream/core/networkaddress/impl/AddressReconciler.kt) combines scans and reports.

New addresses first appear after an accepted scan. A successful native read removes absent
addresses immediately, even if another interface is unreadable. Only reports naming an interface
can fill gaps. A failed read cannot revive a report contradicted by a conclusive scan. Losing the
last report preserves an address still backed by native evidence.

After an inconclusive read, an address without supporting evidence gets four seconds of grace.
At expiry, the monitor keeps it if it already has a current, matching, uncontradicted report,
even if the next scan is still running. Losing the last such report then removes the address unless
native evidence has returned. Wi-Fi tethering classification gets a separate grace period of up to four seconds.
Discovery and grace periods use elapsed time. The monitor applies expiry on its next run or update,
even during a blocking native read.

Android transport information takes priority over tethering information and name inference.
Hotspots and other tethered interfaces can appear under Other. Tethering callbacks require API 36.

Native scans run at startup and on changes. The normal refresh is due 30 seconds after an accepted
scan finishes. A newer change invalidates an in-flight scan. A transport change immediately updates
classification and filtering and requests a scan. Equivalent callbacks can request a refresh at most
once per second. Registration failures retry independently every 30 seconds.

An accepted incomplete scan starts a four-second window. Schedule the next retry one second after
each incomplete scan finishes only if it falls strictly before the deadline. An accepted complete
scan ends the window. Repeated failures alone cannot restart it. An address newly entering grace
can extend rechecks for its own recovery without extending discovery or another address’s grace.

A withdrawal or a newly contradicted address report schedules one follow-up scan one second later.
These events share one deadline measured from the latest such event. Earlier scans cannot consume
the follow-up. An unchanged contradiction or a transport change alone does not reschedule it.

When a network change, scan or expiry removes the last matching address, the monitor rescans one, two,
three and four seconds after publishing the empty list. A follow-up not yet due moves to the first of
these scans. A blocking read can delay or skip some of them. A new match, a filter update or closure
ends the series. An initially empty list or a filter change does not start it. This helps find an
address that arrives soon after the loss without a callback, such as a hotspot before API 36.
A later silent change can go undetected until the next periodic scan.

## Verify discovery and cleanup

Run `./gradlew :streaming:core:testDebugUnitTest --tests 'io.screenstream.core.networkaddress.*'`
to exercise IP identity, synthetic callbacks, reads, timing and cleanup. In the [cleanup tests](../src/test/kotlin/io/screenstream/core/networkaddress/NetworkAddressMonitorCloseTest.kt),
verify that the terminal state can appear before a blocked read finishes.
Device-specific observation remains a separate check.
