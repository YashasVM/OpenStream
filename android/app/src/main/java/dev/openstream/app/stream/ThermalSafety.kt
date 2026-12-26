package dev.openstream.app.stream

enum class ThermalTier { NOMINAL, WARM, HOT, CRITICAL }

data class SafetyStatus(
    val thermalStatus: Int?,
    val thermalHeadroom: Float?,
    val batteryTemperatureC: Double?,
    val batteryPercent: Int?,
    val charging: Boolean?,
    val tier: ThermalTier,
    val enabled: Boolean,
    val autoDimmed: Boolean,
    val bitrateCapBps: Int?,
    val capRejected: Boolean,
) {
    val warning: String? get() = when (tier) {
        ThermalTier.CRITICAL -> "Stop streaming and cool the phone"
        ThermalTier.HOT -> "Cool the phone to avoid camera shutdown"
        else -> null
    }
}

class ThermalSafety {
    private var tier = ThermalTier.NOMINAL
    private var coolingSince: Long? = null
    private var dimRequested = false
    private var ownsDim = false

    // Android LIGHT/MODERATE, SEVERE and CRITICAL+. Headroom 1.0 means severe.
    // Battery thresholds are fallback policy, not sensor calibration.
    fun sample(status: Int?, temperature: Double?, headroom: Float?, nowMs: Long): ThermalTier {
        val level = status ?: 0
        val degrees = temperature ?: 0.0
        val pressure = headroom ?: 0f
        val next = when {
            level >= 4 || degrees >= 48 -> ThermalTier.CRITICAL
            level >= 3 || degrees >= 44 || pressure >= 1f -> ThermalTier.HOT
            level >= 1 || degrees >= 40 || pressure >= 0.8f -> ThermalTier.WARM
            else -> ThermalTier.NOMINAL
        }
        if (next >= tier) {
            tier = next
            coolingSince = null
        } else {
            val since = coolingSince ?: nowMs.also { coolingSince = it }
            if (nowMs - since >= 60_000) {
                // Release only one step at a time after sustained cooling.
                tier = ThermalTier.entries[tier.ordinal - 1]
                coolingSince = null
            }
        }
        return tier
    }

    // A tap to wake overrides automation until this heat episode ends.
    fun updateDim(eligible: Boolean, displayOff: Boolean): Boolean {
        val request = eligible && tier >= ThermalTier.WARM
        if (!displayOff) ownsDim = false
        if (request && !dimRequested && !displayOff) ownsDim = true
        dimRequested = request
        val target = if (ownsDim) request else displayOff
        if (!request) ownsDim = false
        return target
    }

    val autoDimmed get() = ownsDim

    fun bitrateCap(maxBps: Int, eligible: Boolean): Int? {
        if (!eligible) return null
        val divisor = when (tier) {
            ThermalTier.CRITICAL -> 4
            ThermalTier.HOT -> 2
            else -> return null
        }
        return (maxBps / divisor).coerceAtLeast(minOf(250_000, maxBps))
    }
}

/** Keep the ABR target independent so removing the cap respects network congestion. */
class SafetyBitrate(private var requested: Int) {
    var cap: Int? = null
        private set

    fun effective(target: Int) = minOf(target, cap ?: Int.MAX_VALUE)

    fun request(target: Int, apply: (Int) -> Boolean): Boolean {
        if (!apply(effective(target))) return false
        requested = target
        return true
    }

    fun limit(next: Int?, apply: (Int) -> Boolean): Boolean {
        if (next == cap) return true
        val rate = minOf(requested, next ?: Int.MAX_VALUE)
        if (rate != effective(requested) && !apply(rate)) return false
        cap = next
        return true
    }
}
