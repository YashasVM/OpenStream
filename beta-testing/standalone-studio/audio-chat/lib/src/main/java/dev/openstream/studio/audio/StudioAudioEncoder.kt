package dev.openstream.studio.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Real-time microphone AAC-LC encoder. Callback buffers are borrowed through the callback only.
 * Use the presentation timestamp from the callback with the same monotonic clock as video.
 */
class StudioAudioEncoder(
    context: Context,
    val processor: StudioAudioProcessor = StudioAudioProcessor(),
    private val bitrate: Int = 128_000,
    private val onError: (Exception) -> Unit = {},
    private val onFormat: (MediaFormat) -> Unit = {},
    private val onAccessUnit: (data: ByteBuffer, presentationTimeUs: Long, flags: Int) -> Unit,
) : AutoCloseable {
    private val context = context.applicationContext
    private val devices = AudioInputDevices(this.context)
    private val lock = Any()
    private var session: Session? = null

    private class Session(val record: AudioRecord, val codec: MediaCodec) {
        @Volatile var running = true
        lateinit var thread: Thread
    }

    @SuppressLint("MissingPermission")
    fun start() = synchronized(lock) {
        check(session == null) { "Stop the current audio session before starting again" }
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "Microphone permission is required"
        }
        val rate = processor.sampleRate
        val channels = processor.channels
        val mask = if (channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(rate, mask, encoding)
        check(minimum > 0) { "Unsupported microphone PCM format" }
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, rate, mask, encoding,
            maxOf(minimum, rate * channels * 2 * 80 / 1000))
        var codec: MediaCodec? = null
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED)
            devices.apply(record, processor.settings.inputDeviceId)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(16384, rate / 50 * channels * 2))
            }
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec = encoder
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val active = Session(record, encoder)
            active.thread = Thread({ capture(active) }, "StudioAudioCapture")
            session = active
            active.thread.start()
        } catch (failure: Throwable) {
            session = null
            release(record, codec)
            throw failure
        }
    }

    override fun close() {
        val active = synchronized(lock) {
            session?.also {
                if (it.running) {
                    it.running = false
                    runCatching { it.record.stop() }
                }
            }
        } ?: return
        if (Thread.currentThread() !== active.thread) active.thread.join()
    }

    private fun capture(active: Session) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val rate = processor.sampleRate
            val channels = processor.channels
            val pcm = ShortArray(maxOf(1, rate / 50) * channels)
            val info = MediaCodec.BufferInfo()
            var capturedFrames = 0L
            val anchorUs = System.nanoTime() / 1000
            var selectedDevice = processor.settings.inputDeviceId
            while (active.running) {
                val desired = processor.settings.inputDeviceId
                if (desired != selectedDevice) {
                    devices.apply(active.record, desired)
                    selectedDevice = desired
                }
                val input = active.codec.dequeueInputBuffer(5_000)
                if (input >= 0 && active.running) {
                    val buffer = checkNotNull(active.codec.getInputBuffer(input))
                    buffer.clear()
                    buffer.order(ByteOrder.nativeOrder())
                    val capacity = minOf(pcm.size, buffer.remaining() / 2 / channels * channels)
                    check(capacity > 0)
                    val count = active.record.read(pcm, 0, capacity, AudioRecord.READ_BLOCKING)
                    if (!active.running) break
                    check(count >= 0 && count % channels == 0) { "AudioRecord returned $count samples" }
                    processor.process(pcm, count)
                    for (i in 0 until count) buffer.putShort(pcm[i])
                    val pts = anchorUs + capturedFrames * 1_000_000L / rate
                    active.codec.queueInputBuffer(input, 0, count * 2, pts, 0)
                    capturedFrames += count / channels
                }
                drain(active, info)
            }
        } catch (failure: Exception) {
            if (active.running) onError(failure)
        } finally {
            synchronized(lock) {
                release(active.record, active.codec)
                session = null
            }
        }
    }

    private fun drain(active: Session, info: MediaCodec.BufferInfo) {
        while (active.running) {
            val index = active.codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(active.codec.outputFormat)
                index < 0 -> return
                else -> try {
                    val buffer = active.codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0) {
                        buffer.limit(info.offset + info.size)
                        buffer.position(info.offset)
                        onAccessUnit(buffer, info.presentationTimeUs, info.flags)
                    }
                } finally {
                    active.codec.releaseOutputBuffer(index, false)
                }
            }
        }
    }

    private fun release(record: AudioRecord, codec: MediaCodec?) {
        runCatching { record.stop() }
        runCatching { record.release() }
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
    }
}
