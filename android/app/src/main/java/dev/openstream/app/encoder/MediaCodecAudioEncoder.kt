package dev.openstream.app.encoder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.util.Log
import dev.openstream.app.audio.AudioRouting
import dev.openstream.app.audio.PcmProcessor
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Captures microphone audio via AudioRecord and encodes it to AAC using MediaCodec.
 * Encoded access units are delivered via [onEncodedAccessUnit] for muxing into MPEG-TS.
 */
class MediaCodecAudioEncoder(
    context: Context,
    private val sampleRate: Int = 48_000,
    private val channelCount: Int = 1,
    private val bitrate: Int = 128_000,
    private val onSilenceStateChanged: ((Boolean) -> Unit)? = null,
    private val onEncodedAccessUnit: (EncodedAccessUnit) -> Unit,
) {
    private val context = context.applicationContext
    private var codec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var routing: AudioRouting? = null
    @Volatile internal var meter: PcmProcessor? = null
        private set
    private var captureThread: Thread? = null
    @Volatile private var captureGeneration = 0L
    private val lifecycleLock = Any()
    private val deliveryLock = Any()
    private var lastSelectedCodecName: String? = null

    /** When true, captured PCM is replaced with silence so the AAC stream stays continuous. */
    @Volatile var muted: Boolean = false

    fun start() = synchronized(lifecycleLock) {
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "Microphone permission is not granted"
        }
        // If already running, stop first to allow clean restart
        if (codec != null) {
            stop()
        }

        try {
            val mime = MediaFormat.MIMETYPE_AUDIO_AAC
            val format = MediaFormat.createAudioFormat(mime, sampleRate, channelCount).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSizeBytes())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                }
            }

            val encoder = startCompatibleAudioCodec(mime, format)
            codec = encoder

            val channelConfig = if (channelCount == 2) {
                AudioFormat.CHANNEL_IN_STEREO
            } else {
                AudioFormat.CHANNEL_IN_MONO
            }
            val minBufferSize = AudioRecord.getMinBufferSize(
                sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT
            )
            check(minBufferSize > 0) { "AudioRecord does not support $sampleRate Hz / $channelCount ch PCM16" }
            // Target at most 80 ms of capture buffering where the device minimum allows it.
            // READ_BLOCKING applies backpressure once this capacity is reached instead of allowing audio to trail video.
            val targetBufferSize = bytesForDurationMs(MAX_CAPTURE_BUFFER_MS)
            if (minBufferSize > targetBufferSize) {
                Log.w(TAG, "AudioRecord minimum buffer exceeds the ${MAX_CAPTURE_BUFFER_MS} ms latency target: $minBufferSize bytes")
            }
            val bufferSize = max(minBufferSize, targetBufferSize)

            val recorder = createRecorder(channelConfig, bufferSize)
            audioRecord = recorder
            val processor = PcmProcessor(sampleRate, channelCount)
            routing = AudioRouting(context, recorder, processor)
            routing?.start()
            recorder.startRecording()
            meter = processor

            val generation = synchronized(deliveryLock) {
                val nextGeneration = captureGeneration + 1
                captureGeneration = nextGeneration
                nextGeneration
            }
            captureThread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                // Align PCM reads to exactly 1024 samples (21.33 ms @ 48 kHz = 1 AAC-LC frame)
                // to avoid partial-frame buffering jitter inside MediaCodec.
                val pcmBuffer = ByteArray(AAC_LC_FRAME_SAMPLES * bytesPerSampleFrame())
                var capturedSamples = 0L
                // Anchor audio PTS on CLOCK_BOOTTIME (elapsedRealtimeNanos) so
                // audio, Camera2/DynamicScaleSurface video, and /clock-sync
                // share one monotonic clock domain.
                val startPresentationTimeUs = runCatching {
                    android.os.SystemClock.elapsedRealtimeNanos() / 1_000L
                }.getOrElse { System.nanoTime() / 1_000L }
                var droppedInputFrames = 0L
                var silenceCheckCounter = 0
                var lastSilenced = false
                try {
                    while (captureGeneration == generation) {
                        val bytesRead = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            recorder.read(pcmBuffer, 0, pcmBuffer.size, AudioRecord.READ_BLOCKING)
                        } else {
                            @Suppress("DEPRECATION")
                            recorder.read(pcmBuffer, 0, pcmBuffer.size)
                        }
                        if (captureGeneration != generation) break
                        if (++silenceCheckCounter >= 50) {
                            silenceCheckCounter = 0
                            val silencedNow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                runCatching { recorder.activeRecordingConfiguration?.isClientSilenced == true }
                                    .getOrDefault(false)
                            } else false
                            if (silencedNow != lastSilenced) {
                                lastSilenced = silencedNow
                                onSilenceStateChanged?.invoke(silencedNow)
                            }
                        }
                        if (bytesRead > 0) {
                            processor.process(pcmBuffer, bytesRead, muted)
                            val samplesRead = bytesRead / bytesPerSampleFrame()
                            val inputIndex = encoder.dequeueInputBuffer(10_000)
                            if (captureGeneration != generation) break
                            if (inputIndex >= 0) {
                                val inputBuffer = encoder.getInputBuffer(inputIndex)
                                if (inputBuffer != null) {
                                    val presentationTimeUs =
                                        startPresentationTimeUs + capturedSamples * 1_000_000L / sampleRate
                                    inputBuffer.clear()
                                    inputBuffer.put(pcmBuffer, 0, bytesRead)
                                    encoder.queueInputBuffer(inputIndex, 0, bytesRead, presentationTimeUs, 0)
                                } else {
                                    droppedInputFrames += 1
                                    Log.w(TAG, "Dropping audio input frame: codec input buffer null (total dropped=$droppedInputFrames)")
                                }
                            } else {
                                droppedInputFrames += 1
                                Log.w(TAG, "Dropping audio input frame: no codec input buffer available (total dropped=$droppedInputFrames)")
                            }
                            capturedSamples += samplesRead
                            drainEncoder(encoder, generation)
                        } else if (bytesRead < 0) {
                            // AudioRecord reports terminal capture failures as negative error codes.
                            // In particular ERROR_DEAD_OBJECT requires the recorder to be recreated;
                            // continuing here would spin the urgent-audio thread and never recover audio.
                            throw IllegalStateException("AudioRecord read failed: $bytesRead")
                        } else {
                            drainEncoder(encoder, generation)
                        }
                    }
                } catch (error: Exception) {
                    if (captureGeneration == generation) {
                        Log.e(TAG, "Audio capture/encoder failed", error)
                        deliverIfCurrent(
                            generation,
                            EncodedAccessUnit(
                                data = ByteArray(0),
                                presentationTimeUs = 0,
                                flags = 0,
                                encoderFailure = true,
                            ),
                        )
                    }
                }
            }, "OpenStreamAudioCapture").apply {
                isDaemon = true
                start()
            }
        } catch (error: Throwable) {
            // start() is transactional: a recorder/codec/thread failure must not leave
            // partially started audio resources behind for the next reconnect.
            stop()
            throw error
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        synchronized(deliveryLock) {
            captureGeneration += 1
        }
        meter = null
        runCatching { routing?.close() }
        routing = null
        val recorder = audioRecord
        audioRecord = null
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        // The capture thread may be blocked in READ_BLOCKING AudioRecord.read or a
        // 10 s dequeueInputBuffer; stopping the recorder above unblocks the read,
        // but never release the codec underneath a still-alive capture thread.
        val capture = captureThread
        if (capture != null && capture !== Thread.currentThread()) {
            runCatching { capture.join(CAPTURE_THREAD_JOIN_TIMEOUT_MS) }
                .onFailure { Thread.currentThread().interrupt() }
            if (capture.isAlive) {
                Log.w(TAG, "Audio capture thread did not exit within timeout; interrupting")
                capture.interrupt()
                runCatching { capture.join(CAPTURE_THREAD_JOIN_TIMEOUT_MS) }
                    .onFailure { Thread.currentThread().interrupt() }
            }
            if (capture.isAlive) {
                Log.w(TAG, "Audio capture thread still alive; releasing codec anyway")
            }
        }
        captureThread = null

        val encoder = codec
        codec = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
    }

    private fun drainEncoder(encoder: MediaCodec, generation: Long) {
        val info = MediaCodec.BufferInfo()
        while (captureGeneration == generation) {
            val outputIndex = encoder.dequeueOutputBuffer(info, 0)
            if (captureGeneration != generation) break
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val newFormat = encoder.outputFormat
                codecConfigFrom(newFormat)?.let { config ->
                    val accessUnit = EncodedAccessUnit(
                        data = config,
                        presentationTimeUs = 0,
                        flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                    )
                    if (!deliverIfCurrent(generation, accessUnit)) return
                }
            } else if (outputIndex >= 0) {
                val buffer: ByteBuffer? = encoder.getOutputBuffer(outputIndex)
                if (buffer != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.get(bytes)
                    if (captureGeneration != generation) {
                        runCatching { encoder.releaseOutputBuffer(outputIndex, false) }
                        return
                    }
                    val accessUnit = if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        EncodedAccessUnit(
                            data = bytes,
                            presentationTimeUs = 0,
                            flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                        )
                    } else {
                        EncodedAccessUnit(
                            data = bytes,
                            presentationTimeUs = info.presentationTimeUs,
                            flags = info.flags,
                        )
                    }
                    if (!deliverIfCurrent(generation, accessUnit)) {
                        runCatching { encoder.releaseOutputBuffer(outputIndex, false) }
                        return
                    }
                }
                encoder.releaseOutputBuffer(outputIndex, false)
            } else {
                break
            }
        }
    }

    private fun deliverIfCurrent(generation: Long, accessUnit: EncodedAccessUnit): Boolean {
        synchronized(deliveryLock) {
            if (captureGeneration != generation) return false
            onEncodedAccessUnit(accessUnit)
            return true
        }
    }

    private fun codecConfigFrom(format: MediaFormat): ByteArray? = format.codecConfigBytes()

    private fun startCompatibleAudioCodec(mime: String, format: MediaFormat): MediaCodec {
        val tried = mutableSetOf<String>()
        var lastError: Throwable? = null
        while (tried.size < 8) {
            lastSelectedCodecName = null
            val candidate = try {
                if (tried.isEmpty()) {
                    createAudioCodec(mime, format)
                } else {
                    createAudioCodec(mime, format, tried)
                }
            } catch (error: Throwable) {
                val failedName = lastSelectedCodecName
                if (failedName != null && failedName !in tried) {
                    Log.w(TAG, "AAC encoder $failedName failed during creation; trying next compatible codec", error)
                    tried.add(failedName)
                    lastError = error
                    continue
                }
                lastError?.let { error.addSuppressed(it) }
                throw lastError ?: error
            }
            val codecName = lastSelectedCodecName ?: runCatching { candidate.name }.getOrDefault("aac#${tried.size}")
            try {
                candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidate.start()
                return candidate
            } catch (error: Throwable) {
                Log.w(TAG, "AAC encoder $codecName rejected configure/start; trying next compatible codec", error)
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
                tried.add(codecName)
                lastError = error
            }
        }
        throw lastError ?: IllegalStateException("No AAC encoder could be started for $sampleRate Hz / $channelCount ch")
    }

    private fun createAudioCodec(
        mime: String,
        format: MediaFormat,
        excludedNames: Set<String> = emptySet(),
    ): MediaCodec {
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filter { info ->
                info.isEncoder &&
                    info.name !in excludedNames &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
            }
            .mapNotNull { info ->
                val capabilities = runCatching { info.getCapabilitiesForType(mime) }.getOrNull()
                    ?: return@mapNotNull null
                if (!runCatching { capabilities.isFormatSupported(format) }.getOrDefault(false)) {
                    Log.i(TAG, "Skipping incompatible AAC encoder ${info.name}")
                    return@mapNotNull null
                }
                info
            }
            .sortedWith(
                compareByDescending<MediaCodecInfo> { it.isHardwareAccelerated && !it.isSoftwareOnly }
                    .thenBy { it.name }
            )
            .toList()

        val selected = candidates.firstOrNull()
            ?: throw IllegalStateException(
                "No AAC encoder supports $sampleRate Hz / $channelCount ch / $bitrate bps"
            )
        lastSelectedCodecName = selected.name
        if (selected.isHardwareAccelerated && !selected.isSoftwareOnly) {
            Log.i(TAG, "Using hardware audio encoder ${selected.name} for $mime")
        } else {
            Log.w(TAG, "Using compatible software audio encoder ${selected.name} for $mime")
        }
        return MediaCodec.createByCodecName(selected.name)
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(channelConfig: Int, bufferSize: Int): AudioRecord {
        val sources = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                add(MediaRecorder.AudioSource.UNPROCESSED)
            }
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        var lastError: Throwable? = null
        for (source in sources) {
            val recorder = runCatching {
                AudioRecord(
                    source,
                    sampleRate,
                    channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
            }.onFailure { lastError = it }.getOrNull() ?: continue
            if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "Using audio source $source at $sampleRate Hz, $channelCount ch, $bitrate bps")
                return recorder
            }
            recorder.release()
        }
        throw IllegalStateException("Could not initialize AudioRecord", lastError)
    }

    private fun bytesPerSampleFrame(): Int = channelCount * BYTES_PER_PCM16_SAMPLE

    private fun bytesForDurationMs(durationMs: Int): Int {
        val bytes = sampleRate * bytesPerSampleFrame() * durationMs / 1_000
        val aligned = bytes - (bytes % bytesPerSampleFrame())
        return max(aligned, bytesPerSampleFrame())
    }

    private fun maxInputSizeBytes(): Int = max(bytesForDurationMs(40), 16_384)

    companion object {
        private const val TAG = "OpenStreamAudioEncoder"
        private const val BYTES_PER_PCM16_SAMPLE = 2
        private const val AAC_LC_FRAME_SAMPLES = 1024
        private const val MAX_CAPTURE_BUFFER_MS = 80
        private const val CAPTURE_THREAD_JOIN_TIMEOUT_MS = 500L
    }
}
