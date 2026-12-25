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

    @Test fun severeCongestionCutsImmediatelyAndRecoversQuickly() {
        val control = AdaptiveBitrateController(4_000_000)
        assertNull(control.update(sample(0, true), 0))
        // Immediate 50% panic drop on severe loss/buffer within 300ms
        assertEquals(2_000_000, control.update(sample(1, true), 300))
        // Cooldown prevents double cut within 350ms (250ms poll interval met at 550ms)
        assertNull(control.update(sample(2, true), 550))
        // Second panic drop after both 250ms poll interval and 350ms panic cooldown
        assertEquals(1_000_000, control.update(sample(3, true), 850))
        // Healthy samples trigger brisk recovery after 1.5s
        assertNull(control.update(sample(4), 1200))
        assertNull(control.update(sample(5), 2100))
        val recovered = control.update(sample(6), 2800)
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
        for (n in 0..6) controller.update(sample(n), n * 250L)
        assertEquals(4_600_000, controller.currentBitrate)
        assertEquals(4_000_000, controller.update(sample(7).copy(sendBufferMs = 90.0), 1750))
        for (n in 8..26) assertNull(controller.update(sample(n), n * 250L))
        assertEquals(4_240_000, controller.update(sample(27), 6750))
    }

    @Test fun severeDropsStillTakePriorityDuringAProbe() {
        val controller = AdaptiveBitrateController(12_000_000, initialBitrate = 4_000_000)
        for (n in 0..7) controller.update(sample(n), n * 250L)
        assertEquals(2_300_000, controller.update(sample(8, srtDrops = 1), 2000))
    }

    @Test fun acceleratedGrowthNeedsHeadroomAndContinuousFeedback() {
        val controller = AdaptiveBitrateController(12_000_000, initialBitrate = 4_000_000)
        for (n in 0..12) controller.update(sample(n), n * 250L)
        assertEquals(5_290_000, controller.currentBitrate)
        for (n in 13..15) assertNull(controller.update(sample(n, estBwMbps = 6.0), n * 250L))
        assertNull(controller.update(sample(16), 6000))
        assertEquals(5_290_000, controller.currentBitrate)
    }
}
