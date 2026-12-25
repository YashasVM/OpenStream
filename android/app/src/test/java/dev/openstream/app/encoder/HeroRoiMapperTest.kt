package dev.openstream.app.encoder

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
}
