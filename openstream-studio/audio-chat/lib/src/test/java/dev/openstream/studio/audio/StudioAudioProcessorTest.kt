package dev.openstream.studio.audio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class StudioAudioProcessorTest {
    @Test fun gainAndMuteRampWithoutDroppingSamples() {
        val processor = StudioAudioProcessor(1_800)
        processor.settings = AudioMixerSettings(gainPercent = 200)
        val boost = ShortArray(20) { 1000 }
        processor.process(boost)
        assertTrue(boost[0] in 1001..1199)
        assertEquals(2000, boost.last().toInt())

        processor.settings = processor.settings.copy(muted = true)
        val muted = ShortArray(30) { 1000 }
        processor.process(muted)
        assertTrue(muted[0] in 1800..1999)
        assertTrue(muted.asList().zipWithNext().all { (a, b) -> a >= b })
        assertEquals(0, muted.last().toInt())

        processor.settings = processor.settings.copy(muted = false)
        val resumed = ShortArray(20) { 1000 }
        processor.process(resumed)
        assertTrue(resumed[0] in 1..200)
        assertEquals(2000, resumed.last().toInt())
    }

    @Test fun stereoUsesOneGainStepPerFrameAndPreservesUnprocessedTail() {
        val processor = StudioAudioProcessor(1_800, 2)
        processor.settings = AudioMixerSettings(gainPercent = 0)
        val samples = shortArrayOf(1000, 1000, 1000, 1000, 777, 777)
        processor.process(samples, 4)
        assertEquals(samples[0], samples[1])
        assertEquals(samples[2], samples[3])
        assertTrue(samples[0] > samples[2])
        assertEquals(777, samples[4].toInt())
    }

    @Test fun gateSuppressesQuietInputAndOpensSmoothly() {
        val processor = StudioAudioProcessor(48_000)
        processor.settings = AudioMixerSettings(gateEnabled = true, gateThresholdDb = -30)
        val quiet = ShortArray(48_000) { 100 }
        processor.process(quiet)
        assertEquals(0, quiet.last().toInt())
        val loud = ShortArray(4_800) { 8000 }
        processor.process(loud)
        assertTrue(loud.first() < 200)
        assertTrue(loud[200] in 1000..7000)
        assertTrue(loud.last() >= 7999)
        val tail = ShortArray(48_000) { 100 }
        processor.process(tail)
        assertTrue(tail.first() > 90)
        assertEquals(0, tail.last().toInt())
    }

    @Test fun limiterHasContinuousKneeAndSymmetricHeadroom() {
        assertEquals(0.2, StudioAudioProcessor.softLimit(0.2), 0.0)
        assertEquals(0.8, StudioAudioProcessor.softLimit(0.8), 0.0)
        assertEquals(0.800001, StudioAudioProcessor.softLimit(0.800001), 1e-10)
        val boosted = StudioAudioProcessor.softLimit(2.0)
        assertTrue(boosted in 0.9..<1.0)
        assertEquals(-boosted, StudioAudioProcessor.softLimit(-2.0), 0.0)
        val processor = StudioAudioProcessor(1_800)
        processor.settings = AudioMixerSettings(gainPercent = 200)
        val pcm = ShortArray(100) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        processor.process(pcm)
        assertTrue(pcm.all { abs(it.toInt()) < 32767 })
    }

    @Test fun meterReportsWindowedRmsPeakAndTimedHold() {
        val processor = StudioAudioProcessor(1_800)
        val readings = mutableListOf<Triple<Float, Float, Float>>()
        processor.onMeter = StudioAudioProcessor.MeterListener { rms, peak, hold -> readings.add(Triple(rms, peak, hold)) }
        processor.process(ShortArray(99) { if (it < 50) 16384 else 0 })
        assertTrue(readings.isEmpty())
        processor.process(shortArrayOf(0))
        assertEquals(-9.031f, readings.single().first, 0.001f)
        assertEquals(-6.021f, readings.single().second, 0.001f)
        processor.process(ShortArray(900))
        assertEquals(10, readings.size)
        assertEquals(-96f, readings.last().first, 0f)
        assertEquals(-6.021f, readings.last().third, 0.001f)
        processor.process(ShortArray(100))
        assertEquals(-7.354f, readings.last().third, 0.001f)
        processor.process(ShortArray(100) { 16000 })
        assertEquals(readings.last().second, readings.last().third, 0f)
    }
}
