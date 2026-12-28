package dev.openstream.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import java.net.Inet4Address

/**
 * Feature #4: Keeps Wi-Fi and Cellular (5G/LTE) networks simultaneously warm
 * via Android ConnectivityManager.requestNetwork() so NativeSender can bind
 * libsrt 1.5.7 SRT_GTYPE_BACKUP multi-path links without Android's 4-10 s OS
 * network-switch delay when walking out of Wi-Fi range.
 */
class MultiPathNetworkMonitor(
    context: Context,
    private val onBackupAddressChanged: (String?) -> Unit = {},
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var started = false
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile var cellularIpv4Address: String? = null
        private set

    @Volatile var cellularNetwork: Network? = null
        private set

    fun start(): Unit = synchronized(lock) {
        if (started) return
        val cm = connectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cellularNetwork = network
                updateAddress(cm.getLinkProperties(network))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                cellularNetwork = network
                updateAddress(linkProperties)
            }

            override fun onLost(network: Network) {
                if (cellularNetwork == network) {
                    cellularNetwork = null
                    updateAddress(null)
                }
            }
        }
        runCatching {
            cm.requestNetwork(request, cb)
            cellularCallback = cb
            started = true
        }.onFailure { err ->
            Log.i(TAG, "Cellular multi-path standby unavailable: ${err.message}")
        }
        Unit
    }

    fun stop() = synchronized(lock) {
        if (!started) return
        started = false
        val cb = cellularCallback
        cellularCallback = null
        cellularNetwork = null
        cellularIpv4Address = null
        if (cb != null) {
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        onBackupAddressChanged(null)
    }

    private fun updateAddress(props: LinkProperties?) {
        val ipv4 = props?.linkAddresses
            ?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
        if (ipv4 != cellularIpv4Address) {
            cellularIpv4Address = ipv4
            onBackupAddressChanged(ipv4)
        }
    }

    companion object {
        private const val TAG = "OpenStreamMultiPath"
    }
}
