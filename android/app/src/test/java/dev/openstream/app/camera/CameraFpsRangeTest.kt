package dev.openstream.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraFpsRangeTest {
    @Test
    fun prefersFixedTargetRangeWhenAvailable() {
        val ranges = listOf(15 to 30, 24 to 30, 30 to 30, 30 to 60)
        assertEquals(30 to 30, selectCameraFpsRange(ranges, desiredFps = 30, targetFps = 30))
    }

    @Test
    fun prefersUpperCappedRangeOverNarrowerHigherCeilingRange() {
        // Without fixed [30, 30], [15, 30] must beat [20, 35] and [24, 40] so bright
        // scenes cannot run above 30 fps (saving heat/battery and keeping steady 30 fps).
        val ranges = listOf(15 to 30, 20 to 35, 24 to 40, 30 to 60)
        assertEquals(15 to 30, selectCameraFpsRange(ranges, desiredFps = 30, targetFps = 30))
    }

    @Test
    fun amongUpperCappedRangesPrefersNarrowestSpanAndHighestFloor() {
        val ranges = listOf(10 to 30, 15 to 30, 24 to 30, 30 to 60)
        assertEquals(24 to 30, selectCameraFpsRange(ranges, desiredFps = 30, targetFps = 30))
    }

    @Test
    fun steppingBelowTargetFpsPrefersCappedLowerRangeOverVariableTargetRange() {
        val ranges = listOf(15 to 15, 15 to 20, 15 to 30, 30 to 30)
        assertEquals(15 to 20, selectCameraFpsRange(ranges, desiredFps = 20, targetFps = 30))
        assertEquals(15 to 15, selectCameraFpsRange(ranges, desiredFps = 15, targetFps = 30))
    }

    @Test
    fun returnsNullWhenNoRangeCanSatisfyDesiredFps() {
        assertNull(selectCameraFpsRange(emptyList(), desiredFps = 30, targetFps = 30))
        assertNull(selectCameraFpsRange(listOf(60 to 60), desiredFps = 30, targetFps = 30))
    }

    @Test
    fun centeredCropRegionHonorsNonZeroSensorOrigin() {
        val crop = centeredCropRegion(
            sensorLeft = 100,
            sensorTop = 200,
            sensorRight = 4100,
            sensorBottom = 3200,
            zoomRatio = 2.0f,
        )
        assertEquals(CameraCropRegion(1100, 950, 3100, 2450), crop)
    }
}
