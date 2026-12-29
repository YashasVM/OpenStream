package dev.openstream.app.network

import dev.openstream.app.discovery.NetworkEndpoint
import dev.openstream.app.network.LocalNetworks.Companion.directHosts
import dev.openstream.app.network.LocalNetworks.Companion.isHotspot
import dev.openstream.app.network.LocalNetworks.Companion.linkFor
import dev.openstream.app.network.LocalNetworks.Companion.linkReaching
import dev.openstream.app.network.LocalNetworks.Companion.needsBinding
import dev.openstream.app.network.LocalNetworks.Link
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworksTest {
    private fun endpoint(name: String, address: String, usb: Boolean = false) =
        NetworkEndpoint(name, address, null, 24, usb)
    private fun wifi(address: String, gateway: String, default: Boolean = false, metered: Boolean = false) =
        Link(null, listOf(address to 24), listOf(gateway), wifi = true, metered = metered, isDefault = default)
    private val mobile = Link(null, listOf("10.80.1.4" to 30), cellular = true, metered = true, isDefault = true)

    @Test fun hotspotWithoutInternetIsBoundInsteadOfMobileData() {
        val laptop = wifi("192.168.137.20", "192.168.137.1")
        val links = listOf(mobile, laptop)
        assertEquals(laptop, linkFor("192.168.137.20", links))
        assertEquals(laptop, linkReaching("192.168.137.1", links))
        assertTrue(needsBinding(laptop))
        assertFalse(needsBinding(mobile))
        assertFalse(needsBinding(wifi("192.168.1.5", "192.168.1.1", default = true)))
    }

    @Test fun mobileDataNeverReachesAComputer() {
        assertNull(linkReaching("10.80.1.5", listOf(mobile)))
        assertNull(linkFor("192.168.43.1", listOf(mobile)))
    }

    @Test fun recognisesHotspotsFromEitherSide() {
        // This phone is the hotspot, so Android lists no network for the interface.
        for (name in listOf("ap0", "swlan0", "softap0", "wlan1", "ap_br_wlan2"))
            assertTrue(name, isHotspot(endpoint(name, "192.168.43.1"), listOf(mobile)))
        assertFalse(isHotspot(endpoint("rmnet_data0", "10.80.1.4"), emptyList()))
        assertFalse(isHotspot(endpoint("rndis0", "192.168.42.129", usb = true), emptyList()))
        // This phone joined a Windows, Linux or metered Android hotspot.
        assertTrue(isHotspot(endpoint("wlan0", "192.168.137.20"), listOf(wifi("192.168.137.20", "192.168.137.1"))))
        assertTrue(isHotspot(endpoint("wlan0", "10.42.0.20"), listOf(wifi("10.42.0.20", "10.42.0.1"))))
        assertTrue(isHotspot(endpoint("wlan0", "192.168.80.7"), listOf(wifi("192.168.80.7", "192.168.80.9", metered = true))))
        assertFalse(isHotspot(endpoint("wlan0", "192.168.1.5"), listOf(wifi("192.168.1.5", "192.168.1.1"))))
    }

    @Test fun contactsTheGatewayAndKnownComputersOnTheSameNetworkOnly() {
        val here = endpoint("wlan0", "192.168.137.20")
        assertEquals(
            listOf("192.168.137.1", "192.168.137.8"),
            directHosts(here, wifi("192.168.137.20", "192.168.137.1"),
                listOf("192.168.137.8", " 192.168.137.1 ", "192.168.137.20", "192.168.1.9", "")),
        )
        assertEquals(listOf("192.168.43.77"), directHosts(endpoint("ap0", "192.168.43.1"), null, listOf("192.168.43.77")))
    }
}
