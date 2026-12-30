package dev.openstream.app.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicScaleSurfaceTest {
    @Test
    fun twoQueuedFramesPreservesBothInsteadOfDroppingOnShortHiccup() {
        // Single queued frame renders normally with zero drops.
        assertEquals(FrameDrainPlan(skipCount = 0, consumeCount = 1), computeFrameDrainPlan(1))

        // Two queued frames (e.g. one ~33 ms GL hiccup): render the older frame first
        // and leave 1 frame pending so both frames keep their own sensor timestamps.
        val firstPass = computeFrameDrainPlan(2)
        assertEquals(FrameDrainPlan(skipCount = 0, consumeCount = 1), firstPass)
        val remaining = 2 - firstPass.consumeCount
        assertEquals(1, remaining)
        val secondPass = computeFrameDrainPlan(remaining)
        assertEquals(FrameDrainPlan(skipCount = 0, consumeCount = 1), secondPass)
        assertEquals(0, remaining - secondPass.consumeCount)
    }

    @Test
    fun realBacklogOfThreeOrMoreFramesDropsStaleFramesToLatest() {
        assertEquals(FrameDrainPlan(skipCount = 2, consumeCount = 3), computeFrameDrainPlan(3))
        assertEquals(FrameDrainPlan(skipCount = 4, consumeCount = 5), computeFrameDrainPlan(5))
        assertEquals(FrameDrainPlan(skipCount = 0, consumeCount = 0), computeFrameDrainPlan(0))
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

    @Test
    fun realtimeSensorTimestampPassesThroughUnchanged() {
        val ts = 123_456_789_000L
        assertEquals(
            ts,
            normalizeFrameTimestampNs(
                rawTimestampNs = ts,
                sensorUsesRealtimeClock = true,
                monotonicNs = 0L,
                boottimeNs = 0L,
                lastSubmittedNs = 0L,
            ),
        )
    }

    @Test
    fun monotonicSensorTimestampTranslatesToBoottimeWithoutCallbackJitter() {
        val sleepOffsetNs = 600_000_000_000L // 10 min sleep gap between MONOTONIC and BOOTTIME
        val frame1SensorMonoNs = 50_000_000_000L
        val frame2SensorMonoNs = 50_033_333_333L

        // Frame 1 arrives after 8 ms GL delay; frame 2 arrives after 22 ms GL delay.
        val out1 = normalizeFrameTimestampNs(
            rawTimestampNs = frame1SensorMonoNs,
            sensorUsesRealtimeClock = false,
            monotonicNs = frame1SensorMonoNs + 8_000_000L,
            boottimeNs = frame1SensorMonoNs + 8_000_000L + sleepOffsetNs,
            lastSubmittedNs = 0L,
        )
        val out2 = normalizeFrameTimestampNs(
            rawTimestampNs = frame2SensorMonoNs,
            sensorUsesRealtimeClock = false,
            monotonicNs = frame2SensorMonoNs + 22_000_000L,
            boottimeNs = frame2SensorMonoNs + 22_000_000L + sleepOffsetNs,
            lastSubmittedNs = out1,
        )

        assertEquals(frame1SensorMonoNs + sleepOffsetNs, out1)
        assertEquals(frame2SensorMonoNs + sleepOffsetNs, out2)
        // Hardware 33.333 ms cadence is preserved exactly despite 14 ms callback jitter.
        assertEquals(33_333_333L, out2 - out1)
    }

    @Test
    fun nonMonotonicOrZeroTimestampFallsBackSafelyAndStaysMonotonic() {
        val boottimeNs = 900_000_000_000L
        assertEquals(
            boottimeNs,
            normalizeFrameTimestampNs(
                rawTimestampNs = 0L,
                sensorUsesRealtimeClock = false,
                monotonicNs = 100_000_000_000L,
                boottimeNs = boottimeNs,
                lastSubmittedNs = 0L,
            ),
        )
        // Implausible raw timestamp (10 seconds off from monotonic) falls back to boottime.
        assertEquals(
            boottimeNs,
            normalizeFrameTimestampNs(
                rawTimestampNs = 90_000_000_000L,
                sensorUsesRealtimeClock = false,
                monotonicNs = 100_000_000_000L,
                boottimeNs = boottimeNs,
                lastSubmittedNs = 0L,
            ),
        )
        // Duplicate or backward timestamp still advances monotonically.
        val monotonic = normalizeFrameTimestampNs(
            rawTimestampNs = boottimeNs - 5_000L,
            sensorUsesRealtimeClock = true,
            monotonicNs = 0L,
            boottimeNs = boottimeNs,
            lastSubmittedNs = boottimeNs,
        )
        assertTrue(monotonic > boottimeNs)
    }
}
