package dev.openstream.app

import dev.openstream.app.deck.DeckMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ObsPortTest {
    @Test fun staysClosedAcrossARestartUntilThePersonConnects() {
        var saved = true
        val port = ObsPort(saved) { saved = it }
        assertTrue(port.close())
        assertFalse("closing twice says goodbye once", port.close())

        val restarted = ObsPort(saved) { saved = it }
        assertFalse(restarted.isOpen)
        assertTrue(restarted.open())
        assertTrue(saved)
    }

    @Test fun aClosedPortAlwaysOffersConnect() {
        assertEquals(DeckMain.Connect, mainAction(portOpen = false, connected = false, connecting = false, hasComputer = false))
        assertEquals(DeckMain.Connect, mainAction(portOpen = false, connected = false, connecting = false, hasComputer = true))
    }

    @Test fun anOpenPortFollowsTheSession() {
        assertEquals(DeckMain.Setup, mainAction(portOpen = true, connected = false, connecting = false, hasComputer = false))
        assertEquals(DeckMain.Connect, mainAction(portOpen = true, connected = false, connecting = false, hasComputer = true))
        assertEquals(DeckMain.Cancel, mainAction(portOpen = true, connected = false, connecting = true, hasComputer = true))
        assertEquals(DeckMain.End, mainAction(portOpen = true, connected = true, connecting = false, hasComputer = true))
    }
}
