package dev.openstream.app.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAdbRouteTest {

    @Test
    fun acceptsPhysicalUsbAdbOnLoopback() {
        assertTrue(
            UsbAdbRoute.adbUsbEvidence(
                usbConnected = true,
                usbConfigured = true,
                usbAdbFunction = true,
                adbEnabled = true,
                peerAddress = "127.0.0.1",
                localAddress = "127.0.0.1",
            )
        )
    }

    @Test
    fun rejectsWirelessAdbWhenUsbNotConfiguredOrAdbFunctionInactive() {
        assertFalse(
            UsbAdbRoute.adbUsbEvidence(
                usbConnected = false,
                usbConfigured = false,
                usbAdbFunction = false,
                adbEnabled = true,
                peerAddress = "127.0.0.1",
                localAddress = "127.0.0.1",
            )
        )
        // Charging-only cable or MTP without adb gadget function must fail closed.
        assertFalse(
            UsbAdbRoute.adbUsbEvidence(
                usbConnected = true,
                usbConfigured = true,
                usbAdbFunction = false,
                adbEnabled = true,
                peerAddress = "127.0.0.1",
                localAddress = "127.0.0.1",
            )
        )
        assertFalse(
            UsbAdbRoute.adbUsbEvidence(
                usbConnected = true,
                usbConfigured = false,
                usbAdbFunction = true,
                adbEnabled = true,
                peerAddress = "127.0.0.1",
                localAddress = "127.0.0.1",
            )
        )
    }

    @Test
    fun rejectsWhenUsbDebuggingDisabledOrPeerNotLoopback() {
        assertFalse(
            UsbAdbRoute.adbUsbEvidence(
                usbConnected = true,
                usbConfigured = true,
                usbAdbFunction = true,
                adbEnabled = false,
                peerAddress = "127.0.0.1",
                localAddress = "127.0.0.1",
            )
        )
        assertFalse(
            UsbAdbRoute.adbUsbEvidence(
                usbConnected = true,
                usbConfigured = true,
                usbAdbFunction = true,
                adbEnabled = true,
                peerAddress = "192.168.1.42",
                localAddress = "127.0.0.1",
            )
        )
        assertFalse(
            UsbAdbRoute.adbUsbEvidence(
                usbConnected = true,
                usbConfigured = true,
                usbAdbFunction = true,
                adbEnabled = true,
                peerAddress = "127.0.0.1",
                localAddress = "192.168.1.50",
            )
        )
    }
}
