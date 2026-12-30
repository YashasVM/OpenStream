package dev.openstream.app.audio

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log

/**
 * Listens for the level meter before the stream runs, so the microphone can be checked first.
 * Nothing is kept or sent. The stream's own capture replaces it: call [stop] before that starts.
 */
internal class MicMonitor {
    @Volatile var meter: PcmProcessor? = null
        private set
    private var worker: Thread? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var wanted = false
    private var retryAtMs = 0L

    @SuppressLint("MissingPermission") // The caller checks before asking.
    @Synchronized
    fun start(device: AudioDeviceInfo?) {
        if (wanted || SystemClock.elapsedRealtime() < retryAtMs) return
        val smallest = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = runCatching {
            check(smallest > 0)
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(smallest, RATE / 5),
            )
        }.getOrNull()
        if (record?.state != AudioRecord.STATE_INITIALIZED) {
            record?.release()
            retryAtMs = SystemClock.elapsedRealtime() + RETRY_MS
            return
        }
        if (device != null) record.preferredDevice = device
        wanted = true
        recorder = record
        worker = Thread({ listen(record) }, "OpenStreamMicMonitor").apply { isDaemon = true; start() }
    }

    private fun listen(record: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        try {
            record.startRecording()
            val processor = PcmProcessor(RATE, 1)
            val buffer = ByteArray(RATE / 25 * 2)
            while (wanted) {
                val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (count < 0) error("read returned $count")
                if (count == 0) continue
                processor.process(buffer, count, muted = false)
                if (wanted) meter = processor
            }
        } catch (e: Exception) {
            Log.w("OpenStreamMic", "Level check stopped", e)
            retryAtMs = SystemClock.elapsedRealtime() + RETRY_MS
        } finally {
            meter = null
            runCatching { record.stop() }
            record.release()
            wanted = false
        }
    }

    /** Non-blocking stop signal safe from the UI thread even if the worker is shutting down. */
    fun requestStop() {
        wanted = false
        meter = null
        runCatching { recorder?.stop() }
    }

    /** Returns once the microphone is free again, or after a short wait. */
    @Synchronized
    fun stop() {
        if (worker == null) return
        wanted = false
        meter = null
        runCatching { recorder?.stop() }
        runCatching { worker?.join(300) }
        worker = null
        recorder = null
    }

    private companion object {
        const val RATE = 16_000
        const val RETRY_MS = 5_000L
    }
}
