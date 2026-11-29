package dev.openstream.app.stream

/** Cumulative SRT counters, sampled without clearing the native statistics. */
data class SrtTelemetry(
    val sessionGeneration: Long,
    val sentPackets: Long,
    val lostPackets: Long,
    val retransmittedPackets: Long,
    val rttMs: Double,
    val sendBufferMs: Double,
    val queuedBytes: Long,
    val sendBufferPackets: Int,
)

/** Rate changes preserve the codec surface, timestamps, audio and transport session. */
class AdaptiveBitrateController(
    private val maxBitrate: Int,
    private val minBitrate: Int = maxOf(250_000, maxBitrate / 4),
) {
    init { require(minBitrate > 0 && maxBitrate >= minBitrate) }
    val maxBitrateBps: Int get() = maxBitrate
    val minBitrateBps: Int get() = minBitrate
    var externalCapBitrate: Int? = null
        private set
    val effectiveMaxBitrate: Int
        get() = externalCapBitrate?.coerceIn(minBitrate, maxBitrate) ?: maxBitrate
    var currentBitrate: Int = maxBitrate
        private set
    var lastCongested: Boolean = false
        private set
    var lastLossRatio: Double = 0.0
        private set
    var lastRetransmitRatio: Double = 0.0
        private set
    var lastRttMs: Double = 0.0
        private set
    var lastSendBufferMs: Double = 0.0
        private set
    private var previous: SrtTelemetry? = null
    private var lastSampleMs = Long.MIN_VALUE
    private var lastChangeMs = Long.MIN_VALUE
    private var badSamples = 0
    private var goodSamples = 0
    private var baselineRtt = Double.POSITIVE_INFINITY
    var thermallyThrottled: Boolean = false
        private set

    /**
     * Applies or clears a live external bitrate cap (for example from the OBS
     * multi-cam Wi-Fi bandwidth budget coordinator) while honoring [minBitrate]
     * and [maxBitrate]. Returns the new target bitrate when the encoder should
     * step down immediately; clearing a cap lets normal ABR recovery ramp up.
     */
    fun setExternalCap(capBps: Int?): Int? {
        if (capBps == null) {
            externalCapBitrate = null
            return null
        }
        val clampedCap = capBps.coerceIn(minBitrate, maxBitrate)
        externalCapBitrate = clampedCap
        if (currentBitrate > clampedCap) {
            currentBitrate = clampedCap
            goodSamples = 0
            return currentBitrate
        }
        return null
    }

    fun update(sample: SrtTelemetry, nowMs: Long, batteryTemperatureC: Double? = null): Int? {
        if (!sample.rttMs.isFinite() || sample.rttMs < 0 ||
            !sample.sendBufferMs.isFinite() || sample.sendBufferMs < 0 ||
            sample.sentPackets < 0 || sample.lostPackets < 0 ||
            sample.retransmittedPackets < 0 || sample.queuedBytes < 0
        ) return null
        val old = previous
        if (old == null || old.sessionGeneration != sample.sessionGeneration ||
            sample.sentPackets < old.sentPackets || sample.lostPackets < old.lostPackets ||
            sample.retransmittedPackets < old.retransmittedPackets
        ) {
            previous = sample
            lastSampleMs = nowMs
            badSamples = 0
            goodSamples = 0
            lastCongested = false
            lastLossRatio = 0.0
            lastRetransmitRatio = 0.0
            lastRttMs = sample.rttMs
            lastSendBufferMs = sample.sendBufferMs
            baselineRtt = sample.rttMs.takeIf { it > 0 } ?: Double.POSITIVE_INFINITY
            thermallyThrottled = false
            return null
        }
        if (nowMs <= lastSampleMs || nowMs - lastSampleMs < 800) return null
        previous = sample
        lastSampleMs = nowMs
        if (sample.rttMs > 0) baselineRtt = minOf(baselineRtt, sample.rttMs)
        val temp = batteryTemperatureC?.takeIf { it.isFinite() }
        if (temp != null) {
            if (temp >= THERMAL_THROTTLE_ENTER_C) {
                thermallyThrottled = true
            } else if (temp <= THERMAL_THROTTLE_EXIT_C) {
                thermallyThrottled = false
            }
        }
        val thermalCeiling = if (thermallyThrottled) {
            val factor = if (temp != null && temp >= THERMAL_CRITICAL_C) 0.5 else 0.7
            maxOf(minBitrate, (maxBitrate.toLong() * factor).toInt())
        } else {
            maxBitrate
        }
        val sent = sample.sentPackets - old.sentPackets
        val loss = (sample.lostPackets - old.lostPackets).toDouble() / maxOf(1L, sent)
        val retransmits = (sample.retransmittedPackets - old.retransmittedPackets).toDouble() / maxOf(1L, sent)
        val congested = loss >= 0.02 || retransmits >= 0.04 || sample.sendBufferMs >= 120 ||
            sample.queuedBytes >= currentBitrate / 8 / 5 ||
            sample.rttMs > maxOf(120.0, baselineRtt * 2.5)
        val healthy = !thermallyThrottled && sent > 0 && loss < 0.005 && retransmits < 0.01 && sample.sendBufferMs < 60 &&
            sample.queuedBytes < currentBitrate / 8 / 10 &&
            sample.rttMs <= maxOf(80.0, baselineRtt * 1.5)
        lastCongested = congested
        lastLossRatio = loss
        lastRetransmitRatio = retransmits
        lastRttMs = sample.rttMs
        lastSendBufferMs = sample.sendBufferMs
        badSamples = if (congested) badSamples + 1 else 0
        goodSamples = if (healthy) goodSamples + 1 else 0
        val externalCeiling = effectiveMaxBitrate
        if (currentBitrate > externalCeiling) {
            currentBitrate = externalCeiling
            lastChangeMs = nowMs
            goodSamples = 0
            return currentBitrate
        }
        val ceiling = minOf(externalCeiling, thermalCeiling)
        if (lastChangeMs != Long.MIN_VALUE && nowMs - lastChangeMs < 3000) return null
        val next = when {
            currentBitrate > ceiling -> maxOf(minBitrate, minOf(ceiling, (currentBitrate.toLong() * 3 / 4).toInt()))
            badSamples >= 2 -> maxOf(minBitrate, (currentBitrate.toLong() * 3 / 4).toInt())
            goodSamples >= 8 -> minOf(ceiling.toLong(), currentBitrate.toLong() + maxOf(100_000, currentBitrate / 12)).toInt()
            else -> currentBitrate
        }
        if (next == currentBitrate) return null
        currentBitrate = next
        lastChangeMs = nowMs
        badSamples = 0
        goodSamples = 0
        return next
    }

    companion object {
        const val THERMAL_THROTTLE_ENTER_C = 43.0
        const val THERMAL_THROTTLE_EXIT_C = 40.0
        const val THERMAL_CRITICAL_C = 46.0
    }
}
