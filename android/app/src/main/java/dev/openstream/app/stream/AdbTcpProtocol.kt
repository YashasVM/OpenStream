package dev.openstream.app.stream

import java.security.MessageDigest

/**
 * Kotlin reference implementation of the OSADB1 framed, authenticated loopback
 * TCP protocol constants and framing rules.
 *
 * The live Android sender handshake and framing run in native C++
 * (`android/app/src/main/cpp/openstream_srt.cpp`), while OBS parses frames in
 * `obs-plugin/src/adb-framing.hpp`. JVM unit tests in `AdbTcpProtocolTest`
 * exercise this Kotlin copy and `CameraControlServer`'s loopback token check,
 * not the native C++ handshake in `openstream_srt.cpp`.
 */
object AdbTcpProtocol {
    const val DEFAULT_ADB_MEDIA_PORT = 9102
    const val PROTOCOL_VERSION: Byte = 1
    const val HANDSHAKE_HEADER_BYTES = 10
    const val AUTH_REPLY_BYTES = 4
    const val FRAME_HEADER_BYTES = 8
    const val MIN_TOKEN_BYTES = 32
    const val MAX_TOKEN_BYTES = 256
    const val MAX_FRAME_BYTES = 4 * 1024 * 1024
    const val MPEG_TS_PACKET_SIZE = 188

    const val FRAME_TYPE_MEDIA: Byte = 0x01
    const val FRAME_TYPE_HEARTBEAT: Byte = 0x02

    const val AUTH_STATUS_OK: Byte = 0x00
    const val AUTH_STATUS_UNAUTHORIZED: Byte = 0x01

    private val HANDSHAKE_MAGIC = "OSADB1".toByteArray(Charsets.US_ASCII)

    data class FrameHeader(val type: Byte, val flags: Byte, val length: Int)

    enum class HandshakeStatus {
        OK,
        UNAUTHORIZED,
        MALFORMED,
    }

    fun buildAuthHandshake(token: String): ByteArray? {
        val tokenBytes = token.toByteArray(Charsets.UTF_8)
        if (tokenBytes.size !in MIN_TOKEN_BYTES..MAX_TOKEN_BYTES) return null
        val out = ByteArray(HANDSHAKE_HEADER_BYTES + tokenBytes.size)
        System.arraycopy(HANDSHAKE_MAGIC, 0, out, 0, HANDSHAKE_MAGIC.size)
        out[6] = PROTOCOL_VERSION
        out[7] = 0
        out[8] = ((tokenBytes.size ushr 8) and 0xff).toByte()
        out[9] = (tokenBytes.size and 0xff).toByte()
        System.arraycopy(tokenBytes, 0, out, HANDSHAKE_HEADER_BYTES, tokenBytes.size)
        return out
    }

    fun verifyAuthHandshake(bytes: ByteArray, expectedToken: String): HandshakeStatus {
        if (bytes.size < HANDSHAKE_HEADER_BYTES) return HandshakeStatus.MALFORMED
        for (i in HANDSHAKE_MAGIC.indices) {
            if (bytes[i] != HANDSHAKE_MAGIC[i]) return HandshakeStatus.MALFORMED
        }
        if (bytes[6] != PROTOCOL_VERSION) return HandshakeStatus.MALFORMED
        val tokenLen = ((bytes[8].toInt() and 0xff) shl 8) or (bytes[9].toInt() and 0xff)
        if (tokenLen !in MIN_TOKEN_BYTES..MAX_TOKEN_BYTES) return HandshakeStatus.MALFORMED
        if (bytes.size != HANDSHAKE_HEADER_BYTES + tokenLen) return HandshakeStatus.MALFORMED
        val provided = bytes.copyOfRange(HANDSHAKE_HEADER_BYTES, HANDSHAKE_HEADER_BYTES + tokenLen)
        val expected = expectedToken.toByteArray(Charsets.UTF_8)
        return if (expected.size in MIN_TOKEN_BYTES..MAX_TOKEN_BYTES &&
            MessageDigest.isEqual(provided, expected)
        ) {
            HandshakeStatus.OK
        } else {
            HandshakeStatus.UNAUTHORIZED
        }
    }

    fun buildAuthReply(ok: Boolean): ByteArray = if (ok) {
        byteArrayOf('O'.code.toByte(), 'K'.code.toByte(), PROTOCOL_VERSION, AUTH_STATUS_OK)
    } else {
        byteArrayOf('E'.code.toByte(), 'R'.code.toByte(), PROTOCOL_VERSION, AUTH_STATUS_UNAUTHORIZED)
    }

    fun validateFrameHeader(header: FrameHeader): Boolean = when (header.type) {
        FRAME_TYPE_HEARTBEAT -> header.length == 0
        FRAME_TYPE_MEDIA ->
            header.length in 1..MAX_FRAME_BYTES &&
                (header.length % MPEG_TS_PACKET_SIZE) == 0
        else -> false
    }

    fun encodeFrame(type: Byte, flags: Byte, payload: ByteArray): ByteArray? {
        val header = FrameHeader(type, flags, payload.size)
        if (!validateFrameHeader(header)) return null
        val out = ByteArray(FRAME_HEADER_BYTES + payload.size)
        out[0] = type
        out[1] = flags
        out[2] = 0
        out[3] = 0
        out[4] = ((payload.size ushr 24) and 0xff).toByte()
        out[5] = ((payload.size ushr 16) and 0xff).toByte()
        out[6] = ((payload.size ushr 8) and 0xff).toByte()
        out[7] = (payload.size and 0xff).toByte()
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, FRAME_HEADER_BYTES, payload.size)
        }
        return out
    }

    enum class ParseStatus {
        NEED_MORE,
        FRAME_READY,
        PROTOCOL_ERROR,
    }

    data class ParseStep(
        val status: ParseStatus,
        val consumed: Int,
        val header: FrameHeader? = null,
        val payload: ByteArray? = null,
    )

    class FrameParser {
        private val headerBuf = ByteArray(FRAME_HEADER_BYTES)
        private var headerFilled = 0
        private var inPayload = false
        private var currentHeader: FrameHeader? = null
        private var payloadBuf = ByteArray(0)
        private var payloadFilled = 0

        fun reset() {
            headerFilled = 0
            inPayload = false
            currentHeader = null
            payloadBuf = ByteArray(0)
            payloadFilled = 0
        }

        fun feed(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ParseStep {
            if (length <= 0) return ParseStep(ParseStatus.NEED_MORE, 0)
            var consumed = 0
            while (consumed < length) {
                if (!inPayload) {
                    val need = FRAME_HEADER_BYTES - headerFilled
                    val take = minOf(length - consumed, need)
                    System.arraycopy(data, offset + consumed, headerBuf, headerFilled, take)
                    headerFilled += take
                    consumed += take
                    if (headerFilled < FRAME_HEADER_BYTES) {
                        return ParseStep(ParseStatus.NEED_MORE, consumed)
                    }
                    if (headerBuf[2] != 0.toByte() || headerBuf[3] != 0.toByte()) {
                        reset()
                        return ParseStep(ParseStatus.PROTOCOL_ERROR, consumed)
                    }
                    val frameLen = ((headerBuf[4].toInt() and 0xff) shl 24) or
                        ((headerBuf[5].toInt() and 0xff) shl 16) or
                        ((headerBuf[6].toInt() and 0xff) shl 8) or
                        (headerBuf[7].toInt() and 0xff)
                    val header = FrameHeader(headerBuf[0], headerBuf[1], frameLen)
                    if (frameLen < 0 || !validateFrameHeader(header)) {
                        reset()
                        return ParseStep(ParseStatus.PROTOCOL_ERROR, consumed)
                    }
                    headerFilled = 0
                    if (frameLen == 0) {
                        return ParseStep(ParseStatus.FRAME_READY, consumed, header, ByteArray(0))
                    }
                    currentHeader = header
                    payloadBuf = ByteArray(frameLen)
                    payloadFilled = 0
                    inPayload = true
                }
                val need = payloadBuf.size - payloadFilled
                val take = minOf(length - consumed, need)
                System.arraycopy(data, offset + consumed, payloadBuf, payloadFilled, take)
                payloadFilled += take
                consumed += take
                if (payloadFilled == payloadBuf.size) {
                    val readyHeader = currentHeader
                    val readyPayload = payloadBuf
                    currentHeader = null
                    payloadBuf = ByteArray(0)
                    payloadFilled = 0
                    inPayload = false
                    return ParseStep(ParseStatus.FRAME_READY, consumed, readyHeader, readyPayload)
                }
            }
            return ParseStep(ParseStatus.NEED_MORE, consumed)
        }
    }
}
