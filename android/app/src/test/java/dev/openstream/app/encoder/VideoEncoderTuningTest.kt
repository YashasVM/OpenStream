package dev.openstream.app.encoder

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoEncoderTuningTest {
    private val allAvcLevels = listOf(
        CodecProfileLevel.AVCLevel3,
        CodecProfileLevel.AVCLevel31,
        CodecProfileLevel.AVCLevel32,
        CodecProfileLevel.AVCLevel4,
        CodecProfileLevel.AVCLevel41,
        CodecProfileLevel.AVCLevel42,
        CodecProfileLevel.AVCLevel5,
        CodecProfileLevel.AVCLevel51,
        CodecProfileLevel.AVCLevel52,
        CodecProfileLevel.AVCLevel6,
        CodecProfileLevel.AVCLevel61,
        CodecProfileLevel.AVCLevel62,
    )

    private val allHevcLevels = listOf(
        CodecProfileLevel.HEVCMainTierLevel3,
        CodecProfileLevel.HEVCMainTierLevel31,
        CodecProfileLevel.HEVCMainTierLevel4,
        CodecProfileLevel.HEVCHighTierLevel4,
        CodecProfileLevel.HEVCMainTierLevel41,
        CodecProfileLevel.HEVCHighTierLevel41,
        CodecProfileLevel.HEVCMainTierLevel5,
        CodecProfileLevel.HEVCHighTierLevel5,
        CodecProfileLevel.HEVCMainTierLevel51,
        CodecProfileLevel.HEVCHighTierLevel51,
        CodecProfileLevel.HEVCMainTierLevel62,
        CodecProfileLevel.HEVCHighTierLevel62,
    )

    @Test
    fun avcPicksLowestSufficientLevelInsteadOfMaxDeviceLevel() {
        assertEquals(
            CodecProfileLevel.AVCLevel4,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080, 30, 12_000_000, allAvcLevels,
            ),
        )
        assertEquals(
            CodecProfileLevel.AVCLevel42,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080, 60, 25_000_000, allAvcLevels,
            ),
        )
        assertEquals(
            CodecProfileLevel.AVCLevel31,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720, 30, 5_000_000, allAvcLevels,
            ),
        )
        assertEquals(
            CodecProfileLevel.AVCLevel51,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 3840, 2160, 30, 35_000_000, allAvcLevels,
            ),
        )
    }

    @Test
    fun hevcPrefersMainTierOverHighTierAndAvoidsOverAdvertisingLevel62() {
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel3,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 848, 480, 24, 1_000_000, allHevcLevels,
            ),
        )
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel31,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 1280, 720, 30, 2_500_000, allHevcLevels,
            ),
        )
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel4,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080, 30, 12_000_000, allHevcLevels,
            ),
        )
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel41,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080, 30, 20_000_000, allHevcLevels,
            ),
        )
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel51,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160, 30, 40_000_000, allHevcLevels,
            ),
        )
    }

    @Test
    fun levelUsesHighestReachableBitrateNotReducedStartingBitrate() {
        // Example: 1080p30 HEVC configured for 20 Mbps ceiling starting at 6 Mbps under
        // thermal/ABR cap must still pick Level 4.1 (20 Mbps) instead of Level 4.0 (12 Mbps).
        val ceilingBitrate = maxOf(20_000_000, 6_000_000)
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel41,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080, 30, ceilingBitrate, allHevcLevels,
            ),
        )
        // Example: 1080p30 AVC configured for 25 Mbps ceiling starting at 8 Mbps must pick
        // Level 4.1 (50 Mbps) instead of Level 4.0 (20 Mbps).
        assertEquals(
            CodecProfileLevel.AVCLevel41,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080, 30, maxOf(25_000_000, 8_000_000), allAvcLevels,
            ),
        )
    }

    @Test
    fun fallsBackToHighestSupportedLevelWhenTargetExceedsTableOrReturnsNullIfEmpty() {
        assertEquals(
            CodecProfileLevel.AVCLevel4,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 3840, 2160, 60, 40_000_000,
                listOf(CodecProfileLevel.AVCLevel31, CodecProfileLevel.AVCLevel4),
            ),
        )
        assertNull(
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080, 30, 12_000_000, emptyList(),
            ),
        )
    }

    @Test
    fun tuningTiersPreserveLowLatencyAndColorBeforeCoreFallback() {
        assertEquals(
            listOf(
                EncoderTuningTier.FULL,
                EncoderTuningTier.STANDARD,
                EncoderTuningTier.LOW_LATENCY_AND_COLOR,
                EncoderTuningTier.CORE,
            ),
            encoderTuningTiers(hasAdvancedHints = true, hasProfileOrLevel = true),
        )
        assertEquals(
            listOf(
                EncoderTuningTier.STANDARD,
                EncoderTuningTier.LOW_LATENCY_AND_COLOR,
                EncoderTuningTier.CORE,
            ),
            encoderTuningTiers(hasAdvancedHints = false, hasProfileOrLevel = true),
        )
        assertEquals(
            listOf(
                EncoderTuningTier.LOW_LATENCY_AND_COLOR,
                EncoderTuningTier.CORE,
            ),
            encoderTuningTiers(hasAdvancedHints = false, hasProfileOrLevel = false),
        )
    }
}
