package dev.openstream.app.audio

/**
 * Pure PCM16 little-endian audio conversion and saturating mixer used when combining
 * microphone and Android AudioPlaybackCapture streams onto one clock.
 */
internal object AudioPcmMixer {
    const val BYTES_PER_SAMPLE = 2

    fun readS16LE(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or (bytes[offset + 1].toInt() shl 8)

    fun writeS16LE(bytes: ByteArray, offset: Int, sample: Int) {
        val clamped = sample.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        bytes[offset] = (clamped and 0xFF).toByte()
        bytes[offset + 1] = ((clamped shr 8) and 0xFF).toByte()
    }

    /**
     * Converts interleaved PCM16 little-endian frames between mono (1 ch) and stereo (2 ch).
     * Returns the number of valid bytes written to [dst].
     */
    fun convertChannelsPcm16(
        src: ByteArray,
        srcLength: Int,
        srcChannels: Int,
        dstChannels: Int,
        dst: ByteArray,
    ): Int {
        require(srcChannels in 1..2 && dstChannels in 1..2) {
            "Unsupported channel conversion: $srcChannels -> $dstChannels"
        }
        val safeSrcLen = srcLength.coerceIn(0, src.size)
        val srcFrameBytes = srcChannels * BYTES_PER_SAMPLE
        val frameCount = safeSrcLen / srcFrameBytes
        if (frameCount == 0) return 0

        val dstFrameBytes = dstChannels * BYTES_PER_SAMPLE
        val outBytes = frameCount * dstFrameBytes
        require(dst.size >= outBytes) {
            "Destination buffer too small: need $outBytes bytes, have ${dst.size}"
        }

        if (srcChannels == dstChannels) {
            System.arraycopy(src, 0, dst, 0, outBytes)
            return outBytes
        }

        if (srcChannels == 2 && dstChannels == 1) {
            for (frame in 0 until frameCount) {
                val srcOffset = frame * 4
                val left = readS16LE(src, srcOffset)
                val right = readS16LE(src, srcOffset + 2)
                // Sum in 32-bit Int so (-32768 + -32768) / 2 and (32767 + 32767) / 2 never overflow.
                writeS16LE(dst, frame * 2, (left + right) / 2)
            }
            return outBytes
        }

        // srcChannels == 1 && dstChannels == 2
        for (frame in 0 until frameCount) {
            val sample = readS16LE(src, frame * 2)
            val dstOffset = frame * 4
            writeS16LE(dst, dstOffset, sample)
            writeS16LE(dst, dstOffset + 2, sample)
        }
        return outBytes
    }

    /**
     * Mixes up to two aligned PCM16 little-endian buffers into [output] using saturating
     * 16-bit signed addition. Missing, shorter, or null inputs contribute silence (0)
     * without blocking. When [muted] is true, neither input is sent and [output] is zeroed.
     */
    fun mixPcm16Saturating(
        primary: ByteArray?,
        primaryLength: Int,
        secondary: ByteArray?,
        secondaryLength: Int,
        output: ByteArray,
        outputLength: Int,
        muted: Boolean,
    ) {
        val safeOut = (outputLength.coerceIn(0, output.size) / BYTES_PER_SAMPLE) * BYTES_PER_SAMPLE
        if (safeOut == 0) return
        if (muted) {
            output.fill(0, 0, safeOut)
            return
        }

        val safePrimaryLen = if (primary == null) 0 else primaryLength.coerceIn(0, primary.size)
        val safeSecondaryLen = if (secondary == null) 0 else secondaryLength.coerceIn(0, secondary.size)
        val sampleCount = safeOut / BYTES_PER_SAMPLE
        for (i in 0 until sampleCount) {
            val offset = i * BYTES_PER_SAMPLE
            val a = if (primary != null && offset + 1 < safePrimaryLen) readS16LE(primary, offset) else 0
            val b = if (secondary != null && offset + 1 < safeSecondaryLen) readS16LE(secondary, offset) else 0
            writeS16LE(output, offset, a + b)
        }
    }
}

/**
 * Bounded, frame-aligned circular PCM buffer for non-blocking cross-thread handoff.
 * On overflow, drops the oldest whole frames so audio latency stays bounded.
 */
internal class BoundedPcmRingBuffer(
    capacityBytes: Int,
    private val frameAlignmentBytes: Int,
) {
    private val capacity: Int
    private val buffer: ByteArray
    private var readPos = 0
    private var count = 0

    init {
        require(frameAlignmentBytes > 0) { "frameAlignmentBytes must be positive" }
        val aligned = (capacityBytes / frameAlignmentBytes) * frameAlignmentBytes
        capacity = aligned.coerceAtLeast(frameAlignmentBytes)
        buffer = ByteArray(capacity)
    }

    @Synchronized
    fun write(src: ByteArray, offset: Int = 0, length: Int = src.size - offset) {
        if (length <= 0 || offset < 0 || offset >= src.size) return
        val bounded = length.coerceAtMost(src.size - offset)
        val alignedLen = (bounded / frameAlignmentBytes) * frameAlignmentBytes
        if (alignedLen <= 0) return

        if (alignedLen >= capacity) {
            val tailOffset = offset + alignedLen - capacity
            System.arraycopy(src, tailOffset, buffer, 0, capacity)
            readPos = 0
            count = capacity
            return
        }

        val overflow = (count + alignedLen) - capacity
        if (overflow > 0) {
            readPos = (readPos + overflow) % capacity
            count -= overflow
        }

        val writePos = (readPos + count) % capacity
        val firstChunk = minOf(alignedLen, capacity - writePos)
        System.arraycopy(src, offset, buffer, writePos, firstChunk)
        val remaining = alignedLen - firstChunk
        if (remaining > 0) {
            System.arraycopy(src, offset + firstChunk, buffer, 0, remaining)
        }
        count += alignedLen
    }

    @Synchronized
    fun readNonBlocking(dst: ByteArray, offset: Int = 0, requestedBytes: Int = dst.size - offset): Int {
        if (count == 0 || requestedBytes <= 0 || offset < 0 || offset >= dst.size) return 0
        val bounded = requestedBytes.coerceAtMost(dst.size - offset)
        val alignedReq = (bounded / frameAlignmentBytes) * frameAlignmentBytes
        val toRead = minOf(alignedReq, count)
        if (toRead <= 0) return 0

        val firstChunk = minOf(toRead, capacity - readPos)
        System.arraycopy(buffer, readPos, dst, offset, firstChunk)
        val remaining = toRead - firstChunk
        if (remaining > 0) {
            System.arraycopy(buffer, 0, dst, offset + firstChunk, remaining)
        }
        readPos = (readPos + toRead) % capacity
        count -= toRead
        return toRead
    }

    @Synchronized
    fun clear() {
        readPos = 0
        count = 0
    }

    @Synchronized
    fun availableBytes(): Int = count
}

/**
 * Drift-free monotonic frame pacer used when no microphone AudioRecord drives the clock
 * (app-audio-only or muted screen share). Keeps exact sample-accurate cadence over long runs.
 */
internal class SingleClockPacer(
    private val sampleRate: Int,
    private val frameSamples: Int,
) {
    private var anchored = false
    private var anchorBoottimeNs = 0L
    private var pacedFrames = 0L

    fun reset() {
        anchored = false
        anchorBoottimeNs = 0L
        pacedFrames = 0L
    }

    fun nextSleepNs(nowBoottimeNs: Long): Long {
        if (!anchored) {
            anchored = true
            anchorBoottimeNs = nowBoottimeNs
            pacedFrames = 1L
            return targetTimeNs(1L) - nowBoottimeNs
        }
        val nextFrame = pacedFrames + 1L
        val targetNs = targetTimeNs(nextFrame)
        if (nowBoottimeNs - targetNs > MAX_CATCHUP_NS) {
            anchorBoottimeNs = nowBoottimeNs
            pacedFrames = 1L
            return targetTimeNs(1L) - nowBoottimeNs
        }
        pacedFrames = nextFrame
        return (targetNs - nowBoottimeNs).coerceAtLeast(0L)
    }

    private fun targetTimeNs(frameIndex: Long): Long =
        anchorBoottimeNs + (frameIndex * frameSamples.toLong() * 1_000_000_000L) / sampleRate.toLong()

    companion object {
        private const val MAX_CATCHUP_NS = 200_000_000L
    }
}
