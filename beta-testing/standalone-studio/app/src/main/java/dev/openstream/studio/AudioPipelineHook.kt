package dev.openstream.studio

import kotlin.math.roundToInt

data class AudioControls(val muted: Boolean = false, val gain: Float = 1f)

/** Studio's microphone controls. Updates take effect on the next PCM block. */
interface AudioPipelineHook {
    fun setMuted(muted: Boolean)
    fun setGain(gain: Float)
    fun controls(): AudioControls
}

internal fun AudioControls.applyToPcm16(buffer: ByteArray, size: Int) {
    if (muted) {
        buffer.fill(0, 0, size)
    } else if (gain != 1f) {
        for (i in 0 until (size and -2) step 2) {
            val value = (buffer[i].toInt() and 0xff) or (buffer[i + 1].toInt() shl 8)
            val scaled = (value * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            buffer[i] = scaled.toByte()
            buffer[i + 1] = (scaled shr 8).toByte()
        }
    }
}
