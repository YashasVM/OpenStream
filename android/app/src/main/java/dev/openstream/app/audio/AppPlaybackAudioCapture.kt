package dev.openstream.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import kotlin.math.max

/**
 * Captures internal app playback audio on Android 10+ (API 29+) using
 * [AudioPlaybackCaptureConfiguration] and feeds a bounded non-blocking ring buffer
 * matching the encoder's sample rate and channel count.
 *
 * Uses READ_NON_BLOCKING on its reader thread so silent apps or apps that block
 * playback capture never stall the mixer clock or teardown.
 */
internal class AppPlaybackAudioCapture(
    context: Context,
    private val mediaProjection: MediaProjection,
    private val sampleRate: Int,
    private val targetChannelCount: Int,
    private val onFailure: ((String) -> Unit)? = null,
) {
    private val context = context.applicationContext
    private val frameAlignmentBytes = targetChannelCount * AudioPcmMixer.BYTES_PER_SAMPLE
    private val ringBuffer = BoundedPcmRingBuffer(
        capacityBytes = sampleRate * frameAlignmentBytes * RING_CAPACITY_MS / 1_000,
        frameAlignmentBytes = frameAlignmentBytes,
    )
    private val lifecycleLock = Any()
    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null
    @Volatile private var running = false

    fun start() {
        synchronized(lifecycleLock) {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                "RECORD_AUDIO permission is required for app audio capture"
            }
            if (running) return

            try {
                val (recorder, captureChannels) = createPlaybackRecorder()
                audioRecord = recorder
                ringBuffer.clear()
                recorder.startRecording()
                running = true

                readerThread = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    val readBuf = ByteArray(READ_CHUNK_SAMPLES * captureChannels * AudioPcmMixer.BYTES_PER_SAMPLE)
                    val convertedBuf = ByteArray(READ_CHUNK_SAMPLES * targetChannelCount * AudioPcmMixer.BYTES_PER_SAMPLE)
                    try {
                        while (running) {
                            val bytesRead = recorder.read(readBuf, 0, readBuf.size, AudioRecord.READ_NON_BLOCKING)
                            if (!running) break
                            if (bytesRead > 0) {
                                if (captureChannels == targetChannelCount) {
                                    ringBuffer.write(readBuf, 0, bytesRead)
                                } else {
                                    val convertedBytes = AudioPcmMixer.convertChannelsPcm16(
                                        src = readBuf,
                                        srcLength = bytesRead,
                                        srcChannels = captureChannels,
                                        dstChannels = targetChannelCount,
                                        dst = convertedBuf,
                                    )
                                    if (convertedBytes > 0) {
                                        ringBuffer.write(convertedBuf, 0, convertedBytes)
                                    }
                                }
                            } else if (bytesRead == 0) {
                                // No app is playing capturable audio right now; back off briefly without blocking the mixer.
                                try {
                                    Thread.sleep(IDLE_POLL_SLEEP_MS)
                                } catch (_: InterruptedException) {
                                    if (!running) break
                                }
                            } else {
                                throw IllegalStateException("App audio AudioRecord read failed: $bytesRead")
                            }
                        }
                    } catch (error: Exception) {
                        if (running) {
                            Log.w(TAG, "App audio playback capture stopped with error", error)
                            running = false
                            ringBuffer.clear()
                            onFailure?.invoke("App audio stopped: ${error.message ?: "capture ended"}")
                        }
                    }
                }, "OpenStreamAppAudioCapture").apply {
                    isDaemon = true
                    start()
                }
            } catch (error: Throwable) {
                stop()
                throw error
            }
        }
    }

    fun drainNonBlocking(dst: ByteArray, requestedBytes: Int): Int =
        ringBuffer.readNonBlocking(dst, 0, requestedBytes)

    fun clearBuffer() {
        ringBuffer.clear()
    }

    fun isRunning(): Boolean = running

    /**
     * Phase 1 of teardown (non-blocking): signals the reader thread to stop, stops the
     * AudioRecord so any read unblocks, and interrupts idle sleep without blocking.
     */
    fun beginStop() {
        running = false
        val recorder: AudioRecord?
        val thread: Thread?
        synchronized(lifecycleLock) {
            recorder = audioRecord
            thread = readerThread
        }
        runCatching { recorder?.stop() }
        thread?.interrupt()
    }

    /**
     * Phase 2 of teardown: joins the reader thread within [remainingMs] and releases the
     * AudioRecord and ring buffer.
     */
    fun finishStop(remainingMs: Long) {
        running = false
        val thread: Thread?
        synchronized(lifecycleLock) {
            thread = readerThread
            readerThread = null
        }
        if (thread != null && thread !== Thread.currentThread()) {
            thread.interrupt()
            if (remainingMs > 0L) {
                runCatching { thread.join(remainingMs) }
                    .onFailure { Thread.currentThread().interrupt() }
            }
        }
        val recorder: AudioRecord?
        synchronized(lifecycleLock) {
            recorder = audioRecord
            audioRecord = null
        }
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        ringBuffer.clear()
    }

    fun stop(timeoutMs: Long = STOP_JOIN_TIMEOUT_MS) {
        beginStop()
        finishStop(timeoutMs)
    }

    @SuppressLint("MissingPermission")
    private fun createPlaybackRecorder(): Pair<AudioRecord, Int> {
        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val channelCandidates = if (targetChannelCount == 1) listOf(1, 2) else listOf(2, 1)
        var lastError: Throwable? = null
        for (channels in channelCandidates) {
            val channelMask = if (channels == 2) {
                AudioFormat.CHANNEL_IN_STEREO
            } else {
                AudioFormat.CHANNEL_IN_MONO
            }
            val minBuffer = AudioRecord.getMinBufferSize(
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuffer <= 0) continue
            val frameBytes = channels * AudioPcmMixer.BYTES_PER_SAMPLE
            val targetBuffer = max(
                minBuffer,
                ((sampleRate * frameBytes * CAPTURE_BUFFER_MS / 1_000) / frameBytes) * frameBytes,
            )
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()
            val recorder = runCatching {
                AudioRecord.Builder()
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(targetBuffer)
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
            }.onFailure { lastError = it }.getOrNull() ?: continue

            if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "Started AudioPlaybackCapture at $sampleRate Hz, $channels ch (output $targetChannelCount ch)")
                return recorder to channels
            }
            runCatching { recorder.release() }
        }
        throw IllegalStateException("Could not initialize AudioPlaybackCapture AudioRecord", lastError)
    }

    companion object {
        private const val TAG = "OpenStreamAppAudio"
        private const val READ_CHUNK_SAMPLES = 512
        private const val CAPTURE_BUFFER_MS = 80
        private const val RING_CAPACITY_MS = 120
        private const val IDLE_POLL_SLEEP_MS = 5L
        private const val STOP_JOIN_TIMEOUT_MS = 200L
    }
}
