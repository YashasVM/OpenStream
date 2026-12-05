package dev.openstream.studio.camera

import android.hardware.camera2.CameraCharacteristics
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A direct camera selection or a zoom preset on a logical multi-camera device.
 */
data class CameraLens(
    val displayName: String,
    val shortLabel: String,
    val facing: Int,
    /** Approximate focal-length hint used to disambiguate multiple back cameras. */
    val focalHint: FocalHint = FocalHint.Normal,
    val cameraId: String? = null,
    val zoomRatio: Float = 1f,
) {
    val isBackFacing: Boolean get() = facing == CameraCharacteristics.LENS_FACING_BACK
    val isFrontFacing: Boolean get() = facing == CameraCharacteristics.LENS_FACING_FRONT

    enum class FocalHint { Ultrawide, Normal, Telephoto }

    companion object {
        val Back = CameraLens("Back camera", "1×", CameraCharacteristics.LENS_FACING_BACK)
        val BackUltrawide = CameraLens("Ultrawide", "0.5×", Back.facing, FocalHint.Ultrawide)
        val BackTelephoto = CameraLens("Telephoto", "2×", Back.facing, FocalHint.Telephoto)
        val Front = CameraLens("Front camera", "Front", CameraCharacteristics.LENS_FACING_FRONT)
    }
}

/** Focal length divided by sensor width approximates inverse horizontal field of view. */
internal fun logicalLensZoomRatios(
    mainFocalScale: Float,
    physicalFocalScales: List<Float>,
    zoomRange: ClosedFloatingPointRange<Float>,
): List<Float> {
    val ratios = mutableSetOf(1f)
    if (zoomRange.start < 1f) ratios.add(zoomRange.start)
    if (mainFocalScale.isFinite() && mainFocalScale > 0f) {
        physicalFocalScales.forEach { focalScale ->
            val ratio = focalScale / mainFocalScale
            // The zoom range already gives the HAL's calibrated ultrawide endpoint.
            if (!ratio.isFinite() || ratio < 1.15f) return@forEach
            val nearestInteger = ratio.roundToInt()
            val preset = if (nearestInteger >= 2 && abs(ratio - nearestInteger) < 0.35f) {
                nearestInteger.toFloat()
            } else {
                (ratio * 10).roundToInt() / 10f
            }
            if (preset in zoomRange) ratios.add(preset)
        }
    }
    return ratios.sorted()
}
