package dev.openstream.app.discovery

import dev.openstream.app.control.CameraControlServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneGoodbyeTest {
    @Test fun goodbyeNamesThePhoneAndOffersNothingToConnectTo() {
        val proof = CameraControlServer.computeGoodbyeProof("0123456789abcdef0123456789abcdef", "port-1")
        // The plugin computes the same value. phone_stream.py checks it against the real one.
        assertEquals("4f75a482eea8f97bb82e9631ae791ba02a236b17f325f8d228daaed9e85e18b3", proof)
        val message = PhoneDiscoveryAdvertiser.closedPayload("phone-1", PhoneDiscoveryAdvertiser.Goodbye("port-1", proof))
        assertTrue(message.startsWith(PhoneDiscoveryAdvertiser.PREFIX + " "))
        val json = JSONObject(message.removePrefix(PhoneDiscoveryAdvertiser.PREFIX))
        assertEquals("phone-1", json.getString("instanceId"))
        assertEquals("port-1", json.getString("portId"))
        assertEquals(proof, json.getString("proof"))
        assertTrue(json.getBoolean("closed"))
        // Plugins without support for it skip a phone without ports.
        assertFalse(json.has("listenerPort") || json.has("controlPort"))
    }
}
