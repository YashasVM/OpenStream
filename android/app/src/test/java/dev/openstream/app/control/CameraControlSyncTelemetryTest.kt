package dev.openstream.app.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraControlSyncTelemetryTest {
    @Test
    fun buildSyncTelemetryJsonReportsUsbAndWifiLatencyMetadata() {
        val usb = CameraControlServer.buildSyncTelemetryJson(
            srtLatencyMs = 80,
            rttMs = 2.5,
            sendBufferMs = 4.0,
            fps = 60,
            isUsbTransport = true,
        )
        assertEquals(80, usb.getInt("srtLatencyMs"))
        assertEquals(2.5, usb.getDouble("srtRttMs"), 0.001)
        assertEquals(4.0, usb.getDouble("sendBufferMs"), 0.001)
        assertEquals(1000.0 / 60.0, usb.getDouble("capturePipelineMs"), 0.01)
        assertEquals(60, usb.getInt("fps"))
        assertEquals("usb", usb.getString("transport"))

        val wifi = CameraControlServer.buildSyncTelemetryJson(
            srtLatencyMs = 120,
            rttMs = 28.0,
            sendBufferMs = 15.0,
            fps = 30,
            isUsbTransport = false,
        )
        assertEquals(120, wifi.getInt("srtLatencyMs"))
        assertEquals(28.0, wifi.getDouble("srtRttMs"), 0.001)
        assertEquals(15.0, wifi.getDouble("sendBufferMs"), 0.001)
        assertEquals(1000.0 / 30.0, wifi.getDouble("capturePipelineMs"), 0.01)
        assertEquals("wifi", wifi.getString("transport"))
    }

    @Test
    fun buildSyncTelemetryJsonSanitizesMissingAndOutOfRangeValues() {
        val sanitized = CameraControlServer.buildSyncTelemetryJson(
            srtLatencyMs = -50,
            rttMs = Double.NaN,
            sendBufferMs = -3.0,
            fps = 0,
            isUsbTransport = false,
        )
        assertEquals(0, sanitized.getInt("srtLatencyMs"))
        assertEquals(1, sanitized.getInt("fps"))
        assertFalse(sanitized.has("srtRttMs"))
        assertFalse(sanitized.has("sendBufferMs"))

        val capped = CameraControlServer.buildSyncTelemetryJson(
            srtLatencyMs = 9999,
            rttMs = 5000.0,
            sendBufferMs = 3000.0,
            fps = 30,
            isUsbTransport = true,
        )
        assertEquals(2000, capped.getInt("srtLatencyMs"))
        assertTrue(capped.getDouble("srtRttMs") <= 2000.0)
        assertTrue(capped.getDouble("sendBufferMs") <= 2000.0)
    }
}
