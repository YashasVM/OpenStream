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
    fun profileCeilingCoversRuntimeBitrateIncreasesWithoutReconfigure() {
        // 1080p30 AVC configured at 12 Mbps can be raised to 25 Mbps at runtime -> Level 4.1 (50 Mbps).
        val avc1080Ceiling = profileLevelBitrateCeiling(CodecPreference.ForceAvc, 1920, 30, 12_000_000)
        assertEquals(25_000_000, avc1080Ceiling)
        assertEquals(
            CodecProfileLevel.AVCLevel41,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080, 30, avc1080Ceiling, allAvcLevels,
            ),
        )

        // 1080p60 AVC starting at 12 Mbps can reach 25 Mbps -> Level 4.2 (50 Mbps).
        val avc1080p60Ceiling = profileLevelBitrateCeiling(CodecPreference.ForceAvc, 1920, 60, 12_000_000)
        assertEquals(25_000_000, avc1080p60Ceiling)
        assertEquals(
            CodecProfileLevel.AVCLevel42,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080, 60, avc1080p60Ceiling, allAvcLevels,
            ),
        )

        // 1080p30 HLG10 starting at 8 Mbps under a thermal cap can reach 20 Mbps -> Main Tier Level 4.1.
        val hlg1080Ceiling = profileLevelBitrateCeiling(CodecPreference.HevcMain10, 1920, 30, 8_000_000)
        assertEquals(20_000_000, hlg1080Ceiling)
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel41,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080, 30, hlg1080Ceiling, allHevcLevels,
            ),
        )

        // 4K30 HLG10 starting at 15 Mbps under a thermal cap can reach 40 Mbps -> Main Tier Level 5.1.
        val hlg4kCeiling = profileLevelBitrateCeiling(CodecPreference.HevcMain10, 3840, 30, 15_000_000)
        assertEquals(40_000_000, hlg4kCeiling)
        assertEquals(
            CodecProfileLevel.HEVCMainTierLevel51,
            selectRecommendedCodecLevel(
                MediaFormat.MIMETYPE_VIDEO_HEVC, 3840, 2160, 30, hlg4kCeiling, allHevcLevels,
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
