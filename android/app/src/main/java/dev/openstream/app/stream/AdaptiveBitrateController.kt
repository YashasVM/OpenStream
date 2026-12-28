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
    val estimatedBandwidthMbps: Double = 0.0,
    val sendRateMbps: Double = 0.0,
    val srtDroppedPackets: Long = 0L,
    val queueDroppedFrames: Long = 0L,
    val needsKeyframe: Boolean = false,
)

data class AdaptiveDecision(
    val bitrate: Int? = null,
    val requestKeyframe: Boolean = false,
    val targetFps: Int? = null,
    val targetResolution: Pair<Int, Int>? = null,
)

/**
 * Low-latency GCC/BBR-inspired adaptive bitrate controller.
 *
 * Reacts in 250-600 ms to packet loss, RTT delay gradient, SRT send-buffer
 * growth, and native frame drops; drops all the way down to 250 kbps on poor
 * wireless links instead of starving and killing the session; requests instant
 * IDR recovery after drops; recommends dynamic FPS shedding at ultra-low
 * bitrates; and steps cleanly down/up a 16-aligned resolution ladder
 * (1080p -> 720p -> 480p -> 360p) over the same live SRT session.
 */
class AdaptiveBitrateController(
    private val maxBitrate: Int,
    private val minBitrate: Int = minOf(250_000, maxBitrate),
    initialBitrate: Int = maxBitrate,
    private val baseFps: Int = 30,
    private val lowFpsBitrateThreshold: Int = 900_000,
    private val baseWidth: Int = 0,
    private val baseHeight: Int = 0,
    supportedResolutions: List<Pair<Int, Int>>? = null,
) {
    init { require(minBitrate > 0 && maxBitrate >= minBitrate) }

    private data class ResolutionTier(val width: Int, val height: Int, val minGoodBps: Int)

    private val resolutionLadder: List<ResolutionTier> =
        buildResolutionLadder(baseWidth, baseHeight, supportedResolutions)
    private var currentResolutionIndex: Int = 0
    private var lowResSamples = 0
    private var highResSamples = 0
    private var lastResolutionChangeMs = Long.MIN_VALUE
    private var retryOneTier = false

    private fun canRestoreTier(tier: ResolutionTier): Boolean =
        maxBitrate >= tier.minGoodBps && currentBitrate >= minOf(maxBitrate, tier.minGoodBps * 3 / 2)

    /** Confirms that the encoder successfully switched to [width]x[height]. */
    fun commitResolution(width: Int, height: Int, nowMs: Long = lastSampleMs) {
        val idx = resolutionLadder.indexOfFirst { it.width == width && it.height == height }
        if (idx >= 0) {
            currentResolutionIndex = idx
            retryOneTier = false
            lowResSamples = 0
            highResSamples = 0
            lastResolutionChangeMs = nowMs
        }
    }

    /** Records a failed/rejected tier switch so ABR backs off before retrying. */
    fun rejectResolution(nowMs: Long = lastSampleMs) {
        retryOneTier = true
        lowResSamples = 0
        highResSamples = 0
        lastResolutionChangeMs = nowMs
    }

    var currentBitrate: Int = initialBitrate.coerceIn(minBitrate, maxBitrate)
        private set
    var currentTargetFps: Int = baseFps
        private set
    val currentResolution: Pair<Int, Int>?
        get() = resolutionLadder.getOrNull(currentResolutionIndex)?.let { it.width to it.height }
    var congestionCeilingBitrate: Int = maxBitrate
        private set

    private var previous: SrtTelemetry? = null
    private var lastSampleMs = Long.MIN_VALUE
    private var lastChangeMs = Long.MIN_VALUE
    private var lastKeyframeRequestMs = Long.MIN_VALUE
    private var healthySinceMs = Long.MIN_VALUE
    private var rateBeforeProbe = 0
    private var cleanProbes = 0
    private var retryProbeAfterMs = 0L
    private var badSamples = 0
    private var lowBitrateSamples = 0
    private var baselineRtt = Double.POSITIVE_INFINITY
    private var smoothedRtt = Double.NaN
    private var shiftedRttMs = 0.0
    private var shiftedSamples = 0
    private var restoreUntilMs = Long.MIN_VALUE
    private var previousSendBufferMs = 0.0
    private var windowSent = 0L
    private var windowLost = 0L
    private var windowRetrans = 0L

    fun update(sample: SrtTelemetry, nowMs: Long): Int? = evaluate(sample, nowMs).bitrate

    fun evaluate(sample: SrtTelemetry, nowMs: Long, safetyCap: Int? = null): AdaptiveDecision {
        if (!sample.rttMs.isFinite() || sample.rttMs < 0 ||
            !sample.sendBufferMs.isFinite() || sample.sendBufferMs < 0 ||
            sample.sentPackets < 0 || sample.lostPackets < 0 ||
            sample.retransmittedPackets < 0 || sample.queuedBytes < 0 ||
            sample.srtDroppedPackets < 0 || sample.queueDroppedFrames < 0 ||
            !sample.estimatedBandwidthMbps.isFinite() || sample.estimatedBandwidthMbps < 0 ||
            !sample.sendRateMbps.isFinite() || sample.sendRateMbps < 0
        ) return AdaptiveDecision()

        val old = previous
        if (old == null || old.sessionGeneration != sample.sessionGeneration ||
            sample.sentPackets < old.sentPackets || sample.lostPackets < old.lostPackets ||
            sample.retransmittedPackets < old.retransmittedPackets ||
            sample.srtDroppedPackets < old.srtDroppedPackets ||
            sample.queueDroppedFrames < old.queueDroppedFrames
        ) {
            previous = sample
            lastSampleMs = nowMs
            healthySinceMs = nowMs
            rateBeforeProbe = 0
            cleanProbes = 0
            retryProbeAfterMs = 0L
            badSamples = 0
            lowBitrateSamples = 0
            lowResSamples = 0
            highResSamples = 0
            baselineRtt = sample.rttMs.takeIf { it > 0 } ?: Double.POSITIVE_INFINITY
            smoothedRtt = sample.rttMs.takeIf { it > 0 } ?: Double.NaN
            shiftedSamples = 0
            restoreUntilMs = Long.MIN_VALUE
            previousSendBufferMs = sample.sendBufferMs
            windowSent = 0L
            windowLost = 0L
            windowRetrans = 0L
            return AdaptiveDecision()
        }

        if (nowMs <= lastSampleMs || nowMs - lastSampleMs < MIN_SAMPLE_INTERVAL_MS - POLL_JITTER_MS) {
            return AdaptiveDecision()
        }
        if (nowMs - lastSampleMs > 4 * MIN_SAMPLE_INTERVAL_MS) {
            // No delivery evidence while the ticker was suspended.
            shiftedSamples = 0
            restoreUntilMs = Long.MIN_VALUE
            highResSamples = 0
            cleanProbes = 0
            healthySinceMs = nowMs
        }
        previous = sample
        lastSampleMs = nowMs

        if (sample.rttMs > 0) {
            if (baselineRtt.isInfinite()) {
                baselineRtt = sample.rttMs
            } else {
                // Fast downward tracking of true min RTT, very slow upward drift for route changes.
                baselineRtt = if (sample.rttMs < baselineRtt) {
                    sample.rttMs
                } else {
                    baselineRtt + (sample.rttMs - baselineRtt) * 0.005
                }
            }
            smoothedRtt = if (smoothedRtt.isNaN()) sample.rttMs else smoothedRtt * 0.7 + sample.rttMs * 0.3
        }

        val sent = sample.sentPackets - old.sentPackets
        val lostDelta = sample.lostPackets - old.lostPackets
        val retransDelta = sample.retransmittedPackets - old.retransmittedPackets
        val srtDropsDelta = sample.srtDroppedPackets - old.srtDroppedPackets
        val queueDropsDelta = sample.queueDroppedFrames - old.queueDroppedFrames

        // Rolling loss window (>= 20 packets) prevents a single lost packet at
        // 500 kbps (~12 packets / 250 ms) from falsely registering as 8%+ loss.
        windowSent += sent
        windowLost += lostDelta
        windowRetrans += retransDelta
        val hasLossWindow = windowSent >= MIN_LOSS_WINDOW_PACKETS
        val loss = if (hasLossWindow) windowLost.toDouble() / windowSent else 0.0
        val retransmits = if (hasLossWindow) windowRetrans.toDouble() / windowSent else 0.0
        if (hasLossWindow) {
            windowSent = 0L
            windowLost = 0L
            windowRetrans = 0L
        }

        // A cap alone leaves the network target intact. Back off from the actual
        // output and avoid probing bandwidth the encoder cannot send.
        val rateLimit = safetyCap?.coerceIn(minBitrate, maxBitrate) ?: maxBitrate
        val effectiveRate = minOf(currentBitrate, rateLimit)
        val anyDrops = srtDropsDelta > 0 || queueDropsDelta > 0
        val estimatedCapBps = if (sample.estimatedBandwidthMbps > 0.2) {
            (sample.estimatedBandwidthMbps * 1_000_000.0 * 0.72).toLong()
        } else {
            Long.MAX_VALUE
        }
        // SRT includes unacknowledged flight time in msSndBuf. After roaming,
        // a higher but stable RTT can otherwise look like congestion for minutes.
        val headroom = estimatedCapBps != Long.MAX_VALUE && estimatedCapBps >= maxBitrate
        val shifted = sample.rttMs > maxOf(60.0, baselineRtt * 1.4) &&
            sent > 0 && lostDelta == 0L && retransDelta == 0L && !sample.needsKeyframe &&
            sample.queuedBytes < effectiveRate / 80 && sample.sendBufferMs <= sample.rttMs + 15.0
        val wasStable = nowMs - healthySinceMs >= FAST_RECOVERY_WINDOW_MS
        if (!shifted || anyDrops) {
            shiftedSamples = 0
            // A lone loss still gets the normal emergency cut. Only a previously
            // sustained full rate can be restored, after separate clean samples.
            restoreUntilMs = if (shifted && headroom && wasStable && effectiveRate == maxBitrate &&
                srtDropsDelta == 1L && queueDropsDelta == 0L
            ) nowMs + PROBE_SETTLE_MS else Long.MIN_VALUE
        } else {
            if (shiftedSamples == 0 || kotlin.math.abs(sample.rttMs - shiftedRttMs) > 8.0) {
                if (shiftedSamples > 0) restoreUntilMs = Long.MIN_VALUE
                shiftedRttMs = sample.rttMs
                shiftedSamples = 0
            }
            shiftedSamples++
            if (!headroom) restoreUntilMs = Long.MIN_VALUE
        }
        val confirmedShift = shiftedSamples >= 3
        if (confirmedShift) {
            baselineRtt = minOf(shiftedRttMs, sample.rttMs)
            smoothedRtt = baselineRtt
        }
        val holdRate = headroom && shiftedSamples > 0 &&
            (wasStable || shiftedSamples > 1 || nowMs <= restoreUntilMs)
        val flightRtt = if (holdRate) sample.rttMs else baselineRtt
        val expectedFlightMs = if (flightRtt.isFinite()) flightRtt * 1.15 else 0.0
        val excessBufferMs = maxOf(0.0, sample.sendBufferMs - expectedFlightMs)
        val sendBufferRising = sample.sendBufferMs > previousSendBufferMs + 15.0
        previousSendBufferMs = sample.sendBufferMs

        val severeQueueBytes = maxOf(64_000L, effectiveRate.toLong() / 8L / 4L)
        val moderateQueueBytes = maxOf(32_000L, effectiveRate.toLong() / 8L / 6L)
        val healthyQueueBytes = maxOf(16_000L, effectiveRate.toLong() / 8L / 10L)

        val severe = anyDrops || loss >= 0.06 || excessBufferMs >= 130.0 ||
            sample.queuedBytes >= severeQueueBytes ||
            (!baselineRtt.isInfinite() && sample.rttMs > maxOf(150.0, flightRtt * 3.0))

        val moderate = loss >= 0.015 || retransmits >= 0.035 || excessBufferMs >= 70.0 ||
            sample.queuedBytes >= moderateQueueBytes ||
            (!baselineRtt.isInfinite() && sample.rttMs > maxOf(75.0, flightRtt * 2.0))

        val earlyDelayWarning = (excessBufferMs >= 40.0 && sendBufferRising) ||
            (!baselineRtt.isInfinite() && !smoothedRtt.isNaN() &&
                smoothedRtt > maxOf(45.0, flightRtt * 1.55) && sendBufferRising)

        val healthy = sent > 0 && !anyDrops && !sample.needsKeyframe &&
            loss < 0.005 && retransmits < 0.01 &&
            excessBufferMs < 35.0 && sample.queuedBytes < healthyQueueBytes &&
            (baselineRtt.isInfinite() || sample.rttMs <= maxOf(60.0, baselineRtt * 1.4))

        val keyframeCooldown = if (sample.needsKeyframe) URGENT_KEYFRAME_COOLDOWN_MS else KEYFRAME_COOLDOWN_MS
        val shouldRequestKeyframe = (sample.needsKeyframe || anyDrops) &&
            (lastKeyframeRequestMs == Long.MIN_VALUE || nowMs - lastKeyframeRequestMs >= keyframeCooldown)
        if (shouldRequestKeyframe) {
            lastKeyframeRequestMs = nowMs
        }

        if (severe || moderate || earlyDelayWarning) {
            healthySinceMs = nowMs
            badSamples += 1
        } else {
            badSamples = 0
            if (!healthy) healthySinceMs = nowMs
        }

        val sinceChange = if (lastChangeMs == Long.MIN_VALUE) Long.MAX_VALUE else nowMs - lastChangeMs
        // Undo a recent increase at the first sign of queue growth. Severe
        // congestion still takes the normal emergency cut, even mid-probe.
        val failedProbe = rateBeforeProbe in 1 until effectiveRate && sinceChange <= PROBE_SETTLE_MS &&
            !severe && (moderate || earlyDelayWarning)
        val nextBitrate = when {
            confirmedShift && healthy && rateLimit == maxBitrate && nowMs <= restoreUntilMs && effectiveRate * 2L >= maxBitrate -> {
                restoreUntilMs = Long.MIN_VALUE
                congestionCeilingBitrate = maxBitrate
                maxBitrate
            }
            failedProbe -> {
                congestionCeilingBitrate = rateBeforeProbe
                retryProbeAfterMs = nowMs + PROBE_RETRY_MS
                rateBeforeProbe
            }
            severe && sinceChange >= PANIC_COOLDOWN_MS -> {
                congestionCeilingBitrate = minOf(congestionCeilingBitrate, (effectiveRate.toLong() * 85 / 100).toInt().coerceAtLeast(minBitrate))
                val halved = effectiveRate.toLong() / 2L
                minOf(halved, estimatedCapBps).coerceIn(minBitrate.toLong(), maxBitrate.toLong()).toInt()
            }
            moderate && badSamples >= 1 && sinceChange >= MODERATE_COOLDOWN_MS -> {
                congestionCeilingBitrate = minOf(congestionCeilingBitrate, (effectiveRate.toLong() * 92 / 100).toInt().coerceAtLeast(minBitrate))
                val cut = effectiveRate.toLong() * 72L / 100L
                minOf(cut, estimatedCapBps).coerceIn(minBitrate.toLong(), maxBitrate.toLong()).toInt()
            }
            earlyDelayWarning && badSamples >= 2 && sinceChange >= EARLY_COOLDOWN_MS -> {
                (effectiveRate.toLong() * 88L / 100L).coerceIn(minBitrate.toLong(), maxBitrate.toLong()).toInt()
            }
            healthy && currentBitrate < rateLimit && nowMs >= retryProbeAfterMs -> {
                val belowCeiling = currentBitrate < (congestionCeilingBitrate.toLong() * 85L / 100L)
                // Two clean increases give evidence the path has opened up.
                // Accelerate only with bandwidth headroom or no estimate.
                val acceleratedStep = maxOf(100_000L, currentBitrate.toLong() / 4L)
                val accelerate = cleanProbes >= 2 && currentBitrate + acceleratedStep <= estimatedCapBps
                val requiredHealthyMs = when {
                    accelerate -> OPEN_PATH_WINDOW_MS
                    belowCeiling -> FAST_RECOVERY_WINDOW_MS
                    else -> PROBE_RECOVERY_WINDOW_MS
                }
                if (nowMs - healthySinceMs >= requiredHealthyMs && sinceChange >= requiredHealthyMs) {
                    val step = if (accelerate) {
                        acceleratedStep
                    } else if (belowCeiling) {
                        maxOf(100_000L, currentBitrate.toLong() * 15L / 100L)
                    } else {
                        maxOf(75_000L, currentBitrate.toLong() * 6L / 100L)
                    }
                    val target = (currentBitrate.toLong() + step).coerceAtMost(rateLimit.toLong())
                    // If probing past the prior ceiling cleanly, gradually lift the ceiling.
                    if (target > congestionCeilingBitrate) {
                        congestionCeilingBitrate = target.toInt()
                    }
                    healthySinceMs = nowMs
                    target.toInt()
                } else {
                    currentBitrate
                }
            }
            else -> currentBitrate
        }

        if (!healthy || earlyDelayWarning) cleanProbes = 0
        val changedBitrate = if (nextBitrate != currentBitrate) {
            if (nextBitrate > currentBitrate) {
                rateBeforeProbe = currentBitrate
                cleanProbes++
            } else {
                rateBeforeProbe = 0
                cleanProbes = 0
            }
            currentBitrate = nextBitrate
            lastChangeMs = nowMs
            badSamples = 0
            nextBitrate
        } else {
            null
        }

        // Dynamic FPS hysteresis: require 3 consecutive starved samples (~750 ms)
        // before stepping down to 15 fps so brief camera whip-pans stay smooth at
        // full FPS, while sustained bandwidth collapse still doubles bits-per-frame.
        val nextFps = if (baseFps >= 24 && lowFpsBitrateThreshold > 0) {
            val lowFps = 15
            if (currentBitrate <= lowFpsBitrateThreshold) {
                lowBitrateSamples += 1
            } else {
                lowBitrateSamples = 0
            }
            when {
                currentTargetFps > lowFps && lowBitrateSamples >= LOW_FPS_SUSTAINED_SAMPLES -> {
                    currentTargetFps = lowFps
                    lowFps
                }
                currentTargetFps < baseFps && currentBitrate >= (lowFpsBitrateThreshold * 3 / 2) -> {
                    currentTargetFps = baseFps
                    baseFps
                }
                else -> null
            }
        } else {
            null
        }

        // Feature #3: Seamless mid-stream dynamic resolution ladder with strict
        // hysteresis (2.0 s starved step-down, 5.0 s healthy step-up, 6 s cooldown).
        val nextResolution: Pair<Int, Int>? = if (resolutionLadder.size > 1) {
            val currentTier = resolutionLadder[currentResolutionIndex]
            val canStepDown = currentResolutionIndex + 1 < resolutionLadder.size
            val canStepUp = currentResolutionIndex > 0
            val sinceResChange = if (lastResolutionChangeMs == Long.MIN_VALUE) {
                Long.MAX_VALUE
            } else {
                nowMs - lastResolutionChangeMs
            }

            if (canStepDown && currentBitrate < currentTier.minGoodBps) {
                lowResSamples += 1
                highResSamples = 0
            } else if (canStepUp && healthy && canRestoreTier(resolutionLadder[currentResolutionIndex - 1])) {
                highResSamples += 1
                lowResSamples = 0
            } else {
                lowResSamples = 0
                highResSamples = 0
            }

            when {
                canStepDown && lowResSamples >= RES_STEP_DOWN_SAMPLES && sinceResChange >= RES_CHANGE_COOLDOWN_MS -> {
                    // Propose the lower tier without mutating currentResolutionIndex
                    // until the caller confirms commitResolution() after encoder swap.
                    lowResSamples = 0
                    highResSamples = 0
                    resolutionLadder[currentResolutionIndex + 1].let { it.width to it.height }
                }
                canStepUp && highResSamples >= RES_STEP_UP_SAMPLES && sinceResChange >= RES_CHANGE_COOLDOWN_MS -> {
                    lowResSamples = 0
                    highResSamples = 0
                    // Avoid rebuilding the codec at every intermediate size on
                    // a recovered path. A rejected jump retries one tier next.
                    val next = if (retryOneTier) currentResolutionIndex - 1 else
                        (0 until currentResolutionIndex).first { canRestoreTier(resolutionLadder[it]) }
                    resolutionLadder[next].let { it.width to it.height }
                }
                else -> null
            }
        } else {
            null
        }

        return AdaptiveDecision(
            bitrate = changedBitrate,
            requestKeyframe = shouldRequestKeyframe,
            targetFps = nextFps,
            targetResolution = nextResolution,
        )
    }

    companion object {
        private const val MIN_SAMPLE_INTERVAL_MS = 250L
        // The ticker schedules every 250 ms, but worker dispatch varies by a few ms.
        // Rejecting a 249 ms interval delays loss feedback until the next tick.
        private const val POLL_JITTER_MS = 15L
        private const val MIN_LOSS_WINDOW_PACKETS = 20L
        private const val PANIC_COOLDOWN_MS = 350L
        private const val MODERATE_COOLDOWN_MS = 600L
        private const val EARLY_COOLDOWN_MS = 800L
        private const val PROBE_SETTLE_MS = 1_500L
        private const val PROBE_RETRY_MS = 5_000L
        private const val OPEN_PATH_WINDOW_MS = 750L
        private const val FAST_RECOVERY_WINDOW_MS = 1_500L
        private const val PROBE_RECOVERY_WINDOW_MS = 2_500L
        private const val KEYFRAME_COOLDOWN_MS = 600L
        private const val URGENT_KEYFRAME_COOLDOWN_MS = 300L
        private const val LOW_FPS_SUSTAINED_SAMPLES = 3
        private const val RES_STEP_DOWN_SAMPLES = 8
        private const val RES_STEP_UP_SAMPLES = 20
        private const val RES_CHANGE_COOLDOWN_MS = 6_000L

        private fun buildResolutionLadder(
            baseWidth: Int,
            baseHeight: Int,
            supportedResolutions: List<Pair<Int, Int>>? = null,
        ): List<ResolutionTier> {
            if (baseWidth < 640 || baseHeight < 360) return emptyList()
            val allowed = supportedResolutions?.toSet()
            val candidates = listOf(
                ResolutionTier(1920, 1080, 1_400_000),
                ResolutionTier(1280, 720, 700_000),
                ResolutionTier(848, 480, 380_000),
                ResolutionTier(640, 360, 0),
            )
            val ladder = mutableListOf(ResolutionTier(baseWidth, baseHeight, when {
                baseHeight >= 1080 -> 1_400_000
                baseHeight >= 720 -> 700_000
                baseHeight >= 480 -> 380_000
                else -> 0
            }))
            for (tier in candidates) {
                if (tier.height < baseHeight && tier.width <= baseWidth &&
                    (allowed == null || (tier.width to tier.height) in allowed)
                ) {
                    ladder.add(tier)
                }
            }
            return ladder
        }
    }
}
