package dev.openstream.app.stream

import org.junit.Assert.*
import org.junit.Test

class AdaptiveBitrateControllerTest {
    private val control = AdaptiveBitrateController(12_000_000)
    private fun sample(n: Int, buffer: Double = 15.0, drops: Long = 0, acks: Long = n.toLong()) =
        SrtTelemetry(1, n * 100L, 0, 0, 15.0, buffer, 0, 0, drops, acks)

    @Test fun isolatedSpikeAndRepairedLossPreserveQuality() {
        control.update(sample(0), 0)
        assertNull(control.update(sample(1, 180.0).copy(lostPackets = 5, retransmittedPackets = 5), 200))
        for (n in 2..30) {
            assertNull(control.update(sample(n).copy(lostPackets = 5, retransmittedPackets = 5), n * 200L))
            assertFalse(control.requestKeyframe)
        }
        assertEquals(12_000_000, control.currentBitrate)
    }

    @Test fun sustainedLossWithoutQueuePressureBacksOffMoreGently() {
        for (n in 0..7) assertNull(control.update(sample(n).copy(lostPackets = n * 3L), n * 200L))
        assertEquals(9_000_000, control.update(sample(8).copy(lostPackets = 24), 1600))
    }

    @Test fun sustainedPressureReachesWifiFloorAndRespectsCooldown() {
        for (n in 0..25) {
            val rate = control.update(sample(n, 180.0), n * 200L)
            when (n) {
                2 -> assertEquals(6_000_000, rate)
                5 -> assertEquals(3_000_000, rate)
                8 -> assertEquals(1_500_000, rate)
                else -> assertNull(rate)
            }
        }
    }

    @Test fun stalledNativeQueueHonorsExplicitFloorAndIgnoresFastSamples() {
        val capped = AdaptiveBitrateController(4_000_000, 3_000_000)
        val blocked = sample(0).copy(queuedBytes = 200_000)
        for (time in listOf(0L, 100L, 200L, 300L)) assertNull(capped.update(blocked, time))
        assertEquals(3_000_000, capped.update(blocked, 400))
        for (n in 3..20) assertNull(capped.update(blocked, n * 200L))
    }

    @Test fun droppedPacketsTriggerOneRefreshOnlyAfterDeliveryResumes() {
        control.update(sample(0), 0)
        assertEquals(6_000_000, control.update(sample(1, 250.0, drops = 3, acks = 0), 200))
        assertFalse(control.requestKeyframe)
        control.update(sample(2, drops = 3, acks = 0), 400)
        assertFalse(control.requestKeyframe)
        control.update(sample(3, drops = 3), 600)
        assertTrue(control.requestKeyframe)
        control.update(sample(4, drops = 3), 800)
        assertFalse(control.requestKeyframe)
        control.update(sample(5, drops = 4), 1000)
        for (n in 6..12) {
            control.update(sample(n, drops = 4), n * 200L)
            assertFalse(control.requestKeyframe)
        }
        control.update(sample(13, drops = 4), 2600)
        assertTrue(control.requestKeyframe)
    }

    @Test fun blackoutRecoveryRequestsAnIdrEvenWithoutSenderDrops() {
        control.update(sample(0), 0)
        for (n in 1..4) {
            control.update(sample(n, buffer = n * 200.0, acks = 0), n * 200L)
            assertFalse(control.requestKeyframe)
        }
        control.update(sample(5), 1000)
        assertTrue(control.requestKeyframe)
    }

    @Test fun healthyTrafficRestoresFullRateAndStopsAtTarget() {
        control.update(sample(0), 0)
        control.update(sample(1, drops = 1), 200)
        for (n in 2..40) control.update(sample(n, drops = 1), n * 200L)
        assertEquals(12_000_000, control.currentBitrate)
    }

    @Test fun failedProbeReturnsToWorkingRateAndWaits() {
        control.update(sample(0), 0)
        control.update(sample(1, drops = 1), 200)
        for (n in 2..10) assertNull(control.update(sample(n, drops = 1), n * 200L))
        assertEquals(7_500_000, control.update(sample(11, drops = 1), 2200))
        assertEquals(6_000_000, control.update(sample(12, drops = 2), 2400))
        for (n in 13..36) assertNull(control.update(sample(n, drops = 2), n * 200L))
        assertEquals(7_500_000, control.update(sample(37, drops = 2), 7400))
    }

    @Test fun resetsDoNotCarryRecoveryHintsAcrossSessions() {
        control.update(sample(0), 0)
        control.update(sample(1, drops = 1), 200)
        assertNull(control.update(sample(0), 400))
        assertNull(control.update(sample(1), 600))
        assertFalse(control.requestKeyframe)
        control.update(sample(2, drops = 2), 800)
        assertNull(control.update(sample(3, drops = 3).copy(sessionGeneration = 2), 1000))
        control.update(sample(4, drops = 3).copy(sessionGeneration = 2), 1200)
        assertFalse(control.requestKeyframe)
    }

    @Test fun idleTrafficInvalidSamplesAndLongGapsCannotTriggerRecovery() {
        control.update(sample(0), 0)
        control.update(sample(1, drops = 1), 200)
        for (n in 2..20) assertNull(control.update(sample(1, drops = 1), n * 200L))
        assertNull(control.update(sample(21, drops = 2).copy(rttMs = Double.NaN), 4200))
        for (n in 22..32) assertNull(control.update(sample(n, drops = 1), n * 1000L))
        assertEquals(6_000_000, control.currentBitrate)
    }

    @Test fun latencyBudgetControlsBacklogThreshold() {
        val tolerant = AdaptiveBitrateController(12_000_000, latencyMs = 200)
        for (n in 0..10) assertNull(tolerant.update(sample(n, 150.0), n * 200L))
    }
}
