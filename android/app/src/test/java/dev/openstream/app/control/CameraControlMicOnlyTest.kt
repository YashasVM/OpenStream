package dev.openstream.app.control

import dev.openstream.app.camera.CameraLens
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraControlMicOnlyTest {

    private fun createServer(
        onSetMicOnly: (Boolean) -> MicOnlySwitchResult,
    ): CameraControlServer {
        var reserved: String? = null
        val server = CameraControlServer(
            cameraProvider = { error("Camera not needed for mic-only test") },
            lensListProvider = { listOf(CameraLens.Back) },
            currentLensProvider = { CameraLens.Back },
            onSwitchLens = {},
            onToggleTorch = {},
            reservationProvider = { reserved },
            onReserve = { sourceId, _, _ ->
                reserved = sourceId
                true
            },
            onRelease = {
                reserved = null
                true
            },
            onIdentify = { _, _ -> },
            micOnlyProvider = { false },
            onSetMicOnly = onSetMicOnly,
        )
        val (reserveStatus, _) = server.handleReserveRequest(
            """{"sourceInstanceId":"obs-1","reservationToken":"tok-1234567890abcdef","slotLabel":"Studio"}""",
            controllerAddress = "192.168.1.10",
            localAddress = "192.168.1.20",
        )
        assertEquals(200, reserveStatus)
        return server
    }

    @Test
    fun micOnlyReturnsAppliedConfirmationOnSuccess() {
        var requested: Boolean? = null
        val server = createServer { enabled ->
            requested = enabled
            MicOnlySwitchResult(applied = true, micOnly = enabled)
        }
        val (status, body) = server.handleMicOnlyRequest(
            """{"enabled":true}""",
            controllerAddress = "192.168.1.10",
        )
        assertEquals(200, status)
        assertEquals(true, requested)
        val json = JSONObject(body)
        assertTrue(json.getBoolean("ok"))
        assertTrue(json.getBoolean("applied"))
        assertTrue(json.getBoolean("micOnly"))
    }

    @Test
    fun micOnlyReturnsConflictAndRequiresForegroundWhenPhoneRejectsSwitch() {
        val server = createServer {
            MicOnlySwitchResult(
                applied = false,
                micOnly = true,
                error = "Reopen OpenStream on phone to restore camera",
                requiresForeground = true,
            )
        }
        val (status, body) = server.handleMicOnlyRequest(
            """{"enabled":false}""",
            controllerAddress = "192.168.1.10",
        )
        assertEquals(409, status)
        val json = JSONObject(body)
        assertFalse(json.getBoolean("ok"))
        assertFalse(json.getBoolean("applied"))
        assertTrue(json.getBoolean("micOnly"))
        assertTrue(json.getBoolean("requiresForeground"))
        assertEquals("Reopen OpenStream on phone to restore camera", json.getString("error"))
    }

    @Test
    fun micOnlyRejectsUnauthorizedPeer() {
        var invoked = false
        val server = createServer {
            invoked = true
            MicOnlySwitchResult(applied = true, micOnly = it)
        }
        val (status, body) = server.handleMicOnlyRequest(
            """{"enabled":true}""",
            controllerAddress = "192.168.1.99",
        )
        assertEquals(401, status)
        assertFalse(invoked)
        assertTrue(JSONObject(body).getBoolean("unauthorized"))
    }
}
