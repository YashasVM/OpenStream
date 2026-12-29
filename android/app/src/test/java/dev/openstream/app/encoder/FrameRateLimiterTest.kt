package dev.openstream.app.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameRateLimiterTest {
    @Test
    fun cameraRatePassesEveryJitteredFrameWhenNoReductionIsRequested() {
        val limiter = FrameRateLimiter(captureFps = 30)
        val timestamps = jitteredTimestamps(fps = 30, frameCount = 600, jitterMs = 8)

        assertTrue(timestamps.all { limiter.shouldRender(it, targetFps = 30) })
    }

    @Test
    fun convertsThirtyToTwentyFourFps() {
        assertCadence(sourceFps = 30, targetFps = 24)
    }

    @Test
    fun convertsThirtyToFifteenFps() {
        assertCadence(sourceFps = 30, targetFps = 15)
    }

    @Test
    fun convertsTwentyFourToFifteenFps() {
        assertCadence(sourceFps = 24, targetFps = 15)
    }

    @Test
    fun convertsSixtyToThirtyFps() {
        assertCadence(sourceFps = 60, targetFps = 30)
    }

    @Test
    fun longGapStartsANewCadenceWithoutBunchingFrames() {
        val limiter = FrameRateLimiter(captureFps = 30)
        val preGap = (0..30).map { it * NANOS_PER_SECOND / 30 }
        val recovered = listOf(
            1_500_000_000L,
            1_533_333_333L,
            1_566_666_666L,
            1_600_000_000L,
            1_633_333_333L,
            1_666_666_666L,
        )
        val outputs = (preGap + recovered).map { timestamp ->
            timestamp to limiter.shouldRender(timestamp, targetFps = 15)
        }

        assertTrue(outputs.first { it.first == recovered.first() }.second)
        assertFalse(outputs.first { it.first == recovered[1] }.second)
        val nextOutputAfterGap = outputs.first { it.first > recovered.first() && it.second }
        assertTrue(nextOutputAfterGap.first - recovered.first() >= 60_000_000L)
    }

    private fun assertCadence(sourceFps: Int, targetFps: Int) {
        val limiter = FrameRateLimiter(captureFps = sourceFps)
        val timestamps = fixedRateTimestamps(sourceFps, durationSeconds = 10)
        val outputCount = timestamps.count { limiter.shouldRender(it, targetFps) }
        val elapsedSeconds = (timestamps.last() - timestamps.first()).toDouble() / NANOS_PER_SECOND
        val measuredFps = outputCount / elapsedSeconds

        assertEquals("$sourceFps to $targetFps", targetFps.toDouble(), measuredFps, 0.15)
    }

    private fun fixedRateTimestamps(fps: Int, durationSeconds: Int): List<Long> =
        (0..fps * durationSeconds).map { it * NANOS_PER_SECOND / fps }

    private fun jitteredTimestamps(fps: Int, frameCount: Int, jitterMs: Int): List<Long> {
        val basePeriod = NANOS_PER_SECOND / fps
        var timestamp = 0L
        return buildList {
            add(timestamp)
            repeat(frameCount - 1) { frame ->
                val jitter = if (frame % 2 == 0) jitterMs else -jitterMs
                timestamp += basePeriod + jitter * 1_000_000L
                add(timestamp)
            }
        }
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
