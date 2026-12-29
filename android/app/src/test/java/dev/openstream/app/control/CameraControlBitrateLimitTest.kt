package dev.openstream.app.control

import dev.openstream.app.camera.CameraLens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraControlBitrateLimitTest {
    private val peer = "192.168.1.10"
    private var owner: String? = null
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
    )

    private fun limit(value: String, address: String = peer) =
        server.handleBitrateLimit("""{"limitKbps":$value}""", address).first

    @Test
    fun onlyTheConnectedComputerCanLimitTheBitrate() {
        assertEquals(401, limit("4000"))
        val body = """{"sourceInstanceId":"obs-1","reservationToken":"tok-1234567890abcdef"}"""
        assertEquals(200, server.handleReserveRequest(body, peer, "192.168.1.20").first)
        assertEquals(401, limit("4000", "192.168.1.11"))
        assertNull(server.bitrateLimitBps)

        assertEquals(200, limit("4000"))
        assertEquals(4_000_000, server.bitrateLimitBps)
        for (invalid in listOf("-1", "true", "\"4000\"", "1.5", "null", "200000")) assertEquals(400, limit(invalid))
        assertEquals(4_000_000, server.bitrateLimitBps)
        assertEquals(200, limit("1"))
        assertEquals(250_000, server.bitrateLimitBps)
        assertEquals(200, limit("0"))
        assertNull(server.bitrateLimitBps)

        assertEquals(200, limit("4000"))
        server.resetTally()
        assertEquals(4_000_000, server.bitrateLimitBps)
        server.clearBitrateLimit()
        assertNull(server.bitrateLimitBps)
    }
}
