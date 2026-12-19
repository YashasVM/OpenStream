package dev.openstream.studio.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

enum class CodecPreference {
    ForceAvc,
    HevcMain10,
}

fun CodecPreference.advertisedMimeType(): String {
    return if (this == CodecPreference.HevcMain10) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
}

data class EncodedAccessUnit(
    val data: ByteArray,
    val presentationTimeUs: Long,
    val flags: Int,
    val encoderFailure: Boolean = false,
)

/** Concatenates csd-0..2 from an encoder output format; shared by audio/video encoders. */
internal fun MediaFormat.codecConfigBytes(): ByteArray? {
    val output = ByteArrayOutputStream()
    for (index in 0..2) {
        val key = "csd-$index"
        if (!containsKey(key)) continue
        val buffer = getByteBuffer(key) ?: continue
        val duplicate = buffer.duplicate()
        duplicate.position(0)
        val bytes = ByteArray(duplicate.remaining())
        duplicate.get(bytes)
        output.write(bytes)
    }
    return output.toByteArray().takeIf { it.isNotEmpty() }
}

class MediaCodecVideoEncoder(
    private val preference: CodecPreference,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val keyframeIntervalSeconds: Int,
    /** Preferred AVC profile. Unsupported profiles fall back during configuration. */
    private val avcProfile: Int? = null,
    private val highQualityMode: Boolean = false,
    private val preferVbr: Boolean = false,
    private val onEncodedAccessUnit: (EncodedAccessUnit) -> Unit,
) {
    private var mimeType = preference.advertisedMimeType()
    private var codec: MediaCodec? = null
    private var callbackThread: HandlerThread? = null
    private var surface: Surface? = null
    @Volatile private var streamGeneration = 0L
    private val lifecycleLock = Any()
    private val deliveryLock = Any()
    private val callbackLock = Any()

    val codecName: String
        get() = mimeType

    fun inputSurface(): Surface = checkNotNull(surface) { "Encoder input surface is not ready" }

    /** Changes rate without replacing the input surface or media timestamps. */
    fun setBitrate(bitsPerSecond: Int): Boolean = synchronized(lifecycleLock) {
        require(bitsPerSecond > 0)
        val encoder = codec ?: return false
        runCatching {
            encoder.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond)
            })
        }.onFailure { Log.w("shinEncoder", "Runtime bitrate change rejected", it) }.isSuccess
    }

    /** Asks a running encoder for an IDR frame as soon as possible. */
    fun requestKeyframe(): Boolean = synchronized(lifecycleLock) {
        val encoder = codec ?: return false
        runCatching {
            encoder.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }.isSuccess
    }

    fun start(repeatPreviousFrameAfterUs: Long? = null) = synchronized(lifecycleLock) {
        // Re-evaluate the codec at every start because bitrate can change per OBS reservation
        // and vendor codec availability may change after a codec failure/restart.
        if (codec != null || callbackThread != null) {
            stop()
        }
        val (resolvedMime, resolvedCodecName, resolvedBitrateMode) = chooseEncoder(width, height, fps, bitrate)
        mimeType = resolvedMime
        val modeLabel = if (resolvedBitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) "CBR" else "VBR"
        Log.i(
            "shinEncoder",
            "Using hardware encoder $resolvedCodecName ($modeLabel) for $mimeType " +
                "${width}x${height}@${fps} (${bitrate / 1_000_000} Mbps)",
        )
        val encoder = createConfiguredEncoder(resolvedCodecName, resolvedBitrateMode, repeatPreviousFrameAfterUs)
        codec = encoder

        val thread = HandlerThread("shinEncoder").apply { start() }
        callbackThread = thread
        val handler = Handler(thread.looper)
        val generation = synchronized(deliveryLock) {
            val nextGeneration = streamGeneration + 1
            streamGeneration = nextGeneration
            nextGeneration
        }
        try {
            encoder.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

                override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    val accessUnit = synchronized(callbackLock) {
                        if (streamGeneration != generation) {
                            runCatching { codec.releaseOutputBuffer(index, false) }
                            return@synchronized null
                        }
                        val buffer: ByteBuffer = codec.getOutputBuffer(index) ?: run {
                            runCatching { codec.releaseOutputBuffer(index, false) }
                            return@synchronized null
                        }
                        if (info.size <= 0) {
                            runCatching { codec.releaseOutputBuffer(index, false) }
                            return@synchronized null
                        }
                        val bytes = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(bytes)
                        runCatching { codec.releaseOutputBuffer(index, false) }
                        EncodedAccessUnit(
                            data = bytes,
                            presentationTimeUs = info.presentationTimeUs,
                            flags = info.flags,
                        )
                    } ?: return
                    deliverIfCurrent(generation, accessUnit)
                }

                override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                    if (streamGeneration != generation) return
                    Log.e("shinEncoder", "MediaCodec encoder error", e)
                    // Route a fatal asynchronous codec failure through the same generation-bound
                    // delivery path as media. SrtStreamClient recognizes this sentinel and marks
                    // the active session failed without attempting to mux an invalid access unit.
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

                override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                    if (streamGeneration != generation) return
                    if (preference == CodecPreference.HevcMain10 && !isHlgMain10Output(
                            format.integerOrNull(MediaFormat.KEY_PROFILE),
                            format.integerOrNull(MediaFormat.KEY_COLOR_STANDARD),
                            format.integerOrNull(MediaFormat.KEY_COLOR_TRANSFER),
                            format.integerOrNull(MediaFormat.KEY_COLOR_RANGE),
                        )) {
                        Log.e("shinEncoder", "Encoder did not confirm Main10 BT2020 HLG limited output: $format")
                        deliverIfCurrent(generation, EncodedAccessUnit(ByteArray(0), 0, 0, encoderFailure = true))
                        return
                    }
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                        format.containsKey(MediaFormat.KEY_LATENCY)
                    ) {
                        Log.i(
                            "shinEncoder",
                            "Encoder accepted latency=${format.getInteger(MediaFormat.KEY_LATENCY)} frame(s)",
                        )
                    }
                    format.codecConfigBytes()?.let { config ->
                        deliverIfCurrent(
                            generation,
                            EncodedAccessUnit(
                                data = config,
                                presentationTimeUs = 0,
                                flags = MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                            ),
                        )
                    }
                }
            }, handler)
            encoder.start()
        } catch (error: Throwable) {
            synchronized(deliveryLock) {
                if (streamGeneration == generation) {
                    streamGeneration += 1
                }
            }
            codec = null
            runCatching { surface?.release() }
            surface = null
            synchronized(callbackLock) {
                runCatching { encoder.stop() }
                runCatching { encoder.release() }
            }
            stopCallbackThread()
            throw error
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        synchronized(deliveryLock) {
            streamGeneration += 1
        }
        val encoder = codec
        codec = null
        runCatching { surface?.release() }
        surface = null
        if (encoder != null) {
            synchronized(callbackLock) {
                runCatching { encoder.stop() }
                runCatching { encoder.release() }
            }
        }
        stopCallbackThread()
    }

    private fun createConfiguredEncoder(
        codecName: String,
        bitrateMode: Int,
        repeatPreviousFrameAfterUs: Long?,
    ): MediaCodec {
        var firstError: Throwable? = null
        for (attempt in videoEncoderTuningAttempts(avcProfile)) {
            val encoder = MediaCodec.createByCodecName(codecName)
            try {
                encoder.configure(
                    createVideoFormat(attempt, bitrateMode, repeatPreviousFrameAfterUs),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                surface = encoder.createInputSurface()
                if (firstError != null) {
                    Log.w(
                        "shinEncoder",
                        "Encoder accepted fallback configuration (AVC profile=${attempt.profile}, " +
                            "tuning=${attempt.tier}, level=${attempt.includeLevel})",
                        firstError,
                    )
                }
                return encoder
            } catch (error: Throwable) {
                runCatching { surface?.release() }
                surface = null
                runCatching { encoder.release() }
                if (attempt.profile == null && attempt.tier == EncoderTuningTier.MINIMAL) {
                    firstError?.let { error.addSuppressed(it) }
                    throw error
                }
                if (firstError == null) firstError = error
            }
        }
        error("Encoder configuration retry exhausted")
    }

    private fun createVideoFormat(
        attempt: EncoderTuningAttempt,
        bitrateMode: Int,
        repeatPreviousFrameAfterUs: Long?,
    ): MediaFormat {
        val includeCore = attempt.tier != EncoderTuningTier.MINIMAL
        val includeAdvisory = attempt.tier == EncoderTuningTier.FULL
        return MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (preference == CodecPreference.HevcMain10) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            } else if (includeCore && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                // Tag SDR H.264 streams as BT.709 limited so YouTube preserves accurate colorimetry.
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeIntervalSeconds)
            setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            if (includeAdvisory && repeatPreviousFrameAfterUs != null && repeatPreviousFrameAfterUs > 0L) {
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, repeatPreviousFrameAfterUs)
            }
            if (includeAdvisory && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setFloat(MediaFormat.KEY_OPERATING_RATE, fps.toFloat())
            }
            if (includeAdvisory && !highQualityMode && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
            }
            if (includeCore && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (attempt.profile != null) {
                setInteger(MediaFormat.KEY_PROFILE, attempt.profile)
                if (attempt.includeLevel) {
                    setInteger(MediaFormat.KEY_LEVEL, avcLevelFor(width, height, fps))
                }
            }
        }
    }

    private fun stopCallbackThread() {
        val thread = callbackThread ?: return
        callbackThread = null
        thread.quitSafely()
        if (Thread.currentThread() != thread) {
            runCatching { thread.join(CALLBACK_THREAD_JOIN_TIMEOUT_MS) }
            if (thread.isAlive) {
                Log.w("shinEncoder", "Encoder callback thread did not exit within timeout")
                thread.quit()
            }
        }
    }

    private fun deliverIfCurrent(generation: Long, accessUnit: EncodedAccessUnit): Boolean {
        synchronized(deliveryLock) {
            if (streamGeneration != generation) return false
            onEncodedAccessUnit(accessUnit)
            return true
        }
    }

    private fun chooseEncoder(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
    ): Triple<String, String, Int> {
        val mime = preference.advertisedMimeType()
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val candidates = infos.mapNotNull { candidate ->
            if (!candidate.isEncoder ||
                !candidate.isHardwareAccelerated ||
                candidate.isSoftwareOnly ||
                candidate.supportedTypes.none { it.equals(mime, true) }
            ) {
                return@mapNotNull null
            }

            val capabilities = runCatching {
                candidate.getCapabilitiesForType(mime)
            }.getOrNull() ?: return@mapNotNull null
            if (preference == CodecPreference.HevcMain10 &&
                !supportsMain10(capabilities.profileLevels.map { it.profile })) return@mapNotNull null
            if (!capabilities.colorFormats.contains(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
            ) {
                return@mapNotNull null
            }
            val supportsCbr = capabilities.encoderCapabilities.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
            )
            val supportsVbr = capabilities.encoderCapabilities.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            val bitrateMode = when {
                preferVbr && supportsVbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                supportsCbr -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                supportsVbr -> {
                    Log.i("shinEncoder", "${candidate.name}: CBR unsupported; falling back to VBR")
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                }
                else -> {
                    Log.d("shinEncoder", "Skipping ${candidate.name}: neither CBR nor VBR is supported")
                    return@mapNotNull null
                }
            }

            val videoCapabilities = capabilities.videoCapabilities
            val supportsTarget = runCatching {
                videoCapabilities.areSizeAndRateSupported(width, height, fps.toDouble()) &&
                    videoCapabilities.bitrateRange.contains(bitrate)
            }.getOrDefault(false)
            if (!supportsTarget) {
                Log.d(
                    "shinEncoder",
                    "Skipping ${candidate.name}: cannot sustain ${width}x${height}@${fps} " +
                        "at ${bitrate / 1_000_000} Mbps",
                )
                return@mapNotNull null
            }

            Triple(mime, candidate.name, bitrateMode)
        }

        val preferredMode = if (preferVbr) {
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        } else {
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
        }
        return candidates.sortedByDescending {
            it.third == preferredMode
        }.firstOrNull() ?: run {
            Log.e(
                "shinEncoder",
                "No hardware surface encoder can satisfy ${width}x${height}@${fps} " +
                    "at ${bitrate / 1_000_000} Mbps",
            )
            throw IllegalStateException(
                "OpenStream needs a hardware $mime encoder that supports the selected stream profile",
            )
        }
    }

    companion object {
        private const val CALLBACK_THREAD_JOIN_TIMEOUT_MS = 500L
    }
}

internal fun avcLevelFor(width: Int, height: Int, fps: Int): Int {
    val pixels = width.toLong() * height.toLong()
    return when {
        pixels > 1920L * 1080L -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
        pixels >= 1920L * 1080L && fps > 30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
        pixels >= 1920L * 1080L -> MediaCodecInfo.CodecProfileLevel.AVCLevel41
        pixels >= 1280L * 720L && fps > 30 -> MediaCodecInfo.CodecProfileLevel.AVCLevel32
        else -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
    }
}

internal enum class EncoderTuningTier {
    FULL,
    CORE,
    MINIMAL,
}

internal data class EncoderTuningAttempt(
    val profile: Int?,
    val tier: EncoderTuningTier,
    val includeLevel: Boolean = true,
)

internal fun videoEncoderTuningAttempts(avcProfile: Int?): List<EncoderTuningAttempt> = buildList {
    add(EncoderTuningAttempt(avcProfile, EncoderTuningTier.FULL, includeLevel = avcProfile != null))
    add(EncoderTuningAttempt(avcProfile, EncoderTuningTier.CORE, includeLevel = avcProfile != null))
    if (avcProfile != null) {
        add(EncoderTuningAttempt(avcProfile, EncoderTuningTier.CORE, includeLevel = false))
        add(EncoderTuningAttempt(avcProfile, EncoderTuningTier.MINIMAL, includeLevel = false))
    }
    if (avcProfile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) {
        add(EncoderTuningAttempt(MediaCodecInfo.CodecProfileLevel.AVCProfileMain, EncoderTuningTier.CORE, includeLevel = true))
        add(EncoderTuningAttempt(MediaCodecInfo.CodecProfileLevel.AVCProfileMain, EncoderTuningTier.CORE, includeLevel = false))
        add(EncoderTuningAttempt(MediaCodecInfo.CodecProfileLevel.AVCProfileMain, EncoderTuningTier.MINIMAL, includeLevel = false))
    }
    add(EncoderTuningAttempt(null, EncoderTuningTier.MINIMAL, includeLevel = false))
}

internal fun supportsMain10(profiles: List<Int>): Boolean =
    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 in profiles

private fun MediaFormat.integerOrNull(key: String): Int? =
    if (containsKey(key)) getInteger(key) else null

internal fun isHlgMain10Output(profile: Int?, standard: Int?, transfer: Int?, range: Int?): Boolean =
    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 &&
        standard == MediaFormat.COLOR_STANDARD_BT2020 && transfer == MediaFormat.COLOR_TRANSFER_HLG &&
        range == MediaFormat.COLOR_RANGE_LIMITED
