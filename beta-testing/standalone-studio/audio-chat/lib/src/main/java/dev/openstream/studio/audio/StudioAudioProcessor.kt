package dev.openstream.studio.audio

import kotlin.math.*

data class AudioMixerSettings(
    val gainPercent: Int = 100,
    val muted: Boolean = false,
    val gateEnabled: Boolean = false,
    val gateThresholdDb: Int = -45,
    val inputDeviceId: Int? = null,
) {
    val gainDb: Double get() = 20 * log10(gainPercent / 100.0)
}

/** Single capture-thread processor. Settings can be replaced from any thread. */
class StudioAudioProcessor(
    val sampleRate: Int = 48_000,
    val channels: Int = 1,
) {
    init { require(sampleRate >= 18 && channels in 1..2) }

    @Volatile var settings = AudioMixerSettings()
    private val overlayLock = Any()
    private var overlaySamples: ShortArray? = null
    private var overlayCursor = 0

    /** Mixes a one-shot 48 kHz mono 16-bit PCM clip (e.g. stinger SFX) into the live stream audio. */
    fun playOverlayPcm(pcm: ShortArray) {
        synchronized(overlayLock) {
            overlaySamples = pcm
            overlayCursor = 0
        }
    }
    fun interface MeterListener {
        fun onLevels(rmsDb: Float, peakDb: Float, holdDb: Float)
    }

    @Volatile var onMeter: MeterListener? = null

    private val gainStep = 2.0 / max(1, sampleRate / 100)
    private val attack = 1 - exp(-1.0 / (sampleRate * 0.005))
    private val release = 1 - exp(-1.0 / (sampleRate * 0.120))
    private val gateAttack = 1 - exp(-1.0 / (sampleRate * 0.002))
    private var gain = 1.0
    private var envelope = 0.0
    private var gate = 1.0
    private var frames = 0
    private var power = 0.0
    private var peak = 0.0
    private var hold = -96f
    private var holdFrames = 0
    private val meterFrames = sampleRate / 18

    fun process(samples: ShortArray, count: Int = samples.size) {
        require(count in 0..samples.size && count % channels == 0)
        val config = settings
        val targetGain = if (config.muted) 0.0 else config.gainPercent.coerceIn(0, 200) / 100.0
        val threshold = 10.0.pow(config.gateThresholdDb.coerceIn(-96, 0) / 20.0)
        var offset = 0
        while (offset < count) {
            gain += (targetGain - gain).coerceIn(-gainStep, gainStep)
            if (config.gateEnabled) {
                var inputPeak = 0.0
                for (channel in 0 until channels) {
                    inputPeak = max(inputPeak, abs(samples[offset + channel] / 32768.0))
                }
                envelope += (inputPeak - envelope) * if (inputPeak > envelope) gateAttack else release
                val targetGate = if (envelope >= threshold) 1.0 else 0.0
                gate += (targetGate - gate) * if (targetGate > gate) attack else release
            } else {
                envelope = 0.0
                gate += (1.0 - gate) * attack
            }
            val sfxSample = synchronized(overlayLock) {
                val clip = overlaySamples
                if (clip != null && overlayCursor < clip.size) {
                    val sample = clip[overlayCursor++] / 32768.0
                    if (overlayCursor >= clip.size) overlaySamples = null
                    sample
                } else {
                    0.0
                }
            }
            repeat(channels) {
                val value = softLimit(samples[offset] / 32768.0 * gain * gate + sfxSample)
                samples[offset++] = (value * 32768).roundToInt().coerceIn(-32768, 32767).toShort()
                power += value * value
                peak = max(peak, abs(value))
            }
            if (++frames == meterFrames) {
                val peakDb = db(peak)
                if (peakDb >= hold) {
                    hold = peakDb
                    holdFrames = sampleRate / 2
                } else if (holdFrames > 0) {
                    holdFrames -= frames
                } else {
                    hold = max(peakDb, hold - 24f * frames / sampleRate)
                }
                onMeter?.onLevels(db(sqrt(power / (frames * channels))), peakDb, hold)
                frames = 0
                power = 0.0
                peak = 0.0
            }
        }
    }

    companion object {
        private fun db(value: Double) = (20 * log10(value)).toFloat().coerceAtLeast(-96f)

        internal fun softLimit(value: Double): Double {
            val magnitude = abs(value)
            if (magnitude <= 0.8) return value
            val excess = magnitude - 0.8
            return (0.8 + 0.2 * excess / (0.2 + excess)).withSign(value)
        }
    }
}
