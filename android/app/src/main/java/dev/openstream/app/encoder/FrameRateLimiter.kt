package dev.openstream.app.encoder

import java.util.ArrayDeque

/** Selects frames from measured camera timestamps while tracking the requested output cadence. */
internal class FrameRateLimiter {
    private enum class Mode { UNKNOWN, PASS_THROUGH, THROTTLE }

    private var previousTimestampNs: Long? = null
    private var previousTargetFps: Int? = null
    private var lastOutputTimestampNs: Long? = null
    private var mode = Mode.UNKNOWN
    private var phase = 0L
    private val intervals = ArrayDeque<Long>()
    private var intervalSumNs = 0L

    fun shouldRender(timestampNs: Long, targetFps: Int): Boolean {
        if (targetFps <= 0) {
            reset(targetFps)
            return true
        }
        if (previousTargetFps != targetFps) reset(targetFps)

        val previous = previousTimestampNs
        previousTimestampNs = timestampNs
        if (previous == null) {
            lastOutputTimestampNs = timestampNs
            return true
        }

        val elapsedNs = timestampNs - previous
        if (elapsedNs <= 0L) return false

        val targetPeriodNs = NANOS_PER_SECOND / targetFps
        if (elapsedNs >= targetPeriodNs * 3 / 2) {
            // Don't carry frame debt over a camera stall. The recovered frame is
            // emitted once, and a fresh phase starts at its timestamp.
            clearCadence()
            previousTimestampNs = timestampNs
            lastOutputTimestampNs = timestampNs
            return true
        }

        recordInterval(elapsedNs)

        when (mode) {
            Mode.UNKNOWN -> {
                // 30 fps with ±8 ms jitter stays just above this boundary; 60 fps
                // with the same jitter stays below it, so detect the doubled input
                // immediately without mistaking normal 30 fps jitter for overload.
                if (elapsedNs * 4 < targetPeriodNs * 3) {
                    mode = Mode.THROTTLE
                } else if (intervals.size >= CADENCE_WINDOW) {
                    if (averageIntervalNs() < targetPeriodNs * 95 / 100) {
                        mode = Mode.THROTTLE
                    } else {
                        mode = Mode.PASS_THROUGH
                        phase = 0L
                        lastOutputTimestampNs = timestampNs
                        return true
                    }
                } else {
                    lastOutputTimestampNs = timestampNs
                    return true
                }
            }
            Mode.PASS_THROUGH -> {
                if (elapsedNs * 4 < targetPeriodNs * 3 ||
                    (intervals.size >= CADENCE_WINDOW &&
                        averageIntervalNs() < targetPeriodNs * 95 / 100)
                ) {
                    mode = Mode.THROTTLE
                    phase = 0L
                } else {
                    lastOutputTimestampNs = timestampNs
                    return true
                }
            }
            Mode.THROTTLE -> {
                if (intervals.size >= CADENCE_WINDOW &&
                    averageIntervalNs() > targetPeriodNs * 105 / 100
                ) {
                    mode = Mode.PASS_THROUGH
                    phase = 0L
                    lastOutputTimestampNs = timestampNs
                    return true
                }
            }
        }

        phase += elapsedNs * targetFps
        // A tiny phase tolerance absorbs integer-nanosecond rounding. Subtracting
        // the full cycle below lets the phase go slightly negative without drift.
        if (phase < NANOS_PER_SECOND - PHASE_TOLERANCE) return false

        val minimumSpacingNs = targetPeriodNs / 2
        val lastOutput = lastOutputTimestampNs
        if (lastOutput != null && timestampNs - lastOutput < minimumSpacingNs) {
            // Keep at most one pending frame. Never pay back a long camera gap or
            // jitter burst by emitting several adjacent input frames.
            phase = NANOS_PER_SECOND - 1L
            return false
        }

        phase -= NANOS_PER_SECOND
        lastOutputTimestampNs = timestampNs
        return true
    }

    private fun recordInterval(elapsedNs: Long) {
        intervals.addLast(elapsedNs)
        intervalSumNs += elapsedNs
        if (intervals.size > CADENCE_WINDOW) intervalSumNs -= intervals.removeFirst()
    }

    private fun averageIntervalNs(): Long = intervalSumNs / intervals.size

    private fun clearCadence() {
        mode = Mode.UNKNOWN
        phase = 0L
        intervals.clear()
        intervalSumNs = 0L
    }

    private fun reset(targetFps: Int) {
        previousTimestampNs = null
        previousTargetFps = targetFps
        lastOutputTimestampNs = null
        clearCadence()
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val PHASE_TOLERANCE = 10_000_000L
        const val CADENCE_WINDOW = 8
    }
}
