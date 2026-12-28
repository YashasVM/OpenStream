package dev.openstream.app.control

import dev.openstream.app.camera.CameraLens
import org.junit.Assert.assertEquals
import org.junit.Test

class CameraControlTallyTest {
    private val peer = "192.168.1.10"
    private val token = "tok-1234567890abcdef"
    private var owner: String? = null
    private var changes = 0
    private val server = CameraControlServer(
        cameraProvider = { error("No camera needed") },
        lensListProvider = { emptyList() },
        currentLensProvider = { CameraLens.Back },
        onSwitchLens = {},
        onToggleTorch = {},
        reservationProvider = { owner },
        onReserve = { source, _, _ -> owner = source; true },
        onRelease = { owner = null; true },
        onIdentify = { _, _ -> },
        onTallyChanged = { changes++ },
    )

    private fun reserve() {
        val body = """{"sourceInstanceId":"obs-1","reservationToken":"$token"}"""
        assertEquals(200, server.handleReserveRequest(body, peer, "192.168.1.20").first)
    }

    private fun send(state: String, address: String = peer, credential: String = token) =
        server.handleTally("""{"state":$state,"reservationToken":"$credential"}""", address).first

    @Test
    fun onlyCurrentControllerCanChangeTally() {
        assertEquals(401, send("\"program\""))
        reserve()
        assertEquals(401, send("\"program\"", address = "192.168.1.11"))
        assertEquals(401, send("\"program\"", credential = "stale"))
        assertEquals(401, server.handleTally("""{"state":"program"}""", peer).first)
        assertEquals(Tally.OFF, server.tally)
        assertEquals(0, changes)
    }

    @Test
    fun validatesStatesAndClearsOnDisconnect() {
        reserve()
        assertEquals(200, send("\"preview\""))
        assertEquals(Tally.PREVIEW, server.tally)
        assertEquals(200, send("\"program\""))
        for (invalid in listOf("null", "1", "false", "{}", "\"PROGRAM\"", "\"live\"")) {
            assertEquals(400, send(invalid))
        }
        assertEquals(400, server.handleTally("{", peer).first)
        assertEquals(Tally.PROGRAM, server.tally)
        assertEquals(2, changes)
        assertEquals(200, send("\"off\""))
        assertEquals(Tally.OFF, server.tally)
        assertEquals(200, send("\"preview\""))
        server.resetTally()
        assertEquals(Tally.OFF, server.tally)
    }
}
