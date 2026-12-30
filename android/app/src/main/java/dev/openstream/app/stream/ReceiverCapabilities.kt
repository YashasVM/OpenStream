package dev.openstream.app.stream

import dev.openstream.app.encoder.advertisedMimeType
import org.json.JSONObject

/** Missing/legacy capabilities can only reserve SDR profiles up to 1080p. */
object ReceiverCapabilities {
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

    fun supportsCodec(json: JSONObject?, codecMime: String): Boolean {
        if (json == null || json.opt("version") != 1) return codecMime == "video/avc"
        val array = json.optJSONArray("codecs") ?: return codecMime == "video/avc"
        return (0 until array.length()).any { array.opt(it) == codecMime }
    }

    /** Frames per second OBS renders, or null when this receiver does not say. */
    fun canvasFps(json: JSONObject?): Int? =
        (json?.opt("canvasFps") as? Int)?.takeIf { it in 10..240 }

    /** Frames OBS cannot render cost Wi-Fi bandwidth and decoding time and never appear. */
    fun sessionFps(configuredFps: Int, canvasFps: Int?): Int =
        if (canvasFps == null) configuredFps else minOf(configuredFps, canvasFps)

    fun session(config: StreamConfig, resolvedCodecMime: String = config.codecPreference.advertisedMimeType()): JSONObject =
        JSONObject()
            .put("codec", resolvedCodecMime)
            .put("width", config.width).put("height", config.height).put("fps", config.fps)
            .put("dynamicRange", config.dynamicRange)
}
