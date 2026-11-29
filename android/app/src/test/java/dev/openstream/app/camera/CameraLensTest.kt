package dev.openstream.app.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraLensTest {
    @Test
    fun logicalPresetsUseTheMainLensAsOneAndAccountForSensorWidth() {
        val main = 6.3f / 9.792f
        val lenses = listOf(2.2f / 5.6f, main, 7.9f / 4.48f, 18.6f / 5.712f, 18.6f / 5.712f)

        assertEquals(listOf(0.6f, 1f, 3f, 5f), logicalLensZoomRatios(main, lenses, 0.6f..10f))
        assertEquals(listOf(1f, 3f), logicalLensZoomRatios(main, lenses, 1f..4f))
    }

    @Test
    fun missingPhysicalMetadataStillUsesTheZoomRangeForUltrawide() {
        assertEquals(listOf(0.5f, 1f), logicalLensZoomRatios(0f, emptyList(), 0.5f..6f))
    }
}
