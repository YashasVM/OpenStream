package dev.openstream.app.control

import dev.openstream.app.camera.CameraLens
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraControlServerBitrateTest {
    private fun createServer(
        onBitrateCap: (Int?) -> CameraControlServer.BitrateCapResult,
        streamHealthProvider: () -> JSONObject? = { null },
    ): CameraControlServer {
        var currentReservation: String? = null
        return CameraControlServer(
            cameraProvider = { error("camera not needed for bitrate test") },
            lensListProvider = { listOf(CameraLens.Back) },
            currentLensProvider = { CameraLens.Back },
            onSwitchLens = {},
            onToggleTorch = {},
            reservationProvider = { currentReservation },
            streamHealthProvider = streamHealthProvider,
            onBitrateCap = onBitrateCap,
            onReserve = { sourceId, _, _ ->
                if (currentReservation == null || currentReservation == sourceId) {
                    currentReservation = sourceId
                    true
                } else {
                    false
                }
            },
            onRelease = { sourceId ->
                if (currentReservation == sourceId) {
                    currentReservation = null
                    true
                } else {
                    false
                }
            },
            onIdentify = { _, _ -> },
        )
    }

    @Test
    fun enforcesAuthValidationAndLiveCapUpdates() {
        var lastCap: Int? = -1
        val server = createServer(
            onBitrateCap = { cap ->
                lastCap = cap
                CameraControlServer.BitrateCapResult(
                    accepted = true,
                    appliedBitrateBps = cap ?: 12_000_000,
                    capBitrateBps = cap,
                    adaptiveEnabled = true,
                )
            },
        )

        // Unauthorized peer is rejected with 401.
        val (unauthStatus, _) = server.handleBitrateRequest("""{"capBps":8000000}""", "192.168.1.50")
        assertEquals(401, unauthStatus)

        // Reserve as authorized OBS controller.
        val (reserveStatus, _) = server.handleReserveRequest(
            """{"sourceInstanceId":"obs-1","reservationToken":"0123456789abcdef0123456789abcdef","slotLabel":"CAM A","bitrateMbps":12}""",
            controllerAddress = "192.168.1.20",
            localAddress = "192.168.1.50",
        )
        assertEquals(200, reserveStatus)

        // Strict validation rejects strings, out-of-range values, and malformed bodies.
        assertEquals(400, server.handleBitrateRequest("""{"capBps":"8000000"}""", "192.168.1.20").first)
        assertEquals(400, server.handleBitrateRequest("""{"capBps":1000}""", "192.168.1.20").first)
        assertEquals(400, server.handleBitrateRequest("""{"clear":false}""", "192.168.1.20").first)
        assertEquals(400, server.handleBitrateRequest("""{}""", "192.168.1.20").first)

        // Valid capBps update succeeds with 200.
        val (capStatus, capBody) = server.handleBitrateRequest("""{"capBps":8000000}""", "192.168.1.20")
        assertEquals(200, capStatus)
        assertEquals(8_000_000, lastCap)
        val capJson = JSONObject(capBody)
        assertTrue(capJson.getBoolean("ok"))
        assertEquals(8_000_000, capJson.getInt("appliedBitrateBps"))
        assertEquals(8_000_000, capJson.getInt("capBitrateBps"))

        // Clear cap succeeds with 200 and passes null.
        val (clearStatus, clearBody) = server.handleBitrateRequest("""{"clear":true}""", "192.168.1.20")
        assertEquals(200, clearStatus)
        assertNull(lastCap)
        assertTrue(JSONObject(clearBody).isNull("capBitrateBps"))
    }

    @Test
    fun returnsConflictWhenAbrOptedOut() {
        val server = createServer(
            onBitrateCap = {
                CameraControlServer.BitrateCapResult(
                    accepted = false,
                    appliedBitrateBps = 12_000_000,
                    capBitrateBps = null,
                    adaptiveEnabled = false,
                    reason = "adaptive bitrate is disabled on this phone",
                )
            },
        )
        server.handleReserveRequest(
            """{"sourceInstanceId":"obs-1","reservationToken":"0123456789abcdef0123456789abcdef","slotLabel":"CAM A","bitrateMbps":12}""",
            controllerAddress = "192.168.1.20",
            localAddress = "192.168.1.50",
        )
        val (status, body) = server.handleBitrateRequest("""{"capBps":8000000}""", "192.168.1.20")
        assertEquals(409, status)
        val json = JSONObject(body)
        assertFalse(json.getBoolean("ok"))
        assertFalse(json.getBoolean("adaptiveEnabled"))
    }
}
