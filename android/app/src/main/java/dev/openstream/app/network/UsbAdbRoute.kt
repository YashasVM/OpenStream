package dev.openstream.app.network

import android.content.Context
import android.content.IntentFilter
import android.provider.Settings

/**
 * Verifies that an ADB loopback (`127.0.0.1`) session is backed by a physical
 * USB data cable with the `adb` USB gadget function active.
 *
 * Fails closed for wireless ADB (`adb tcpip` / Android 11+ Wireless Debugging)
 * because those do not set `connected=true`, `configured=true`, and `adb=true`
 * on the protected `android.hardware.usb.action.USB_STATE` sticky broadcast.
 */
class UsbAdbRoute(private val context: Context) {

    fun verify(peerAddress: String, localAddress: String): UsbStreamRoute.Result = try {
        val usb = context.registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
        val connected = usb?.getBooleanExtra("connected", false) == true
        val configured = usb?.getBooleanExtra("configured", false) == true
        val adbFunction = usb?.getBooleanExtra("adb", false) == true
        val adbEnabled = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        }.getOrDefault(false)

        if (adbUsbEvidence(
                usbConnected = connected,
                usbConfigured = configured,
                usbAdbFunction = adbFunction,
                adbEnabled = adbEnabled,
                peerAddress = peerAddress,
                localAddress = localAddress,
            )
        ) {
            UsbStreamRoute.Result(
                route = UsbStreamRoute.Verified(
                    localAddress = LOOPBACK_IPV4,
                    interfaceName = ADB_INTERFACE_LABEL,
                    targetAddress = LOOPBACK_IPV4,
                    transport = UsbStreamRoute.Transport.ADB,
                ),
                reason = "USB ADB route verified over physical USB",
            )
        } else {
            UsbStreamRoute.Result(
                route = null,
                reason = "USB (ADB) requires a physical USB data cable with USB debugging enabled. Wireless ADB is not accepted.",
            )
        }
    } catch (error: Exception) {
        UsbStreamRoute.Result(null, "Cannot verify USB (ADB) route: ${error.message}")
    }

    fun isCurrent(route: UsbStreamRoute.Verified): Boolean {
        if (route.transport != UsbStreamRoute.Transport.ADB) return false
        return UsbStreamRoute.matches(route, verify(route.targetAddress, route.localAddress).route)
    }

    companion object {
        const val LOOPBACK_IPV4 = "127.0.0.1"
        const val ADB_INTERFACE_LABEL = "adb-usb"
        const val TRANSPORT_VALUE = "usb_adb"

        internal fun isLoopbackIpv4(address: String): Boolean = address.trim() == LOOPBACK_IPV4

        internal fun adbUsbEvidence(
            usbConnected: Boolean,
            usbConfigured: Boolean,
            usbAdbFunction: Boolean,
            adbEnabled: Boolean,
            peerAddress: String,
            localAddress: String,
        ): Boolean =
            usbConnected &&
                usbConfigured &&
                usbAdbFunction &&
                adbEnabled &&
                isLoopbackIpv4(peerAddress) &&
                isLoopbackIpv4(localAddress)
    }
}
