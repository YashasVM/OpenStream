package dev.openstream.app.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicScaleSurfaceTest {
    @Test
    fun skipsUnchangedPositiveRawSensorTimestampsOnly() {
        assertFalse(isDuplicateSensorTimestamp(rawTimestampNs = 100_000_000L, lastRawTimestampNs = 0L))
        assertTrue(isDuplicateSensorTimestamp(rawTimestampNs = 100_000_000L, lastRawTimestampNs = 100_000_000L))
        assertFalse(isDuplicateSensorTimestamp(rawTimestampNs = 133_333_333L, lastRawTimestampNs = 100_000_000L))
        assertFalse(isDuplicateSensorTimestamp(rawTimestampNs = 0L, lastRawTimestampNs = 0L))
    }

    @Test
    fun native1080pUsesFastSingleTapPath() {
        val params = computeDownscaleFilterParams(
            captureWidth = 1920,
            captureHeight = 1080,
            viewportWidth = 1920,
            viewportHeight = 1080,
            swapsAxes = false,
            texScaleU = 1.0f,
            texScaleV = 1.0f,
            texOffsetU = 0.0f,
            texOffsetV = 0.0f,
        )
        assertFalse(params.useMultiTap)
        assertEquals(0f, params.stepU, 1e-6f)
        assertEquals(0f, params.stepV, 1e-6f)
    }

    @Test
    fun abrDownscaleTo720pAnd480pUsesFourTapPrefilterWithCropBounds() {
        val cropScaleV = 1080f / 1088f
        val p720 = computeDownscaleFilterParams(
            captureWidth = 1920,
            captureHeight = 1080,
            viewportWidth = 1280,
            viewportHeight = 720,
            swapsAxes = false,
            texScaleU = 1.0f,
            texScaleV = cropScaleV,
            texOffsetU = 0.0f,
            texOffsetV = 0.0f,
        )
        assertTrue(p720.useMultiTap)
        assertEquals(0.25f / 1280f, p720.stepU, 1e-7f)
        assertEquals(0.25f * cropScaleV / 720f, p720.stepV, 1e-7f)
        assertEquals(0.0f, p720.minU, 1e-7f)
        assertEquals(1.0f, p720.maxU, 1e-7f)
        assertEquals(cropScaleV, p720.maxV, 1e-7f)

        val p480 = computeDownscaleFilterParams(
            captureWidth = 1920,
            captureHeight = 1080,
            viewportWidth = 848,
            viewportHeight = 480,
            swapsAxes = false,
            texScaleU = 1.0f,
            texScaleV = 1.0f,
            texOffsetU = 0.0f,
            texOffsetV = 0.0f,
        )
        assertTrue(p480.useMultiTap)
        assertEquals(0.25f / 848f, p480.stepU, 1e-7f)
        assertEquals(0.25f / 480f, p480.stepV, 1e-7f)
    }

    @Test
    fun portraitRotatedIntoLandscapeSwapsDownscaleAxes() {
        val params = computeDownscaleFilterParams(
            captureWidth = 1920,
            captureHeight = 1080,
            viewportWidth = 608,
            viewportHeight = 1080,
            swapsAxes = true,
            texScaleU = 1.0f,
            texScaleV = 1.0f,
            texOffsetU = 0.0f,
            texOffsetV = 0.0f,
        )
        assertTrue(params.useMultiTap)
        // Sensor X (1920) maps to viewportHeight (1080); sensor Y (1080) maps to viewportWidth (608).
        assertEquals(0.25f / 1080f, params.stepU, 1e-7f)
        assertEquals(0.25f / 608f, params.stepV, 1e-7f)
    }
}
