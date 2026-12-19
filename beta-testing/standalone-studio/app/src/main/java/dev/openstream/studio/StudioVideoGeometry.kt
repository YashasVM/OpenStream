package dev.openstream.studio

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

const val STUDIO_WIDTH = 1920
const val STUDIO_HEIGHT = 1080
internal const val STUDIO_ASPECT = STUDIO_WIDTH.toFloat() / STUDIO_HEIGHT

internal data class FrameSize(val width: Int, val height: Int) {
    val aspect get() = width.toFloat() / height
    val area get() = width.toLong() * height
}

internal fun studioFit(width: Int, height: Int): FrameSize = FrameSize(
    min(width, (height * STUDIO_ASPECT).roundToInt()),
    min(height, (width / STUDIO_ASPECT).roundToInt()),
)

internal fun chooseCameraSize(sizes: List<FrameSize>, maxHeight: Int): FrameSize? {
    val maxWidth = when (maxHeight) {
        1080 -> 1920
        720 -> 1280
        else -> 854
    }
    return sizes.filter { it.width in 1..maxWidth && it.height in 1..maxHeight }
        .minWithOrNull(compareBy<FrameSize> { abs(it.aspect - STUDIO_ASPECT) > .005f }
            .thenBy { if (abs(it.aspect - STUDIO_ASPECT) <= .005f) 0f else abs(it.aspect - STUDIO_ASPECT) }
            .thenByDescending { it.area })
}

internal fun cameraQuarterTurns(sensorDegrees: Int, displayDegrees: Int, front: Boolean): Int =
    Math.floorMod((if (front) -sensorDegrees else sensorDegrees) - displayDegrees, 360) / 90

internal fun orientedCameraAspect(width: Int, height: Int, turns: Int): Float =
    if (turns % 2 == 0) width.toFloat() / height else height.toFloat() / width

/**
 * Maps top-left scene coordinates to the OES buffer. Camera2 can encode rotations and reflections
 * in the SurfaceTexture transform. Recover its buffer-space crop, then apply the intended
 * unmirrored display orientation once. SurfaceTexture transforms use axis-aligned quarter turns.
 */
internal fun cameraUvMatrix(producer: FloatArray, turns: Int, result: FloatArray, mirrorX: Boolean = false) {
    val width = abs(producer[0]) + abs(producer[4])
    val height = abs(producer[1]) + abs(producer[5])
    val left = producer[12] + min(0f, producer[0]) + min(0f, producer[4])
    val baseY = producer[13] + min(0f, producer[1]) + min(0f, producer[5])
    val xAxis = when (turns) { 0 -> 1; 2 -> -1; else -> 0 }
    val yAxis = when (turns) { 1 -> 1; 3 -> -1; else -> 0 }
    result[0] = xAxis * width
    result[1] = -yAxis * height
    result[3] = yAxis * width
    result[4] = xAxis * height
    result[6] = left + if (xAxis < 0 || yAxis < 0) width else 0f
    result[7] = baseY + if (xAxis < 0 || yAxis > 0) height else 0f
    result[8] = 1f
    if (mirrorX) {
        result[6] += result[0]
        result[7] += result[1]
        result[0] = -result[0]
        result[1] = -result[1]
    }
}
