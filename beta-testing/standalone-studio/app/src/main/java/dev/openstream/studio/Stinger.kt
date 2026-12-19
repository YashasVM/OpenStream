package dev.openstream.studio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.view.Surface
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

data class Stinger(
    val name: String,
    val uri: Uri,
    val timing: StingerTiming,
    val matte: Matte,
    val audioResId: Int = 0,
)

/** Audio tracks are ignored. Decoded video is released directly to the OES surface. */
internal class StingerDecoder(private val context: Context) {
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong()

    fun play(stinger: Stinger, output: Surface, started: (Long) -> Unit, failed: () -> Unit) {
        val run = generation.incrementAndGet()
        worker.execute {
            try {
                if (generation.get() == run) decode(stinger, output, run, started)
            } catch (_: Exception) {
                if (generation.get() == run) failed()
            } finally {
                output.release()
            }
        }
    }

    fun cancel() { generation.incrementAndGet() }

    fun close() {
        cancel()
        worker.shutdown()
    }

    private fun decode(stinger: Stinger, output: Surface, run: Long, started: (Long) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, stinger.uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: error("Missing video track")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
            val decoder = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                !info.isEncoder && info.isHardwareAccelerated && !info.isSoftwareOnly &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    runCatching { info.getCapabilitiesForType(mime).isFormatSupported(format) }.getOrDefault(false)
            } ?: error("Hardware decoder unavailable")
            val active = MediaCodec.createByCodecName(decoder.name)
            codec = active
            active.configure(format, output, null, 0)
            active.start()
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var firstPts = 0L
            var start = 0L
            val deadline = System.nanoTime() + 5_000_000_000L
            while (generation.get() == run) {
                if (start == 0L) check(System.nanoTime() < deadline) { "No video output" }
                if (!inputEnded) {
                    val inputIndex = active.dequeueInputBuffer(5_000)
                    if (inputIndex >= 0) {
                        val buffer = checkNotNull(active.getInputBuffer(inputIndex))
                        val size = extractor.readSampleData(buffer, 0)
                        inputEnded = size < 0
                        active.queueInputBuffer(inputIndex, 0, size.coerceAtLeast(0),
                            if (inputEnded) 0 else extractor.sampleTime,
                            if (inputEnded) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        if (!inputEnded) extractor.advance()
                    }
                }
                val index = active.dequeueOutputBuffer(info, 5_000)
                if (index < 0) continue
                if (info.size > 0) {
                    if (start == 0L) {
                        firstPts = info.presentationTimeUs
                        start = System.nanoTime()
                        started(start)
                    }
                    val elapsedUs = (info.presentationTimeUs - firstPts).coerceAtLeast(0)
                    if (elapsedUs >= stinger.timing.durationMs * 1000) {
                        active.releaseOutputBuffer(index, false)
                        return
                    }
                    val time = start + elapsedUs * 1000
                    while (generation.get() == run && System.nanoTime() < time) {
                        LockSupport.parkNanos(minOf(time - System.nanoTime(), 5_000_000L))
                    }
                    if (generation.get() == run) active.releaseOutputBuffer(index, time)
                    else active.releaseOutputBuffer(index, false)
                } else active.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                    check(start != 0L) { "Empty video" }
                    return
                }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }
}
