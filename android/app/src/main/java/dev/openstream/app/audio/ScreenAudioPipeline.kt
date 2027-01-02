package dev.openstream.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import dev.openstream.app.SettingsActivity
import dev.openstream.app.encoder.AudioTimestampTracker
import dev.openstream.app.encoder.EncodedAccessUnit
import dev.openstream.app.encoder.codecConfigBytes
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Single-clock screen-share audio pipeline supporting live switching across
 * Microphone, App audio (AudioPlaybackCapture), Both (saturating mix), and Muted
 * without stopping video or resetting AAC timestamps.
 */
internal class ScreenAudioPipeline(
    context: Context,
    private val mediaProjection: MediaProjection,
    private val sampleRate: Int = 48_000,
    private val channelCount: Int = 1,
    private val bitrate: Int = 128_000,
    initialMode: ScreenAudioMode,
    private val onSilenceStateChanged: ((Boolean) -> Unit)? = null,
    private val onAudioNoticeChanged: ((String?) -> Unit)? = null,
    private val onEncodedAccessUnit: (EncodedAccessUnit) -> Unit,
) {
    private val context = context.applicationContext
    private val prefs = this.context.getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
    private val lifecycleLock = Any()
    private val deliveryLock = Any()
    private val inputLock = Any()

    private var codec: MediaCodec? = null
    private var micRecord: AudioRecord? = null
    private var micRouting: AudioRouting? = null
    private var appCapture: AppPlaybackAudioCapture? = null
    private var captureThread: Thread? = null
    private var lastSelectedCodecName: String? = null
    private var prefListenerRegistered = false

    @Volatile internal var meter: PcmProcessor? = null
        private set
    @Volatile private var captureGeneration = 0L
    @Volatile private var requestedMode: ScreenAudioMode = initialMode
    @Volatile private var playbackCaptureRefused = false
    @Volatile private var micUnavailable = false

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        syncProcessorEffects()
    }

    val isPlaybackCaptureRefused: Boolean get() = playbackCaptureRefused

    fun setMode(nextMode: ScreenAudioMode) {
        requestedMode = nextMode
        micUnavailable = false
        if (nextMode == ScreenAudioMode.MUTED) {
            // Immediately clear buffered app audio so nothing leaks on the next frame.
            synchronized(inputLock) {
                appCapture?.clearBuffer()
            }
        }
        // Wake the capture loop promptly if it is sleeping on the wall-clock pacer.
        captureThread?.interrupt()
    }

    fun start() = synchronized(lifecycleLock) {
        check(hasRecordAudioPermission()) { "RECORD_AUDIO permission is not granted" }
        if (codec != null) stop()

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

            val processor = PcmProcessor(sampleRate, channelCount)
            meter = processor
            prefs.registerOnSharedPreferenceChangeListener(prefListener)
            prefListenerRegistered = true
            syncProcessorEffects()

            val generation = synchronized(deliveryLock) {
                val nextGeneration = captureGeneration + 1
                captureGeneration = nextGeneration
                nextGeneration
            }

            synchronized(inputLock) {
                captureThread = Thread({
                    runCaptureLoop(encoder, processor, generation)
                }, "OpenStreamScreenAudio").apply {
                    isDaemon = true
                    start()
                }
            }
        } catch (error: Throwable) {
            stop()
            throw error
        }
    }

    /**
     * Phase 1 of teardown (non-blocking): invalidates the capture generation, stops active
     * mic and app AudioRecords so blocking reads return immediately, and interrupts both
     * the mixer loop and the playback capture reader concurrently.
     */
    fun beginStop() {
        synchronized(deliveryLock) {
            captureGeneration += 1
        }
        meter = null
        val routing: AudioRouting?
        val recorder: AudioRecord?
        val playback: AppPlaybackAudioCapture?
        val capture: Thread?
        synchronized(inputLock) {
            routing = micRouting
            micRouting = null
            recorder = micRecord
            playback = appCapture
            capture = captureThread
        }
        runCatching { routing?.close() }
        runCatching { recorder?.stop() }
        runCatching { playback?.beginStop() }
        capture?.interrupt()
    }

    /**
     * Phase 2 of teardown: waits for audio threads up to [remainingMs] (shared deadline),
     * then releases mic AudioRecord, app AudioRecord, and AAC MediaCodec.
     */
    fun finishStop(remainingMs: Long) = synchronized(lifecycleLock) {
        val deadlineNs = System.nanoTime() + remainingMs.coerceAtLeast(0L) * 1_000_000L
        beginStop()
        if (prefListenerRegistered) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
            prefListenerRegistered = false
        }

        val capture = synchronized(inputLock) {
            val t = captureThread
            captureThread = null
            t
        }
        if (capture != null && capture !== Thread.currentThread()) {
            capture.interrupt()
            val joinMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
            if (joinMs > 0L) {
                runCatching { capture.join(joinMs) }
                    .onFailure { Thread.currentThread().interrupt() }
            }
            if (capture.isAlive) {
                Log.w(TAG, "Screen audio capture thread still alive after deadline; releasing resources")
            }
        }

        val appRemainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)
        closeMicrophoneLocked()
        closeAppCaptureLocked(appRemainingMs)

        val encoder = codec
        codec = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
    }

    fun stop(timeoutMs: Long = CAPTURE_THREAD_JOIN_TIMEOUT_MS) {
        beginStop()
        finishStop(timeoutMs)
    }

    private fun runCaptureLoop(encoder: MediaCodec, processor: PcmProcessor, generation: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val frameBytes = AAC_LC_FRAME_SAMPLES * bytesPerSampleFrame()
        val micBuffer = ByteArray(frameBytes)
        val appBuffer = ByteArray(frameBytes)
        val mixedBuffer = ByteArray(frameBytes)
        val outputInfo = MediaCodec.BufferInfo()
        val audioTimestamp = AudioTimestamp()
        val timestampTracker = AudioTimestampTracker(sampleRate)
        val pacer = SingleClockPacer(sampleRate, AAC_LC_FRAME_SAMPLES)

        var capturedSamples = 0L
        var silenceCheckCounter = 0
        var timestampPollCounter = 0
        var lastSilenced = false
        var wasUsingMic = false
        var lastReportedNotice: String? = null

        fun publishNotice(notice: String?) {
            if (notice != lastReportedNotice) {
                lastReportedNotice = notice
                onAudioNoticeChanged?.invoke(notice)
            }
        }

        try {
            while (captureGeneration == generation) {
                val resolved = ScreenAudioPolicy.resolve(
                    requested = requestedMode,
                    muted = requestedMode == ScreenAudioMode.MUTED,
                    hasRecordAudioPermission = hasRecordAudioPermission(),
                    playbackCaptureAvailable = !playbackCaptureRefused,
                )

                var runtimeNotice = resolved.notice
                val activeMic = reconcileMicrophone(generation, resolved.captureMic && !micUnavailable, processor) { reason ->
                    micUnavailable = true
                    runtimeNotice = reason
                }
                val activeApp = reconcileAppAudio(generation, resolved.captureAppAudio) { reason ->
                    playbackCaptureRefused = true
                    runtimeNotice = reason
                }
                publishNotice(runtimeNotice)

                val usingMic = activeMic != null
                if (usingMic != wasUsingMic) {
                    syncProcessorEffects(activeMic != null)
                    if (!usingMic) {
                        pacer.reset()
                        if (lastSilenced) {
                            lastSilenced = false
                            onSilenceStateChanged?.invoke(false)
                        }
                    }
                    wasUsingMic = usingMic
                }

                var primaryBuf: ByteArray? = null
                var primaryBytes = 0
                var outBytes = frameBytes
                var halFramePosition: Long? = null
                var halTimestampNs: Long? = null
                var halPollFailed = false

                if (activeMic != null) {
                    val bytesRead = activeMic.read(micBuffer, 0, frameBytes, AudioRecord.READ_BLOCKING)
                    if (captureGeneration != generation) break
                    if (++silenceCheckCounter >= 50) {
                        silenceCheckCounter = 0
                        val silencedNow = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            runCatching { activeMic.activeRecordingConfiguration?.isClientSilenced == true }
                                .getOrDefault(false)
                        } else false
                        if (silencedNow != lastSilenced) {
                            lastSilenced = silencedNow
                            onSilenceStateChanged?.invoke(silencedNow)
                        }
                    }
                    if (bytesRead > 0) {
                        primaryBuf = micBuffer
                        primaryBytes = bytesRead
                        outBytes = bytesRead
                        val shouldPollTimestamp = !timestampTracker.isHalAnchored ||
                            timestampTracker.needsFastPoll ||
                            ++timestampPollCounter >= TIMESTAMP_POLL_INTERVAL_FRAMES
                        if (shouldPollTimestamp) {
                            timestampPollCounter = 0
                            if (activeMic.getTimestamp(audioTimestamp, AudioTimestamp.TIMEBASE_BOOTTIME) ==
                                AudioRecord.SUCCESS
                            ) {
                                halFramePosition = audioTimestamp.framePosition
                                halTimestampNs = audioTimestamp.nanoTime
                            } else {
                                halPollFailed = true
                            }
                        }
                    } else if (bytesRead < 0) {
                        Log.w(TAG, "Screen share mic read failed ($bytesRead); continuing without mic")
                        micUnavailable = true
                        closeMicrophoneLocked()
                        pacer.reset()
                        publishNotice("Microphone unavailable; continuing screen share")
                        continue
                    } else {
                        drainEncoder(encoder, generation, outputInfo)
                        continue
                    }
                } else {
                    val nowBeforeSleepNs = boottimeNs()
                    val sleepNs = pacer.nextSleepNs(nowBeforeSleepNs)
                    if (sleepNs > 0L) {
                        val sleepMs = sleepNs / 1_000_000L
                        val sleepExtraNs = (sleepNs % 1_000_000L).toInt()
                        try {
                            Thread.sleep(sleepMs, sleepExtraNs)
                        } catch (_: InterruptedException) {
                            // Mode change or stop(); re-evaluate loop immediately.
                            if (captureGeneration != generation) break
                            continue
                        }
                    }
                    if (captureGeneration != generation) break
                    // Allow fallback wall-clock tracking if previously HAL-anchored on mic.
                    halPollFailed = timestampTracker.isHalAnchored
                }

                // Re-check mute right before mixing so a live mute silences immediately.
                val effectiveMuted = requestedMode == ScreenAudioMode.MUTED || !hasRecordAudioPermission()
                val secondaryBytes = if (!effectiveMuted && activeApp != null && activeApp.isRunning()) {
                    activeApp.drainNonBlocking(appBuffer, outBytes)
                } else {
                    0
                }

                AudioPcmMixer.mixPcm16Saturating(
                    primary = primaryBuf,
                    primaryLength = primaryBytes,
                    secondary = if (secondaryBytes > 0) appBuffer else null,
                    secondaryLength = secondaryBytes,
                    output = mixedBuffer,
                    outputLength = outBytes,
                    muted = effectiveMuted,
                )

                processor.process(mixedBuffer, outBytes, effectiveMuted)
                val samplesRead = outBytes / bytesPerSampleFrame()
                val presentationTimeUs = timestampTracker.nextPresentationTimeUs(
                    capturedSamplesBeforeRead = capturedSamples,
                    samplesRead = samplesRead,
                    nowBoottimeNs = boottimeNs(),
                    halFramePosition = halFramePosition,
                    halTimestampNs = halTimestampNs,
                    halPollFailed = halPollFailed,
                )

                val inputIndex = encoder.dequeueInputBuffer(10_000)
                if (captureGeneration != generation) break
                if (inputIndex >= 0) {
                    val inputBuffer = encoder.getInputBuffer(inputIndex)
                    if (inputBuffer != null) {
                        inputBuffer.clear()
                        inputBuffer.put(mixedBuffer, 0, outBytes)
                        encoder.queueInputBuffer(inputIndex, 0, outBytes, presentationTimeUs, 0)
                    }
                }
                capturedSamples += samplesRead
                drainEncoder(encoder, generation, outputInfo)
            }
        } catch (error: Exception) {
            if (captureGeneration == generation) {
                Log.e(TAG, "Screen audio pipeline failed; continuing video without audio", error)
                publishNotice("Audio stopped; sharing video without audio")
            }
        } finally {
            stopActiveInputsLocked()
        }
    }

    private fun reconcileMicrophone(
        generation: Long,
        wantsMic: Boolean,
        processor: PcmProcessor,
        onWarning: (String) -> Unit,
    ): AudioRecord? {
        if (!wantsMic || captureGeneration != generation) {
            if (micRecord != null) closeMicrophoneLocked()
            return null
        }
        micRecord?.let { return it }
        return try {
            val channelConfig = if (channelCount == 2) {
                AudioFormat.CHANNEL_IN_STEREO
            } else {
                AudioFormat.CHANNEL_IN_MONO
            }
            val minBufferSize = AudioRecord.getMinBufferSize(
                sampleRate,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            check(minBufferSize > 0) { "AudioRecord unsupported for $sampleRate Hz / $channelCount ch" }
            val bufferSize = max(minBufferSize, bytesForDurationMs(MAX_CAPTURE_BUFFER_MS))
            val recorder = createMicRecorder(channelConfig, bufferSize)
            if (captureGeneration != generation) {
                runCatching { recorder.release() }
                return null
            }
            val routing = AudioRouting(context, recorder, processor)
            synchronized(inputLock) {
                if (captureGeneration != generation) {
                    runCatching { recorder.release() }
                    return null
                }
                micRecord = recorder
                micRouting = routing
            }
            routing.start()
            recorder.startRecording()
            recorder
        } catch (error: Exception) {
            Log.w(TAG, "Could not start microphone during screen share", error)
            closeMicrophoneLocked()
            onWarning("Microphone unavailable; continuing screen share")
            null
        }
    }

    private fun reconcileAppAudio(
        generation: Long,
        wantsAppAudio: Boolean,
        onRefused: (String) -> Unit,
    ): AppPlaybackAudioCapture? {
        if (!wantsAppAudio || captureGeneration != generation) {
            if (appCapture != null) closeAppCaptureLocked()
            return null
        }
        appCapture?.takeIf { it.isRunning() }?.let { return it }
        closeAppCaptureLocked()
        return try {
            val capture = AppPlaybackAudioCapture(
                context = context,
                mediaProjection = mediaProjection,
                sampleRate = sampleRate,
                targetChannelCount = channelCount,
                onFailure = { reason ->
                    playbackCaptureRefused = true
                    onAudioNoticeChanged?.invoke(reason)
                },
            )
            synchronized(inputLock) {
                if (captureGeneration != generation) {
                    return null
                }
                appCapture = capture
            }
            capture.start()
            capture
        } catch (error: Exception) {
            Log.w(TAG, "AudioPlaybackCapture refused or failed", error)
            closeAppCaptureLocked()
            val fallbackNotice = if (requestedMode == ScreenAudioMode.BOTH) {
                ScreenAudioPolicy.NOTICE_APP_AUDIO_FALLBACK_MIC
            } else {
                ScreenAudioPolicy.NOTICE_APP_AUDIO_UNAVAILABLE
            }
            onRefused(fallbackNotice)
            null
        }
    }

    private fun stopActiveInputsLocked(appRemainingMs: Long = 100L) {
        closeMicrophoneLocked()
        closeAppCaptureLocked(appRemainingMs)
    }

    private fun closeMicrophoneLocked() {
        val routing: AudioRouting?
        val recorder: AudioRecord?
        synchronized(inputLock) {
            routing = micRouting
            micRouting = null
            recorder = micRecord
            micRecord = null
        }
        runCatching { routing?.close() }
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
    }

    private fun closeAppCaptureLocked(remainingMs: Long = 100L) {
        val capture: AppPlaybackAudioCapture?
        synchronized(inputLock) {
            capture = appCapture
            appCapture = null
        }
        runCatching {
            capture?.beginStop()
            capture?.finishStop(remainingMs)
        }
    }

    private fun syncProcessorEffects(micActive: Boolean = micRecord != null) {
        val processor = meter ?: return
        processor.highPass = micActive && prefs.getBoolean(SettingsActivity.KEY_HIGH_PASS, false)
        processor.limiter = prefs.getBoolean(SettingsActivity.KEY_LIMITER, false)
    }

    private fun hasRecordAudioPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun boottimeNs(): Long =
        runCatching { SystemClock.elapsedRealtimeNanos() }.getOrElse { System.nanoTime() }

    private fun drainEncoder(encoder: MediaCodec, generation: Long, info: MediaCodec.BufferInfo) {
        while (captureGeneration == generation) {
            val outputIndex = encoder.dequeueOutputBuffer(info, 0)
            if (captureGeneration != generation) break
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                encoder.outputFormat.codecConfigBytes()?.let { config ->
                    val accessUnit = EncodedAccessUnit(
                        data = config,
                        presentationTimeUs = 0,
                        flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                    )
                    if (!deliverIfCurrent(generation, accessUnit)) return
                }
            } else if (outputIndex >= 0) {
                val buffer: ByteBuffer? = encoder.getOutputBuffer(outputIndex)
                val accessUnit = if (buffer != null && info.size > 0) {
                    val bytes = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    buffer.get(bytes)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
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
                } else {
                    null
                }
                encoder.releaseOutputBuffer(outputIndex, false)
                if (captureGeneration != generation) return
                if (accessUnit != null && !deliverIfCurrent(generation, accessUnit)) return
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

    private fun startCompatibleAudioCodec(mime: String, format: MediaFormat): MediaCodec {
        val tried = mutableSetOf<String>()
        var lastError: Throwable? = null
        while (tried.size < 8) {
            lastSelectedCodecName = null
            val candidate = try {
                createAudioCodec(mime, format, tried)
            } catch (error: Throwable) {
                val failedName = lastSelectedCodecName
                if (failedName != null && failedName !in tried) {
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
                runCatching { candidate.stop() }
                runCatching { candidate.release() }
                tried.add(codecName)
                lastError = error
            }
        }
        throw lastError ?: IllegalStateException("No AAC encoder could be started for screen share")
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
                    return@mapNotNull null
                }
                info
            }
            .sortedWith(
                compareByDescending<MediaCodecInfo> { it.isHardwareAccelerated && !it.isSoftwareOnly }
                    .thenBy { it.name },
            )
            .toList()

        val selected = candidates.firstOrNull()
            ?: throw IllegalStateException("No AAC encoder supports $sampleRate Hz / $channelCount ch / $bitrate bps")
        lastSelectedCodecName = selected.name
        return MediaCodec.createByCodecName(selected.name)
    }

    @SuppressLint("MissingPermission")
    private fun createMicRecorder(channelConfig: Int, bufferSize: Int): AudioRecord {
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
                return recorder
            }
            recorder.release()
        }
        throw IllegalStateException("Could not initialize microphone AudioRecord", lastError)
    }

    private fun bytesPerSampleFrame(): Int = channelCount * AudioPcmMixer.BYTES_PER_SAMPLE

    private fun bytesForDurationMs(durationMs: Int): Int {
        val bytes = sampleRate * bytesPerSampleFrame() * durationMs / 1_000
        val aligned = bytes - (bytes % bytesPerSampleFrame())
        return max(aligned, bytesPerSampleFrame())
    }

    private fun maxInputSizeBytes(): Int = max(bytesForDurationMs(40), 16_384)

    companion object {
        private const val TAG = "OpenStreamScreenAudio"
        private const val AAC_LC_FRAME_SAMPLES = 1024
        private const val MAX_CAPTURE_BUFFER_MS = 80
        private const val TIMESTAMP_POLL_INTERVAL_FRAMES = 24
        private const val CAPTURE_THREAD_JOIN_TIMEOUT_MS = 250L
    }
}
