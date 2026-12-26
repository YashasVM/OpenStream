package dev.openstream.app.audio

import org.junit.Assert.*
import org.junit.Test

class AudioInputTest {
    private val phone = AudioInput(1, 15, "", "Phone")
    private val usb = AudioInput(2, 11, "card=1;device=0", "USB mic")
    private val headset = AudioInput(3, 7, "headset", "Bluetooth")

    @Test fun autoAndDisconnectedInputsLeaveRoutingToAndroid() {
        val devices = listOf(phone, usb, headset)
        assertNull(selectInput(null, devices))
        for (selected in devices) {
            assertEquals(selected, selectInput(selected.key, devices.reversed()))
            assertNull(selectInput(selected.key, devices - selected))
            assertNull(selectInput(selected.key, emptyList()))
        }
    }

    @Test fun reconnectUsesAddressAndTypeInsteadOfTransientPort() {
        val replacement = headset.copy(id = 21)
        val wrongType = headset.copy(type = 11)
        assertEquals(replacement, selectInput(headset.key, listOf(wrongType, replacement)))
        assertNull(selectInput(headset.key, listOf(wrongType)))
    }

    @Test fun ambiguousOrReusedPortDoesNotChooseAnArbitraryMic() {
        assertNull(selectInput(phone.key, listOf(phone.copy(name = "Other"))))
        assertNull(selectInput(usb.key, listOf(usb, usb.copy(id = 22))))
    }

    @Test fun failedResetRetriesUntilAndroidAcceptsDefault() {
        val route = PreferredRoute()
        assertTrue(route.update(usb) { it == usb })
        assertFalse(route.update(null) { assertNull(it); false })
        var resets = 0
        repeat(2) {
            assertTrue(route.update(null) {
                assertNull(it)
                resets++
                true
            })
        }
        assertEquals(1, resets)
    }

    @Test fun failedSelectionAndResetRetryEvenWithoutPreviousPreference() {
        val route = PreferredRoute()
        assertFalse(route.update(usb) { false })
        var retried = false
        assertTrue(route.update(null) {
            assertNull(it)
            retried = true
            true
        })
        assertTrue(retried)
    }
}
