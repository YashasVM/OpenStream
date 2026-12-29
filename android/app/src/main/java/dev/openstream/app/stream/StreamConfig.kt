package dev.openstream.app.stream

import dev.openstream.app.encoder.CodecPreference

data class StreamConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val keyframeIntervalSeconds: Int,
    val latencyMs: Int,
    val codecPreference: CodecPreference,
    val audioSampleRate: Int,
    val audioChannelCount: Int,
    val audioBitrate: Int,
) {
    val hdr: Boolean get() = codecPreference == CodecPreference.HevcMain10
    val requiresUsb: Boolean get() = width >= 3840 || hdr
    val dynamicRange: String get() = if (hdr) "hlg10" else "sdr"

    val bitrateMbps: Int
        get() = maxOf(1, (bitrate + 500_000) / 1_000_000)

    companion object {
        const val MIN_BITRATE_MBPS = 1
        const val MAX_BITRATE_MBPS = 50
        const val MIN_LATENCY_MS = 40
        const val MAX_LATENCY_MS = 1000

        // The sustainable default is 1080p30 AVC. 60 fps and HEVC remain
        // useful device-specific choices, but they should not be forced on a
        // phone before its thermal and hardware limits are known.
        val Default1080p30 = StreamConfig(
            width = 1920,
            height = 1080,
            fps = 30,
            bitrate = 12_000_000,
            keyframeIntervalSeconds = 2,
            latencyMs = ConnectionTarget.DEFAULT_LATENCY_MS,
            codecPreference = CodecPreference.ForceAvc,
            audioSampleRate = 48_000,
            audioChannelCount = 1,
            audioBitrate = 128_000,
        )

        fun forQuality(quality: VideoQuality): StreamConfig = when (quality) {
            // 848x480 is 16-pixel aligned for every hardware HEVC/AVC encoder.
            VideoQuality.UltraLow -> Default1080p30.copy(
                width = 848,
                height = 480,
                fps = 24,
                bitrate = 1_000_000,
                keyframeIntervalSeconds = 2,
                latencyMs = 200,
                codecPreference = CodecPreference.HevcSdr,
                audioBitrate = 48_000,
            )
            // 56 kbps mono AAC-LC fits in a single 188-byte MPEG-TS packet (~170 B),
            // cutting audio wire overhead in half vs 64 kbps (which spills to 2 TS packets).
            VideoQuality.LowBandwidth -> Default1080p30.copy(
                width = 1280,
                height = 720,
                fps = 30,
                bitrate = 2_500_000,
                keyframeIntervalSeconds = 2,
                latencyMs = 120,
                codecPreference = CodecPreference.HevcSdr,
                audioBitrate = 56_000,
            )
            VideoQuality.DataSaver -> Default1080p30.copy(
                width = 1280,
                height = 720,
                bitrate = 5_000_000,
                audioBitrate = 96_000,
            )
            VideoQuality.Balanced -> Default1080p30
            VideoQuality.Usb4k -> Default1080p30.copy(width = 3840, height = 2160, bitrate = 35_000_000, latencyMs = 40, keyframeIntervalSeconds = 1)
            VideoQuality.UsbHdr -> Default1080p30.copy(codecPreference = CodecPreference.HevcMain10, bitrate = 20_000_000, latencyMs = 40, keyframeIntervalSeconds = 1)
            VideoQuality.Usb4kHdr -> Default1080p30.copy(width = 3840, height = 2160, codecPreference = CodecPreference.HevcMain10, bitrate = 40_000_000, latencyMs = 40, keyframeIntervalSeconds = 1)
            VideoQuality.High -> Default1080p30.copy(fps = 60, bitrate = 25_000_000, keyframeIntervalSeconds = 1, audioBitrate = 192_000)
        }
    }
}

enum class VideoQuality {
    UltraLow,
    LowBandwidth,
    DataSaver,
    Balanced,
    High,
    Usb4k,
    UsbHdr,
    Usb4kHdr;

    companion object {
        fun fromPreference(value: String?): VideoQuality = entries.firstOrNull { it.name == value } ?: Balanced
    }
}
