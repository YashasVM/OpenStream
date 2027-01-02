package dev.openstream.app.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ScreenCaptureGeometryTest {
    @Test
    fun exactAspectMatchFillsEncodedFrameWithNoBars() {
        val fit = ScreenCaptureGeometry.fit(1920, 1080, 1920, 1080)
        assertNotNull(fit)
        assertEquals(ScreenCaptureFit(1920, 1080, 0, 0, 1920, 1080), fit)
        assertFalse(fit!!.isPillarboxed)
        assertFalse(fit.isLetterboxed)
    }

    @Test
    fun portraitSingleAppIsPillarboxedWithoutStretching() {
        val fit = ScreenCaptureGeometry.fit(1080, 2400, 1920, 1080)!!
        assertEquals(486, fit.virtualWidth)
        assertEquals(1080, fit.virtualHeight)
        assertEquals(717, fit.viewportX)
        assertEquals(0, fit.viewportY)
        assertTrue(fit.isPillarboxed)
        assertFalse(fit.isLetterboxed)
        assertEquals(1080.0 / 2400.0, fit.viewportWidth.toDouble() / fit.viewportHeight.toDouble(), 0.005)
    }

    @Test
    fun wideLandscapeAppIsLetterboxedWithoutStretching() {
        val fit = ScreenCaptureGeometry.fit(2400, 1080, 1920, 1080)!!
        assertEquals(1920, fit.virtualWidth)
        assertEquals(864, fit.virtualHeight)
        assertEquals(0, fit.viewportX)
        assertEquals(108, fit.viewportY)
        assertFalse(fit.isPillarboxed)
        assertTrue(fit.isLetterboxed)
        assertEquals(2400.0 / 1080.0, fit.viewportWidth.toDouble() / fit.viewportHeight.toDouble(), 0.005)
    }

    @Test
    fun rotationSequenceKeepsFixedEncodedBoundsAndEvenDimensions() {
        val outputW = 1280
        val outputH = 720
        val sequence = listOf(
            1080 to 1920,
            1920 to 1080,
            1000 to 1000,
            600 to 800,
            1080 to 2340,
        )
        for ((w, h) in sequence) {
            val fit = ScreenCaptureGeometry.fit(w, h, outputW, outputH)!!
            assertEquals("virtualWidth must be even", 0, fit.virtualWidth % 2)
            assertEquals("virtualHeight must be even", 0, fit.virtualHeight % 2)
            assertTrue(fit.virtualWidth in 2..outputW)
            assertTrue(fit.virtualHeight in 2..outputH)
            assertTrue(fit.viewportX >= 0 && fit.viewportX + fit.viewportWidth <= outputW)
            assertTrue(fit.viewportY >= 0 && fit.viewportY + fit.viewportHeight <= outputH)
            val expectedAspect = w.toDouble() / h.toDouble()
            val actualAspect = fit.viewportWidth.toDouble() / fit.viewportHeight.toDouble()
            val relativeError = abs(actualAspect - expectedAspect) / expectedAspect
            assertTrue("Aspect error too large ($relativeError) for ${w}x${h}", relativeError < 0.01)
        }
    }

    @Test
    fun extremeAndInvalidDimensionsAreSafelyHandled() {
        assertNull(ScreenCaptureGeometry.fit(0, 1080, 1920, 1080))
        assertNull(ScreenCaptureGeometry.fit(1080, 0, 1920, 1080))
        assertNull(ScreenCaptureGeometry.fit(-100, 1080, 1920, 1080))

        val thin = ScreenCaptureGeometry.fit(1, 10000, 1920, 1080)!!
        assertEquals(2, thin.virtualWidth)
        assertEquals(1080, thin.virtualHeight)

        val flat = ScreenCaptureGeometry.fit(10000, 1, 1920, 1080)!!
        assertEquals(1920, flat.virtualWidth)
        assertEquals(2, flat.virtualHeight)
    }

    @Test
    fun visibilityStateRedrawsStaticAppOnReturnAndResizeWithoutLeakingHiddenFrames() {
        val state = ScreenFrameVisibilityState()

        // Before any frame arrives, resize draws nothing.
        assertEquals(ScreenRenderAction.NONE, state.onResize())

        // First visible frame latches clean texture.
        assertEquals(ScreenRenderAction.DRAW_NEW_FRAME, state.onFrameAvailable())
        assertTrue(state.hasCleanVisibleFrame)

        // Resizing a static visible app redraws the latched frame immediately.
        assertEquals(ScreenRenderAction.REDRAW_LATCHED, state.onResize())

        // App goes hidden with no frames arriving while hidden -> draws black, then redraws on return.
        assertEquals(ScreenRenderAction.DRAW_BLACK, state.onVisibilityChanged(false))
        assertEquals(ScreenRenderAction.NONE, state.onResize())
        assertEquals(ScreenRenderAction.REDRAW_LATCHED, state.onVisibilityChanged(true))

        // App goes hidden and a frame arrives during the hidden period -> texture is invalidated.
        assertEquals(ScreenRenderAction.DRAW_BLACK, state.onVisibilityChanged(false))
        assertEquals(ScreenRenderAction.DRAW_BLACK, state.onFrameAvailable())
        assertFalse(state.hasCleanVisibleFrame)

        // Returning to visibility must NOT show the hidden-period frame (neither directly nor on resize).
        assertEquals(ScreenRenderAction.NONE, state.onVisibilityChanged(true))
        assertEquals(ScreenRenderAction.NONE, state.onResize())

        // Once a fresh visible frame arrives, normal rendering and resize redraw resume.
        assertEquals(ScreenRenderAction.DRAW_NEW_FRAME, state.onFrameAvailable())
        assertTrue(state.hasCleanVisibleFrame)
        assertEquals(ScreenRenderAction.REDRAW_LATCHED, state.onResize())
    }
}
