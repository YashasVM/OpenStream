package dev.openstream.studio

/** Keep encoder timestamps on the frame grid and skip missed slots after a slow render. */
internal class StudioFramePacer {
    private var rate = 0
    private var originNs = 0L
    private var frameIndex = -1L

    fun frameAt(nowNs: Long, fps: Int): Long {
        if (rate != fps) {
            rate = fps
            originNs = nowNs
            frameIndex = -1
        }
        val elapsed = nowNs - originNs
        val latest = ((elapsed + 1) * rate - 1) / NANOS_PER_SECOND
        frameIndex = maxOf(frameIndex + 1, latest)
        return timestamp(frameIndex)
    }

    fun delayMillis(nowNs: Long): Long {
        val remainingNs = (timestamp(frameIndex + 1) - nowNs).coerceAtLeast(0)
        return (remainingNs + 999_999) / 1_000_000
    }

    private fun timestamp(index: Long) = originNs + index * NANOS_PER_SECOND / rate

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
