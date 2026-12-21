package io.screenstream.core.networkaddress

import android.Manifest
import android.content.Context
import androidx.annotation.RequiresPermission
import io.screenstream.core.networkaddress.impl.AndroidNetworkAddressMonitor
import kotlinx.coroutines.flow.StateFlow

/** Observes local interfaces and their IP addresses. Methods are safe to use from any thread. */
public interface NetworkAddressMonitor {
    /**
     * Current filtered observations. The list may be incomplete or lag behind system changes.
     * An address indicates local assignment, without any guarantee of reachability.
     * Before filtering, the monitor excludes unspecified, multicast and IPv6 link-local addresses,
     * plus 192.0.0.0/29 on `v4-*` interfaces.
     *
     * @property addresses Matching addresses on named interfaces in display order. An IP may occur on several interfaces.
     * @property isDiscovering True until the first accepted complete native scan, four seconds after
     *   the first incomplete scan, or closure, whichever comes first.
     *   Already discovered addresses are available immediately. Once settled, an empty list means
     *   no matching address is currently known.
     * @property isClosed The terminal snapshot has no addresses and discovery has ended.
     *   Call [NetworkAddressMonitor.close] to await cleanup and receive any failure.
     */
    public data class State(
        public val addresses: List<NetworkAddress> = emptyList(),
        public val isDiscovering: Boolean = true,
        public val isClosed: Boolean = false,
    )

    /**
     * The latest snapshot, updated even without collectors. Collectors may skip intermediate snapshots.
     * Stop collecting when [State.isClosed] becomes true.
     */
    public val state: StateFlow<State>

    /** Immediately apply [filter] to current and subsequent observations. Ignored after closure. */
    public fun updateFilter(filter: NetworkAddressFilter)

    /**
     * Publishes the terminal snapshot, then waits for observer cleanup and any blocking native read.
     * Safe to repeat. Cancelling a waiter leaves cleanup running. Unexpected failures propagate.
     */
    public suspend fun close()

    /** Creates independent monitors. */
    public companion object {
        /**
         * Start discovery immediately. The host must declare [Manifest.permission.ACCESS_NETWORK_STATE].
         * @param context Android context. Only the application context is retained.
         * @param filter Initial selection, defaulting to private IPv4 on Wi-Fi and Ethernet.
         * @return A running monitor. Call [close] when observation is no longer needed.
         */
        @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
        public fun create(context: Context, filter: NetworkAddressFilter = NetworkAddressFilter()): NetworkAddressMonitor =
            AndroidNetworkAddressMonitor(context, filter)
    }
}
