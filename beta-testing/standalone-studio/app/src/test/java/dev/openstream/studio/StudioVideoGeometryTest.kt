package dev.openstream.studio

import dev.openstream.studio.irl.LivePlatform
import dev.openstream.studio.irl.LiveQuality
import dev.openstream.studio.irl.LiveSettings
import org.junit.Assert.*
import org.junit.Test

class StudioVideoGeometryTest {
    @Test fun defaultsToFullHdHighQualityWithRecordingCache() {
        val defaults = LiveSettings()
        val quality = defaults.quality
        assertEquals(LiveQuality.P1080, quality)
        assertEquals(1920, quality.width)
        assertEquals(1080, quality.height)
        assertEquals(30, quality.fps)
        assertEquals(12_000_000, quality.bitrate(LivePlatform.YOUTUBE))
        assertEquals(10, defaults.normalizedCacheSeconds)
        assertEquals(quality.width, STUDIO_WIDTH)
        assertEquals(quality.height, STUDIO_HEIGHT)
    }

    @Test fun capturePrefersWideSizesWithinThePrimaryAndPipBudgets() {
        val fullHd = FrameSize(1920, 1080)
        val hd = FrameSize(1280, 720)
        val sd = FrameSize(854, 480)
        val sizes = listOf(FrameSize(3840, 2160), FrameSize(1440, 1080), fullHd, hd, sd,
            FrameSize(640, 480), FrameSize(320, 180))
        assertEquals(fullHd, chooseCameraSize(sizes, ThermalPolicy.at(0).primaryHeight))
        assertEquals(hd, chooseCameraSize(sizes - fullHd, 1080))
        assertEquals(hd, chooseCameraSize(sizes, ThermalPolicy.at(3).primaryHeight))
        assertEquals(sd, chooseCameraSize(sizes, ThermalPolicy.at(4).primaryHeight))
        assertEquals(sd, chooseCameraSize(sizes, checkNotNull(ThermalPolicy.at(0).secondaryHeight)))
        assertEquals(FrameSize(848, 480), chooseCameraSize(listOf(FrameSize(848, 480), FrameSize(640, 480)), 480))
        assertNull(chooseCameraSize(listOf(fullHd), 480))
    }

    @Test fun displayRotationControlsTheUprightAspectForBothCameras() {
        for ((sensor, front) in listOf(90 to false, 270 to true)) {
            val landscape = cameraQuarterTurns(sensor, 90, front)
            val reverse = cameraQuarterTurns(sensor, 270, front)
            val portrait = cameraQuarterTurns(sensor, 0, front)
            assertEquals(0, landscape)
            assertEquals(2, reverse)
            assertEquals(1, portrait)
            assertEquals(16f / 9, orientedCameraAspect(1920, 1080, landscape), .00001f)
            assertEquals(16f / 9, orientedCameraAspect(1920, 1080, reverse), .00001f)
            assertEquals(9f / 16, orientedCameraAspect(1920, 1080, portrait), .00001f)
        }
        assertEquals(3, cameraQuarterTurns(90, 180, false))
    }

    @Test fun cameraUvPreservesProducerCropAndAppliesOneRotation() {
        val rotatedProducer = FloatArray(16).apply {
            // The producer has already rotated its mapping. The usable buffer region is
            // x = [.1, .9], y = [.2, .8].
            this[1] = .6f
            this[4] = -.8f
            this[12] = .9f
            this[13] = .2f
            this[15] = 1f
        }
        val expectedCorners = listOf(
            floatArrayOf(.1f, .2f, .9f, .8f),
            floatArrayOf(.1f, .8f, .9f, .2f),
            floatArrayOf(.9f, .8f, .1f, .2f),
            floatArrayOf(.9f, .2f, .1f, .8f),
        )
        val uv = FloatArray(9)
        for ((turns, corners) in expectedCorners.withIndex()) {
            cameraUvMatrix(rotatedProducer, turns, uv)
            assertArrayEquals(corners, floatArrayOf(uv[6], uv[7],
                uv[0] + uv[3] + uv[6], uv[1] + uv[4] + uv[7]), .00001f)
            assertEquals(.5f, .5f * (uv[0] + uv[3]) + uv[6], .00001f)
            assertEquals(.5f, .5f * (uv[1] + uv[4]) + uv[7], .00001f)
        }
    }

    @Test fun previewFitsLandscapeAndPortraitWindowsAtSixteenByNine() {
        assertEquals(FrameSize(1920, 1080), studioFit(2340, 1080))
        assertEquals(FrameSize(1920, 1080), studioFit(1920, 1200))
        assertEquals(FrameSize(1080, 608), studioFit(1080, 2340))
    }
}
