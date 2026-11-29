package dev.openstream.app.stream

import dev.openstream.app.encoder.advertisedMimeType
import org.json.JSONObject
import java.security.SecureRandom

/** Missing/legacy capabilities can only reserve SDR profiles up to 1080p. */
object ReceiverCapabilities {
    private val secureRandom = SecureRandom()
    private val supportedKeyLengths = setOf(16, 24, 32)

    fun accepts(json: JSONObject?, config: StreamConfig): Boolean {
        if (!config.requiresUsb) return true
        if (json == null || json.opt("version") != 1) return false
        fun supports(key: String, value: String): Boolean {
            val array = json.optJSONArray(key) ?: return false
            return (0 until array.length()).any { array.opt(it) == value }
        }
        fun limit(key: String, needed: Int): Boolean =
            (json.opt(key) as? Int)?.let { it >= needed } == true
        return supports("codecs", config.codecPreference.advertisedMimeType()) &&
            supports("dynamicRanges", config.dynamicRange) &&
            limit("maxWidth", config.width) && limit("maxHeight", config.height) && limit("maxFps", config.fps)
    }

    fun supportsSrtEncryption(json: JSONObject?): Boolean =
        json?.opt("srtEncryption") == true

    fun preferredSrtKeyLength(json: JSONObject?): Int {
        val array = json?.optJSONArray("srtKeyLengths") ?: return 32
        val lengths = (0 until array.length()).mapNotNull { array.opt(it) as? Int }
            .filter { it in supportedKeyLengths }
        return lengths.maxOrNull() ?: 32
    }

    /** Generates a 256-bit (64 hex char) per-session SRT passphrase (within 10-79 byte SRT limit). */
    fun generateSessionPassphrase(): String {
        val bytes = ByteArray(32)
        secureRandom.nextBytes(bytes)
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                append("%02x".format(byte.toInt() and 0xff))
            }
        }
    }

    fun session(
        config: StreamConfig,
        srtPassphrase: String? = null,
        srtPbkeylen: Int = 32,
    ): JSONObject = JSONObject()
        .put("codec", config.codecPreference.advertisedMimeType())
        .put("width", config.width).put("height", config.height).put("fps", config.fps)
        .put("dynamicRange", config.dynamicRange)
        .apply {
            if (srtPassphrase != null) {
                val keyLen = if (srtPbkeylen in supportedKeyLengths) srtPbkeylen else 32
                put("srtEncryption", true)
                put("srtPassphrase", srtPassphrase)
                put("srtPbkeylen", keyLen)
            }
        }
}
