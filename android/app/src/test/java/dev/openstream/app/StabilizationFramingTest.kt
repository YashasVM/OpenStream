package dev.openstream.app

import dev.openstream.app.camera.StabilizationPolicy
import dev.openstream.app.camera.Stabilizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StabilizationFramingTest {
    @Test fun legacyElectronicRequiresExplicitSelection() {
        val policy = StabilizationPolicy(electronic = true)
        assertEquals(listOf("auto", "off", "eis"), policy.modes(true))
        assertEquals(Stabilizer.OFF, policy.resolve("auto", true))
        assertEquals(Stabilizer.ELECTRONIC, policy.resolve("eis", true))
        assertEquals(Stabilizer.OFF, policy.resolve("ois", true))
        assertEquals(listOf("auto", "off"), StabilizationPolicy().modes(true))
    }

    @Test fun autoPrefersOpticalAndHonorsSessionRestrictions() {
        val policy = StabilizationPolicy(optical = true, electronic = true, preview = true)
        assertEquals(listOf("auto", "off", "ois", "eis"), policy.modes(true))
        assertEquals(Stabilizer.OPTICAL, policy.resolve("auto", true))
        assertEquals(Stabilizer.OPTICAL, policy.resolve("ois", false))
        assertEquals(Stabilizer.OFF, policy.resolve("off", true))
        assertEquals(Stabilizer.PREVIEW, policy.resolve("eis", true))
        assertEquals(Stabilizer.ELECTRONIC, policy.resolve("eis", false))
        val preview = StabilizationPolicy(preview = true)
        assertEquals(listOf("auto", "off"), preview.modes(false))
        assertEquals(listOf("auto", "off", "eis"), preview.modes(true))
        assertEquals(Stabilizer.PREVIEW, preview.resolve("auto", true))
        assertEquals(Stabilizer.OFF, preview.resolve("auto", false))
    }

    @Test fun safeZonesFitAndCenterInBothOrientations() {
        assertEquals(SafeZone.Bounds(0f, 35f, 160f, 125f), SafeZone.LANDSCAPE.bounds(160f, 160f))
        assertEquals(SafeZone.Bounds(35f, 0f, 125f, 160f), SafeZone.PORTRAIT.bounds(160f, 160f))
        assertEquals(SafeZone.Bounds(0f, 35f, 90f, 125f), SafeZone.SQUARE.bounds(90f, 160f))
        assertNull(SafeZone.fromPreference("unknown").bounds(90f, 160f))
        assertNull(SafeZone.PORTRAIT.bounds(0f, 0f))
        SafeZone.entries.forEach { assertEquals(it, SafeZone.fromPreference(it.name)) }
    }
}
