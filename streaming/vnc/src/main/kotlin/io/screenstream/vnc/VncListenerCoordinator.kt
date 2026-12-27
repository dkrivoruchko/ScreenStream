package io.screenstream.vnc

import android.content.Context
import android.os.SystemClock
import android.util.Size
import io.screenstream.capture.vnc.FramebufferSize
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.IpKey
import io.screenstream.core.networkaddress.NetworkAddress
import io.screenstream.core.networkaddress.NetworkAddressFilter
import io.screenstream.core.networkaddress.NetworkAddressMonitor
import io.screenstream.core.permission.RuntimePermission
import io.screenstream.vnc.access.VncTlsIdentity
import io.screenstream.vnc.server.VncServer
import io.screenstream.vnc.server.VncServer.Endpoint
import io.screenstream.vnc.settings.AccessProfile
import io.screenstream.vnc.settings.ImageSettings
import io.screenstream.vnc.settings.VncSettings
import io.screenstream.vnc.ui.UiController
import io.screenstream.vnc.ui.UiController.ListenerStatus
import kotlin.time.Duration.Companion.seconds

/** One selector endpoint for all selected interface names sharing the same [IpKey]. */
private class Selection(
    val endpoint: Endpoint,
    val representative: NetworkAddress,
    val names: Set<String>,
    val requiresGrant: Boolean,
)

// Mobile networks are exempt from the local network permission.
// Treat every other non-loopback interface as local, including VPN.
private val NetworkAddress.requiresGrant: Boolean
    get() = !ip.isLoopbackAddress && when (interfaceType) {
        InterfaceType.Wifi, InterfaceType.Ethernet, InterfaceType.Vpn, InterfaceType.Other -> true
        InterfaceType.Mobile -> false
    }

/** Controller-loop view of selected addresses, listener acknowledgments and the current attempt’s loss timer. */
internal class VncListenerCoordinator(private val context: Context) {
    private var requestedConfiguration: VncServer.Configuration? = null
    private var requestedRevision = 0L
    private var permissionGranted = false
    private var filter: NetworkAddressFilter? = null
    private var nextEndpointId = 0L
    private var selected = emptyMap<IpKey, Selection>()
    private var observed: NetworkAddressMonitor.State? = null

    private var lossAttempt: VncCaptureAttempt? = null
    private var lossStartedAtMillis = 0L
    private var deadlineMillis: Long? = null

    private var displaySize: Size? = null

    val isDiscovering: Boolean get() = observed?.isDiscovering != false

    fun millisUntilAddressCheck(): Long = deadlineMillis?.let { it - SystemClock.elapsedRealtime() } ?: Long.MAX_VALUE

    fun remainingSeconds(): Int? = deadlineMillis?.let {
        ((it - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(1).toInt()
    }

    fun refreshPermission() {
        permissionGranted = RuntimePermission.LocalNetwork.isGranted(context)
    }

    fun updateDisplay(size: Size?) {
        displaySize = size
    }

    fun isApplied(snapshot: VncServer.Snapshot): Boolean = requestedConfiguration != null && snapshot.appliedRevision == requestedRevision

    // If an observed snapshot drops a selected interface, replace the endpoint even if the IP has returned.
    // Losing a duplicate can invalidate the socket while its representative is unchanged.
    fun onAddresses(state: NetworkAddressMonitor.State) {
        if (observed === state) return
        observed = state
        selected = state.addresses.groupBy { it.ipKey }.mapValues { (ip, rows) ->
            val names = rows.mapTo(mutableSetOf()) { it.interfaceName }
            val previous = selected[ip]
            val representative = rows.firstOrNull { it.interfaceName == previous?.representative?.interfaceName } ?: rows.first()
            val endpoint = previous?.takeIf { names.containsAll(it.names) }?.endpoint
                ?: Endpoint(++nextEndpointId, representative.ip)
            Selection(endpoint, representative, names, rows.any { it.requiresGrant })
        }
    }

    fun reconcile(
        server: VncServer,
        monitor: NetworkAddressMonitor,
        settings: VncSettings.Data,
        identity: VncTlsIdentity?,
        attempt: VncCaptureAttempt?,
    ) {
        val network = settings.network
        if (filter != network.filter) {
            filter = network.filter
            lossAttempt = null
        }
        val latest = monitor.state.value
        val access = settings.access
        val password = access.active.password
        // Keep listeners for established viewers while a retired identity blocks new TLS handshakes.
        val canBind = password != null && (access.profile != AccessProfile.X509Plain || identity != null)
        val permitted = selected.values.mapNotNullTo(linkedSetOf()) { selection ->
            if (canBind && isCurrentAndPermitted(selection, latest, permissionGranted)) selection.endpoint else null
        }
        val next = VncServer.Configuration(
            permitted = permitted,
            port = network.port,
            streamName = settings.name,
            fallbackSize = estimateFallbackSize(settings.image),
            profile = access.profile,
            password = password,
            limitFailedLogins = access.limitFailedLogins,
            blockMinutes = access.blockMinutes,
            identity = identity,
            keyAvailable = identity?.available == true,
        )
        if (next != requestedConfiguration) {
            requestedRevision = server.configure(next)
            requestedConfiguration = next
        }
        updateLossDeadline(attempt, settings, monitor, server)
    }

    /**
     * Loss starts when discovery has settled and no usable listener remains, even during consent.
     * A filter change resets the timer. A timeout edit keeps the original loss time.
     */
    private fun updateLossDeadline(
        attempt: VncCaptureAttempt?,
        settings: VncSettings.Data,
        monitor: NetworkAddressMonitor,
        server: VncServer,
    ) {
        deadlineMillis = null
        if (attempt == null || attempt.stopping || isDiscovering || hasUsableListener(server.snapshot.value, monitor)) {
            lossAttempt = null
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lossAttempt !== attempt) {
            lossAttempt = attempt
            lossStartedAtMillis = now
        }
        val deadline = lossStartedAtMillis + settings.behavior.addressLossTimeoutSeconds.seconds.inWholeMilliseconds
        if (now < deadline) {
            deadlineMillis = deadline
        } else {
            if (!hasUsableListener(server.snapshot.value, monitor)) attempt.requestStop()
            lossAttempt = null
        }
    }

    private fun estimateFallbackSize(settings: ImageSettings): FramebufferSize {
        val size = displaySize ?: context.resources.displayMetrics.let {
            Size(it.widthPixels.coerceAtLeast(1), it.heightPixels.coerceAtLeast(1))
        }
        // ServerInit always needs a size. If the estimate fails, halve the untransformed display dimensions.
        return VncCaptureImage(settings).estimateSize(size.width, size.height)
            ?: FramebufferSize((size.width + 1) / 2, (size.height + 1) / 2)
    }

    /** A queued command can race an address withdrawal, a newly local duplicate or grant revocation. */
    private fun isCurrentAndPermitted(selection: Selection, latest: NetworkAddressMonitor.State, granted: Boolean): Boolean {
        if (latest.isClosed) return false
        if (latest === observed) return granted || !selection.requiresGrant
        val matches = latest.addresses.filter { it.ipKey == selection.representative.ipKey }
        return (granted || matches.none { it.requiresGrant }) &&
                selection.names.all { name -> matches.any { it.interfaceName == name } }
    }

    fun canStart(snapshot: VncServer.Snapshot, monitor: NetworkAddressMonitor): Boolean =
        isApplied(snapshot) && hasUsableListener(snapshot, monitor)

    // During capture the port and access profile are fixed. A pending size or name update must
    // not start the countdown for an unchanged, still-listening endpoint.
    private fun hasUsableListener(snapshot: VncServer.Snapshot, monitor: NetworkAddressMonitor): Boolean {
        val current = requestedConfiguration ?: return false
        if (snapshot.fatalCause != null || snapshot.listening.isEmpty()) return false
        if (current.profile == AccessProfile.X509Plain && current.identity?.available != true) return false
        val latest = monitor.state.value
        val granted = RuntimePermission.LocalNetwork.isGranted(context)
        return selected.values.any {
            it.endpoint in current.permitted && it.endpoint in snapshot.listening && isCurrentAndPermitted(it, latest, granted)
        }
    }

    fun retryListener(server: VncServer, monitor: NetworkAddressMonitor, row: UiController.Address, onAccepted: (Long) -> Unit) {
        val current = requestedConfiguration ?: return
        val snapshot = server.snapshot.value
        if (!isApplied(snapshot) || snapshot.fatalCause != null) return
        val address = selected.values.firstOrNull { it.endpoint.id == row.addressId } ?: return
        val failure = snapshot.failures[address.endpoint] ?: return
        if (address.toUiAddress(current.port, ListenerStatus.Failed(failure)) != row) return
        if (!isCurrentAndPermitted(address, monitor.state.value, RuntimePermission.LocalNetwork.isGranted(context))) return

        val revision = snapshot.appliedRevision
        server.retryListener(address.endpoint, revision, failure) { onAccepted(revision) }
    }

    fun addressRows(snapshot: VncServer.Snapshot): List<UiController.Address> {
        val current = requestedConfiguration ?: return emptyList()
        val applied = isApplied(snapshot)
        return selected.values.map { address ->
            val endpoint = address.endpoint
            val failure = snapshot.failures[endpoint]
            val status = when {
                !permissionGranted && address.requiresGrant -> ListenerStatus.PermissionRequired
                endpoint !in current.permitted -> ListenerStatus.AccessBlocked
                !applied -> ListenerStatus.Pending
                failure != null -> ListenerStatus.Failed(failure)
                current.profile == AccessProfile.X509Plain && current.identity?.available != true -> ListenerStatus.AccessBlocked
                endpoint in snapshot.listening -> ListenerStatus.Listening
                else -> ListenerStatus.Pending
            }
            address.toUiAddress(current.port, status)
        }
    }
}

private fun Selection.toUiAddress(port: Int, status: ListenerStatus): UiController.Address = with(representative) {
    // Omit the server’s local IPv6 zone from the viewer address.
    val host = checkNotNull(ip.hostAddress).substringBefore('%')
    UiController.Address(
        host = host,
        port = port,
        interfaceName = interfaceName,
        status = status,
        addressId = endpoint.id,
        interfaceType = interfaceType,
        family = family,
        category = category,
    )
}
