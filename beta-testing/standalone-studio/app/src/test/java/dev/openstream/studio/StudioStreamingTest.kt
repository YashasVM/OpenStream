package dev.openstream.studio

import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.os.PowerManager
import dev.openstream.studio.encoder.EncodedAccessUnit
import dev.openstream.studio.encoder.EncoderTuningAttempt
import dev.openstream.studio.encoder.EncoderTuningTier
import dev.openstream.studio.encoder.avcLevelFor
import dev.openstream.studio.encoder.videoEncoderTuningAttempts
import dev.openstream.studio.irl.AdaptiveBitratePolicy
import dev.openstream.studio.irl.LiveAudioParams
import dev.openstream.studio.irl.LiveDelayCache
import dev.openstream.studio.irl.LiveHud
import dev.openstream.studio.irl.LivePlatform
import dev.openstream.studio.irl.LiveQuality
import dev.openstream.studio.irl.LiveSettings
import dev.openstream.studio.irl.LiveStatus
import dev.openstream.studio.irl.LiveTimeline
import dev.openstream.studio.irl.MediaClockSample
import dev.openstream.studio.irl.PcRelayDiskQueue
import dev.openstream.studio.irl.PcRelayPairing
import dev.openstream.studio.irl.SenderHealth
import dev.openstream.studio.irl.SrtStatsSampler
import dev.openstream.studio.irl.StreamLook
import dev.openstream.studio.irl.rtmpQueueLowWatermark
import dev.openstream.studio.irl.rtmpQueueThreshold
import dev.openstream.studio.irl.senderHealth
import dev.openstream.studio.irl.streamLook
import dev.openstream.studio.stream.SrtPublisherStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioStreamingTest {
    @Test fun isolatedJitterAndDropsLeaveBitrateAlone() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        policy.sample(true, 20, 1) { error("Isolated pressure must not change bitrate") }
        now += 1_000
        policy.sample(false, 0, 0) { error("Queue has drained") }
        now += 1_000
        assertEquals(8_000_000, policy.sample(true, 20, 0) { error("New isolated sample") })
    }

    @Test fun sustainedPressureStepsDownAndDrainedQueueRecoversPromptly() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        policy.sample(true, 20, 0) { true }
        now = 1_000
        assertEquals(6_800_000, policy.sample(true, 20, 0) { true })
        now = 2_000
        assertEquals(6_800_000, policy.sample(true, 20, 0) { error("Cooldown") })
        now = 3_000
        policy.sample(false, 0, 0) { true }
        now = 8_000
        assertEquals(7_600_000, policy.sample(false, 0, 0) { true })
        now = 11_000
        assertEquals(8_000_000, policy.sample(false, 0, 0) { true })
    }

    @Test fun rejectedCodecChangeKeepsAppliedRateAndReconnectClearsPressure() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        policy.sample(true, 20, 0) { true }
        now = 1_000
        assertEquals(8_000_000, policy.sample(true, 20, 0) { false })
        policy.resetObservations()
        now = 5_000
        assertEquals(8_000_000, policy.sample(true, 20, 0) { error("First sample since reconnect") })
    }

    @Test fun persistentCongestionDoesNotCollapseBitrate() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(8_000_000) { now }
        repeat(12) {
            policy.sample(true, 20, 1) { true }
            now += 3_000
        }
        assertEquals(4_000_000, policy.current)
    }

    @Test fun queueThresholdAccountsForVideoCadenceAndAac() {
        assertEquals(20, rtmpQueueThreshold(30, LiveAudioParams()))
        assertEquals(27, rtmpQueueThreshold(60, LiveAudioParams()))
        assertEquals(8, rtmpQueueThreshold(30, LiveAudioParams(enabled = false)))
    }

    @Test fun senderHealthUsesFreshDropsAndDetectsEncoderLag() {
        val hud = LiveHud(
            status = LiveStatus.Live(0), fps = 30, targetFps = 30,
            targetBitrate = 8_000_000, currentBitrate = 8_000_000, sentBitrate = 8_128_000,
            statsSampled = true, droppedFrames = 5,
        )
        assertEquals(SenderHealth.OK, hud.senderHealth())
        assertEquals(SenderHealth.WAITING, hud.copy(statsSampled = false).senderHealth())
        assertEquals(SenderHealth.WAITING, hud.copy(status = LiveStatus.Reconnecting(1, "Network")).senderHealth())
        assertEquals(SenderHealth.CONGESTED, hud.copy(congested = true).senderHealth())
        assertEquals(SenderHealth.CONGESTED, hud.copy(currentBitrate = 6_800_000).senderHealth())
        assertEquals(SenderHealth.LAGGING, hud.copy(droppedThisSample = 1).senderHealth())
        assertEquals(SenderHealth.LAGGING, hud.copy(fps = 15).senderHealth())
    }

    @Test fun framePacerKeepsTimestampsOnGridThroughJitterAndSkipsMissedSlots() {
        val pacer = StudioFramePacer()
        val start = 1_000_000_000L
        assertEquals(start, pacer.frameAt(start, 30))
        assertEquals(34L, pacer.delayMillis(start))
        assertEquals(start + 33_333_333, pacer.frameAt(start + 35_000_000, 30))
        assertEquals(start + 133_333_333, pacer.frameAt(start + 150_000_000, 30))
        assertEquals(start + 175_000_000, pacer.frameAt(start + 175_000_000, 15))
    }

    @Test fun avcFallbackAndThermalPolicyPreserveQuality() {
        assertEquals(6_000_000, LiveQuality.P1080.bitrate(LivePlatform.TWITCH))
        val high = CodecProfileLevel.AVCProfileHigh
        val main = CodecProfileLevel.AVCProfileMain
        assertEquals(
            listOf(
                EncoderTuningAttempt(high, EncoderTuningTier.FULL, includeLevel = true),
                EncoderTuningAttempt(high, EncoderTuningTier.CORE, includeLevel = true),
                EncoderTuningAttempt(high, EncoderTuningTier.CORE, includeLevel = false),
                EncoderTuningAttempt(high, EncoderTuningTier.MINIMAL, includeLevel = false),
                EncoderTuningAttempt(main, EncoderTuningTier.CORE, includeLevel = true),
                EncoderTuningAttempt(main, EncoderTuningTier.CORE, includeLevel = false),
                EncoderTuningAttempt(main, EncoderTuningTier.MINIMAL, includeLevel = false),
                EncoderTuningAttempt(null, EncoderTuningTier.MINIMAL, includeLevel = false),
            ),
            videoEncoderTuningAttempts(high),
        )
        assertEquals(1080, ThermalPolicy.at(2).primaryHeight)
        assertEquals(720, ThermalPolicy.at(3).primaryHeight)
    }

    @Test fun recordingCacheBuffersTargetDelayPausesOnCongestionAndResumesOnKeyframe() {
        val cache = LiveDelayCache(targetDelayMs = 5_000L, maxBufferMs = 15_000L)
        fun frame(ptsMs: Long, key: Boolean = false) = EncodedAccessUnit(
            data = ByteArray(1024),
            presentationTimeUs = ptsMs * 1_000L,
            flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
        fun sample(ms: Long) = MediaClockSample(monotonicUs = ms * 1_000L + 5_000L, boottimeUs = ms * 1_000L + 50_000_000L)
        cache.enqueue(frame(0, key = true), isVideo = true, nowMs = 0L, clockSample = sample(0L))
        cache.enqueue(frame(1_000, key = false), isVideo = true, nowMs = 1_000L, clockSample = sample(1_000L))

        // Stalled encoder (only 1s of real media span even when wall clock is 8s) must NOT falsely prime.
        assertTrue(cache.drainReady(nowMs = 8_000L, transportConnected = true, transportCongested = false).isEmpty())
        assertFalse(cache.snapshot().primed)

        // Feed real media up to 5s span.
        cache.enqueue(frame(2_000, key = true), isVideo = true, nowMs = 2_000L, clockSample = sample(2_000L))
        cache.enqueue(frame(2_020, key = false), isVideo = false, nowMs = 2_020L, clockSample = sample(2_020L))
        cache.enqueue(frame(5_000, key = false), isVideo = true, nowMs = 5_000L, clockSample = sample(5_000L))

        // At 5s real media span, primes and drains frames <= now - 5s.
        val ready = cache.drainReady(nowMs = 5_000L, transportConnected = true, transportCongested = false)
        assertEquals(1, ready.size)
        assertEquals(0L, ready[0].capturedAtMs)
        assertTrue(cache.snapshot().primed)

        // Congestion pauses draining without dropping frames.
        assertTrue(cache.drainReady(nowMs = 7_000L, transportConnected = true, transportCongested = true).isEmpty())

        // Reconnect trims leading non-keyframe (1_000ms) and resumes cleanly on keyframe (2_000ms),
        // preserving exact A/V sync via the capture-time MediaClockSample even 15s later.
        cache.enqueue(frame(7_500, key = false), isVideo = true, nowMs = 7_500L, clockSample = sample(7_500L))
        cache.onTransportReconnected()
        val resumed = buildList {
            addAll(cache.drainReady(nowMs = 17_000L, transportConnected = true, transportCongested = false))
            addAll(cache.drainReady(nowMs = 17_016L, transportConnected = true, transportCongested = false))
        }
        assertEquals(2, resumed.size) // 2_000ms video IDR + 2_020ms audio (paced across 16ms ticks)
        assertEquals(2_000L, resumed[0].capturedAtMs)
        val timeline = LiveTimeline { sample(17_000L) }
        val vPts = timeline.video(resumed[0].unit.presentationTimeUs, keyframe = true, sample = resumed[0].clockSample)
        val aPts = timeline.audio(resumed[1].unit.presentationTimeUs, sample = resumed[1].clockSample)
        assertEquals(0L, vPts)
        assertEquals(20_000L, aPts)
        assertEquals(LiveQuality.P1080_60.bitrate(LivePlatform.YOUTUBE), 18_000_000)
        assertEquals(5, LiveSettings(cacheSeconds = 3).normalizedCacheSeconds)
        assertEquals(20, LiveSettings(cacheSeconds = 40).normalizedCacheSeconds)

        // StreamLook classifies crisp, degrading, and bad streams clearly for the HUD.
        val goodHud = LiveHud(
            status = LiveStatus.Live(0), fps = 30, targetFps = 30, cameraFps = 30,
            targetBitrate = 10_000_000, currentBitrate = 10_000_000, sentBitrate = 10_000_000,
            statsSampled = true, cachePrimed = true,
        )
        assertEquals(StreamLook.GOOD, goodHud.streamLook())
        assertEquals(StreamLook.DEGRADING, goodHud.copy(congested = true).streamLook())
        assertEquals(StreamLook.BAD, goodHud.copy(droppedThisSample = 2).streamLook())
        assertEquals(StreamLook.BAD, goodHud.copy(cameraFps = 18).streamLook())
    }

    @Test fun persistentCrossTickPacerPreventsBurstingAt110PercentCatchup() {
        val cache = LiveDelayCache(targetDelayMs = 5_000L, maxBufferMs = 60_000L)
        fun unit(ptsUs: Long, key: Boolean = false) = EncodedAccessUnit(
            data = ByteArray(1024),
            presentationTimeUs = ptsUs,
            flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
        fun sample(us: Long) = MediaClockSample(monotonicUs = us, boottimeUs = us)

        // Enqueue 12 seconds of 60fps video + ~47fps AAC (7s excess backlog past 5s target).
        var videoPtsUs = 0L
        var audioPtsUs = 0L
        var frameIdx = 0
        while (videoPtsUs <= 12_000_000L) {
            cache.enqueue(unit(videoPtsUs, key = frameIdx % 120 == 0), isVideo = true, nowMs = videoPtsUs / 1_000L, clockSample = sample(videoPtsUs))
            while (audioPtsUs <= videoPtsUs) {
                cache.enqueue(unit(audioPtsUs), isVideo = false, nowMs = audioPtsUs / 1_000L, clockSample = sample(audioPtsUs))
                audioPtsUs += 21_333L
            }
            videoPtsUs += 16_667L
            frameIdx++
        }
        assertTrue(cache.snapshot().backlogMs >= 6_900L)

        // Simulate 4 seconds of 16ms drain ticks at 1.10x catch-up.
        var wallMs = 12_000L
        var firstVideoUs = Long.MIN_VALUE
        var lastVideoUs = Long.MIN_VALUE
        repeat(250) { // 250 * 16ms = 4,000ms wall time
            val drained = cache.drainReady(
                nowMs = wallMs,
                transportConnected = true,
                transportCongested = false,
                maxFrames = 16,
                catchupRatePercent = 110,
            )
            for (e in drained) {
                if (e.isVideo) {
                    if (firstVideoUs == Long.MIN_VALUE) firstVideoUs = e.mediaPtsUs
                    lastVideoUs = e.mediaPtsUs
                }
            }
            wallMs += 16L
        }
        val drainedMediaMs = (lastVideoUs - firstVideoUs) / 1_000L
        // 4,000ms wall * 1.10x = 4,400ms media (must stay tightly around 4.4s, never 5.3s-8.3s burst!).
        assertTrue("Expected ~4400ms drained, got ${drainedMediaMs}ms", drainedMediaMs in 4_250L..4_550L)
    }

    @Test fun gopEvictionAlignsAudioAndKeepsLiveTimelineContinuous() {
        val cache = LiveDelayCache(targetDelayMs = 2_000L, maxBufferMs = 4_000L)
        fun unit(ms: Long, key: Boolean = false) = EncodedAccessUnit(
            data = ByteArray(1024),
            presentationTimeUs = ms * 1_000L,
            flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
        fun sample(ms: Long) = MediaClockSample(monotonicUs = ms * 1_000L, boottimeUs = ms * 1_000L)

        // Enqueue 0..2s to prime, drain first IDR at 0ms.
        for (ms in 0L..2_000L step 1_000L) {
            cache.enqueue(unit(ms, key = ms % 2_000L == 0L), isVideo = true, nowMs = ms, clockSample = sample(ms))
        }
        val timeline = LiveTimeline { sample(2_000L) }
        val first = cache.drainReady(nowMs = 2_000L, transportConnected = true, transportCongested = false)
        assertEquals(1, first.size)
        assertEquals(0L, timeline.video(first[0].unit.presentationTimeUs, keyframe = true, sample = first[0].clockSample))

        // Stall transport and push 3s..7s to force GOP eviction past 4s maxBufferMs.
        for (ms in 3_000L..7_000L step 1_000L) {
            cache.enqueue(unit(ms - 100L), isVideo = false, nowMs = ms, clockSample = sample(ms))
            cache.enqueue(unit(ms, key = ms % 2_000L == 0L), isVideo = true, nowMs = ms, clockSample = sample(ms))
        }
        assertTrue(cache.snapshot().droppedGops >= 1L)

        // Next drained frame carries discontinuityUs so LiveTimeline doesn't jump +3000ms.
        val afterEviction = cache.drainReady(nowMs = 7_000L, transportConnected = true, transportCongested = false)
        assertTrue(afterEviction.isNotEmpty())
        val entry = afterEviction.first()
        assertTrue(entry.isVideo)
        assertTrue("Expected positive discontinuityUs, got ${entry.discontinuityUs}", entry.discontinuityUs > 0L)
        timeline.adjustForDiscontinuity(entry.discontinuityUs)
        val rebased = timeline.video(entry.unit.presentationTimeUs, keyframe = true, sample = entry.clockSample)!!
        assertEquals(1_000_000L, rebased) // 1s after 0ms instead of jumping to 4s!
    }

    @Test fun delayAwareAbrWaitsForEvidenceAndRecoversAboveFiveQueuedFrames() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(
            target = 10_000_000,
            minimum = 2_000_000,
            sustainSamples = 2,
            stepCooldownMs = 3_000L,
            recoveryHoldMs = 5_000L,
            recoveryStepPercent = 10,
            recoveryQueueLimit = rtmpQueueLowWatermark(27), // 10 frames
            audioAndOverheadBps = 292_000L,
            clock = { now },
        )
        // First sustained drop steps down.
        policy.sample(congested = true, queuedFrames = 30, newDrops = 0, measuredSentBitrate = 6_000_000) { true }
        now = 1_000L
        val firstCut = policy.sample(congested = true, queuedFrames = 30, newDrops = 0, measuredSentBitrate = 6_000_000) { true }
        assertEquals(7_000_000, firstCut)

        // While awaitingChangeEvidence = true (previous cut still inside 10s cache), MUST NOT cut again!
        now = 5_000L
        assertEquals(firstCut, policy.sample(congested = true, queuedFrames = 30, newDrops = 0, awaitingChangeEvidence = true) { error("Must wait for evidence") })
        now = 9_000L
        assertEquals(firstCut, policy.sample(congested = true, queuedFrames = 30, newDrops = 0, awaitingChangeEvidence = true) { error("Must wait for evidence") })

        // Imminent overflow (urgentDownshift = true) bypasses evidence wait (respecting cooldown).
        now = 10_000L
        val urgentCut = policy.sample(
            congested = true,
            queuedFrames = 30,
            newDrops = 0,
            measuredSentBitrate = 4_000_000,
            awaitingChangeEvidence = true,
            urgentDownshift = true,
        ) { true }
        assertTrue("Urgent downshift must cut below $firstCut, got $urgentCut", urgentCut < firstCut)

        // Recovery succeeds even when queuedFrames = 8 (above old hardcoded 5, below lowWatermark 10).
        now = 15_000L
        policy.sample(congested = false, queuedFrames = 8, newDrops = 0, awaitingChangeEvidence = false) { true }
        now = 20_000L
        assertEquals(urgentCut + 1_000_000, policy.sample(congested = false, queuedFrames = 8, newDrops = 0, awaitingChangeEvidence = false) { true })
    }

    @Test fun largeGapThermal15FpsPacerCarriesDebtAndNeverExceeds110Percent() {
        val cache = LiveDelayCache(targetDelayMs = 2_000L, maxBufferMs = 60_000L)
        fun unit(ptsUs: Long, key: Boolean = false) = EncodedAccessUnit(
            data = ByteArray(1024),
            presentationTimeUs = ptsUs,
            flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
        fun sample(us: Long) = MediaClockSample(monotonicUs = us, boottimeUs = us)

        // Enqueue 10 seconds of 15fps video-only (66.67ms frame spacing > 50ms credit cap).
        var ptsUs = 0L
        var idx = 0
        while (ptsUs <= 10_000_000L) {
            cache.enqueue(unit(ptsUs, key = idx % 30 == 0), isVideo = true, nowMs = ptsUs / 1_000L, clockSample = sample(ptsUs))
            ptsUs += 66_667L
            idx++
        }

        // Simulate 4 seconds of 16ms ticks at 1.10x catch-up.
        var wallMs = 10_000L
        var firstUs = Long.MIN_VALUE
        var lastUs = Long.MIN_VALUE
        repeat(250) {
            for (e in cache.drainReady(wallMs, transportConnected = true, transportCongested = false, catchupRatePercent = 110)) {
                if (firstUs == Long.MIN_VALUE) firstUs = e.mediaPtsUs
                lastUs = e.mediaPtsUs
            }
            wallMs += 16L
        }
        val drainedMs = (lastUs - firstUs) / 1_000L
        // 4,000ms wall * 1.10x = 4,400ms (must NOT burst to 1.39x / ~5,560ms!).
        assertTrue("Expected <= 4600ms drained at 15fps, got ${drainedMs}ms", drainedMs in 4_000L..4_600L)
    }

    @Test fun fullClearFollowedByGopEvictionDoesNotDoubleCountDiscontinuity() {
        val cache = LiveDelayCache(targetDelayMs = 2_000L, maxBufferMs = 4_000L)
        fun unit(ms: Long, key: Boolean = false) = EncodedAccessUnit(
            data = ByteArray(1024),
            presentationTimeUs = ms * 1_000L,
            flags = if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
        fun sample(ms: Long) = MediaClockSample(monotonicUs = ms * 1_000L, boottimeUs = ms * 1_000L)

        // Prime at 0..2s and drain 0ms IDR.
        for (ms in 0L..2_000L step 1_000L) {
            cache.enqueue(unit(ms, key = ms == 0L), isVideo = true, nowMs = ms, clockSample = sample(ms))
        }
        val first = cache.drainReady(2_000L, transportConnected = true, transportCongested = false)
        assertEquals(1, first.size)

        // Push non-keyframes to 6s -> triggers full clear (no second IDR), recording origin = 1_000ms.
        for (ms in 3_000L..6_000L step 1_000L) {
            cache.enqueue(unit(ms, key = false), isVideo = true, nowMs = ms, clockSample = sample(ms))
        }
        // Now push IDRs at 7s, 9s, 11s, 13s so another GOP eviction happens before draining.
        for (ms in 7_000L..13_000L step 2_000L) {
            cache.enqueue(unit(ms, key = true), isVideo = true, nowMs = ms, clockSample = sample(ms))
        }
        val resumed = cache.drainReady(13_000L, transportConnected = true, transportCongested = false)
        assertTrue(resumed.isNotEmpty())
        val entry = resumed.first()
        // Retained IDR is 9_000ms, origin was 1_000ms -> exact 8_000ms discontinuity (NOT 10_000ms!).
        assertEquals(9_000_000L, entry.mediaPtsUs)
        assertEquals(8_000_000L, entry.discontinuityUs)
    }

    @Test fun srtPeekCongestedDoesNotThrottleHealthyInFlightLink() {
        val sampler = SrtStatsSampler(previousNs = 0L)
        sampler.sample(SrtPublisherStats(sentBytes = 0, bufferedPackets = 0, queuedAccessUnits = 0), nowNs = 1_000_000_000L)
        // Normal 100ms-RTT in-flight packets (e.g. 40 unacked packets, 2 queued AUs, 0 drops) must NOT pause drain.
        assertFalse(sampler.peekCongested(SrtPublisherStats(sentBytes = 500_000, bufferedPackets = 40, queuedAccessUnits = 2)))
        // Genuine local send-queue buildup (>= 24 AUs) DOES pause drain.
        assertTrue(sampler.peekCongested(SrtPublisherStats(sentBytes = 500_000, bufferedPackets = 40, queuedAccessUnits = 24)))
    }

    @Test fun pcRelayPairingAllowsHttpsAndTailscaleOrLanHttpAndValidatesBitrate() {
        val token = "a".repeat(64)
        val session = "123e4567-e89b-42d3-a456-426614174000"
        val tailscaleUrl = "openstreamirl://pair?relay=http%3A%2F%2F100.64.12.34%3A8790&session=$session&token=$token"
        val parsed = PcRelayPairing.parse(tailscaleUrl)
        assertEquals("http://100.64.12.34:8790/api/sessions/$session", parsed.base)
        assertEquals(8_000_000, LiveQuality.P1080.bitrate(LivePlatform.PC_RELAY))
        assertEquals(tailscaleUrl, LiveSettings(platform = LivePlatform.PC_RELAY, server = tailscaleUrl, key = "").publishUrl())

        // Short URL validation (with or without https:// prefix).
        assertEquals(
            "https://irl.yash0.in/p/k7m2p9x4",
            LiveSettings(platform = LivePlatform.PC_RELAY, server = "irl.yash0.in/p/k7m2p9x4", key = "").publishUrl(),
        )
        val shortParsed = PcRelayPairing.parseShortLink("https://irl.yash0.in/p/k7m2p9x4")
        assertEquals("https://irl.yash0.in/api/pair/k7m2p9x4", shortParsed.resolveUrl)

        // Public plain HTTP must be rejected.
        var rejected = false
        try {
            PcRelayPairing.parse("openstreamirl://pair?relay=http%3A%2F%2Fexample.com%3A8790&session=$session&token=$token")
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("Public plain HTTP relay should be rejected", rejected)

        // DiskQueue round-trip append -> head -> acknowledge.
        val dir = java.nio.file.Files.createTempDirectory("pc-relay-test").toFile()
        try {
            val queue = PcRelayDiskQueue(dir)
            queue.begin(parsed, "run-1")
            queue.append(ByteArray(188 * 4) { 0x47 }, durationMs = 2_000L, captureTimeMs = 1_000L)
            assertEquals(1, queue.pendingCount())
            assertEquals(2_000L, queue.pendingDurationMs())
            val head = queue.head()!!
            assertEquals(0L, head.sequence)
            assertEquals(2_000L, head.durationMs)
            queue.acknowledge(0L)
            assertEquals(0, queue.pendingCount())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun throughputGuidedAbrConvergesToMobileLinkAndRecoversFast() {
        var now = 0L
        val policy = AdaptiveBitratePolicy(
            target = 18_000_000,
            minimum = 3_000_000,
            sustainSamples = 2,
            stepCooldownMs = 3_000L,
            recoveryHoldMs = 4_000L,
            recoveryStepPercent = 15,
            clock = { now },
        )
        // Sustained congestion on a 10 Mbps mobile tower guides bitrate down smoothly.
        policy.sample(congested = true, queuedFrames = 30, newDrops = 0, measuredSentBitrate = 10_000_000) { true }
        now = 1_000L
        val stepped = policy.sample(congested = true, queuedFrames = 30, newDrops = 0, measuredSentBitrate = 10_000_000) { true }
        // Guided step-down capped at 70% of current (12.6 Mbps) so it converges faster than 85% (15.3 Mbps) without cliff-dropping.
        assertEquals(12_600_000, stepped)

        // Recovery after queue clears steps up by 15% of target (+2.7 Mbps).
        now = 4_000L
        policy.sample(congested = false, queuedFrames = 0, newDrops = 0, measuredSentBitrate = 12_600_000) { true }
        now = 8_000L
        val recovered = policy.sample(congested = false, queuedFrames = 0, newDrops = 0, measuredSentBitrate = 12_600_000) { true }
        assertEquals(15_300_000, recovered)
    }

    @Test fun avcLevelMatchesResolutionAndThermalPreviewShedsEarly() {
        assertEquals(CodecProfileLevel.AVCLevel41, avcLevelFor(1920, 1080, 30))
        assertEquals(CodecProfileLevel.AVCLevel42, avcLevelFor(1920, 1080, 60))
        assertEquals(CodecProfileLevel.AVCLevel32, avcLevelFor(1280, 720, 60))
        assertEquals(CodecProfileLevel.AVCLevel31, avcLevelFor(1280, 720, 30))

        assertEquals(30, StudioCanvas.previewFpsForThermal(PowerManager.THERMAL_STATUS_NONE))
        assertEquals(24, StudioCanvas.previewFpsForThermal(PowerManager.THERMAL_STATUS_LIGHT))
        assertEquals(15, StudioCanvas.previewFpsForThermal(PowerManager.THERMAL_STATUS_MODERATE))
    }
}
