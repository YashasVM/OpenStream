package dev.openstream.app.stream

import dev.openstream.app.encoder.CodecPreference
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamConfigTest {
    @Test
    fun defaultProfileIsBoundedForSustainablePhoneStreaming() {
        val config = StreamConfig.Default1080p30

        assertEquals(30, config.fps)
        assertEquals(12, config.bitrateMbps)
        assertEquals(CodecPreference.ForceAvc, config.codecPreference)
        assertEquals(1, config.audioChannelCount)
        assertEquals(128_000, config.audioBitrate)
    }

    @Test
    fun bitrateBoundsMatchPairingAndManualTargetValidation() {
        assertEquals(1, StreamConfig.MIN_BITRATE_MBPS)
        assertEquals(50, StreamConfig.MAX_BITRATE_MBPS)
    }

    @Test
    fun lowBandwidthAndUltraLowProfilesUseHevcSdrAndLowAudioBitrate() {
        val low = StreamConfig.forQuality(VideoQuality.LowBandwidth)
        assertEquals(1280, low.width)
        assertEquals(720, low.height)
        assertEquals(2_500_000, low.bitrate)
        assertEquals(CodecPreference.HevcSdr, low.codecPreference)
        assertEquals(56_000, low.audioBitrate)

        val ultra = StreamConfig.forQuality(VideoQuality.UltraLow)
        assertEquals(848, ultra.width)
        assertEquals(480, ultra.height)
        assertEquals(24, ultra.fps)
        assertEquals(1_000_000, ultra.bitrate)
        assertEquals(CodecPreference.HevcSdr, ultra.codecPreference)
        assertEquals(48_000, ultra.audioBitrate)
    }

    @Test
    fun bitrateMbpsIsDerivedFromBitrateBps() {
        assertEquals(12, StreamConfig.Default1080p30.bitrateMbps)
        assertEquals(8, StreamConfig.Default1080p30.copy(bitrate = 8_000_000).bitrateMbps)
        assertEquals(1, StreamConfig.Default1080p30.copy(bitrate = 1_000_000).bitrateMbps)
    }
}
