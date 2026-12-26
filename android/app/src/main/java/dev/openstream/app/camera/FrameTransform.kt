package dev.openstream.app.camera

/** Clockwise from the raw sensor frame, followed by a horizontal output reflection. */
enum class OrientationLock(val wire: String, val degrees: Int?) {
    Auto("auto", null), Zero("0", 0), Right("90", 90), Half("180", 180), Left("270", 270),
}

// Screen sharing feeds MediaCodec directly, bypassing the camera GL transform.
internal fun frameTransformsSupported(cameraTransformsAvailable: Boolean, screenCaptureActive: Boolean) =
    cameraTransformsAvailable && !screenCaptureActive

data class FrameSettings(val orientation: OrientationLock = OrientationLock.Auto, val mirror: Boolean = false) {
    fun updated(orientation: OrientationLock? = null, mirror: Boolean? = null) =
        FrameSettings(orientation ?: this.orientation, mirror ?: this.mirror)

    fun resolve(sensor: Int, device: Int, front: Boolean): FrameTransform {
        val auto = (sensor + (if (front) -device else device) + 360) % 360
        return FrameTransform(orientation.degrees ?: auto, mirror)
    }
}

data class FrameTransform(val rotation: Int = 0, val mirror: Boolean = false) {
    val swapsAxes get() = rotation % 180 != 0

    fun sensorPoint(x: Float, y: Float): Pair<Float, Float>? {
        if (x !in 0f..1f || y !in 0f..1f) return null
        val u = if (mirror) 1f - x else x
        return when (rotation) {
            90 -> y to (1f - u)
            180 -> (1f - u) to (1f - y)
            270 -> (1f - y) to u
            else -> u to y
        }
    }

    fun outputPoint(x: Float, y: Float): Pair<Float, Float> {
        val (u, v) = when (rotation) {
            90 -> (1f - y) to x
            180 -> (1f - x) to (1f - y)
            270 -> y to (1f - x)
            else -> x to y
        }
        return (if (mirror) 1f - u else u) to v
    }

    fun fit(inputAspect: Float, outputAspect: Float): Pair<Float, Float> {
        val aspect = if (swapsAxes) 1f / inputAspect else inputAspect
        return minOf(1f, aspect / outputAspect) to minOf(1f, outputAspect / aspect)
    }
}
