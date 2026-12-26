package dev.openstream.app.audio

import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tan

/** Single capture thread, interleaved little-endian PCM16. Meter the quantized AAC input. */
internal class PcmProcessor(sampleRate: Int, private val channels: Int) {
    private val previousInput = DoubleArray(channels)
    private val previousOutput = DoubleArray(channels)
    // Bilinear transform of a one-pole 80 Hz high-pass, unity gain at Nyquist.
    private val gain = 1.0 / (1.0 + tan(PI * 80 / sampleRate))
    private val feedback = 2 * gain - 1
    @Volatile var highPass = false
    @Volatile var limiter = false
    private val window = AtomicLong()

    // Only the HUD thread reads these values, after polling.
    var peakDb = FLOOR_DB
        private set
    var rmsDb = FLOOR_DB
        private set

    fun process(bytes: ByteArray, length: Int, muted: Boolean) {
        val filter = highPass
        val limit = limiter
        if (!filter || muted) {
            previousInput.fill(0.0)
            previousOutput.fill(0.0)
        }
        val count = length / 2
        if (muted || count == 0) {
            if (muted) bytes.fill(0, 0, length)
            if (count > 0) accumulate(0, 0L, count)
            return
        }
        var peak = 0
        var energy = 0L
        for (i in 0 until count) {
            val offset = i * 2
            var sample = (bytes[offset].toInt() and 255) or (bytes[offset + 1].toInt() shl 8)
            if (filter || limit) {
                var value = sample.toDouble()
                if (filter) {
                    val channel = i % channels
                    val output = gain * (value - previousInput[channel]) + feedback * previousOutput[channel]
                    previousInput[channel] = value
                    previousOutput[channel] = output
                    value = output
                }
                if (limit) value = softLimit(value)
                sample = value.roundToInt().coerceIn(-32768, 32767)
                bytes[offset] = sample.toByte()
                bytes[offset + 1] = (sample shr 8).toByte()
            }
            peak = maxOf(peak, abs(sample))
            energy += sample.toLong() * sample
        }
        accumulate(peak, energy, count)
    }

    // One CAS publishes a whole frame. If the HUD drains the window concurrently,
    // retry against the empty window so the frame belongs to exactly one poll.
    // Layout: unsigned peak (16), sample weight (16), mean square (Float bits).
    private fun accumulate(peak: Int, energy: Long, count: Int) {
        while (true) {
            val old = window.get()
            val weight = (old ushr 32) and 0xffffL
            val held = maxOf(old ushr 48, peak.toLong())
            val total = weight + count
            val mean = (Float.fromBits(old.toInt()).toDouble() * weight + energy) / total
            // Bound RMS history if the HUD is hidden for a long time.
            val next = (held shl 48) or (minOf(total, 0xffffL) shl 32) or
                mean.toFloat().toRawBits().toLong()
            if (window.compareAndSet(old, next)) return
        }
    }

    fun pollLevels() {
        val snapshot = window.getAndSet(0L)
        peakDb = db((snapshot ushr 48).toDouble())
        rmsDb = db(sqrt(Float.fromBits(snapshot.toInt()).toDouble()))
    }

    private fun db(amplitude: Double) =
        if (amplitude == 0.0) FLOOR_DB else maxOf(FLOOR_DB, 20 * log10(amplitude / 32768))

    companion object {
        const val FLOOR_DB = -96.0

        // Unit slope at the knee, approaching full scale without a hard corner.
        fun softLimit(sample: Double): Double {
            val knee = 0.85 * 32767
            val excess = abs(sample) - knee
            if (excess <= 0) return sample
            return Math.copySign(knee + excess / (1 + excess / (32767 - knee)), sample)
        }
    }
}
