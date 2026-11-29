package dev.openstream.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchWbExposureTest {
    private val fullCaps = CameraControlCapabilities(
        exposureMin = -12,
        exposureMax = 12,
        exposureStep = 0.5f,
        aeLock = true,
        awbLock = true,
        whiteBalanceModes = listOf(1, 2, 5, 6),
    )

    @Test
    fun appliesWhiteBalanceExposureAndLocksCleanlyAndIdempotently() {
        val initial = CameraControlState(
            exposureCompensation = 0,
            aeLocked = false,
            awbLocked = false,
            exposureTimeNs = 16_000_000L,
            sensitivityIso = 400,
            whiteBalanceMode = 1,
        )

        val first = computeBatchWbExposureState(
            caps = fullCaps,
            current = initial,
            whiteBalanceMode = 5,
            exposureCompensation = 20, // should clamp to 12
            aeLocked = true,
            awbLocked = true,
        )

        assertTrue(first.appliedAny)
        assertTrue(first.changed)
        assertEquals(5, first.nextState.whiteBalanceMode)
        assertEquals(12, first.nextState.exposureCompensation)
        assertNull(first.nextState.exposureTimeNs)
        assertNull(first.nextState.sensitivityIso)
        assertTrue(first.nextState.aeLocked)
        assertTrue(first.nextState.awbLocked)

        // Repeating the exact same batch command is a clean idempotent no-op.
        val second = computeBatchWbExposureState(
            caps = fullCaps,
            current = first.nextState,
            whiteBalanceMode = 5,
            exposureCompensation = 20,
            aeLocked = true,
            awbLocked = true,
        )

        assertTrue(second.appliedAny)
        assertFalse(second.changed)
        assertEquals(first.nextState, second.nextState)
    }

    @Test
    fun skipsUnsupportedModesAndLocksWithoutCorruptingState() {
        val limitedCaps = CameraControlCapabilities(
            exposureMin = 0,
            exposureMax = 0,
            aeLock = false,
            awbLock = false,
            whiteBalanceModes = listOf(1),
        )
        val initial = CameraControlState(whiteBalanceMode = 1)

        val result = computeBatchWbExposureState(
            caps = limitedCaps,
            current = initial,
            whiteBalanceMode = 8,
            exposureCompensation = 3,
            aeLocked = true,
            awbLocked = true,
        )

        assertFalse(result.appliedAny)
        assertFalse(result.changed)
        assertEquals(initial, result.nextState)
    }
}
