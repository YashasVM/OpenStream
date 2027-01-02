package dev.openstream.app.encoder

import dev.openstream.app.camera.FrameTransform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeroRoiMapperTest {
    @Test
    fun mapsSensorFaceToNormalizedRectAndMirrorsFrontCamera() {
        val back = HeroRoiMapper.fromSensorFace(
            faceLeft = 1000,
            faceTop = 500,
            faceRight = 2000,
            faceBottom = 1500,
            cropLeft = 0,
            cropTop = 0,
            cropRight = 4000,
            cropBottom = 3000,
            streamAspectRatio = 4f / 3f,
            mirrorHorizontal = false,
        )
        assertNotNull(back)
        assertEquals(0.25f, back!!.left, 0.001f)
        assertEquals(0.50f, back.right, 0.001f)

        val front = HeroRoiMapper.fromSensorFace(
            faceLeft = 1000,
            faceTop = 500,
            faceRight = 2000,
            faceBottom = 1500,
            cropLeft = 0,
            cropTop = 0,
            cropRight = 4000,
            cropBottom = 3000,
            streamAspectRatio = 4f / 3f,
            mirrorHorizontal = true,
        )
        assertNotNull(front)
        assertEquals(0.50f, front!!.left, 0.001f)
        assertEquals(0.75f, front.right, 0.001f)
    }

    @Test
    fun formats16AlignedAndroid15RoiQpOffsetStringWithFaceFirst() {
        val face = NormalizedFaceRect(0.40f, 0.30f, 0.60f, 0.55f)
        val roi = HeroRoiMapper.buildRoiQpOffsetString(face, 1280, 720)
        assertTrue(roi.contains("=-6;"))
        assertTrue(roi.endsWith("0,0-720,1280=3;"))
        // Hero rect must precede background rect so earlier rect wins precedence.
        assertTrue(roi.indexOf("=-6;") < roi.indexOf("=3;"))

        val reset = HeroRoiMapper.buildRoiQpOffsetString(null, 1280, 720)
        assertEquals("0,0-720,1280=0;", reset)
    }

    @Test
    fun deadbandSuppressesMicroJitter() {
        val a = NormalizedFaceRect(0.40f, 0.30f, 0.60f, 0.50f)
        val tinyMove = NormalizedFaceRect(0.41f, 0.31f, 0.61f, 0.51f)
        val bigMove = NormalizedFaceRect(0.46f, 0.30f, 0.66f, 0.50f)
        assertFalse(HeroRoiMapper.hasMovedSignificantly(a, tinyMove))
        assertTrue(HeroRoiMapper.hasMovedSignificantly(a, bigMove))
        assertNull(HeroRoiMapper.fromSensorFace(0, 0, 5, 5, 0, 0, 4000, 3000))
    }

    @Test
    fun mapsSensorFaceToNativePortraitAndLetterboxedFrames() {
        val sensorFace = NormalizedFaceRect(left = 0.2f, top = 0.1f, right = 0.4f, bottom = 0.3f)

        // 90° clockwise into native 9:16 portrait (no bars -> full output range).
        val portrait90 = HeroRoiMapper.mapToEncodedFrame(
            face = sensorFace,
            transform = FrameTransform(90, false),
            captureAspectRatio = 16f / 9f,
            outputAspectRatio = 9f / 16f,
        )
        assertEquals(0.7f, portrait90.left, 0.001f)
        assertEquals(0.2f, portrait90.top, 0.001f)
        assertEquals(0.9f, portrait90.right, 0.001f)
        assertEquals(0.4f, portrait90.bottom, 0.001f)

        // 90° clockwise + mirror reflects horizontally across the portrait frame.
        val portrait90Mirror = HeroRoiMapper.mapToEncodedFrame(
            face = sensorFace,
            transform = FrameTransform(90, true),
            captureAspectRatio = 16f / 9f,
            outputAspectRatio = 9f / 16f,
        )
        assertEquals(0.1f, portrait90Mirror.left, 0.001f)
        assertEquals(0.2f, portrait90Mirror.top, 0.001f)
        assertEquals(0.3f, portrait90Mirror.right, 0.001f)
        assertEquals(0.4f, portrait90Mirror.bottom, 0.001f)

        // 270° clockwise into native 9:16 portrait.
        val portrait270 = HeroRoiMapper.mapToEncodedFrame(
            face = sensorFace,
            transform = FrameTransform(270, false),
            captureAspectRatio = 16f / 9f,
            outputAspectRatio = 9f / 16f,
        )
        assertEquals(0.1f, portrait270.left, 0.001f)
        assertEquals(0.6f, portrait270.top, 0.001f)
        assertEquals(0.3f, portrait270.right, 0.001f)
        assertEquals(0.8f, portrait270.bottom, 0.001f)

        // Letterboxed 90° in 16:9 compresses horizontally into the centered 81/256 pillarbox.
        val letterboxed = HeroRoiMapper.mapToEncodedFrame(
            face = sensorFace,
            transform = FrameTransform(90, false),
            captureAspectRatio = 16f / 9f,
            outputAspectRatio = 16f / 9f,
        )
        assertEquals(0.2f * (81f / 256f), letterboxed.right - letterboxed.left, 0.001f)
        assertEquals(0.2f, letterboxed.bottom - letterboxed.top, 0.001f)

        // Android 15 ROI QP rect formatting with portrait 1080x1920 dimensions.
        val roi = HeroRoiMapper.buildRoiQpOffsetString(portrait90, 1080, 1920)
        assertTrue(roi.contains("=-6;"))
        assertTrue(roi.endsWith("0,0-1920,1080=3;"))
    }
}
