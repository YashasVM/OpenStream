package dev.openstream.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioPcmMixerTest {
    private fun pcm(vararg samples: Int): ByteArray =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it.toShort()) }
        }.array()

    private fun decode(bytes: ByteArray, length: Int = bytes.size): IntArray {
        val buf = ByteBuffer.wrap(bytes, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(length / 2) { buf.short.toInt() }
    }

    @Test
    fun silenceWhenBothInputsMissingOrEmpty() {
        val out = pcm(1234, -5678, 9999, -1)
        AudioPcmMixer.mixPcm16Saturating(null, 0, null, 0, out, out.size, muted = false)
        assertArrayEquals(intArrayOf(0, 0, 0, 0), decode(out))

        val out2 = pcm(42, 42)
        AudioPcmMixer.mixPcm16Saturating(ByteArray(0), 0, ByteArray(0), 0, out2, out2.size, muted = false)
        assertArrayEquals(intArrayOf(0, 0), decode(out2))
    }

    @Test
    fun saturatingAdditionClampsBothPositiveAndNegativeOverflow() {
        val primary = pcm(32767, 25000, -32768, -25000, 10000, 32767)
        val secondary = pcm(32767, 20000, -32768, -20000, -4000, -32768)
        val out = ByteArray(primary.size)

        AudioPcmMixer.mixPcm16Saturating(primary, primary.size, secondary, secondary.size, out, out.size, muted = false)

        assertArrayEquals(
            intArrayOf(32767, 32767, -32768, -32768, 6000, -1),
            decode(out),
        )
    }

    @Test
    fun oneMissingOrShorterInputMixesWithoutBlocking() {
        val mic = pcm(1200, -3400, 5600, -7800)
        val outMicOnly = ByteArray(mic.size)
        AudioPcmMixer.mixPcm16Saturating(mic, mic.size, null, 0, outMicOnly, outMicOnly.size, muted = false)
        assertArrayEquals(intArrayOf(1200, -3400, 5600, -7800), decode(outMicOnly))

        val app = pcm(-500, 2500, 100, -100)
        val outAppOnly = ByteArray(app.size)
        AudioPcmMixer.mixPcm16Saturating(null, 0, app, app.size, outAppOnly, outAppOnly.size, muted = false)
        assertArrayEquals(intArrayOf(-500, 2500, 100, -100), decode(outAppOnly))

        // Partial secondary buffer (only 2 samples available) mixes the prefix and keeps mic tail intact.
        val partialApp = pcm(300, 400)
        val outPartial = ByteArray(mic.size)
        AudioPcmMixer.mixPcm16Saturating(mic, mic.size, partialApp, partialApp.size, outPartial, outPartial.size, muted = false)
        assertArrayEquals(intArrayOf(1500, -3000, 5600, -7800), decode(outPartial))
    }

    @Test
    fun mutedOutputsPureSilenceRegardlessOfInputsAndPreservesTailBeyondOutputLength() {
        val mic = pcm(30000, -30000, 15000)
        val app = pcm(20000, -20000, 15000)
        val out = pcm(777, 888, 999)

        AudioPcmMixer.mixPcm16Saturating(mic, mic.size, app, app.size, out, 4, muted = true)

        assertArrayEquals(intArrayOf(0, 0, 999), decode(out))
    }

    @Test
    fun channelConversionStereoToMonoAndMonoToStereoAndPassthrough() {
        // Stereo -> Mono averages L+R without 16-bit overflow on extremes.
        val stereo = pcm(1000, -1000, 2000, 1000, -32768, -32768, 32767, 32767)
        val monoOut = ByteArray(8)
        val monoBytes = AudioPcmMixer.convertChannelsPcm16(stereo, stereo.size, 2, 1, monoOut)
        assertEquals(8, monoBytes)
        assertArrayEquals(intArrayOf(0, 1500, -32768, 32767), decode(monoOut, monoBytes))

        // Mono -> Stereo duplicates each sample to left and right.
        val mono = pcm(-12345, 23456)
        val stereoOut = ByteArray(8)
        val stereoBytes = AudioPcmMixer.convertChannelsPcm16(mono, mono.size, 1, 2, stereoOut)
        assertEquals(8, stereoBytes)
        assertArrayEquals(intArrayOf(-12345, -12345, 23456, 23456), decode(stereoOut, stereoBytes))

        // Passthrough ignores incomplete trailing bytes.
        val oddLen = pcm(111, 222) + byteArrayOf(0x7F)
        val passOut = ByteArray(6)
        val passBytes = AudioPcmMixer.convertChannelsPcm16(oddLen, oddLen.size, 1, 1, passOut)
        assertEquals(4, passBytes)
        assertArrayEquals(intArrayOf(111, 222), decode(passOut, passBytes))
    }

    @Test
    fun ringBufferIsNonBlockingWrapsDropsOldestOnOverflowAndClears() {
        val ring = BoundedPcmRingBuffer(capacityBytes = 8, frameAlignmentBytes = 2)
        val dst = ByteArray(8)

        // Empty read returns 0 immediately without blocking.
        assertEquals(0, ring.readNonBlocking(dst, 0, 8))

        // Write 3 samples (6 bytes), read 2 samples (4 bytes), then write 3 more to force wrap-around.
        ring.write(pcm(1, 2, 3))
        assertEquals(6, ring.availableBytes())
        assertEquals(4, ring.readNonBlocking(dst, 0, 4))
        assertArrayEquals(intArrayOf(1, 2), decode(dst, 4))

        ring.write(pcm(4, 5, 6))
        assertEquals(8, ring.availableBytes())
        assertEquals(8, ring.readNonBlocking(dst, 0, 8))
        assertArrayEquals(intArrayOf(3, 4, 5, 6), decode(dst, 8))

        // Overflow drops oldest whole frames, keeping newest samples.
        ring.write(pcm(10, 20, 30))
        ring.write(pcm(40, 50, 60))
        assertEquals(8, ring.availableBytes())
        assertEquals(8, ring.readNonBlocking(dst, 0, 8))
        assertArrayEquals(intArrayOf(30, 40, 50, 60), decode(dst, 8))

        // Clear flushes immediately.
        ring.write(pcm(99, 100))
        ring.clear()
        assertEquals(0, ring.availableBytes())
        assertEquals(0, ring.readNonBlocking(dst, 0, 4))
    }

    @Test
    fun singleClockPacerKeepsExactCadenceWithoutCumulativeDriftAndResyncsAfterStall() {
        val pacer = SingleClockPacer(sampleRate = 48_000, frameSamples = 1024)
        var nowNs = 1_000_000_000L
        val startNs = nowNs

        repeat(1000) {
            val sleepNs = pacer.nextSleepNs(nowNs)
            assertTrue("Expected non-negative sleep, got $sleepNs", sleepNs >= 0L)
            nowNs += sleepNs
        }
        val expectedElapsedNs = 1000L * 1024L * 1_000_000_000L / 48_000L
        assertEquals(expectedElapsedNs, nowNs - startNs)

        // Simulate a 500 ms stall -> pacer re-anchors instead of returning 0 forever.
        val afterStallNs = nowNs + 500_000_000L
        val resyncedSleep = pacer.nextSleepNs(afterStallNs)
        assertEquals(1024L * 1_000_000_000L / 48_000L, resyncedSleep)
    }
}
