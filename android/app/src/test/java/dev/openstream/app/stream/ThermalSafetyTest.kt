package dev.openstream.app.stream

import org.junit.Assert.*
import org.junit.Test

class ThermalSafetyTest {
    @Test fun worstSensorWinsAndEscalationIsImmediate() {
        val policy = ThermalSafety()
        assertEquals(ThermalTier.NOMINAL, policy.sample(0, 39.9, null, 0))
        assertEquals(ThermalTier.WARM, policy.sample(1, null, null, 1))
        assertEquals(ThermalTier.HOT, policy.sample(0, 44.0, null, 2))
        assertEquals(ThermalTier.CRITICAL, policy.sample(4, 37.0, null, 3))
        assertEquals(ThermalTier.WARM, ThermalSafety().sample(null, 40.0, null, 0))
        assertEquals(ThermalTier.HOT, ThermalSafety().sample(3, null, null, 0))
        assertEquals(ThermalTier.HOT, ThermalSafety().sample(0, null, 1f, 0))
        assertEquals(ThermalTier.CRITICAL, ThermalSafety().sample(null, 48.0, null, 0))
    }

    @Test fun interruptedCoolingRestartsTheMinuteAndReleasesOneStep() {
        val policy = ThermalSafety()
        policy.sample(3, null, null, 0)
        policy.sample(0, null, null, 1)
        policy.sample(3, null, null, 50_000)
        policy.sample(0, null, null, 51_000)
        assertEquals(ThermalTier.HOT, policy.sample(0, null, null, 110_999))
        assertEquals(ThermalTier.WARM, policy.sample(0, null, null, 111_000))
        policy.sample(0, null, null, 112_000)
        assertEquals(ThermalTier.NOMINAL, policy.sample(0, null, null, 172_000))
    }

    @Test fun dimRespectsOptOutManualDimAndWake() {
        val policy = ThermalSafety()
        assertFalse(policy.updateDim(true, false))
        policy.sample(2, null, null, 0)
        assertFalse(policy.updateDim(false, false))
        assertTrue(policy.updateDim(true, true))
        assertFalse(policy.autoDimmed)
        assertTrue(policy.updateDim(false, true))
        assertTrue(policy.updateDim(true, false))
        assertTrue(policy.autoDimmed)
        assertFalse(policy.updateDim(true, false))
        assertFalse(policy.updateDim(true, false))
        policy.updateDim(false, false)
        assertTrue(policy.updateDim(true, false))
        assertFalse(policy.updateDim(false, true))
    }

    @Test fun capTracksNegotiatedRateAndPreservesLowerAdaptiveTarget() {
        val policy = ThermalSafety()
        val max = 8_000_000
        val video = SafetyBitrate(max)
        val applied = mutableListOf<Int>()
        assertNull(policy.bitrateCap(max, true))
        policy.sample(3, null, null, 0)
        assertNull(policy.bitrateCap(max, false))
        assertTrue(video.limit(policy.bitrateCap(max, true), applied::add))
        assertTrue(video.request(6_000_000, applied::add))
        policy.sample(5, null, null, 1)
        assertTrue(video.limit(policy.bitrateCap(max, true), applied::add))
        assertTrue(video.request(500_000, applied::add))
        assertTrue(video.limit(null, applied::add))
        assertEquals(listOf(4_000_000, 4_000_000, 2_000_000, 500_000), applied)
        assertEquals(250_000, policy.bitrateCap(750_000, true))
    }

    @Test fun failedChangesDoNotClaimSuccessAndFixedRateRecovers() {
        val rate = SafetyBitrate(5_000_000)
        assertFalse(rate.limit(2_500_000) { false })
        assertNull(rate.cap)
        assertTrue(rate.limit(2_500_000) { true })
        assertFalse(rate.limit(null) { false })
        assertEquals(2_500_000, rate.cap)
        assertTrue(rate.limit(null) { it == 5_000_000 })
    }
}
