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
    val droppedPackets: Long,
    val receivedAcks: Long,
)

/** Rate changes preserve the codec surface, timestamps, audio and transport session. */
class AdaptiveBitrateController(
    private val maxBitrate: Int,
    private val minBitrate: Int = maxOf(250_000, minOf(1_500_000, maxBitrate / 8)),
    private val latencyMs: Int = 120,
) {
    init { require(minBitrate > 0 && maxBitrate >= minBitrate) }
    var currentBitrate: Int = maxBitrate
        private set
    private var previous: SrtTelemetry? = null
    private var lastSampleMs = Long.MIN_VALUE
    private var lastChangeMs = Long.MIN_VALUE
    private var pressureMs = 0L
    private var lossMs = 0L
    private var cleanMs = 0L
    private var awaitingRefresh = false
    private var lastRefreshMs = Long.MIN_VALUE
    private var rateBeforeProbe = 0
    private var probeAfterMs = 0L

    /** One-shot hint. Wait for ACK progress and a drained queue before sending a large IDR. */
    var requestKeyframe = false
        private set

    fun update(sample: SrtTelemetry, nowMs: Long): Int? {
        requestKeyframe = false
        if (!sample.rttMs.isFinite() || sample.rttMs < 0 ||
            !sample.sendBufferMs.isFinite() || sample.sendBufferMs < 0 ||
            sample.sentPackets < 0 || sample.lostPackets < 0 ||
            sample.retransmittedPackets < 0 || sample.queuedBytes < 0 ||
            sample.droppedPackets < 0 || sample.receivedAcks < 0 || sample.sendBufferPackets < 0
        ) return null
        val old = previous
        if (old == null || old.sessionGeneration != sample.sessionGeneration ||
            sample.sentPackets < old.sentPackets || sample.lostPackets < old.lostPackets ||
            sample.retransmittedPackets < old.retransmittedPackets ||
            sample.droppedPackets < old.droppedPackets || sample.receivedAcks < old.receivedAcks
        ) {
            previous = sample
            lastSampleMs = nowMs
            pressureMs = 0
            lossMs = 0
            cleanMs = 0
            awaitingRefresh = false
            lastRefreshMs = Long.MIN_VALUE
            lastChangeMs = Long.MIN_VALUE
            rateBeforeProbe = 0
            probeAfterMs = 0
            return null
        }
        if (nowMs <= lastSampleMs || nowMs - lastSampleMs < POLL_MS) return null
        // A suspended worker must not turn one observation into several seconds of evidence.
        if (nowMs - lastSampleMs > 3 * POLL_MS) {
            pressureMs = 0
            lossMs = 0
            cleanMs = 0
        }
        previous = sample
        lastSampleMs = nowMs
        val sent = sample.sentPackets - old.sentPackets
        val loss = (sample.lostPackets - old.lostPackets).toDouble() / maxOf(1L, sent)
        val retransmits = (sample.retransmittedPackets - old.retransmittedPackets).toDouble() / maxOf(1L, sent)
        val dropped = sample.droppedPackets > old.droppedPackets
        val acked = sample.receivedAcks > old.receivedAcks
        // msSndBuf includes unacknowledged data. A higher RTT alone is not a growing queue.
        val backlog = sample.sendBufferMs >= latencyMs || sample.queuedBytes >= currentBitrate / 40
        val drained = sample.sendBufferMs < latencyMs * 0.6 && sample.queuedBytes < currentBitrate / 80
        pressureMs = if (backlog) pressureMs + POLL_MS else 0
        lossMs = if (loss >= 0.02 || retransmits >= 0.04) lossMs + POLL_MS else 0
        if (dropped || (pressureMs >= 400 && !acked)) awaitingRefresh = true
        if (awaitingRefresh && acked && drained && !dropped &&
            (lastRefreshMs == Long.MIN_VALUE || nowMs - lastRefreshMs >= 2_000)
        ) {
            requestKeyframe = true
            awaitingRefresh = false
            lastRefreshMs = nowMs
        }

        val healthy = sent > 0 && acked && !dropped && drained &&
            loss < 0.005 && retransmits < 0.01 && sample.rttMs < latencyMs
        cleanMs = if (healthy) cleanMs + POLL_MS else 0
        val sinceChange = if (lastChangeMs == Long.MIN_VALUE) Long.MAX_VALUE else nowMs - lastChangeMs
        // Back off quickly when packets miss their deadline. Give SRT time to repair
        // isolated losses, and avoid repeatedly probing a ceiling we just hit.
        val failedProbe = rateBeforeProbe > 0 && sinceChange < 2_000
        val next = when {
            (pressureMs >= 400 || dropped) && failedProbe -> rateBeforeProbe
            (pressureMs >= 400 || dropped) && sinceChange >= 600 ->
                maxOf(minBitrate, currentBitrate / 2)
            lossMs >= 1_600 && sinceChange >= 1_600 ->
                maxOf(minBitrate, currentBitrate / 4 * 3)
            cleanMs >= (if (rateBeforeProbe > 0) 1_200 else 2_000) && nowMs >= probeAfterMs ->
                minOf(maxBitrate.toLong(), currentBitrate.toLong() + currentBitrate / 4).toInt()
            else -> return null
        }
        if (next == currentBitrate) return null
        if (next < currentBitrate && failedProbe) {
            probeAfterMs = nowMs + 5_000
        }
        rateBeforeProbe = if (next > currentBitrate) currentBitrate else 0
        currentBitrate = next
        lastChangeMs = nowMs
        pressureMs = 0
        lossMs = 0
        cleanMs = 0
        return next
    }

    companion object {
        const val POLL_MS = 200L
    }
}
