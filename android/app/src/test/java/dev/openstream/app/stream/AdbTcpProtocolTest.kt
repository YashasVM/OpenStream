package dev.openstream.app.stream

import dev.openstream.app.control.CameraControlServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the Kotlin reference copy (`AdbTcpProtocol`) of the OSADB1 framing
 * rules and `CameraControlServer`'s loopback token enforcement. The native C++
 * handshake in `openstream_srt.cpp` is not executed by these JVM tests.
 */
class AdbTcpProtocolTest {

    private val validToken = "0123456789abcdef0123456789abcdef"

    @Test
    fun authHandshakeValidatesAndRejectsWrongOrMalformedTokens() {
        assertNull(AdbTcpProtocol.buildAuthHandshake("short"))
        assertNull(AdbTcpProtocol.buildAuthHandshake("a".repeat(AdbTcpProtocol.MAX_TOKEN_BYTES + 1)))

        val handshake = requireNotNull(AdbTcpProtocol.buildAuthHandshake(validToken))
        assertEquals(
            AdbTcpProtocol.HandshakeStatus.OK,
            AdbTcpProtocol.verifyAuthHandshake(handshake, validToken),
        )
        assertEquals(
            AdbTcpProtocol.HandshakeStatus.UNAUTHORIZED,
            AdbTcpProtocol.verifyAuthHandshake(handshake, "fedcba9876543210fedcba9876543210"),
        )
        val badMagic = handshake.copyOf().also { it[0] = 'X'.code.toByte() }
        assertEquals(
            AdbTcpProtocol.HandshakeStatus.MALFORMED,
            AdbTcpProtocol.verifyAuthHandshake(badMagic, validToken),
        )
    }

    @Test
    fun frameParserHandlesOneBytePartialReads() {
        val tsPayload = ByteArray(AdbTcpProtocol.MPEG_TS_PACKET_SIZE * 2) { 0x55 }
        tsPayload[0] = 0x47
        tsPayload[188] = 0x47
        val mediaFrame = requireNotNull(
            AdbTcpProtocol.encodeFrame(AdbTcpProtocol.FRAME_TYPE_MEDIA, 0x01, tsPayload)
        )
        val heartbeat = requireNotNull(
            AdbTcpProtocol.encodeFrame(AdbTcpProtocol.FRAME_TYPE_HEARTBEAT, 0x00, ByteArray(0))
        )
        val stream = mediaFrame + heartbeat

        val parser = AdbTcpProtocol.FrameParser()
        val decoded = mutableListOf<Pair<AdbTcpProtocol.FrameHeader, ByteArray>>()
        for (i in stream.indices) {
            val step = parser.feed(stream, i, 1)
            assertEquals(1, step.consumed)
            if (step.status == AdbTcpProtocol.ParseStatus.FRAME_READY) {
                decoded.add(step.header!! to step.payload!!)
            } else {
                assertEquals(AdbTcpProtocol.ParseStatus.NEED_MORE, step.status)
            }
        }
        assertEquals(2, decoded.size)
        assertEquals(AdbTcpProtocol.FRAME_TYPE_MEDIA, decoded[0].first.type)
        assertArrayEquals(tsPayload, decoded[0].second)
        assertEquals(AdbTcpProtocol.FRAME_TYPE_HEARTBEAT, decoded[1].first.type)
        assertEquals(0, decoded[1].second.size)
    }

    @Test
    fun frameParserRejectsOversizeUnalignedAndMalformedHeaders() {
        // Oversize (> 4 MiB)
        val oversize = byteArrayOf(
            AdbTcpProtocol.FRAME_TYPE_MEDIA, 0, 0, 0,
            0x00, 0x40, 0x00, 0xBC.toByte(),
        )
        assertEquals(
            AdbTcpProtocol.ParseStatus.PROTOCOL_ERROR,
            AdbTcpProtocol.FrameParser().feed(oversize).status,
        )

        // Non-188 aligned media length
        val unaligned = byteArrayOf(AdbTcpProtocol.FRAME_TYPE_MEDIA, 0, 0, 0, 0, 0, 0, 100)
        assertEquals(
            AdbTcpProtocol.ParseStatus.PROTOCOL_ERROR,
            AdbTcpProtocol.FrameParser().feed(unaligned).status,
        )

        // Non-zero reserved byte
        val badReserved = byteArrayOf(AdbTcpProtocol.FRAME_TYPE_HEARTBEAT, 0, 1, 0, 0, 0, 0, 0)
        assertEquals(
            AdbTcpProtocol.ParseStatus.PROTOCOL_ERROR,
            AdbTcpProtocol.FrameParser().feed(badReserved).status,
        )

        // Heartbeat with non-zero length
        val badHeartbeat = byteArrayOf(AdbTcpProtocol.FRAME_TYPE_HEARTBEAT, 0, 0, 0, 0, 0, 0, 4)
        assertEquals(
            AdbTcpProtocol.ParseStatus.PROTOCOL_ERROR,
            AdbTcpProtocol.FrameParser().feed(badHeartbeat).status,
        )
    }

    @Test
    fun loopbackControlRequestsRequireReservationToken() {
        var reservedBy: String? = null
        val server = CameraControlServer(
            cameraProvider = { error("unused") },
            lensListProvider = { emptyList() },
            currentLensProvider = { error("unused") },
            onSwitchLens = {},
            onToggleTorch = {},
            reservationProvider = { reservedBy },
            onReserve = { sourceId, _, _ ->
                reservedBy = sourceId
                true
            },
            onRelease = { sourceId ->
                if (reservedBy == sourceId) {
                    reservedBy = null
                    true
                } else false
            },
            onIdentify = { _, _ -> },
        )

        // Loopback reserve without reservationToken is rejected (400)
        val missingTok = server.handleReserveRequest(
            body = """{"sourceInstanceId":"src-1","transport":"usb_adb"}""",
            controllerAddress = "127.0.0.1",
            localAddress = "127.0.0.1",
        )
        assertEquals(400, missingTok.first)

        // Loopback reserve with valid reservationToken succeeds (200)
        val ok = server.handleReserveRequest(
            body = """{"sourceInstanceId":"src-1","reservationToken":"$validToken","transport":"usb_adb"}""",
            controllerAddress = "127.0.0.1",
            localAddress = "127.0.0.1",
        )
        assertEquals(200, ok.first)

        // Other loopback app without token is unauthorized
        assertFalse(server.isPeerAuthorized("127.0.0.1", null))
        assertFalse(server.isPeerAuthorized("127.0.0.1", "wrong-token-0123456789abcdef0123"))
        // Authorized OBS client presenting matching reservationToken succeeds
        assertTrue(server.isPeerAuthorized("127.0.0.1", validToken))
    }
}
