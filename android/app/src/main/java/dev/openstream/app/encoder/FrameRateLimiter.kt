package dev.openstream.app.encoder

/** Selects camera frames using elapsed timestamp phase rather than a fixed interval. */
internal class FrameRateLimiter(private val captureFps: Int) {
    private var previousTimestampNs: Long? = null
    private var previousTargetFps: Int? = null
    // Accumulated fractional output frames, with one second represented by 1e9 units.
    private var phase = 0L

    fun shouldRender(timestampNs: Long, targetFps: Int): Boolean {
        if (targetFps <= 0 || (captureFps > 0 && targetFps >= captureFps)) {
            reset(targetFps)
            return true
        }
        if (previousTargetFps != targetFps) reset(targetFps)

        val previous = previousTimestampNs
        previousTimestampNs = timestampNs
        if (previous == null) return true

        val elapsedNs = timestampNs - previous
        if (elapsedNs <= 0L) return false

        // A long camera stall starts a fresh cadence. Emit its first recovered frame,
        // then accrue a complete output interval before allowing another one through.
        val gapThresholdNs = 1_500_000_000L / targetFps
        if (elapsedNs >= gapThresholdNs) {
            phase = 0L
            return true
        }

        phase += elapsedNs * targetFps
        if (phase < NANOS_PER_SECOND) return false
        phase -= NANOS_PER_SECOND
        return true
    }

    private fun reset(targetFps: Int) {
        previousTimestampNs = null
        previousTargetFps = targetFps
        phase = 0L
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
