package dev.openstream.app.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameRateLimiterTest {
    @Test
    fun thirtyDeliveredAtThirtyPassesEveryFrameWithJitter() {
        val timestamps = jitteredTimestamps(fps = 30, frameCount = 1_801)
        val outputs = select(timestamps, targetFps = 30)

        assertEquals(timestamps.size, outputs.size)
    }

    @Test
    fun sixtyDeliveredAtConfiguredThirtyKeepsEverySecondFrame() {
        val timestamps = jitteredTimestamps(fps = 60, frameCount = 601)
        val outputIndexes = selectedIndexes(timestamps, targetFps = 30)

        assertEquals((0..600 step 2).toList(), outputIndexes)
    }

    @Test
    fun sixtyToTwentyFourStaysOnCadenceWithJitter() {
        assertCadence(sourceFps = 60, targetFps = 24)
    }

    @Test
    fun thirtyToTwentyFourStaysOnCadenceWithJitter() {
        assertCadence(sourceFps = 30, targetFps = 24)
    }

    @Test
    fun thirtyToFifteenStaysOnCadenceWithJitter() {
        assertCadence(sourceFps = 30, targetFps = 15)
    }

    @Test
    fun twentyFourToFifteenStaysOnCadenceWithJitter() {
        assertCadence(sourceFps = 24, targetFps = 15)
    }

    @Test
    fun changingDeliveryBetweenThirtyAndSixtyTracksThirtyFpsTarget() {
        val timestamps = variableRateTimestamps(listOf(30 to 20, 60 to 20, 30 to 20))
        val outputs = select(timestamps, targetFps = 30)
        assertCadence(outputs, timestamps, expectedFps = 30.0)
        assertNoBunching(outputs, targetFps = 30)
    }

    @Test
    fun longGapStartsANewCadenceWithoutABurst() {
        val limiter = FrameRateLimiter()
        val preGap = jitteredTimestamps(fps = 30, frameCount = 31)
        val afterGap = listOf(
            1_500_000_000L,
            1_533_333_333L,
            1_566_666_666L,
            1_600_000_000L,
            1_633_333_333L,
            1_666_666_666L,
        )
        val frames = (preGap + afterGap).map { timestamp ->
            timestamp to limiter.shouldRender(timestamp, targetFps = 15)
        }

        assertTrue(frames.first { it.first == afterGap.first() }.second)
        assertFalse(frames.first { it.first == afterGap[1] }.second)
        val nextAfterGap = frames.first { it.first > afterGap.first() && it.second }
        assertTrue(nextAfterGap.first - afterGap.first() >= 1_000_000_000L / 30)
    }

    private fun assertCadence(sourceFps: Int, targetFps: Int) {
        val timestamps = jitteredTimestamps(fps = sourceFps, frameCount = sourceFps * 60 + 1)
        val outputs = select(timestamps, targetFps)
        assertCadence(outputs, timestamps, targetFps.toDouble())
        assertNoBunching(outputs, targetFps)
    }

    private fun assertCadence(outputs: List<Long>, inputs: List<Long>, expectedFps: Double) {
        val elapsedSeconds = (inputs.last() - inputs.first()).toDouble() / NANOS_PER_SECOND
        val measuredFps = outputs.size / elapsedSeconds
        assertEquals(expectedFps, measuredFps, expectedFps * 0.01)
    }

    private fun assertNoBunching(outputs: List<Long>, targetFps: Int) {
        val minimumSpacingNs = NANOS_PER_SECOND / targetFps / 2
        assertTrue(outputs.zipWithNext().all { (earlier, later) -> later - earlier >= minimumSpacingNs })
    }

    private fun select(timestamps: List<Long>, targetFps: Int): List<Long> {
        val limiter = FrameRateLimiter()
        return timestamps.filter { limiter.shouldRender(it, targetFps) }
    }

    private fun selectedIndexes(timestamps: List<Long>, targetFps: Int): List<Int> {
        val limiter = FrameRateLimiter()
        return timestamps.mapIndexedNotNull { index, timestamp ->
            if (limiter.shouldRender(timestamp, targetFps)) index else null
        }
    }

    private fun jitteredTimestamps(fps: Int, frameCount: Int): List<Long> {
        val basePeriodNs = NANOS_PER_SECOND / fps
        var timestampNs = 0L
        return buildList {
            add(timestampNs)
            repeat(frameCount - 1) { frame ->
                val jitterMs = if (frame % 2 == 0) 8 else -8
                timestampNs += basePeriodNs + jitterMs * 1_000_000L
                add(timestampNs)
            }
        }
    }

    private fun variableRateTimestamps(segments: List<Pair<Int, Int>>): List<Long> {
        var timestampNs = 0L
        return buildList {
            add(timestampNs)
            for ((fps, seconds) in segments) {
                repeat(fps * seconds) { frame ->
                    val jitterMs = if (frame % 2 == 0) 8 else -8
                    timestampNs += NANOS_PER_SECOND / fps + jitterMs * 1_000_000L
                    add(timestampNs)
                }
            }
        }
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
