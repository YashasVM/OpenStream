package dev.openstream.app.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTimestampTrackerTest {
    @Test
    fun anchorsToHalBoottimeWhenAvailableAndKeepsExactSampleCadence() {
        val tracker = AudioTimestampTracker(SAMPLE_RATE)
        val startUs = 10_000_000L
        val blockDurationUs = SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE

        // Simulate 40 ms AudioRecord HAL buffering between sample 0 capture and read() return.
        val firstPts = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 0L,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 40_000L + blockDurationUs) * 1_000L,
            halFramePosition = SAMPLES_PER_FRAME.toLong(),
            halTimestampNs = (startUs + blockDurationUs) * 1_000L,
        )
        assertTrue(tracker.isHalAnchored)
        assertEquals(startUs, firstPts)

        // Small (+/-2 ms) HAL jitter inside the 4 ms deadband must not perturb steady cadence.
        val secondPts = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = SAMPLES_PER_FRAME.toLong(),
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 40_000L + 2 * blockDurationUs) * 1_000L,
            halFramePosition = (2 * SAMPLES_PER_FRAME).toLong(),
            halTimestampNs = (startUs + 2 * blockDurationUs + 2_000L) * 1_000L,
        )
        assertEquals(startUs + blockDurationUs, secondPts)
    }

    @Test
    fun slewsSmoothlyToEliminateCrystalClockDriftOverLongStream() {
        val tracker = AudioTimestampTracker(SAMPLE_RATE)
        val startUs = 5_000_000L
        val frameUs = SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE
        var captured = 0L
        var prevPts = Long.MIN_VALUE

        // Simulate +200 ppm audio clock drift over 300 seconds (~60 ms total drift),
        // polling HAL timestamp every 24 frames (~0.5 s).
        val totalFrames = (300.0 * SAMPLE_RATE / SAMPLES_PER_FRAME).toInt()
        for (i in 0 until totalFrames) {
            val nominalElapsedUs = captured * 1_000_000L / SAMPLE_RATE
            val driftedElapsedUs = nominalElapsedUs + (nominalElapsedUs * 200L) / 1_000_000L
            val poll = i == 0 || i % 24 == 0
            val pts = tracker.nextPresentationTimeUs(
                capturedSamplesBeforeRead = captured,
                samplesRead = SAMPLES_PER_FRAME,
                nowBoottimeNs = (startUs + driftedElapsedUs + frameUs) * 1_000L,
                halFramePosition = if (poll) captured + SAMPLES_PER_FRAME else null,
                halTimestampNs = if (poll) (startUs + driftedElapsedUs + frameUs) * 1_000L else null,
            )
            if (prevPts != Long.MIN_VALUE) {
                val step = pts - prevPts
                assertTrue("Audio PTS must stay strictly monotonic (step=$step)", step > 0L)
                assertTrue("Slew step must stay smooth (step=$step)", step in (frameUs - 3_000L)..(frameUs + 3_000L))
            }
            prevPts = pts
            captured += SAMPLES_PER_FRAME
        }

        val finalExpectedUs = startUs + captured * 1_000_000L / SAMPLE_RATE +
            (captured * 1_000_000L / SAMPLE_RATE * 200L) / 1_000_000L - frameUs
        assertTrue(
            "Final PTS should track drifted boottime within deadband (diff=${kotlin.math.abs(prevPts - finalExpectedUs)} us)",
            kotlin.math.abs(prevPts - finalExpectedUs) <= 5_000L,
        )
    }

    @Test
    fun singleWrongReadingDoesNotMoveClockNoticeably() {
        val tracker = AudioTimestampTracker(SAMPLE_RATE)
        val startUs = 20_000_000L
        val frameUs = SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE

        val pts0 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 0L,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + frameUs) * 1_000L,
            halFramePosition = SAMPLES_PER_FRAME.toLong(),
            halTimestampNs = (startUs + frameUs) * 1_000L,
        )
        assertEquals(startUs, pts0)

        // Single spurious +250 ms forward reading must not step the clock.
        val pts1 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = SAMPLES_PER_FRAME.toLong(),
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 2 * frameUs + 250_000L) * 1_000L,
            halFramePosition = (2 * SAMPLES_PER_FRAME).toLong(),
            halTimestampNs = (startUs + 2 * frameUs + 250_000L) * 1_000L,
        )
        assertTrue(tracker.needsFastPoll)
        assertEquals(startUs + frameUs, pts1)

        // Next reading is normal -> confirmation resets with zero clock shift.
        val pts2 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 2L * SAMPLES_PER_FRAME,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 3 * frameUs) * 1_000L,
            halFramePosition = (3 * SAMPLES_PER_FRAME).toLong(),
            halTimestampNs = (startUs + 3 * frameUs) * 1_000L,
        )
        assertFalse(tracker.needsFastPoll)
        assertEquals(startUs + 2 * frameUs, pts2)

        // Single spurious -200 ms backward reading slews by at most 2 ms.
        val pts3 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 3L * SAMPLES_PER_FRAME,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 4 * frameUs) * 1_000L,
            halFramePosition = (4 * SAMPLES_PER_FRAME).toLong(),
            halTimestampNs = (startUs + 4 * frameUs - 200_000L) * 1_000L,
        )
        val expectedNominal3 = startUs + 3L * SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE
        assertTrue(
            "Single wrong backward reading moved clock by ${kotlin.math.abs(pts3 - expectedNominal3)} us",
            kotlin.math.abs(pts3 - expectedNominal3) <= 2_000L,
        )
    }

    @Test
    fun stepsForwardOnlyAfterConsecutiveAgreeingOverrunReadings() {
        val tracker = AudioTimestampTracker(SAMPLE_RATE)
        val startUs = 20_000_000L
        val frameUs = SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE

        val pts0 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 0L,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + frameUs) * 1_000L,
            halFramePosition = SAMPLES_PER_FRAME.toLong(),
            halTimestampNs = (startUs + frameUs) * 1_000L,
        )
        assertEquals(startUs, pts0)

        val overrunUs = 250_000L
        // First two readings confirm pending forward step without jumping yet.
        val pts1 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = SAMPLES_PER_FRAME.toLong(),
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 2 * frameUs + overrunUs) * 1_000L,
            halFramePosition = (2 * SAMPLES_PER_FRAME).toLong(),
            halTimestampNs = (startUs + 2 * frameUs + overrunUs) * 1_000L,
        )
        assertEquals(startUs + frameUs, pts1)

        val pts2 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 2L * SAMPLES_PER_FRAME,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 3 * frameUs + overrunUs) * 1_000L,
            halFramePosition = (3 * SAMPLES_PER_FRAME).toLong(),
            halTimestampNs = (startUs + 3 * frameUs + overrunUs) * 1_000L,
        )
        assertEquals(startUs + 2 * frameUs, pts2)

        // Third agreeing reading confirms the overrun and steps forward cleanly.
        val pts3 = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 3L * SAMPLES_PER_FRAME,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + 4 * frameUs + overrunUs) * 1_000L,
            halFramePosition = (4 * SAMPLES_PER_FRAME).toLong(),
            halTimestampNs = (startUs + 4 * frameUs + overrunUs) * 1_000L,
        )
        assertFalse(tracker.needsFastPoll)
        assertEquals(startUs + 3 * frameUs + overrunUs, pts3)
    }

    @Test
    fun sustainedLargeBackwardErrorConvergesSmoothlyWhilePreservingCadence() {
        val tracker = AudioTimestampTracker(SAMPLE_RATE)
        val trueStartUs = 40_000_000L
        val frameUs = SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE

        // First getTimestamp fails, leaving the fallback anchor 200 ms ahead of true HAL capture.
        var prevPts = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 0L,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (trueStartUs + 200_000L + frameUs) * 1_000L,
            halPollFailed = true,
        )
        assertFalse(tracker.isHalAnchored)

        // Subsequent HAL readings consistently report trueStartUs (-200 ms error).
        // Tracker must converge to within the deadband while keeping ~21.33 ms frame spacing.
        var captured = SAMPLES_PER_FRAME.toLong()
        repeat(150) { i ->
            val trueNowUs = trueStartUs + (captured + SAMPLES_PER_FRAME) * 1_000_000L / SAMPLE_RATE
            val pts = tracker.nextPresentationTimeUs(
                capturedSamplesBeforeRead = captured,
                samplesRead = SAMPLES_PER_FRAME,
                nowBoottimeNs = (trueNowUs + 200_000L) * 1_000L,
                halFramePosition = captured + SAMPLES_PER_FRAME,
                halTimestampNs = trueNowUs * 1_000L,
            )
            val step = pts - prevPts
            assertTrue(
                "Frame $i spacing must stay near $frameUs us (was $step us)",
                step in (frameUs - 2_001L)..(frameUs + 1L),
            )
            prevPts = pts
            captured += SAMPLES_PER_FRAME
        }

        val finalTruePts = trueStartUs + (captured - SAMPLES_PER_FRAME) * 1_000_000L / SAMPLE_RATE
        assertTrue(
            "Sustained backward error should converge within deadband (remaining=${kotlin.math.abs(prevPts - finalTruePts)} us)",
            kotlin.math.abs(prevPts - finalTruePts) <= 4_000L,
        )
    }

    @Test
    fun rejectsWrongClockDomainHalTimestampAndFallsBackToBoottime() {
        val tracker = AudioTimestampTracker(SAMPLE_RATE)
        val boottimeUs = 500_000_000L
        val monotonicUs = 100_000_000L // 400 s behind boottime after device sleep
        val frameUs = SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE

        val pts = tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 0L,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (boottimeUs + frameUs) * 1_000L,
            halFramePosition = SAMPLES_PER_FRAME.toLong(),
            halTimestampNs = (monotonicUs + frameUs) * 1_000L,
        )
        assertFalse(tracker.isHalAnchored)
        assertEquals(boottimeUs, pts)
    }

    @Test
    fun fallsBackToWallClockDriftRecoveryAfterRepeatedHalFailures() {
        val tracker = AudioTimestampTracker(SAMPLE_RATE)
        val startUs = 30_000_000L
        val frameUs = SAMPLES_PER_FRAME * 1_000_000L / SAMPLE_RATE

        tracker.nextPresentationTimeUs(
            capturedSamplesBeforeRead = 0L,
            samplesRead = SAMPLES_PER_FRAME,
            nowBoottimeNs = (startUs + frameUs) * 1_000L,
            halFramePosition = SAMPLES_PER_FRAME.toLong(),
            halTimestampNs = (startUs + frameUs) * 1_000L,
        )
        assertTrue(tracker.isHalAnchored)

        // Three failed polls drop HAL anchoring, then three agreeing wall-clock overrun
        // readings step forward to recover.
        var captured = SAMPLES_PER_FRAME.toLong()
        repeat(3) {
            tracker.nextPresentationTimeUs(
                capturedSamplesBeforeRead = captured,
                samplesRead = SAMPLES_PER_FRAME,
                nowBoottimeNs = (startUs + (captured + SAMPLES_PER_FRAME) * 1_000_000L / SAMPLE_RATE) * 1_000L,
                halPollFailed = true,
            )
            captured += SAMPLES_PER_FRAME
        }
        assertFalse(tracker.isHalAnchored)

        val jumpUs = 350_000L
        var recoveredPts = 0L
        repeat(3) {
            recoveredPts = tracker.nextPresentationTimeUs(
                capturedSamplesBeforeRead = captured,
                samplesRead = SAMPLES_PER_FRAME,
                nowBoottimeNs = (startUs + (captured + SAMPLES_PER_FRAME) * 1_000_000L / SAMPLE_RATE + jumpUs) * 1_000L,
                halPollFailed = true,
            )
            captured += SAMPLES_PER_FRAME
        }
        assertEquals(startUs + (captured - SAMPLES_PER_FRAME) * 1_000_000L / SAMPLE_RATE + jumpUs, recoveredPts)
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val SAMPLES_PER_FRAME = 1024
    }
}
