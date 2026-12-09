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

    @Test
    fun logicalBackCameraPrefersPrimaryZeroOverVendorAuxLogicalIds() {
        val chosen = selectPreferredLogicalBackCameraId(
            listOf("21" to 4, "20" to 3, "0" to 2),
        )
        assertEquals("0", chosen)
    }

    @Test
    fun normalBackCameraPrefersPrimaryZeroWhenCustomRomExposesAuxSensors() {
        val chosen = selectNormalBackCameraId(
            orderedIds = listOf("0", "2", "3", "4"),
            sortedByFocal = listOf("2" to 1.8f, "3" to 2.2f, "4" to 3.5f, "0" to 4.7f),
            hasWideFocalSpread = { s, l -> l / s > 1.5f },
        )
        assertEquals("0", chosen)
    }
}
