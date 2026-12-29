package dev.openstream.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.openstream.app.discovery.NetworkEndpoint
import dev.openstream.app.discovery.UsbNetworkSupport
import java.net.Inet4Address

/**
 * Finds the Android network that reaches a nearby computer.
 *
 * A hotspot often has no internet. Android then keeps mobile data as the default
 * network, and an ordinary socket would send OBS traffic out over mobile data.
 * Sockets for OBS are bound to the network that owns the local address instead.
 * A hotspot hosted by this phone is not a [Network]. Android routes it by itself.
 */
class LocalNetworks(context: Context) {
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)

    data class Link(
        val network: Network?,
        val addresses: List<Pair<String, Short>>,
        val gateways: List<String> = emptyList(),
        val wifi: Boolean = false,
        val cellular: Boolean = false,
        val metered: Boolean = false,
        val isDefault: Boolean = false,
    )

    @Suppress("DEPRECATION")
    fun links(): List<Link> = runCatching {
        val manager = connectivity ?: return emptyList()
        val active = manager.activeNetwork
        manager.allNetworks.mapNotNull { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            // A VPN owns no nearby computers.
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            val properties = manager.getLinkProperties(network) ?: return@mapNotNull null
            Link(
                network = network,
                addresses = properties.linkAddresses.mapNotNull { link ->
                    (link.address as? Inet4Address)?.hostAddress?.let { it to link.prefixLength.toShort() }
                },
                gateways = properties.routes.mapNotNull { it.gateway as? Inet4Address }
                    .filterNot { it.isAnyLocalAddress }.mapNotNull { it.hostAddress }.distinct(),
                wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                isDefault = network == active,
            )
        }
    }.getOrDefault(emptyList())

    /** Native handle for sockets that use [localAddress], or 0 when Android already routes them correctly. */
    fun handleForLocal(localAddress: String): Long = handle(linkFor(localAddress, links()))

    /** Native handle for sockets that connect to [host], or 0 when Android already routes them correctly. */
    fun handleForHost(host: String): Long = handle(linkReaching(host, links()))

    fun usesWifiForLocal(localAddress: String): Boolean {
        val links = links()
        val link = linkFor(localAddress, links)
        if (link != null) return link.wifi
        return UsbNetworkSupport.collectIpv4Endpoints().any {
            it.hostAddress == localAddress && isHotspot(it, links)
        }
    }

    fun usesWifiForHost(host: String): Boolean {
        val links = links()
        return (linkReaching(host, links) ?: links.firstOrNull { it.isDefault })?.wifi == true
    }

    private fun handle(link: Link?): Long = link?.takeIf(::needsBinding)?.network?.networkHandle ?: 0L

    companion object {
        private val HOTSPOT_INTERFACE = Regex("(?:ap|swlan|softap|wlan)[-_a-z]*[0-9]+")

        /** Gateways that Windows, Linux, older Android and iPhone hotspots always use. */
        private val HOTSPOT_GATEWAY =
            Regex("192\\.168\\.137\\.1|10\\.42\\.[0-9]+\\.1|192\\.168\\.4[39]\\.1|172\\.20\\.10\\.1")

        internal fun linkFor(localAddress: String, links: List<Link>): Link? =
            links.firstOrNull { link -> link.addresses.any { it.first == localAddress } }

        internal fun linkReaching(host: String, links: List<Link>): Link? = links.firstOrNull { link ->
            !link.cellular && link.addresses.any { (address, prefix) ->
                UsbNetworkSupport.isOnSameIpv4Subnet(host, address, prefix)
            }
        }

        internal fun needsBinding(link: Link): Boolean = !link.isDefault && !link.cellular

        /** True when this phone hosts the hotspot, or joined one hosted by a computer or another phone. */
        fun isHotspot(endpoint: NetworkEndpoint, links: List<Link>): Boolean {
            if (endpoint.isUsb) return false
            val link = linkFor(endpoint.hostAddress, links)
                ?: return HOTSPOT_INTERFACE.matches(endpoint.interfaceName.lowercase())
            return link.wifi && (link.metered || link.gateways.any(HOTSPOT_GATEWAY::matches))
        }

        /** Computers to contact directly from [endpoint], for hotspots that drop broadcasts. */
        internal fun directHosts(endpoint: NetworkEndpoint, link: Link?, known: Collection<String>): List<String> =
            (link?.gateways.orEmpty() + known).map(String::trim).distinct().filter {
                it != endpoint.hostAddress &&
                    UsbNetworkSupport.isOnSameIpv4Subnet(it, endpoint.hostAddress, endpoint.prefixLength)
            }
    }
}
