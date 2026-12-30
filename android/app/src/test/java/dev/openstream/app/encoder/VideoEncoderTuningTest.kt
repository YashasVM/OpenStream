package dev.openstream.app.encoder

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoEncoderTuningTest {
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
