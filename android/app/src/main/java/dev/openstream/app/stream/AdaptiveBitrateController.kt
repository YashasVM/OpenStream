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

/** Adapts to sender-side congestion and restores quality after sustained clean delivery. */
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
        maxBitrate >= tier.minGoodBps && currentBitrate >= minOf(maxBitrate, tier.minGoodBps * 5 / 4)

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
    private var highFpsSamples = 0
    private var previousExcessBufferMs = 0.0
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
            highFpsSamples = 0
            previousExcessBufferMs = maxOf(0.0, sample.sendBufferMs - sample.rttMs * 1.25)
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
            rateBeforeProbe = 0
            badSamples = 0
            lowBitrateSamples = 0
            highFpsSamples = 0
            lowResSamples = 0
            highResSamples = 0
            cleanProbes = 0
            healthySinceMs = nowMs
        }
        previous = sample
        lastSampleMs = nowMs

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
            (sample.estimatedBandwidthMbps * 850_000.0).toLong()
        } else {
            Long.MAX_VALUE
        }
        // msSndBuf includes packets in flight. Use the current RTT to account
        // for delayed ACKs on Wi-Fi. RTT by itself says nothing about capacity.
        val excessBufferMs = maxOf(0.0, sample.sendBufferMs - sample.rttMs * 1.25)
        val sendBufferRising = excessBufferMs > previousExcessBufferMs + 15.0
        previousExcessBufferMs = excessBufferMs

        val severeQueueBytes = maxOf(64_000L, effectiveRate.toLong() / 8L / 4L)
        val moderateQueueBytes = maxOf(32_000L, effectiveRate.toLong() / 8L / 6L)
        val healthyQueueBytes = maxOf(16_000L, effectiveRate.toLong() / 8L / 10L)

        val severe = anyDrops || loss >= 0.06 || excessBufferMs >= 130.0 ||
            sample.queuedBytes >= severeQueueBytes
        val moderate = loss >= 0.015 || retransmits >= 0.035 || excessBufferMs >= 60.0 ||
            sample.queuedBytes >= moderateQueueBytes
        val earlyDelayWarning = excessBufferMs >= 40.0 && sendBufferRising

        val healthy = sent > 0 && !anyDrops && !sample.needsKeyframe &&
            lostDelta == 0L && retransDelta == 0L && loss < 0.005 && retransmits < 0.01 &&
            excessBufferMs < 35.0 && sample.queuedBytes < healthyQueueBytes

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
        val probing = rateBeforeProbe in 1 until effectiveRate && sinceChange <= PROBE_SETTLE_MS
        val failedProbe = probing && !severe && (moderate || earlyDelayWarning)
        val nextBitrate = when {
            failedProbe -> {
                congestionCeilingBitrate = rateBeforeProbe
                retryProbeAfterMs = nowMs + PROBE_RETRY_MS
                rateBeforeProbe
            }
            severe && (probing || sinceChange >= PANIC_COOLDOWN_MS) -> {
                congestionCeilingBitrate = minOf(congestionCeilingBitrate, (effectiveRate.toLong() * 85 / 100).toInt().coerceAtLeast(minBitrate))
                val halved = effectiveRate.toLong() / 2L
                minOf(halved, estimatedCapBps).coerceIn(minBitrate.toLong(), maxBitrate.toLong()).toInt()
            }
            moderate && (badSamples >= 2 || loss >= 0.015 || excessBufferMs >= 75.0) && sinceChange >= MODERATE_COOLDOWN_MS -> {
                congestionCeilingBitrate = minOf(congestionCeilingBitrate, (effectiveRate.toLong() * 92 / 100).toInt().coerceAtLeast(minBitrate))
                val cut = effectiveRate.toLong() * 85L / 100L
                minOf(cut, estimatedCapBps).coerceIn(minBitrate.toLong(), maxBitrate.toLong()).toInt()
            }
            earlyDelayWarning && badSamples >= 2 && sinceChange >= EARLY_COOLDOWN_MS -> {
                (effectiveRate.toLong() * 88L / 100L).coerceIn(minBitrate.toLong(), maxBitrate.toLong()).toInt()
            }
            healthy && currentBitrate < rateLimit && nowMs >= retryProbeAfterMs -> {
                val belowCeiling = currentBitrate < congestionCeilingBitrate * 0.85
                val acceleratedStep = maxOf(150_000L, currentBitrate.toLong() / 3L)
                // A packet-pair estimate is advisory. Sustained clean probes can
                // reopen a path even if that estimate still reflects the old link.
                val accelerate = cleanProbes >= 2 &&
                    (currentBitrate + acceleratedStep <= estimatedCapBps || cleanProbes >= 4)
                val requiredHealthyMs = when {
                    accelerate || belowCeiling -> FAST_RECOVERY_WINDOW_MS
                    else -> PROBE_RECOVERY_WINDOW_MS
                }
                if (nowMs - healthySinceMs >= requiredHealthyMs && sinceChange >= requiredHealthyMs) {
                    val step = when {
                        accelerate -> acceleratedStep
                        belowCeiling -> maxOf(150_000L, currentBitrate.toLong() / 5L)
                        else -> maxOf(75_000L, currentBitrate.toLong() * 8L / 100L)
                    }
                    val target = (currentBitrate.toLong() + step).coerceAtMost(rateLimit.toLong())
                    // Credit the previous probe after a clean window. The ceiling
                    // controls the speed of recovery and never caps the bitrate.
                    congestionCeilingBitrate = maxOf(congestionCeilingBitrate, currentBitrate)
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

        // Give 60 fps fewer frames first. Preserve 30 fps at smaller sizes
        // until even that would spread too few bits across each frame.
        val fullFpsBitrate = (resolutionLadder.firstOrNull()?.minGoodBps ?: 3_200_000) * 2L
        val lowFps = when {
            baseFps < 24 || lowFpsBitrateThreshold <= 0 -> baseFps
            currentBitrate <= lowFpsBitrateThreshold -> 15
            baseFps > 30 && currentBitrate < fullFpsBitrate -> 30
            else -> baseFps
        }
        val restoredFps = when {
            baseFps > 30 && maxBitrate >= fullFpsBitrate &&
                currentBitrate >= minOf(maxBitrate.toLong(), fullFpsBitrate * 5 / 4) -> baseFps
            currentBitrate >= lowFpsBitrateThreshold * 3L / 2 -> minOf(baseFps, 30)
            else -> currentTargetFps
        }
        lowBitrateSamples = if (lowFps < currentTargetFps) lowBitrateSamples + 1 else 0
        highFpsSamples = if (restoredFps > currentTargetFps && healthy) highFpsSamples + 1 else 0
        val nextFps = when {
            lowBitrateSamples >= LOW_FPS_SUSTAINED_SAMPLES -> lowFps
            highFpsSamples >= RES_STEP_UP_SAMPLES -> restoredFps
            else -> null
        }
        if (nextFps != null) {
            currentTargetFps = nextFps
            lowBitrateSamples = 0
            highFpsSamples = 0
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
        private const val PROBE_RETRY_MS = 2_000L
        private const val FAST_RECOVERY_WINDOW_MS = 750L
        private const val PROBE_RECOVERY_WINDOW_MS = 1_500L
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
            val longEdge = maxOf(baseWidth, baseHeight)
            val shortEdge = minOf(baseWidth, baseHeight)
            if (longEdge < 640 || shortEdge < 360) return emptyList()
            val portrait = baseHeight > baseWidth
            val allowed = supportedResolutions?.toSet()
            val candidates = if (portrait) {
                listOf(
                    ResolutionTier(1080, 1920, 3_200_000),
                    ResolutionTier(720, 1280, 1_400_000),
                    ResolutionTier(480, 848, 650_000),
                    ResolutionTier(360, 640, 0),
                )
            } else {
                listOf(
                    ResolutionTier(1920, 1080, 3_200_000),
                    ResolutionTier(1280, 720, 1_400_000),
                    ResolutionTier(848, 480, 650_000),
                    ResolutionTier(640, 360, 0),
                )
            }
            val ladder = mutableListOf(ResolutionTier(baseWidth, baseHeight, when {
                shortEdge >= 1080 -> 3_200_000
                shortEdge >= 720 -> 1_400_000
                shortEdge >= 480 -> 650_000
                else -> 0
            }))
            for (tier in candidates) {
                val tierLong = maxOf(tier.width, tier.height)
                val tierShort = minOf(tier.width, tier.height)
                if (tierShort < shortEdge && tierLong <= longEdge &&
                    (allowed == null || (tier.width to tier.height) in allowed)
                ) {
                    ladder.add(tier)
                }
            }
            return ladder
        }
    }
}
