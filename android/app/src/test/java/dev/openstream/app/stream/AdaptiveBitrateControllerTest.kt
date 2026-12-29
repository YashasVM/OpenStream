package dev.openstream.app.stream

import org.junit.Assert.*
import org.junit.Test

class AdaptiveBitrateControllerTest {
    private fun sample(
        n: Int,
        loss: Boolean = false,
        session: Long = 1,
        srtDrops: Long = 0,
        queueDrops: Long = 0,
        estBwMbps: Double = 0.0,
    ) = SrtTelemetry(
        sessionGeneration = session,
        sentPackets = n * 100L,
        lostPackets = if (loss) n * 10L else 0,
        retransmittedPackets = if (loss) n * 8L else 0,
        rttMs = 20.0,
        sendBufferMs = if (loss) 160.0 else 10.0,
        queuedBytes = 0,
        sendBufferPackets = 0,
        estimatedBandwidthMbps = estBwMbps,
        sendRateMbps = 0.0,
        srtDroppedPackets = srtDrops,
        queueDroppedFrames = queueDrops,
    )

    @Test fun congestionCutsTheThermallyLimitedOutputAndSurvivesCooling() {
        val max = 8_000_000
        val policy = ThermalSafety()
        val video = SafetyBitrate(max)
        val control = AdaptiveBitrateController(max)
        val applied = mutableListOf<Int>()
        control.evaluate(sample(0), 0)
        policy.sample(4, null, null, 100)
        assertTrue(video.limit(policy.bitrateCap(max, true), applied::add))

        val decision = control.evaluate(sample(1, srtDrops = 1), 300, video.cap)
        assertEquals(1_000_000, decision.bitrate)
        assertTrue(video.request(requireNotNull(decision.bitrate), applied::add))
        assertTrue(video.limit(null, applied::add))
        assertEquals(listOf(2_000_000, 1_000_000), applied)
        assertEquals(1_700_000, control.congestionCeilingBitrate)
    }

    @Test fun capDuringProbePreventsRollbackAboveActualOutput() {
        val control = AdaptiveBitrateController(8_000_000, initialBitrate = 4_000_000)
        for (i in 0..6) control.evaluate(sample(i), i * 250L)
        assertTrue(control.currentBitrate > 4_000_000)
        val busy = sample(9).copy(sendBufferMs = 100.0)
        assertEquals(1_700_000, control.evaluate(busy, 2250, 2_000_000).bitrate)
        for (i in 10..60) control.evaluate(sample(i), i * 250L, 2_000_000)
        assertEquals(2_000_000, control.currentBitrate)
    }

    @Test fun severeCongestionCutsImmediatelyAndRecoversQuickly() {
        val control = AdaptiveBitrateController(4_000_000)
        assertNull(control.update(sample(0, true), 0))
        // Immediate 50% panic drop on severe loss/buffer within 300ms
        assertEquals(2_000_000, control.update(sample(1, true), 300))
        // Cooldown prevents double cut within 350ms (250ms poll interval met at 550ms)
        assertNull(control.update(sample(2, true), 550))
        // Second panic drop after both 250ms poll interval and 350ms panic cooldown
        assertEquals(1_000_000, control.update(sample(3, true), 850))
        // Recovery can start after 750 ms of clear flight and delivery.
        assertNull(control.update(sample(4), 1200))
        assertNull(control.update(sample(5), 1500))
        val recovered = control.update(sample(6), 1950)
        assertNotNull(recovered)
        assertTrue(recovered!! > 1_000_000)
    }

    @Test fun dropsAllTheWayToLowBandwidthFloorAndRequestsKeyframeOnDrop() {
        val control = AdaptiveBitrateController(12_000_000, baseFps = 30, lowFpsBitrateThreshold = 1_100_000)
        control.evaluate(sample(0), 0)
        var t = 400L
        var n = 1
        var sawKeyframe = false
        var sawLowFps = false
        repeat(10) {
            val decision = control.evaluate(sample(n, loss = true, queueDrops = n.toLong()), t)
            if (decision.requestKeyframe) sawKeyframe = true
            if (decision.targetFps == 15) sawLowFps = true
            t += 400L
            n++
        }
        assertEquals(250_000, control.currentBitrate)
        assertTrue("Expected keyframe recovery request on drop", sawKeyframe)
        assertTrue("Expected dynamic FPS step-down at low bitrate", sawLowFps)
    }

    @Test fun floorAndSessionResetAndFastPollingAreSafe() {
        val control = AdaptiveBitrateController(1_000_000, 750_000)
        control.update(sample(0, true), 0)
        assertNull(control.update(sample(1, true), 100))
        assertEquals(750_000, control.update(sample(2, true), 400))
        for (n in 3..10) assertNull(control.update(sample(n, true), n * 500L))
        assertNull(control.update(sample(0, session = 2), 6000))
        assertEquals(750_000, control.currentBitrate)
        assertNull(control.update(sample(1).copy(rttMs = Double.NaN), 6500))
    }

    @Test fun slightlyEarlyPollStillSeesDropsWithoutCountingRapidDuplicates() {
        val control = AdaptiveBitrateController(4_000_000)
        control.evaluate(sample(0), 0)
        val dropped = sample(1, queueDrops = 1)
        assertFalse(control.evaluate(dropped, 100).requestKeyframe)
        assertEquals(4_000_000, control.currentBitrate)
        assertTrue(control.evaluate(dropped, 248).requestKeyframe)
        assertEquals(2_000_000, control.currentBitrate)
        assertFalse(control.evaluate(dropped, 250).requestKeyframe)
    }

    @Test fun idleTrafficCannotTriggerRecovery() {
        val control = AdaptiveBitrateController(4_000_000)
        control.update(sample(0, true), 0)
        assertEquals(2_000_000, control.update(sample(1, true), 400))
        for (n in 2..20) assertNull(control.update(sample(1, true).copy(sendBufferMs = 10.0), n * 1000L))
        assertEquals(2_000_000, control.currentBitrate)
    }

    @Test fun stalledSenderStillReactsToQueuePressure() {
        val control = AdaptiveBitrateController(4_000_000)
        val blocked = sample(0).copy(queuedBytes = 200_000)
        assertNull(control.update(blocked, 0))
        assertEquals(2_000_000, control.update(blocked, 400))
    }

    @Test fun dynamicResolutionLadderStepsDownOnSustainedStarvationAndStepsUpWhenHealthy() {
        val control = AdaptiveBitrateController(
            maxBitrate = 6_000_000,
            baseFps = 30,
            baseWidth = 1920,
            baseHeight = 1080,
        )
        assertEquals(1920 to 1080, control.currentResolution)
        control.evaluate(sample(0), 0)
        var t = 400L
        var n = 1
        var steppedTo720 = false
        repeat(15) {
            val d = control.evaluate(sample(n, loss = true, queueDrops = n.toLong()), t)
            if (d.targetResolution == (1280 to 720)) {
                steppedTo720 = true
                control.commitResolution(1280, 720, t)
            }
            t += 400L
            n++
        }
        assertTrue("Expected dynamic step-down to 720p under sustained collapse", steppedTo720)
        assertEquals(1280 to 720, control.currentResolution)
    }

    @Test fun cleanPathRegainsFullQualityAfterADeepFade() {
        val controller = AdaptiveBitrateController(12_000_000, initialBitrate = 250_000)
        for (n in 0..96) controller.evaluate(sample(n), n * 250L)
        assertEquals(12_000_000, controller.currentBitrate)
    }

    @Test fun queueGrowthRevertsRecentProbeAndDelaysRetry() {
        val controller = AdaptiveBitrateController(12_000_000, initialBitrate = 4_000_000)
        for (n in 0..3) controller.update(sample(n), n * 250L)
        assertEquals(4_800_000, controller.currentBitrate)
        assertEquals(4_000_000, controller.update(sample(4).copy(sendBufferMs = 90.0), 1000))
        for (n in 5..11) assertNull(controller.update(sample(n), n * 250L))
        assertEquals(4_320_000, controller.update(sample(12), 3000))
    }

    @Test fun severeDropsStillTakePriorityDuringAProbe() {
        val controller = AdaptiveBitrateController(12_000_000, initialBitrate = 4_000_000)
        for (n in 0..3) controller.update(sample(n), n * 250L)
        val probedRate = controller.currentBitrate
        assertEquals(probedRate / 2, controller.update(sample(4, srtDrops = 1), 1000))
    }

    @Test fun lowEstimateDelaysAccelerationAndATickerGapResetsCleanEvidence() {
        val controller = AdaptiveBitrateController(12_000_000, initialBitrate = 4_000_000)
        for (n in 0..6) controller.update(sample(n, estBwMbps = 6.0), n * 250L)
        assertEquals(5_760_000, controller.currentBitrate)
        assertEquals(6_912_000, controller.update(sample(9, estBwMbps = 6.0), 2250))
        assertNull(controller.update(sample(10), 6000))
        assertEquals(6_912_000, controller.currentBitrate)
        for (n in 11..28) controller.update(sample(n, estBwMbps = 6.0), 6000 + (n - 10) * 250L)
        assertEquals(12_000_000, controller.currentBitrate)
    }

    private fun roamSample(n: Int, drops: Long = 0, capacity: Double = 24.0): SrtTelemetry {
        val rtt = if (n < 16) 15.0 else 90.0 + (n % 4 - 2)
        return sample(n, srtDrops = drops, estBwMbps = capacity).copy(rttMs = rtt, sendBufferMs = rtt)
    }

    @Test fun stableLongerRoutePreservesQualityWhenCapacityIsAvailable() {
        val control = AdaptiveBitrateController(12_000_000, baseWidth = 1920, baseHeight = 1080)
        for (n in 0..80) assertEquals(AdaptiveDecision(), control.evaluate(roamSample(n), n * 250L))
    }

    @Test fun singleRoamingDropRecoversInStepsAfterThreeCleanMeasurements() {
        val control = AdaptiveBitrateController(12_000_000)
        for (n in 0..15) control.update(roamSample(n), n * 250L)
        val cut = control.evaluate(roamSample(16, 1), 4000)
        assertEquals(6_000_000, cut.bitrate)
        assertTrue(cut.requestKeyframe)
        for (n in 17..18) assertNull(control.update(roamSample(n, 1), n * 250L))
        assertEquals(7_200_000, control.update(roamSample(19, 1), 4750))
        for (n in 20..28) control.update(roamSample(n, 1), n * 250L)
        assertEquals(12_000_000, control.currentBitrate)
    }

    @Test fun persistentPressureOrMissingFeedbackPreventsFullRecovery() {
        for (mode in listOf("queue", "native", "rising", "loss", "low estimate", "gap", "session")) {
            val control = AdaptiveBitrateController(12_000_000)
            for (n in 0..16) control.update(roamSample(n, if (n == 16) 1 else 0), n * 250L)
            for (n in 17..20) {
                val sample = roamSample(n, 1)
                val disturbed = when (mode) {
                    "queue" -> sample.copy(sendBufferMs = 300.0)
                    "native" -> sample.copy(queuedBytes = 500_000)
                    "rising" -> sample.copy(sendBufferMs = sample.rttMs * 1.25 + 70 + (n - 17) * 25)
                    "loss" -> sample.copy(lostPackets = (n - 16) * 10L, retransmittedPackets = (n - 16) * 8L)
                    "low estimate" -> sample.copy(estimatedBandwidthMbps = 3.0)
                    "session" -> sample.copy(sessionGeneration = 2)
                    else -> sample
                }
                control.update(disturbed, n * 250L + if (mode == "gap") 1500L else 0L)
                assertTrue(mode, control.currentBitrate < 12_000_000)
            }
            if (mode in listOf("queue", "native", "rising", "loss")) {
                assertTrue(mode, control.currentBitrate < 6_000_000)
            }
        }
    }

    @Test fun missingEstimateAllowsMeasuredRecovery() {
        val control = AdaptiveBitrateController(12_000_000)
        for (n in 0..19) control.update(roamSample(n, if (n >= 16) 1 else 0, 0.0), n * 250L)
        assertEquals(7_200_000, control.currentBitrate)
        for (n in 20..48) {
            control.update(roamSample(n, 1, 0.0), n * 250L)
            assertTrue(control.currentBitrate >= 6_000_000)
        }
        assertEquals(12_000_000, control.currentBitrate)
    }

    @Test fun recoveredCapacitySkipsIntermediateEncoderRebuildsAndRetriesRejectedJump() {
        val control = AdaptiveBitrateController(12_000_000, baseWidth = 1920, baseHeight = 1080)
        control.commitResolution(640, 360, 0)
        for (n in 0..23) assertNull(control.evaluate(sample(n), n * 250L).targetResolution)
        assertEquals(1920 to 1080, control.evaluate(sample(24), 6000).targetResolution)
        assertEquals(640 to 360, control.currentResolution)
        control.rejectResolution(6000)
        for (n in 25..47) assertNull(control.evaluate(sample(n), n * 250L).targetResolution)
        assertEquals(848 to 480, control.evaluate(sample(48), 12000).targetResolution)
    }

    @Test fun cappedProfileCanRestoreOnlyAnAffordableSupportedResolution() {
        for ((rate, expected) in listOf(4_000_000 to (1920 to 1080), 2_000_000 to (1280 to 720))) {
            val control = AdaptiveBitrateController(rate, baseWidth = 1920, baseHeight = 1080,
                supportedResolutions = listOf(1280 to 720, 640 to 360))
            control.commitResolution(640, 360, 0)
            for (n in 0..23) control.evaluate(sample(n), n * 250L)
            assertEquals(expected, control.evaluate(sample(24), 6000).targetResolution)
        }
    }
}
