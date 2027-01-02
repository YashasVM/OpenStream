package dev.openstream.app.screen

import kotlin.math.roundToInt

/**
 * Virtual display buffer size and centered GL viewport inside the fixed encoded video frame.
 */
internal data class ScreenCaptureFit(
    val virtualWidth: Int,
    val virtualHeight: Int,
    val viewportX: Int,
    val viewportY: Int,
    val viewportWidth: Int,
    val viewportHeight: Int,
) {
    val isPillarboxed: Boolean get() = viewportX > 0
    val isLetterboxed: Boolean get() = viewportY > 0
}

/**
 * Fits arbitrary single-app or rotated screen dimensions inside a fixed encoded output frame
 * without stretching. VirtualDisplay dimensions stay even (>= 2) and within encoder bounds.
 */
internal object ScreenCaptureGeometry {
    fun fit(
        contentWidth: Int,
        contentHeight: Int,
        outputWidth: Int,
        outputHeight: Int,
    ): ScreenCaptureFit? {
        require(outputWidth >= 2 && outputHeight >= 2) {
            "Encoded output size must be at least 2x2 (was ${outputWidth}x${outputHeight})"
        }
        if (contentWidth <= 0 || contentHeight <= 0) return null

        val scale = minOf(
            outputWidth.toDouble() / contentWidth.toDouble(),
            outputHeight.toDouble() / contentHeight.toDouble(),
        )
        val fitWidth = alignEven((contentWidth * scale).roundToInt(), outputWidth)
        val fitHeight = alignEven((contentHeight * scale).roundToInt(), outputHeight)
        val viewportX = (outputWidth - fitWidth) / 2
        val viewportY = (outputHeight - fitHeight) / 2
        return ScreenCaptureFit(
            virtualWidth = fitWidth,
            virtualHeight = fitHeight,
            viewportX = viewportX,
            viewportY = viewportY,
            viewportWidth = fitWidth,
            viewportHeight = fitHeight,
        )
    }

    private fun alignEven(value: Int, maxBound: Int): Int {
        val maxEven = (maxBound and 1.inv()).coerceAtLeast(2)
        val clamped = value.coerceIn(2, maxEven)
        return (clamped and 1.inv()).coerceIn(2, maxEven)
    }
}

internal enum class ScreenRenderAction {
    NONE,
    DRAW_BLACK,
    REDRAW_LATCHED,
    DRAW_NEW_FRAME,
}

/**
 * Tracks whether the latched OES texture holds a clean frame captured while visible.
 *
 * - Frames arriving while hidden still must be consumed via updateTexImage(), which
 *   replaces the latched texture with hidden-period pixels; [hasCleanVisibleFrame] is
 *   cleared so returning to visibility never reveals a hidden-period frame.
 * - Returning to visibility when no hidden-period frame overwrote the texture redraws
 *   the last clean visible frame immediately so static apps do not stay black.
 * - Resizing while visible with a clean frame redraws immediately with the new viewport.
 */
internal class ScreenFrameVisibilityState {
    var visible: Boolean = true
        private set
    var hasCleanVisibleFrame: Boolean = false
        private set

    fun onFrameAvailable(): ScreenRenderAction =
        if (visible) {
            hasCleanVisibleFrame = true
            ScreenRenderAction.DRAW_NEW_FRAME
        } else {
            hasCleanVisibleFrame = false
            ScreenRenderAction.DRAW_BLACK
        }

    fun onVisibilityChanged(isVisible: Boolean): ScreenRenderAction {
        if (visible == isVisible) return ScreenRenderAction.NONE
        visible = isVisible
        return when {
            !isVisible -> ScreenRenderAction.DRAW_BLACK
            hasCleanVisibleFrame -> ScreenRenderAction.REDRAW_LATCHED
            else -> ScreenRenderAction.NONE
        }
    }

    fun onResize(): ScreenRenderAction =
        if (visible && hasCleanVisibleFrame) ScreenRenderAction.REDRAW_LATCHED else ScreenRenderAction.NONE
}
