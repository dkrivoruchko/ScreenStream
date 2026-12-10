package io.screenstream.vnc.networkaddress

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections

private const val PERIODIC_SCAN_MS = 30_000L
private val RETRY_DELAYS_MS = longArrayOf(250, 1_000, 3_000)

internal data class NetworkAddressObservation(val addresses: List<NetworkAddress>, val complete: Boolean)

internal fun ConnectivityManager.observeNetworkAddresses(
    context: Context,
    onObserved: (NetworkAddressObservation) -> Unit,
): Flow<NetworkAddressObservation> = flow {
    val changes = Channel<Unit>(Channel.CONFLATED)
    val observation = PlatformObservation(this@observeNetworkAddresses, context) { changes.trySend(Unit) }
    var previousAddresses = emptyList<NetworkAddress>()
    var retryIndex = 0
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            observation.registerObservers()
            val snapshot = observation.snapshot()
            val networks = observation.networks(snapshot)
            val scan = scanInterfaces(networks.knownInterfaces(), snapshot.tetheredInterfaces, previousAddresses)
            if (!observation.isCurrent(snapshot)) {
                // A callback during a scan invalidates its evidence of absence.
                retryIndex = 0
                continue
            }
            previousAddresses = scan.addresses
            val ready = observation.ready && networks.all { it.link != null && it.interfaceType != null }
            emit(NetworkAddressObservation(scan.addresses, complete = ready && scan.complete))
            val refreshDelay = when {
                ready && scan.complete -> {
                    retryIndex = 0
                    PERIODIC_SCAN_MS
                }

                retryIndex < RETRY_DELAYS_MS.size -> RETRY_DELAYS_MS[retryIndex++]
                else -> PERIODIC_SCAN_MS
            }
            if (withTimeoutOrNull(refreshDelay) { changes.receive() } != null) retryIndex = 0
        }
    } finally {
        changes.cancel()
        observation.close()
    }
}.onEach(onObserved).flowOn(Dispatchers.IO).conflate().distinctUntilChanged()

private class PlatformObservation(
    private val connectivity: ConnectivityManager,
    private val context: Context,
    private val onChange: () -> Unit,
) {
    private val gate = Any()
    private val callbackNetworks = mutableMapOf<Network, NetworkMetadata>()
    private var tetheredInterfaces = emptyMap<String, InterfaceType>()
    private var revision = 0L
    private var registered = false
    private var stopTetheringObservation: (() -> Unit)? = null

    val ready: Boolean
        get() = registered && (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA || stopTetheringObservation != null)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = change { callbackNetworks.putIfAbsent(network, NetworkMetadata()) }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = change {
            val previous = callbackNetworks[network] ?: NetworkMetadata()
            callbackNetworks[network] = previous.copy(interfaceType = networkCapabilities.interfaceType())
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = change {
            val previous = callbackNetworks[network] ?: NetworkMetadata()
            callbackNetworks[network] = previous.copy(link = linkProperties.copyLink())
        }

        override fun onLost(network: Network) = change { callbackNetworks.remove(network) }
    }

    fun registerObservers() {
        if (!registered) {
            val request = NetworkRequest.Builder().apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    clearCapabilities()
                } else {
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                }
                addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            }.build()
            registered = runCatching { connectivity.registerNetworkCallback(request, callback) }.isSuccess
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && stopTetheringObservation == null) {
            stopTetheringObservation = runCatching {
                observeTethering(context) { interfaces -> change { tetheredInterfaces = interfaces } }
            }.getOrNull()
        }
    }

    fun snapshot(): Snapshot = synchronized(gate) { Snapshot(revision, callbackNetworks.toMap(), tetheredInterfaces) }

    fun isCurrent(snapshot: Snapshot): Boolean = synchronized(gate) { revision == snapshot.revision }

    fun networks(snapshot: Snapshot): Collection<NetworkMetadata> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && registered) return snapshot.networks.values

        // API 24–25 do not guarantee initial capability and link callbacks after onAvailable.
        // Callback values take precedence over synchronous getters on this worker.
        val networks = snapshot.networks.toMutableMap()

        @Suppress("DEPRECATION")
        val platformNetworks = runCatching { connectivity.allNetworks }.getOrNull().orEmpty()
        for (network in platformNetworks) {
            val callback = networks[network]
            if (callback?.link != null && callback.interfaceType != null) continue
            val capabilities = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
            if (callback == null && capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) != true) continue
            val link = callback?.link ?: runCatching { connectivity.getLinkProperties(network)?.copyLink() }.getOrNull()
            networks[network] = NetworkMetadata(link, callback?.interfaceType ?: capabilities?.interfaceType())
        }
        return networks.values
    }

    fun close() {
        try {
            stopTetheringObservation?.invoke()
        } finally {
            if (registered) connectivity.unregisterNetworkCallback(callback)
        }
    }

    private fun change(update: () -> Unit) {
        synchronized(gate) {
            update()
            revision++
        }
        onChange()
    }

    data class Snapshot(
        val revision: Long,
        val networks: Map<Network, NetworkMetadata>,
        val tetheredInterfaces: Map<String, InterfaceType>,
    )
}

private data class NetworkMetadata(val link: ObservedLink? = null, val interfaceType: InterfaceType? = null)

private data class ObservedLink(val interfaceName: String, val addresses: List<InetAddress>)

private data class ObservedInterface(val frameworkType: InterfaceType?, val addresses: List<InetAddress>)

private fun Collection<NetworkMetadata>.knownInterfaces(): Map<String, ObservedInterface> = filter { it.link != null }
    .groupBy { checkNotNull(it.link).interfaceName }
    .mapValues { (_, networks) ->
        val types = networks.mapNotNull { it.interfaceType }
        val type = if (InterfaceType.Vpn in types) InterfaceType.Vpn else types.firstOrNull { it != InterfaceType.Other }
        ObservedInterface(type, networks.flatMap { checkNotNull(it.link).addresses })
    }

private fun LinkProperties.copyLink(): ObservedLink? =
    interfaceName?.let { name -> ObservedLink(name, linkAddresses.map { it.address }) }

private fun NetworkCapabilities.interfaceType(): InterfaceType = when {
    hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> InterfaceType.Vpn
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> InterfaceType.Wifi
    hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> InterfaceType.Ethernet
    hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> InterfaceType.Mobile
    else -> InterfaceType.Other
}

@RequiresApi(Build.VERSION_CODES.BAKLAVA)
private fun observeTethering(context: Context, onInterfaces: (Map<String, InterfaceType>) -> Unit): (() -> Unit)? {
    val manager = context.getSystemService(TetheringManager::class.java) ?: return null
    val callback = object : TetheringManager.TetheringEventCallback {
        override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
            onInterfaces(interfaces.associate {
                val type = if (it.type == TetheringManager.TETHERING_WIFI) InterfaceType.Wifi else InterfaceType.Other
                it.`interface` to type
            })
        }
    }
    manager.registerTetheringEventCallback({ it.run() }, callback)
    return { manager.unregisterTetheringEventCallback(callback) }
}

private data class ScanResult(val addresses: List<NetworkAddress>, val complete: Boolean)

private fun scanInterfaces(
    knownInterfaces: Map<String, ObservedInterface>,
    tetheredInterfaces: Map<String, InterfaceType>,
    previousAddresses: List<NetworkAddress>,
): ScanResult {
    val addressesByInterface = mutableMapOf<String, List<InetAddress>>()
    val failedInterfaces = mutableSetOf<String>()
    fun readInterface(item: NetworkInterface) {
        try {
            addressesByInterface[item.name] = if (item.isUp) item.inetAddresses.toList() else emptyList()
            failedInterfaces.remove(item.name)
        } catch (_: SocketException) {
            failedInterfaces.add(item.name)
        }
    }

    // Older Android can throw when enumerating a virtual interface without a parent.
    val enumerationComplete = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces?.hasMoreElements() == true) readInterface(interfaces.nextElement())
    }.isSuccess
    val retryNames = if (enumerationComplete) {
        failedInterfaces.toSet()
    } else {
        failedInterfaces + knownInterfaces.keys + tetheredInterfaces.keys + "lo"
    }
    for (name in retryNames) {
        if (name in addressesByInterface) continue
        runCatching { NetworkInterface.getByName(name) }.getOrNull()?.let(::readInterface)
    }

    // Use callback links and previously observed addresses only when native evidence is incomplete.
    val previousByInterface = previousAddresses.groupBy({ it.interfaceName }, { it.ip })
    for (name in knownInterfaces.keys + previousByInterface.keys) {
        if (name !in addressesByInterface && (!enumerationComplete || name in failedInterfaces)) {
            addressesByInterface[name] = knownInterfaces[name]?.addresses.orEmpty() + previousByInterface[name].orEmpty()
        }
    }

    val addresses = addressesByInterface.flatMap { (name, ips) ->
        val frameworkType = knownInterfaces[name]?.frameworkType
        val type = frameworkType ?: tetheredInterfaces[name]?.takeUnless { it == InterfaceType.Other } ?: inferInterfaceType(name)
        ips.filter { it.isSupportedAddress() }.map { ip ->
            NetworkAddress(ip, name, type)
        }
    }.distinctBy { it.interfaceName to it.ipKey }

    val scopedInterfaceIps = addresses.filter { it.ipKey.hasIpv6Scope }.mapTo(HashSet()) { it.interfaceName to it.ipKey.bytes }
    val normalizedAddresses = addresses.filter { it.ipKey.hasIpv6Scope || (it.interfaceName to it.ipKey.bytes) !in scopedInterfaceIps }
    return ScanResult(
        addresses = Collections.unmodifiableList(normalizedAddresses.sortedWith(NetworkAddress.ORDER)),
        complete = enumerationComplete && failedInterfaces.isEmpty(),
    )
}

private fun inferInterfaceType(name: String): InterfaceType = when {
    name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") -> InterfaceType.Vpn

    name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("softap") ||
            name.startsWith("ap_br_") || name.startsWith("p2p") || name.matches(Regex("ap\\d+")) -> InterfaceType.Wifi

    name.startsWith("eth") -> InterfaceType.Ethernet

    name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") -> InterfaceType.Mobile

    else -> InterfaceType.Other
}
