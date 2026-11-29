package dev.openstream.app.stream

import org.junit.Assert.*
import org.junit.Test

class AdaptiveBitrateControllerTest {
    private fun sample(n: Int, loss: Boolean = false, session: Long = 1) = SrtTelemetry(
        session, n * 100L, if (loss) n * 10L else 0, if (loss) n * 8L else 0,
        20.0, if (loss) 160.0 else 10.0, 0, 0,
    )

    @Test fun congestionReducesAfterTwoSamplesAndRecoversSlowly() {
        val control = AdaptiveBitrateController(4_000_000)
        assertNull(control.update(sample(0, true), 0))
        assertNull(control.update(sample(1, true), 1000))
        assertEquals(3_000_000, control.update(sample(2, true), 2000))
        assertNull(control.update(sample(3, true), 3000))
        assertNull(control.update(sample(4, true), 4000))
        assertEquals(2_250_000, control.update(sample(5, true), 5000))
        // Counter reset establishes a new baseline without interpreting a negative delta.
        assertNull(control.update(sample(6), 6000))
        for (n in 7..13) assertNull(control.update(sample(n), n * 1000L))
        assertEquals(2_437_500, control.update(sample(14), 14000))
    }

    @Test fun floorAndSessionResetAndFastPollingAreSafe() {
        val control = AdaptiveBitrateController(1_000_000, 750_000)
        control.update(sample(0, true), 0)
        assertNull(control.update(sample(1, true), 100))
        assertNull(control.update(sample(1, true), 1000))
        assertEquals(750_000, control.update(sample(2, true), 2000))
        for (n in 3..10) assertNull(control.update(sample(n, true), n * 1000L))
        assertNull(control.update(sample(0, session = 2), 11000))
        assertEquals(750_000, control.currentBitrate)
        assertNull(control.update(sample(1).copy(rttMs = Double.NaN), 12000))
    }

    @Test fun idleTrafficCannotTriggerRecovery() {
        val control = AdaptiveBitrateController(4_000_000)
        control.update(sample(0, true), 0)
        control.update(sample(1, true), 1000)
        control.update(sample(2, true), 2000)
        for (n in 3..20) assertNull(control.update(sample(2, true).copy(sendBufferMs = 10.0), n * 1000L))
        assertEquals(3_000_000, control.currentBitrate)
    }
    @Test fun stalledSenderStillReactsToQueuePressure() {
        val control = AdaptiveBitrateController(4_000_000)
        val blocked = sample(0).copy(queuedBytes = 200_000)
        assertNull(control.update(blocked, 0))
        assertNull(control.update(blocked, 1000))
        assertEquals(3_000_000, control.update(blocked, 2000))
    }

    @Test fun thermalThrottleCapsHighModeBitrateAndRecoversAfterCooldown() {
        val control = AdaptiveBitrateController(40_000_000) // 4K HLG10 profile
        assertNull(control.update(sample(0), 0, batteryTemperatureC = 38.0))
        assertFalse(control.thermallyThrottled)
        // Entering >= 43.0 C caps bitrate smoothly without dropping the session.
        val stepped = control.update(sample(1), 1000, batteryTemperatureC = 43.5)
        assertNotNull(stepped)
        assertTrue(control.thermallyThrottled)
        assertTrue(stepped!! <= 28_000_000)
        // Critical >= 46.0 C further caps to 50% (20 Mbps).
        val critical = control.update(sample(2), 5000, batteryTemperatureC = 46.5)
        assertNotNull(critical)
        assertTrue(critical!! <= 20_000_000)
        // Hysteresis keeps thermal cap active between 40 C and 43 C.
        for (i in 3..12) {
            assertNull(control.update(sample(i), i * 1000L + 4000L, batteryTemperatureC = 41.5))
        }
        assertTrue(control.thermallyThrottled)
        // Once cooled <= 40.0 C, healthy samples allow gradual recovery.
        var recovered: Int? = null
        for (i in 13..25) {
            val next = control.update(sample(i), i * 1000L + 4000L, batteryTemperatureC = 39.5)
            if (next != null) {
                recovered = next
                break
            }
        }
        assertFalse(control.thermallyThrottled)
        assertNotNull(recovered)
        assertTrue(recovered!! > critical)
    }

    @Test fun externalBudgetCapClampsImmediatelyAndPreventsOvershootOnRecovery() {
        val control = AdaptiveBitrateController(maxBitrate = 12_000_000, minBitrate = 3_000_000)
        // Live budget cap steps down immediately without waiting for congestion samples.
        assertEquals(8_000_000, control.setExternalCap(8_000_000))
        assertEquals(8_000_000, control.currentBitrate)
        assertEquals(8_000_000, control.effectiveMaxBitrate)

        // Cap below floor respects the ABR floor.
        assertEquals(3_000_000, control.setExternalCap(1_000_000))
        assertEquals(3_000_000, control.currentBitrate)
        assertEquals(3_000_000, control.effectiveMaxBitrate)

        // Raise cap to 6 Mbps and feed healthy samples: ABR ramps up but never exceeds 6 Mbps.
        assertNull(control.setExternalCap(6_000_000))
        control.update(sample(0), 0)
        for (n in 1..100) {
            control.update(sample(n), n * 1000L)
            assertTrue(control.currentBitrate <= 6_000_000)
        }
        assertEquals(6_000_000, control.currentBitrate)

        // Clearing external cap allows ABR to recover above 6 Mbps on healthy samples.
        assertNull(control.setExternalCap(null))
        assertEquals(12_000_000, control.effectiveMaxBitrate)
        var recovered = false
        for (n in 101..120) {
            val next = control.update(sample(n), n * 1000L)
            if (next != null && next > 6_000_000) recovered = true
        }
        assertTrue(recovered)
    }

    @Test fun tracksCongestionTelemetryForObsStatusReporting() {
        val control = AdaptiveBitrateController(12_000_000)
        assertFalse(control.lastCongested)
        control.update(sample(0, loss = true), 0)
        control.update(sample(1, loss = true), 1000)
        assertTrue(control.lastCongested)
        assertTrue(control.lastLossRatio >= 0.02)
        assertEquals(160.0, control.lastSendBufferMs, 0.01)

        control.update(sample(2, loss = false), 2000)
        assertFalse(control.lastCongested)
    }
}
