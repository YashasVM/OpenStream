package dev.openstream.app.discovery

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneGoodbyeTest {
    @Test fun goodbyeNamesThePhoneAndOffersNothingToConnectTo() {
        val message = PhoneDiscoveryAdvertiser.closedPayload("phone-1")
        assertTrue(message.startsWith(PhoneDiscoveryAdvertiser.PREFIX + " "))
        val json = JSONObject(message.removePrefix(PhoneDiscoveryAdvertiser.PREFIX))
        assertEquals("phone-1", json.getString("instanceId"))
        assertTrue(json.getBoolean("closed"))
        // Plugins without support for it skip a phone without ports.
        assertFalse(json.has("listenerPort") || json.has("controlPort"))
    }
}
