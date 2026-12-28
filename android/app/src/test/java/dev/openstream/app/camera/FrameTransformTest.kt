package dev.openstream.app.camera

import dev.openstream.app.control.parseOrientationLock
import dev.openstream.app.control.strictBoolean
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FrameTransformTest {
    @Test fun screenCaptureMasksCameraSupportEvenWhenGlWasAvailable() {
        assertTrue(frameTransformsSupported(cameraTransformsAvailable = true, screenCaptureActive = false))
        assertFalse(frameTransformsSupported(cameraTransformsAvailable = true, screenCaptureActive = true))
        assertFalse(frameTransformsSupported(cameraTransformsAvailable = false, screenCaptureActive = true))
        assertFalse(frameTransformsSupported(cameraTransformsAvailable = false, screenCaptureActive = false))
    }

    @Test fun lockSurvivesDeviceAndLensChangesAndAutoResumes() {
        val initial = FrameSettings()
        assertEquals(90, initial.resolve(90, 0, false).rotation)
        assertEquals(0, initial.resolve(90, 270, false).rotation)
        assertEquals(0, initial.resolve(270, 270, true).rotation)
        val locked = initial.updated(OrientationLock.Half).updated(mirror = true)
        for (device in 0..270 step 90) {
            assertEquals(FrameTransform(180, true), locked.resolve(90, device, false))
            assertEquals(FrameTransform(180, true), locked.resolve(270, device, true))
        }
        val auto = locked.updated(OrientationLock.Auto)
        assertEquals(FrameTransform(270, true), auto.resolve(270, 0, true))
        assertEquals(initial, auto.updated(mirror = false))
    }

    @Test fun tapsInvertEveryRotationAndHorizontalReflection() {
        for (angle in 0..270 step 90) for (mirror in listOf(false, true)) {
            val transform = FrameTransform(angle, mirror)
            for (x in listOf(0f, .25f, 1f)) for (y in listOf(0f, .75f, 1f)) {
                val (u, v) = transform.outputPoint(x, y)
                assertEquals(x to y, transform.sensorPoint(u, v))
            }
            assertNull(transform.sensorPoint(Float.NaN, .5f))
            assertNull(transform.sensorPoint(.5f, 1.01f))
        }
        assertEquals(.75f to .25f, FrameTransform(90, true).sensorPoint(.25f, .75f))
    }

    @Test fun quarterTurnFitsWithoutStretchingOrCropping() {
        val aspect = 16f / 9f
        val (width, height) = FrameTransform(270).fit(aspect, aspect)
        assertEquals(81f / 256f, width, .00001f)
        assertEquals(1f, height)
        assertEquals(1f to 1f, FrameTransform(180, true).fit(aspect, aspect))
    }

    @Test fun apiRequiresExactStringsAndJsonBooleans() {
        for (mode in OrientationLock.entries) {
            assertEquals(mode, parseOrientationLock(JSONObject().put("orientationLock", mode.wire)))
        }
        for (bad in listOf(90, "360", "AUTO", true, JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) {
                parseOrientationLock(JSONObject().put("orientationLock", bad))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            strictBoolean(JSONObject().put("mirror", "true"), "mirror")
        }
        assertTrue(strictBoolean(JSONObject().put("mirror", true), "mirror"))
    }
}
