package dev.openstream.app.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class PcmProcessorTest {
    private fun pcm(vararg samples: Int): ByteArray =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it.toShort()) }
        }.array()

    @Test fun bypassIsBitExactAndIgnoresUnreadTail() {
        val processor = PcmProcessor(48000, 1)
        val data = pcm(-16384, 0, 32767)
        val original = data.copyOf()
        processor.process(data, 4, false)
        processor.pollLevels()
        assertArrayEquals(original, data)
        assertEquals(-6.0206, processor.peakDb, 0.0001)
        assertEquals(-9.0309, processor.rmsDb, 0.0001)
    }

    @Test fun pollHoldsTransientAndWeightsRmsBySampleCount() {
        val processor = PcmProcessor(48000, 1)
        processor.process(pcm(0), 2, false)
        processor.process(pcm(-32768), 2, false)
        processor.process(pcm(0, 0), 4, false)
        processor.process(pcm(123), 2, true)
        processor.pollLevels()
        assertEquals(0.0, processor.peakDb, 0.0)
        assertEquals(-6.9897, processor.rmsDb, 0.0001)

        processor.pollLevels()
        assertEquals(-96.0, processor.peakDb, 0.0)
        assertEquals(-96.0, processor.rmsDb, 0.0)
    }

    @Test fun signedMinimumAndLongEnergyAccumulator() {
        val processor = PcmProcessor(48000, 2)
        val data = pcm(*IntArray(2048) { -32768 })
        processor.process(data, data.size, false)
        processor.pollLevels()
        assertEquals(0.0, processor.peakDb, 0.0)
        assertEquals(0.0, processor.rmsDb, 0.0)
        for (size in listOf(4, 0)) {
            processor.process(ByteArray(size), size, false)
            processor.pollLevels()
            assertEquals(-96.0, processor.peakDb, 0.0)
            assertEquals(-96.0, processor.rmsDb, 0.0)
        }
    }

    @Test fun highPassFrequencyResponse() {
        fun response(hz: Int): Double {
            val processor = PcmProcessor(48000, 1).apply { highPass = true }
            val tone = pcm(*IntArray(4800) { (16000 * sin(2 * PI * hz * it / 48000)).toInt() })
            processor.process(tone.copyOf(), tone.size, false)
            processor.pollLevels()
            processor.process(tone, tone.size, false)
            processor.pollLevels()
            return processor.rmsDb
        }
        val passband = response(2000)
        assertEquals(-9.24, passband, 0.03)
        assertEquals(-3.01, response(80) - passband, 0.03)
        assertTrue(response(10) < passband - 17)
    }

    @Test fun stereoHistoryCrossesBuffersWithoutBleedingChannels() {
        val processor = PcmProcessor(48000, 2).apply { highPass = true }
        repeat(10) {
            val data = pcm(*IntArray(512) { if (it % 2 == 0) 20000 else 0 })
            processor.process(data, data.size, false)
            processor.pollLevels()
            for (i in 2 until data.size step 4) {
                assertEquals(0, data[i].toInt())
                assertEquals(0, data[i + 1].toInt())
            }
        }
        assertEquals(-96.0, processor.peakDb, 0.0)
    }

    @Test fun muteClearsFilterHistoryAndMeters() {
        val processor = PcmProcessor(48000, 1).apply { highPass = true }
        processor.process(pcm(30000), 2, false)
        processor.pollLevels()
        val data = pcm(21000, 100)
        processor.process(data, 2, true)
        processor.pollLevels()
        assertArrayEquals(pcm(0, 100), data)
        assertEquals(-96.0, processor.rmsDb, 0.0)
        processor.process(data, 2, false)
        processor.pollLevels()
        assertEquals(-96.0, processor.peakDb, 0.0)
    }

    @Test fun limiterIsSymmetricMonotonicAndTransparentBelowKnee() {
        var last = 0.0
        for (i in 1..65536) {
            val x = i.toDouble()
            val y = PcmProcessor.softLimit(x)
            assertTrue(y > last && y < 32767)
            assertEquals(-y, PcmProcessor.softLimit(-x), 0.0)
            if (i <= 27851) assertEquals(x, y, 0.0)
            last = y
        }
    }

    @Test fun limiterHandlesFilterOvershootBeforeQuantization() {
        val processor = PcmProcessor(48000, 1).apply { highPass = true; limiter = true }
        processor.process(pcm(*IntArray(2048) { -32768 }), 4096, false)
        processor.pollLevels()
        val data = pcm(32767)
        processor.process(data, 2, false)
        processor.pollLevels()
        val sample = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        assertTrue(sample in 31000..32766)
        assertTrue(abs(processor.peakDb) > 0.01)
        assertEquals(processor.peakDb, processor.rmsDb, 1e-6)
    }
}
