package dev.openstream.app

import dev.openstream.app.deck.DeckMain
import dev.openstream.app.discovery.DiscoveredObsDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObsPortTest {
    private fun computer(id: String, busy: Boolean = false) = DiscoveredObsDevice(
        name = id, host = "192.168.1.24", port = 9100, latencyMs = 80, bitrateMbps = 12, instanceId = id,
        sourceInstanceId = id, slotId = id, slotLabel = id, pairingUrl = "", lastSeenMs = 0, busy = busy,
    )

    @Test fun staysClosedAcrossARestartUntilThePersonConnects() {
        var saved = ObsPort.Saved()
        val port = ObsPort(saved) { saved = it }
        val first = port.id
        assertEquals("the goodbye names the period that ended", first, port.close())
        assertNull("closing twice says goodbye once", port.close())

        val restarted = ObsPort(saved) { saved = it }
        assertFalse(restarted.isOpen)
        restarted.savePairing("shin://connect?sourceInstanceId=a")
        assertFalse("a pairing link does not open the port", restarted.isOpen)
        assertEquals("shin://connect?sourceInstanceId=a", ObsPort(saved).pairing)
        assertTrue(restarted.open())
        assertTrue(saved.open)
        assertNotEquals("late messages from before must not count", first, restarted.id)
    }

    @Test fun connectBeforeTheFirstBeaconIsRemembered() {
        val port = ObsPort()
        assertNull("nothing connects by itself", port.wanted(listOf(computer("a")), 10_000))
        port.lookFor(null)
        assertTrue(port.looking)
        assertNull(port.wanted(emptyList(), 0))
        assertNull("the wait starts with the first computer", port.wanted(listOf(computer("a")), 60_000))
        assertEquals("a", port.wanted(listOf(computer("a")), 62_500)?.sourceInstanceId)
        port.found()
        assertNull(port.wanted(listOf(computer("a")), 70_000))
    }

    @Test fun connectPrefersTheLastComputerButTakesTheOnlyOne() {
        val port = ObsPort(ObsPort.Saved(lastComputer = "last"))
        port.lookFor(null)
        assertNull(port.wanted(listOf(computer("other")), 1_000))
        assertEquals("last", port.wanted(listOf(computer("other"), computer("last")), 1_500)?.sourceInstanceId)

        // Another PC, or the source was added again and has a new id.
        assertNull(port.wanted(listOf(computer("other")), 3_499))
        assertEquals("other", port.wanted(listOf(computer("other")), 3_500)?.sourceInstanceId)
        // Another phone has the last one.
        assertEquals("other", port.wanted(listOf(computer("last", busy = true), computer("other")), 3_500)?.sourceInstanceId)
        assertNull("several are for the person to choose", port.wanted(listOf(computer("other"), computer("third")), 9_000))
        assertNull(port.wanted(listOf(computer("last", busy = true)), 9_000))
    }

    @Test fun connectWaitsForTheChosenComputerUntilAnotherIsChosen() {
        val port = ObsPort(ObsPort.Saved(lastComputer = "last"))
        port.lookFor("chosen")
        assertNull(port.wanted(listOf(computer("last")), 60_000))
        assertNull(port.wanted(listOf(computer("last"), computer("chosen", busy = true)), 60_000))
        assertEquals("chosen", port.wanted(listOf(computer("last"), computer("chosen")), 60_000)?.sourceInstanceId)

        port.lookFor("other", chosenBy = 61_000)
        assertNull("the dial is still turning", port.wanted(listOf(computer("other")), 60_999))
        assertEquals("other", port.wanted(listOf(computer("other")), 61_000)?.sourceInstanceId)
        port.close()
        assertFalse("End stream and Cancel forget the tap", port.looking)
    }

    @Test fun aComputerThatMissedTheGoodbyeCanBeUsedAgain() {
        var saved = ObsPort.Saved()
        val port = ObsPort(saved) { saved = it }
        port.connected("a")
        port.close()
        val restarted = ObsPort(saved)
        restarted.open()
        restarted.lookFor(null)
        assertFalse(restarted.canUse(computer("b", busy = true)))
        assertEquals("a", restarted.wanted(listOf(computer("a", busy = true)), 0)?.sourceInstanceId)

        // Once it was free, busy means that another phone has it.
        restarted.seenWhileFree(listOf(computer("a")))
        assertFalse(restarted.canUse(computer("a", busy = true)))
    }

    @Test fun aClosedPortAlwaysOffersConnect() {
        assertEquals(DeckMain.Connect, mainAction(portOpen = false, connected = false, connecting = false, knowsComputer = false))
        assertEquals(DeckMain.Connect, mainAction(portOpen = false, connected = false, connecting = false, knowsComputer = true))
    }

    @Test fun anOpenPortFollowsTheSession() {
        assertEquals(DeckMain.Setup, mainAction(portOpen = true, connected = false, connecting = false, knowsComputer = false))
        assertEquals(DeckMain.Connect, mainAction(portOpen = true, connected = false, connecting = false, knowsComputer = true))
        assertEquals(DeckMain.Cancel, mainAction(portOpen = true, connected = false, connecting = true, knowsComputer = false))
        assertEquals(DeckMain.End, mainAction(portOpen = true, connected = true, connecting = false, knowsComputer = true))
    }
}
