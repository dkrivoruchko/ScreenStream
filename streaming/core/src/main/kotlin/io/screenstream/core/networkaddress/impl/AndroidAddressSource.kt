package io.screenstream.core.networkaddress.impl

import android.Manifest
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
import androidx.annotation.RequiresPermission
import io.screenstream.core.networkaddress.InterfaceType
import io.screenstream.core.networkaddress.IpKey
import java.net.InetAddress
import java.net.NetworkInterface

internal data class NetworkLink(val interfaceName: String?, val addresses: List<InetAddress>, val interfaceType: InterfaceType?) {
    val addressesByKey = addresses.associateBy(::IpKey)
}

/**
 * After successful enumeration, an absent interface is gone unless its own read failed.
 * After failed enumeration, absence is inconclusive.
 */
internal data class InterfaceScan(
    val addressesByInterface: Map<String, List<InetAddress>>,
    val unreadableInterfaceNames: Set<String> = emptySet(),
    val enumerationSucceeded: Boolean = true,
) {
    val isComplete: Boolean get() = enumerationSucceeded && unreadableInterfaceNames.isEmpty()

    fun isConclusiveFor(name: String): Boolean = (name in addressesByInterface) || (enumerationSucceeded && (name !in unreadableInterfaceNames))
}

internal interface AddressSource {
    fun observeNetworks(onUpdate: (Long, NetworkLink?) -> Unit): () -> Unit
    fun observeTethering(onUpdate: (Map<String, InterfaceType>) -> Unit): () -> Unit
    fun scan(knownInterfaceNames: Set<String>): InterfaceScan
}

internal class AndroidAddressSource(context: Context) : AddressSource {
    private val applicationContext = context.applicationContext

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    override fun observeNetworks(onUpdate: (Long, NetworkLink?) -> Unit): () -> Unit {
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java)
        // These callbacks arrive on the connectivity thread. Never query synchronous getters from them.
        val callback = object : ConnectivityManager.NetworkCallback() {
            private val links = mutableMapOf<Network, NetworkLink>()

            override fun onAvailable(network: Network) {
                links[network] = NetworkLink(null, emptyList(), null)
                onUpdate(network.networkHandle, links.getValue(network))
            }

            override fun onLost(network: Network) {
                links.remove(network)
                onUpdate(network.networkHandle, null)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val previous = links[network] ?: return
                val link = previous.copy(interfaceName = linkProperties.interfaceName, addresses = linkProperties.linkAddresses.map { it.address })
                links[network] = link
                onUpdate(network.networkHandle, link)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val previous = links[network] ?: return
                val type = when {
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> InterfaceType.Vpn
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> InterfaceType.Wifi
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> InterfaceType.Ethernet
                    networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> InterfaceType.Mobile
                    else -> InterfaceType.Other
                }
                val link = previous.copy(interfaceType = type)
                links[network] = link
                onUpdate(network.networkHandle, link)
            }
        }
        val request = NetworkRequest.Builder().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                clearCapabilities()
            } else {
                removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
                removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        }.build()
        manager.registerNetworkCallback(request, callback)
        return { manager.unregisterNetworkCallback(callback) }
    }

    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    override fun observeTethering(onUpdate: (Map<String, InterfaceType>) -> Unit): () -> Unit {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return {}
        return observeTetheredInterfaces(onUpdate)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    @RequiresPermission(Manifest.permission.ACCESS_NETWORK_STATE)
    private fun observeTetheredInterfaces(onUpdate: (Map<String, InterfaceType>) -> Unit): () -> Unit {
        val manager = applicationContext.getSystemService(TetheringManager::class.java)
        val callback = object : TetheringManager.TetheringEventCallback {
            override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
                val types = interfaces.associateBy({ it.`interface` }) {
                    if (it.type == TetheringManager.TETHERING_WIFI) InterfaceType.Wifi else InterfaceType.Other
                }
                onUpdate(types)
            }
        }
        manager.registerTetheringEventCallback({ it.run() }, callback)
        return { manager.unregisterTetheringEventCallback(callback) }
    }

    override fun scan(knownInterfaceNames: Set<String>): InterfaceScan {
        val addressesByInterface = mutableMapOf<String, List<InetAddress>>()
        val unreadableInterfaceNames = mutableSetOf<String>()
        fun readInterface(networkInterface: NetworkInterface) {
            val name = networkInterface.name
            try {
                addressesByInterface[name] = if (networkInterface.isUp) networkInterface.inetAddresses.toList() else emptyList()
                unreadableInterfaceNames.remove(name)
            } catch (_: Exception) {
                unreadableInterfaceNames.add(name)
            }
        }

        val enumerationSucceeded = try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) while (interfaces.hasMoreElements()) readInterface(interfaces.nextElement())
            interfaces != null
        } catch (_: Exception) {
            // Some older releases throw for parentless virtual interfaces.
            false
        }
        val namesToRetry = if (enumerationSucceeded) unreadableInterfaceNames.toSet() else unreadableInterfaceNames + knownInterfaceNames
        for (name in namesToRetry) {
            if (name in addressesByInterface) continue
            try {
                NetworkInterface.getByName(name)?.let(::readInterface)
            } catch (_: NullPointerException) {
                // getByName can fail in the same enumeration for every name.
                break
            } catch (_: Exception) {
                unreadableInterfaceNames.add(name)
            }
        }
        return InterfaceScan(addressesByInterface, unreadableInterfaceNames, enumerationSucceeded)
    }
}
