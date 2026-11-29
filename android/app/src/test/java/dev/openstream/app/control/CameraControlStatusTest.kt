package dev.openstream.app.control

import dev.openstream.app.camera.CameraLens
import dev.openstream.app.stream.SrtTelemetry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraControlStatusTest {
    @Test
    fun batchMatchRejectsUnauthorizedPeerBeforeTouchingCamera() {
        var currentReservation: String? = "obs-1"
        val server = CameraControlServer(
            cameraProvider = { error("camera should not be accessed for unauthorized peer") },
            lensListProvider = { listOf(CameraLens.Back) },
            currentLensProvider = { CameraLens.Back },
            onSwitchLens = {},
            onToggleTorch = {},
            reservationProvider = { currentReservation },
            onReserve = { _, _, _ -> true },
            onRelease = { true },
            onIdentify = { _, _ -> },
        )

        val (status, body) = server.handleCameraRequest(
            """{"command":"batchMatch","whiteBalanceMode":5,"exposureCompensation":2,"aeLocked":true,"awbLocked":true}""",
            controllerAddress = "192.168.1.99",
        )
        assertEquals(401, status)
        assertFalse(JSONObject(body).getBoolean("ok"))
    }

    @Test
    fun statusTelemetryIncludesValidBatteryAndSrtFieldsAndOmitsInvalidValues() {
        val validJson = JSONObject()
        appendTelemetryToStatus(
            json = validJson,
            batteryTemperatureC = 34.5,
            batteryPercent = 82,
            srtTelemetry = SrtTelemetry(
                sessionGeneration = 1L,
                sentPackets = 1000L,
                lostPackets = 5L,
                retransmittedPackets = 2L,
                rttMs = 18.5,
                sendBufferMs = 12.0,
                queuedBytes = 0L,
                sendBufferPackets = 0,
            ),
        )
        assertEquals(34.5, validJson.getDouble("batteryTemperatureC"), 1e-6)
        assertEquals(82, validJson.getInt("batteryPercent"))
        assertEquals(18.5, validJson.getDouble("srtRttMs"), 1e-6)
        assertEquals(0.5, validJson.getDouble("srtLossPercent"), 1e-6)
        assertEquals(1000L, validJson.getLong("srtSentPackets"))
        assertEquals(5L, validJson.getLong("srtLostPackets"))

        val invalidJson = JSONObject()
        appendTelemetryToStatus(
            json = invalidJson,
            batteryTemperatureC = Double.NaN,
            batteryPercent = 150,
            srtTelemetry = SrtTelemetry(
                sessionGeneration = 2L,
                sentPackets = -1L,
                lostPackets = -1L,
                retransmittedPackets = 0L,
                rttMs = Double.NaN,
                sendBufferMs = 0.0,
                queuedBytes = 0L,
                sendBufferPackets = 0,
            ),
        )
        assertFalse(invalidJson.has("batteryTemperatureC"))
        assertFalse(invalidJson.has("batteryPercent"))
        assertFalse(invalidJson.has("srtRttMs"))
        assertFalse(invalidJson.has("srtLossPercent"))
        assertTrue(invalidJson.length() == 0)
    }
}
