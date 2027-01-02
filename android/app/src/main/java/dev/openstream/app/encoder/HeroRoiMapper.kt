package dev.openstream.app.encoder

import dev.openstream.app.camera.FrameTransform
import kotlin.math.abs

/** Normalized [0..1] face bounding box in encoded video frame coordinates. */
data class NormalizedFaceRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val area: Float get() = (right - left).coerceAtLeast(0f) * (bottom - top).coerceAtLeast(0f)
}

/**
 * Maps Camera2 hardware face detections (active-array sensor space) into
 * Android 15+ (API 35) MediaCodec PARAMETER_KEY_QP_OFFSET_RECTS strings so the
 * moving hero subject gets sharper quantization (-QP) while moving backgrounds
 * absorb compression (+QP).
 */
object HeroRoiMapper {
    const val DEFAULT_FACE_QP_DELTA = -6
    const val DEFAULT_BACKGROUND_QP_DELTA = 3
    private const val MOVE_DEADBAND = 0.03f

    fun fromSensorFace(
        faceLeft: Int,
        faceTop: Int,
        faceRight: Int,
        faceBottom: Int,
        cropLeft: Int,
        cropTop: Int,
        cropRight: Int,
        cropBottom: Int,
        streamAspectRatio: Float = 16f / 9f,
        mirrorHorizontal: Boolean = false,
    ): NormalizedFaceRect? {
        val cw = (cropRight - cropLeft).toFloat()
        val ch = (cropBottom - cropTop).toFloat()
        if (cw <= 0f || ch <= 0f || !streamAspectRatio.isFinite() || streamAspectRatio <= 0f) return null

        // Camera2 center-crops the active crop region to match the output stream aspect ratio.
        val cropAspect = cw / ch
        val visW: Float
        val visH: Float
        if (cropAspect > streamAspectRatio) {
            visH = ch
            visW = ch * streamAspectRatio
        } else {
            visW = cw
            visH = cw / streamAspectRatio
        }
        val visLeft = cropLeft + (cw - visW) * 0.5f
        val visTop = cropTop + (ch - visH) * 0.5f

        var l = ((faceLeft - visLeft) / visW).coerceIn(0f, 1f)
        val t = ((faceTop - visTop) / visH).coerceIn(0f, 1f)
        var r = ((faceRight - visLeft) / visW).coerceIn(0f, 1f)
        val b = ((faceBottom - visTop) / visH).coerceIn(0f, 1f)
        if (mirrorHorizontal) {
            val ml = 1f - r
            val mr = 1f - l
            l = ml
            r = mr
        }
        if (r - l < 0.02f || b - t < 0.02f) return null
        return NormalizedFaceRect(l, t, r, b)
    }

    /**
     * Maps a normalized sensor-crop face rect into encoded video frame coordinates,
     * applying [transform] and aspect fitting between [captureAspectRatio] and
     * [outputAspectRatio] (e.g. 16:9 capture into 9:16 portrait or 16:9 letterboxed).
     */
    fun mapToEncodedFrame(
        face: NormalizedFaceRect,
        transform: FrameTransform,
        captureAspectRatio: Float,
        outputAspectRatio: Float = captureAspectRatio,
    ): NormalizedFaceRect {
        val (w, h) = transform.fit(captureAspectRatio, outputAspectRatio)
        val (x1, y1) = transform.outputPoint(face.left, face.top)
        val (x2, y2) = transform.outputPoint(face.right, face.bottom)
        return NormalizedFaceRect(
            left = (.5f + (minOf(x1, x2) - .5f) * w).coerceIn(0f, 1f),
            top = (.5f + (minOf(y1, y2) - .5f) * h).coerceIn(0f, 1f),
            right = (.5f + (maxOf(x1, x2) - .5f) * w).coerceIn(0f, 1f),
            bottom = (.5f + (maxOf(y1, y2) - .5f) * h).coerceIn(0f, 1f),
        )
    }

    fun hasMovedSignificantly(
        previous: NormalizedFaceRect?,
        next: NormalizedFaceRect?,
        threshold: Float = MOVE_DEADBAND,
    ): Boolean {
        if (previous == null && next == null) return false
        if (previous == null || next == null) return true
        return abs(previous.left - next.left) >= threshold ||
            abs(previous.top - next.top) >= threshold ||
            abs(previous.right - next.right) >= threshold ||
            abs(previous.bottom - next.bottom) >= threshold
    }

    /**
     * Formats Android 15 MediaCodec.PARAMETER_KEY_QP_OFFSET_RECTS string:
     * `"top,left-bottom,right=qpOffset;"`. Earlier rectangles take precedence
     * over later ones, so the expanded hero head+shoulders rect is placed first
     * with negative QP delta, followed by the full-frame background rect.
     */
    fun buildRoiQpOffsetString(
        face: NormalizedFaceRect?,
        frameWidth: Int,
        frameHeight: Int,
        faceQpDelta: Int = DEFAULT_FACE_QP_DELTA,
        backgroundQpDelta: Int = DEFAULT_BACKGROUND_QP_DELTA,
    ): String {
        if (face == null || frameWidth < 32 || frameHeight < 32) {
            return "0,0-$frameHeight,$frameWidth=0;"
        }
        val fw = (face.right - face.left)
        val fh = (face.bottom - face.top)
        // Expand around face to cover hair, chin, and shoulders smoothly.
        val expLeft = (face.left - fw * 0.25f).coerceIn(0f, 1f)
        val expRight = (face.right + fw * 0.25f).coerceIn(0f, 1f)
        val expTop = (face.top - fh * 0.25f).coerceIn(0f, 1f)
        val expBottom = (face.bottom + fh * 0.45f).coerceIn(0f, 1f)

        val leftPx = ((expLeft * frameWidth).toInt() and 0x7ffffff0).coerceIn(0, frameWidth - 16)
        val topPx = ((expTop * frameHeight).toInt() and 0x7ffffff0).coerceIn(0, frameHeight - 16)
        val rightPx = (((expRight * frameWidth).toInt() + 15) and 0x7ffffff0).coerceIn(leftPx + 16, frameWidth)
        val bottomPx = (((expBottom * frameHeight).toInt() + 15) and 0x7ffffff0).coerceIn(topPx + 16, frameHeight)

        return "$topPx,$leftPx-$bottomPx,$rightPx=$faceQpDelta;0,0-$frameHeight,$frameWidth=$backgroundQpDelta;"
    }
}
