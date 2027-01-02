package dev.openstream.app.network

import android.content.Context
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Fails closed when Android does not expose proof that the selected route is USB. */
class UsbStreamRoute(private val context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    enum class Transport { TETHER, ADB }

    data class Verified(
        val localAddress: String,
        val interfaceName: String,
        val targetAddress: String,
        val transport: Transport = Transport.TETHER,
    )
    data class Result(val route: Verified?, val reason: String)

    /** Run off the UI thread. A cable's charging state and interface names are not transport proof. */
    fun verify(targetHost: String, targetPort: Int, expectedLocalAddress: String? = null): Result = try {
        require(targetPort in 1..65535)
        val targets = InetAddress.getAllByName(targetHost).filterIsInstance<Inet4Address>()
        val requiredLocal = expectedLocalAddress?.trim()?.takeIf { it.isNotEmpty() }
        var verified: Verified? = null
        for (target in targets) {
            for (networkInterface in NetworkInterface.getNetworkInterfaces().asSequence()) {
                val local = networkInterface.inetAddresses.asSequence().filterIsInstance<Inet4Address>()
                    .firstOrNull { candidate ->
                        (requiredLocal == null || candidate.hostAddress == requiredLocal) &&
                        networkInterface.interfaceAddresses.any { address ->
                            candidate != target && address.address == candidate && sameSubnet(candidate.address, target.address, address.networkPrefixLength.toInt())
                        }
                    } ?: continue
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                // Restrict to a directly attached peer. Internet/default routes cannot certify the OBS cable.
                if (networkInterface.interfaceAddresses.none { address ->
                    address.address == local && sameSubnet(local.address, target.address, address.networkPrefixLength.toInt())
                }) continue
                val declaredUsb = Build.VERSION.SDK_INT >= 31 && connectivity.allNetworks.any { network ->
                    val capabilities = connectivity.getNetworkCapabilities(network)
                    capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_USB) == true &&
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN).not() &&
                        connectivity.getLinkProperties(network)?.interfaceName == networkInterface.name
                }
                val devicePath = runCatching {
                    File("/sys/class/net/${networkInterface.name}/device").canonicalPath
                }.getOrDefault("")
                val usbDevice = devicePath.split('/').any { it.matches(Regex("usb[0-9]+")) }
                // Gadget-side tether networks are not ConnectivityManager upstream Networks.
                // Require both protected system broadcasts: active USB networking AND this
                // interface actively tethered. Interface names or charging alone prove nothing.
                val usb = context.registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
                val tether = context.registerReceiver(null, IntentFilter("android.net.conn.TETHER_STATE_CHANGED"))
                val active = tether?.getStringArrayListExtra("tetherArray")
                    ?: tether?.getStringArrayListExtra("activeArray") ?: arrayListOf()
                val gadget = gadgetEvidence(
                    usb?.getBooleanExtra("configured", false) == true,
                    usb?.getBooleanExtra("rndis", false) == true || usb?.getBooleanExtra("ncm", false) == true,
                    networkInterface.name in active,
                    networkInterface.name,
                )
                if (!declaredUsb && !usbDevice && !gadget) continue
                verified = Verified(checkNotNull(local.hostAddress), networkInterface.name, checkNotNull(target.hostAddress))
                break
            }
            if (verified != null) break
        }
        if (verified == null) Result(null,
            "No verified USB route to OBS. Enable USB tethering and use the computer's USB network address; this Android build may hide USB route evidence.")
        else Result(verified, "USB route verified on ${verified.interfaceName}")
    } catch (error: Exception) {
        Result(null, "Cannot verify USB route: ${error.message}")
    }

    /** Recheck before connecting and periodically while live; stop high modes on any mismatch. */
    fun isCurrent(route: Verified, targetPort: Int): Boolean =
        matches(route, verify(route.targetAddress, targetPort).route)

    companion object {
        internal fun matches(expected: Verified, current: Verified?): Boolean = expected == current

        internal fun gadgetEvidence(configured: Boolean, networkingFunction: Boolean, activelyTethered: Boolean, name: String): Boolean =
            configured && networkingFunction && activelyTethered && name.matches(Regex("(?:rndis|usb|ncm)[0-9]+"))

        internal fun sameSubnet(local: ByteArray, peer: ByteArray, prefix: Int): Boolean {
            if (local.size != 4 || peer.size != 4 || prefix !in 1..32) return false
            for (index in local.indices) {
                val bits = (prefix - index * 8).coerceIn(0, 8)
                val mask = (0xff shl (8 - bits)) and 0xff
                if ((local[index].toInt() and mask) != (peer[index].toInt() and mask)) return false
            }
            return true
        }
    }
}
