package dev.openstream.app.encoder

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
    /** Optional MediaCodecInfo.CodecProfileLevel AVC profile, applied only with optional tuning. */
    private val avcProfile: Int? = null,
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
        val candidates = chooseEncoder(width, height, fps, bitrate)
        // For every CBR-capable candidate, also include a VBR retry of the same codec so
        // if CBR configures cleanly and then fails inside start(), we try VBR on that codec
        // before moving on to the next hardware encoder.
        val attempts = candidates.flatMap { candidate ->
            if (candidate.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR && candidate.supportsVbr) {
                listOf(
                    candidate,
                    candidate.copy(bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR),
                )
            } else {
                listOf(candidate)
            }
        }
        var lastError: Throwable? = null
        for ((index, candidate) in attempts.withIndex()) {
            mimeType = candidate.mime
            val modeLabel = if (candidate.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) "CBR" else "VBR"
            Log.i(
                "shinEncoder",
                "Trying hardware encoder ${candidate.name} ($modeLabel, verifiedProfile=${candidate.supportsTarget}) " +
                    "for $mimeType ${width}x${height}@${fps} (${bitrate / 1_000_000} Mbps)",
            )
            val encoder = try {
                createConfiguredEncoder(candidate.name, candidate.bitrateMode, repeatPreviousFrameAfterUs)
            } catch (error: Throwable) {
                Log.w("shinEncoder", "Encoder candidate ${candidate.name} ($modeLabel) rejected configure; trying next", error)
                lastError = error
                if (index == attempts.lastIndex) throw error
                continue
            }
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
                return@synchronized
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
                lastError = error
                Log.w("shinEncoder", "Encoder candidate ${candidate.name} ($modeLabel) failed during start", error)
                if (index == attempts.lastIndex) {
                    throw error
                }
            }
        }
        throw lastError ?: IllegalStateException("OpenStream needs a hardware $mimeType surface encoder")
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
        for (applyOptionalTuning in listOf(true, false)) {
            val encoder = MediaCodec.createByCodecName(codecName)
            try {
                encoder.configure(
                    createVideoFormat(applyOptionalTuning, bitrateMode, repeatPreviousFrameAfterUs),
                    null,
                    null,
                    MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                surface = encoder.createInputSurface()
                if (!applyOptionalTuning && firstError != null) {
                    Log.w(
                        "shinEncoder",
                        "Encoder rejected optional low-latency hints; using core profile",
                        firstError,
                    )
                }
                return encoder
            } catch (error: Throwable) {
                runCatching { surface?.release() }
                surface = null
                runCatching { encoder.release() }
                if (!applyOptionalTuning) {
                    firstError?.let { error.addSuppressed(it) }
                    throw error
                }
                firstError = error
            }
        }
        error("Encoder configuration retry exhausted")
    }

    private fun createVideoFormat(
        applyOptionalTuning: Boolean,
        bitrateMode: Int,
        repeatPreviousFrameAfterUs: Long?,
    ): MediaFormat {
        return MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (preference == CodecPreference.HevcMain10) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyframeIntervalSeconds)
            setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            if (applyOptionalTuning && repeatPreviousFrameAfterUs != null && repeatPreviousFrameAfterUs > 0L) {
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, repeatPreviousFrameAfterUs)
            }
            if (applyOptionalTuning && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setFloat(MediaFormat.KEY_OPERATING_RATE, fps.toFloat())
            }
            if (applyOptionalTuning && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                setInteger(MediaFormat.KEY_LATENCY, 0)
            }
            if (applyOptionalTuning && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            }
            if (applyOptionalTuning && avcProfile != null) {
                setInteger(MediaFormat.KEY_PROFILE, avcProfile)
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

    private data class EncoderCandidate(
        val mime: String,
        val name: String,
        val bitrateMode: Int,
        val hardware: Boolean,
        val supportsTarget: Boolean,
        val supportsVbr: Boolean,
    )

    private fun chooseEncoder(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
    ): List<EncoderCandidate> {
        val mime = preference.advertisedMimeType()
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val candidates = infos.mapNotNull { candidate ->
            if (!candidate.isEncoder ||
                candidate.supportedTypes.none { it.equals(mime, true) }
            ) {
                return@mapNotNull null
            }
            // Never silently fall back to software codecs (c2.android.* / OMX.google.*).
            // Custom ROM vendor codecs occasionally omit isHardwareAccelerated while
            // still reporting isSoftwareOnly == false; allow those for SDR while
            // ranking explicitly hardware-accelerated codecs ahead of them.
            if (candidate.isSoftwareOnly) {
                return@mapNotNull null
            }
            val hardware = candidate.isHardwareAccelerated && !candidate.isSoftwareOnly
            if (preference == CodecPreference.HevcMain10 && !hardware) {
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
            val supportsVbr = capabilities.encoderCapabilities.isBitrateModeSupported(
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            val bitrateMode = when {
                capabilities.encoderCapabilities.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                ) -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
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

            EncoderCandidate(mime, candidate.name, bitrateMode, hardware, supportsTarget, supportsVbr)
        }

        // Rank verified format/size/rate support ahead of unverified hardware candidates,
        // and prefer explicitly hardware-accelerated CBR codecs when tied.
        val ranked = candidates.sortedWith(
            compareByDescending<EncoderCandidate> { it.supportsTarget }
                .thenByDescending { it.hardware }
                .thenByDescending { it.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR },
        )
        if (ranked.isEmpty()) {
            Log.e(
                "shinEncoder",
                "No hardware surface encoder can satisfy ${width}x${height}@${fps} " +
                    "at ${bitrate / 1_000_000} Mbps",
            )
            throw IllegalStateException(
                "OpenStream needs a hardware $mime surface encoder that supports the selected stream profile",
            )
        }
        val primary = ranked.first()
        if (!primary.hardware || !primary.supportsTarget) {
            Log.w(
                "shinEncoder",
                "Using fallback hardware encoder ${primary.name} (hardwareAccelerated=${primary.hardware}, " +
                    "verifiedProfile=${primary.supportsTarget}) for ${width}x${height}@${fps}",
            )
        }
        return ranked
    }

    companion object {
        private const val CALLBACK_THREAD_JOIN_TIMEOUT_MS = 500L
    }
}

internal fun supportsMain10(profiles: List<Int>): Boolean =
    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 in profiles

private fun MediaFormat.integerOrNull(key: String): Int? =
    if (containsKey(key)) getInteger(key) else null

internal fun isHlgMain10Output(profile: Int?, standard: Int?, transfer: Int?, range: Int?): Boolean =
    profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 &&
        standard == MediaFormat.COLOR_STANDARD_BT2020 && transfer == MediaFormat.COLOR_TRANSFER_HLG &&
        range == MediaFormat.COLOR_RANGE_LIMITED
