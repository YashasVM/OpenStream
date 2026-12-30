package dev.openstream.app.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import dev.openstream.app.stream.SafetyBitrate
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Tiered optional-tuning fallback order for MediaCodec.configure().
 * Avoids throwing away zero-B-frame, low-latency, priority, and BT.709 color
 * signaling when an encoder only rejects QP bounds, ROI, low-latency flag, or
 * an explicit profile/level pair.
 */
internal enum class EncoderTuningTier {
    FULL,
    STANDARD,
    LOW_LATENCY_AND_COLOR,
    CORE,
}

internal fun encoderTuningTiers(
    hasAdvancedHints: Boolean,
    hasProfileOrLevel: Boolean,
): List<EncoderTuningTier> = buildList {
    if (hasAdvancedHints) add(EncoderTuningTier.FULL)
    if (hasProfileOrLevel) add(EncoderTuningTier.STANDARD)
    add(EncoderTuningTier.LOW_LATENCY_AND_COLOR)
    add(EncoderTuningTier.CORE)
}

/**
 * Picks the lowest supported codec level that satisfies [width]x[height]@[fps]
 * and [bitrate], preferring Main tier over High tier for HEVC. Avoids tagging
 * 1080p30 streams as Level 5.2/6.2 or HEVC High Tier 6.2, which can push weak
 * PC decoders off hardware acceleration or cause encoder configure rejections.
 */
internal fun selectRecommendedCodecLevel(
    mime: String,
    width: Int,
    height: Int,
    fps: Int,
    bitrate: Int,
    supportedLevels: Collection<Int>,
): Int? {
    if (supportedLevels.isEmpty()) return null
    val supportedSet = supportedLevels.toSet()
    val safeW = width.coerceAtLeast(16)
    val safeH = height.coerceAtLeast(16)
    val safeFps = fps.coerceAtLeast(1)
    val safeBitrate = bitrate.coerceAtLeast(1)
    return when (mime) {
        MediaFormat.MIMETYPE_VIDEO_AVC -> {
            val mbW = (safeW + 15) / 16
            val mbH = (safeH + 15) / 16
            val mbPerFrame = mbW.toLong() * mbH
            val mbPerSecond = mbPerFrame * safeFps
            AVC_LEVEL_LIMITS.firstOrNull { spec ->
                spec.level in supportedSet &&
                    mbPerFrame <= spec.maxFrameUnits &&
                    mbPerSecond <= spec.maxUnitsPerSec &&
                    safeBitrate <= spec.maxBitrate
            }?.level ?: supportedLevels.maxOrNull()
        }
        MediaFormat.MIMETYPE_VIDEO_HEVC -> {
            val samplesPerFrame = safeW.toLong() * safeH
            val samplesPerSecond = samplesPerFrame * safeFps
            HEVC_MAIN_TIER_LEVEL_LIMITS.firstOrNull { spec ->
                spec.level in supportedSet &&
                    samplesPerFrame <= spec.maxFrameUnits &&
                    samplesPerSecond <= spec.maxUnitsPerSec &&
                    safeBitrate <= spec.maxBitrate
            }?.level ?: HEVC_HIGH_TIER_LEVEL_LIMITS.firstOrNull { spec ->
                spec.level in supportedSet &&
                    samplesPerFrame <= spec.maxFrameUnits &&
                    samplesPerSecond <= spec.maxUnitsPerSec &&
                    safeBitrate <= spec.maxBitrate
            }?.level ?: supportedLevels.maxOrNull()
        }
        else -> supportedLevels.maxOrNull()
    }
}

private data class CodecLevelLimit(
    val level: Int,
    val maxFrameUnits: Long,
    val maxUnitsPerSec: Long,
    val maxBitrate: Int,
)

// ITU-T H.264 Table A-1 (Main/High profile ceilings; High allows 1.25x Main bitrate,
// using Main ceilings here keeps a safe margin for decoders with strict level checks).
private val AVC_LEVEL_LIMITS = listOf(
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel3, 1_620L, 40_500L, 10_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel31, 3_600L, 108_000L, 14_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel32, 5_120L, 216_000L, 20_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel4, 8_192L, 245_760L, 20_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel41, 8_192L, 245_760L, 50_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel42, 8_704L, 522_240L, 50_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel5, 22_080L, 589_824L, 135_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel51, 36_864L, 983_040L, 240_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel52, 36_864L, 2_073_600L, 240_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel6, 139_264L, 4_177_920L, 240_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel61, 139_264L, 8_355_840L, 480_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.AVCLevel62, 139_264L, 16_711_680L, 800_000_000),
)

// ITU-T H.265 Table A.8 / A.9 (Main tier first so SDR/HLG streams don't advertise High Tier unnecessarily).
private val HEVC_MAIN_TIER_LEVEL_LIMITS = listOf(
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel3, 552_960L, 16_588_800L, 6_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31, 983_040L, 33_177_600L, 10_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4, 2_228_224L, 66_846_720L, 12_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41, 2_228_224L, 133_693_440L, 20_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5, 8_912_896L, 267_386_880L, 25_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51, 8_912_896L, 534_773_760L, 40_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52, 8_912_896L, 1_069_547_520L, 60_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel6, 35_651_584L, 1_069_547_520L, 60_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel61, 35_651_584L, 2_139_095_040L, 120_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel62, 35_651_584L, 4_278_190_080L, 240_000_000),
)

private val HEVC_HIGH_TIER_LEVEL_LIMITS = listOf(
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel4, 2_228_224L, 66_846_720L, 30_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel41, 2_228_224L, 133_693_440L, 50_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel5, 8_912_896L, 267_386_880L, 100_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel51, 8_912_896L, 534_773_760L, 160_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel52, 8_912_896L, 1_069_547_520L, 240_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel6, 35_651_584L, 1_069_547_520L, 240_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel61, 35_651_584L, 2_139_095_040L, 480_000_000),
    CodecLevelLimit(MediaCodecInfo.CodecProfileLevel.HEVCHighTierLevel62, 35_651_584L, 4_278_190_080L, 800_000_000),
)

enum class CodecPreference {
    ForceAvc,
    HevcSdr,
    HevcMain10,
}

fun CodecPreference.advertisedMimeType(): String {
    return if (this == CodecPreference.HevcMain10 || this == CodecPreference.HevcSdr) {
        MediaFormat.MIMETYPE_VIDEO_HEVC
    } else {
        MediaFormat.MIMETYPE_VIDEO_AVC
    }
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
    private data class CandidateHints(
        val mime: String,
        val name: String,
        val bitrateMode: Int,
        val qpBounds: Boolean,
        val roiSupported: Boolean,
        val lowLatencyFeature: Boolean,
        val optionalProfile: Int?,
        val optionalLevel: Int?,
        val hardware: Boolean,
        val supportsTarget: Boolean,
        val supportsVbr: Boolean,
    )

    private var mimeType = preference.advertisedMimeType()
    private var codec: MediaCodec? = null
    private var callbackThread: HandlerThread? = null
    private var surface: Surface? = null
    private var supportsQpBounds = false
    private var supportsRoi = false
    private var supportsLowLatencyFeature = false
    private var resolvedOptionalProfile: Int? = null
    private var resolvedOptionalLevel: Int? = null
    private var activeWidth: Int = width
    private var activeHeight: Int = height
    private var activeBitrate: Int = bitrate
    private var maxPossibleBitrate: Int = bitrate
    private val safetyRate = SafetyBitrate(bitrate)
    @Volatile private var lastHeroFace: NormalizedFaceRect? = null
    @Volatile private var sessionPinnedMime: String? = null
    @Volatile private var streamGeneration = 0L
    private val lifecycleLock = Any()
    private val deliveryLock = Any()
    private val callbackLock = Any()

    val codecName: String
        get() = mimeType

    /**
     * Resolves and caches the actual hardware codec MIME (e.g. falls back from
     * HevcSdr to video/avc if the device lacks a hardware HEVC surface encoder)
     * BEFORE SRT muxer creation and /reserve session advertisement.
     */
    fun resolvedCodecMime(): String = synchronized(lifecycleLock) {
        val resolved = runCatching { chooseEncoder(width, height, fps, bitrate).first().mime }.getOrNull()
        if (resolved != null) {
            mimeType = resolved
        }
        mimeType
    }

    fun inputSurface(): Surface = checkNotNull(surface) { "Encoder input surface is not ready" }

    fun setSafetyCap(cap: Int?): Boolean = synchronized(lifecycleLock) {
        safetyRate.limit(cap) { codec == null || applyRate(it) }
    }

    val safetyCap: Int? get() = synchronized(lifecycleLock) { if (codec == null) null else safetyRate.cap }

    /** Changes rate without replacing the input surface or media timestamps. */
    fun setBitrate(bitsPerSecond: Int): Boolean = synchronized(lifecycleLock) {
        require(bitsPerSecond > 0)
        maxPossibleBitrate = maxOf(maxPossibleBitrate, bitsPerSecond)
        safetyRate.request(bitsPerSecond, ::applyRate)
    }

    private fun applyRate(bitsPerSecond: Int): Boolean {
        val encoder = codec ?: return false
        return runCatching {
            encoder.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond)
            })
        }.onFailure { Log.w("OpenStreamEncoder", "Runtime bitrate change rejected", it) }.isSuccess
    }

    /** Asks a running encoder for an IDR frame as soon as possible. */
    fun requestKeyframe(): Boolean = synchronized(lifecycleLock) {
        val encoder = codec ?: return false
        runCatching {
            encoder.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }.isSuccess
    }

    val isRoiSupported: Boolean
        get() = synchronized(lifecycleLock) { supportsRoi }

    /**
     * Optimization #4: Validates candidate resolution tiers once against the
     * active hardware encoder's pinned MIME so ABR never proposes an unsupported
     * tier mid-stream.
     */
    fun supportedResolutionTiers(candidates: List<Pair<Int, Int>>): List<Pair<Int, Int>> =
        synchronized(lifecycleLock) {
            val pinned = mimeType
            candidates.filter { (w, h) ->
                runCatching {
                    chooseEncoder(w, h, fps, minOf(bitrate, 500_000), pinnedMime = pinned).any { it.supportsTarget }
                }.getOrDefault(false)
            }
        }

    /**
     * Feature #7: Applies Android 15+ (API 35) hardware ROI QP-offset maps so
     * the detected moving hero face gets higher visual priority (-QP) while
     * busy backgrounds absorb compression (+QP). Safe no-op on API < 35.
     */
    fun setHeroFaceRoi(face: NormalizedFaceRect?): Boolean = synchronized(lifecycleLock) {
        lastHeroFace = face
        if (android.os.Build.VERSION.SDK_INT < 35 || !supportsRoi) return false
        val encoder = codec ?: return false
        val roiRects = HeroRoiMapper.buildRoiQpOffsetString(face, activeWidth, activeHeight)
        runCatching {
            encoder.setParameters(Bundle().apply {
                putString(MediaCodec.PARAMETER_KEY_QP_OFFSET_RECTS, roiRects)
            })
        }.onFailure { Log.d("OpenStreamEncoder", "ROI QP offset update ignored: ${it.message}") }.isSuccess
    }

    val currentWidth: Int get() = synchronized(lifecycleLock) { activeWidth }
    val currentHeight: Int get() = synchronized(lifecycleLock) { activeHeight }

    /**
     * Preflights whether the pinned negotiated MIME can encode [newWidth]x[newHeight]
     * at [newBitrate] BEFORE tearing down the live running encoder.
     */
    fun canReconfigureResolution(newWidth: Int, newHeight: Int, newBitrate: Int): Boolean =
        synchronized(lifecycleLock) {
            runCatching { chooseEncoder(newWidth, newHeight, fps, safetyRate.effective(newBitrate), pinnedMime = mimeType) }.isSuccess
        }

    /**
     * Feature #3: Reconfigures the running encoder to a new resolution (e.g.
     * 1080p -> 720p -> 480p -> 360p) pinned to the session's negotiated MIME so
     * PMT/SEI codec identity never changes mid-stream.
     */
    fun reconfigureResolution(
        newWidth: Int,
        newHeight: Int,
        newBitrate: Int,
        repeatPreviousFrameAfterUs: Long? = null,
    ): Surface = synchronized(lifecycleLock) {
        val pinned = mimeType
        maxPossibleBitrate = maxOf(maxPossibleBitrate, newBitrate)
        // Preflight before destroying the working encoder.
        chooseEncoder(newWidth, newHeight, fps, safetyRate.effective(newBitrate), pinnedMime = pinned)
        activeWidth = newWidth
        activeHeight = newHeight
        safetyRate.request(newBitrate) { activeBitrate = it; true }
        startWithDimensions(newWidth, newHeight, activeBitrate, repeatPreviousFrameAfterUs, pinnedMime = pinned)
        lastHeroFace?.let { setHeroFaceRoi(it) }
        checkNotNull(surface) { "Reconfigured encoder surface is not ready" }
    }

    /** Pins the negotiated session MIME so every subsequent start/resize keeps identical PMT/SEI codec identity. */
    fun pinSessionMime(mime: String?) = synchronized(lifecycleLock) {
        sessionPinnedMime = mime
    }

    fun start(repeatPreviousFrameAfterUs: Long? = null) = synchronized(lifecycleLock) {
        activeWidth = width
        activeHeight = height
        safetyRate.request(bitrate) { activeBitrate = it; true }
        startWithDimensions(width, height, activeBitrate, repeatPreviousFrameAfterUs, pinnedMime = sessionPinnedMime)
        lastHeroFace?.let { setHeroFaceRoi(it) }
    }

    private fun startWithDimensions(
        targetWidth: Int,
        targetHeight: Int,
        targetBitrate: Int,
        repeatPreviousFrameAfterUs: Long?,
        pinnedMime: String?,
    ) = synchronized(lifecycleLock) {
        // Re-evaluate the codec at every start because bitrate/resolution can change
        // per OBS reservation or mid-stream scaling and vendor availability may change.
        if (codec != null || callbackThread != null) {
            stop()
        }
        val candidates = chooseEncoder(targetWidth, targetHeight, fps, targetBitrate, pinnedMime = pinnedMime)
        // For every CBR-capable candidate, also include a VBR retry of the same codec so
        // if CBR configures cleanly and then fails inside start(), we try VBR on that codec
        // before moving on to the next hardware encoder.
        val attempts = candidates.flatMap { candidate ->
            if (candidate.bitrateMode != MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR && candidate.supportsVbr) {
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
            supportsQpBounds = candidate.qpBounds
            supportsRoi = candidate.roiSupported
            supportsLowLatencyFeature = candidate.lowLatencyFeature
            resolvedOptionalProfile = candidate.optionalProfile
            resolvedOptionalLevel = candidate.optionalLevel
            val modeLabel = when {
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                    candidate.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR_FD -> "CBR_FD"
                candidate.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR -> "CBR"
                else -> "VBR"
            }
            Log.i(
                "OpenStreamEncoder",
                "Trying hardware encoder ${candidate.name} ($modeLabel, verifiedProfile=${candidate.supportsTarget}) " +
                    "for $mimeType ${targetWidth}x${targetHeight}@${fps} (${targetBitrate / 1_000} kbps, roi=$supportsRoi)",
            )
            val encoder = try {
                createConfiguredEncoder(candidate.name, candidate.bitrateMode, repeatPreviousFrameAfterUs)
            } catch (error: Throwable) {
                Log.w("OpenStreamEncoder", "Encoder candidate ${candidate.name} ($modeLabel) rejected configure; trying next", error)
                lastError = error
                if (index == attempts.lastIndex) throw error
                continue
            }
            codec = encoder

            val thread = HandlerThread("OpenStreamEncoder").apply { start() }
            callbackThread = thread
            val handler = Handler(thread.looper)
            handler.post { runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) } }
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
                        Log.e("OpenStreamEncoder", "MediaCodec encoder error", e)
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
                            Log.e("OpenStreamEncoder", "Encoder did not confirm Main10 BT2020 HLG limited output: $format")
                            deliverIfCurrent(generation, EncodedAccessUnit(ByteArray(0), 0, 0, encoderFailure = true))
                            return
                        }
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                            format.containsKey(MediaFormat.KEY_LATENCY)
                        ) {
                            Log.i(
                                "OpenStreamEncoder",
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
                Log.w("OpenStreamEncoder", "Encoder candidate ${candidate.name} ($modeLabel) failed during start", error)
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
        val hasAdvancedHints = supportsQpBounds || supportsRoi || supportsLowLatencyFeature
        val hasProfileOrLevel = (preference != CodecPreference.HevcMain10 &&
            resolvedOptionalProfile != null && resolvedOptionalLevel != null) ||
            (preference == CodecPreference.HevcMain10 && resolvedOptionalLevel != null)
        val optionalTiers = encoderTuningTiers(hasAdvancedHints, hasProfileOrLevel)
            .filter { it != EncoderTuningTier.CORE }
        var firstError: Throwable? = null
        for (applyOptionalTuning in listOf(true, false)) {
            val tiersToTry = if (applyOptionalTuning) optionalTiers else listOf(EncoderTuningTier.CORE)
            for (tier in tiersToTry) {
                val encoder = MediaCodec.createByCodecName(codecName)
                try {
                    val format = if (!applyOptionalTuning || tier == EncoderTuningTier.FULL) {
                        createVideoFormat(applyOptionalTuning, bitrateMode, repeatPreviousFrameAfterUs)
                    } else {
                        createVideoFormat(applyOptionalTuning, bitrateMode, repeatPreviousFrameAfterUs, tier)
                    }
                    encoder.configure(
                        format,
                        null,
                        null,
                        MediaCodec.CONFIGURE_FLAG_ENCODE,
                    )
                    surface = encoder.createInputSurface()
                    if (tier != EncoderTuningTier.FULL) {
                        // Tiers below FULL omit QP bounds / ROI / KEY_LOW_LATENCY; reflect configured state.
                        supportsQpBounds = false
                        supportsRoi = false
                        supportsLowLatencyFeature = false
                        if (firstError != null) {
                            Log.w(
                                "OpenStreamEncoder",
                                "Encoder rejected higher tuning tier; configured at $tier",
                                firstError,
                            )
                        }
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
                    if (firstError == null) firstError = error
                }
            }
        }
        error("Encoder configuration retry exhausted")
    }

    private fun createVideoFormat(
        applyOptionalTuning: Boolean,
        bitrateMode: Int,
        repeatPreviousFrameAfterUs: Long?,
        tier: EncoderTuningTier = if (applyOptionalTuning) EncoderTuningTier.FULL else EncoderTuningTier.CORE,
    ): MediaFormat {
        val applyProfileAndLevel = applyOptionalTuning &&
            (tier == EncoderTuningTier.FULL || tier == EncoderTuningTier.STANDARD)
        val applyAdvancedHints = applyOptionalTuning && tier == EncoderTuningTier.FULL
        return MediaFormat.createVideoFormat(mimeType, activeWidth, activeHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (preference == CodecPreference.HevcMain10) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                if (applyProfileAndLevel) {
                    resolvedOptionalLevel?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
                }
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            setInteger(MediaFormat.KEY_BIT_RATE, activeBitrate)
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
            if (applyAdvancedHints &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                supportsLowLatencyFeature
            ) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            // Explicit SDR BT.709 color signaling so 480p/720p/1080p SDR streams
            // never suffer washed-out BT.601 color matrix mismatches in OBS.
            if (applyOptionalTuning && preference != CodecPreference.HevcMain10 &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N
            ) {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
            if (applyProfileAndLevel && preference != CodecPreference.HevcMain10) {
                val profile = resolvedOptionalProfile
                val level = resolvedOptionalLevel
                if (profile != null && level != null) {
                    setInteger(MediaFormat.KEY_PROFILE, profile)
                    setInteger(MediaFormat.KEY_LEVEL, level)
                }
            }
            // Perceptual QP bounds (API 31+): prevent keyframe pumping and SRT queue
            // bursts from overly low I-frame QP while keeping generous QP maxima so
            // panning motion during ABR cuts never causes bitrate overshoot.
            if (applyAdvancedHints &&
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                supportsQpBounds
            ) {
                if (activeBitrate <= 3_000_000) {
                    setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 22)
                    setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 46)
                    setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 22)
                    setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 50)
                } else {
                    setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 18)
                    setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 44)
                    setInteger(MediaFormat.KEY_VIDEO_QP_P_MIN, 18)
                    setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 48)
                }
            }
            if (applyAdvancedHints &&
                android.os.Build.VERSION.SDK_INT >= 35 &&
                supportsRoi
            ) {
                setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_Roi, true)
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
                Log.w("OpenStreamEncoder", "Encoder callback thread did not exit within timeout")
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

    // Side-effect-free hardware encoder probe so tier preflights never mutate
    // capability flags (supportsRoi / supportsQpBounds) of a running encoder.
    private fun chooseEncoder(
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        pinnedMime: String? = null,
        levelBitrate: Int = maxOf(this.bitrate, maxPossibleBitrate, bitrate),
    ): List<CandidateHints> {
        val mime = preference.advertisedMimeType()
        val effectiveMime = pinnedMime ?: mime
        val infos = regularCodecInfos
        fun findForMime(targetMime: String): List<CandidateHints> {
            val candidates = infos.mapNotNull { candidate ->
                if (!candidate.isEncoder ||
                    candidate.supportedTypes.none { it.equals(targetMime, true) }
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
                    candidate.getCapabilitiesForType(targetMime)
                }.getOrNull() ?: return@mapNotNull null
                val supportedProfiles = capabilities.profileLevels.map { it.profile }
                if (preference == CodecPreference.HevcMain10 &&
                    !supportsMain10(supportedProfiles)) return@mapNotNull null
                if (!capabilities.colorFormats.contains(
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                    )
                ) {
                    return@mapNotNull null
                }
                val encoderCapabilities = capabilities.encoderCapabilities ?: return@mapNotNull null
                val supportsVbr = encoderCapabilities.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                )
                // Prefer smooth hardware CBR for predictable cadence; fall back to
                // CBR_FD (API 31+) or VBR when standard CBR is unsupported.
                val bitrateMode = when {
                    encoderCapabilities.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                    ) -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                        encoderCapabilities.isBitrateModeSupported(
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR_FD,
                        ) -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR_FD
                    supportsVbr -> {
                        Log.i("OpenStreamEncoder", "${candidate.name}: CBR unsupported; falling back to VBR")
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                    }
                    else -> {
                        Log.d("OpenStreamEncoder", "Skipping ${candidate.name}: neither CBR nor VBR is supported")
                        return@mapNotNull null
                    }
                }

                val videoCapabilities = capabilities.videoCapabilities ?: return@mapNotNull null
                val supportsTarget = runCatching {
                    videoCapabilities.areSizeAndRateSupported(width, height, fps.toDouble()) &&
                        videoCapabilities.bitrateRange.contains(bitrate)
                }.getOrDefault(false)

                val qpSupported = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                    runCatching {
                        capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_QpBounds)
                    }.getOrDefault(false)
                val roiSupported = android.os.Build.VERSION.SDK_INT >= 35 &&
                    runCatching {
                        capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_Roi)
                    }.getOrDefault(false)
                val lowLatencyFeature = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R &&
                    runCatching {
                        capabilities.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                    }.getOrDefault(false)
                val optionalProfile = when (targetMime) {
                    MediaFormat.MIMETYPE_VIDEO_AVC -> listOfNotNull(
                        avcProfile,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh,
                        MediaCodecInfo.CodecProfileLevel.AVCProfileMain,
                    ).firstOrNull { it in supportedProfiles }
                    MediaFormat.MIMETYPE_VIDEO_HEVC -> when (preference) {
                        CodecPreference.HevcMain10 -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                            .takeIf { it in supportedProfiles }
                        CodecPreference.HevcSdr -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                            .takeIf { it in supportedProfiles }
                        else -> null
                    }
                    else -> null
                }
                // Pair KEY_PROFILE with the lowest supported KEY_LEVEL that meets the
                // target resolution/fps and the highest bitrate the stream may reach
                // (e.g. after ABR recovery or lifting a thermal cap), so neither
                // encoders nor weak PC decoders choke on over-advertised levels.
                val optionalLevel = optionalProfile?.let { prof ->
                    val levelsForProfile = capabilities.profileLevels
                        .filter { it.profile == prof }
                        .map { it.level }
                    selectRecommendedCodecLevel(targetMime, width, height, fps, levelBitrate, levelsForProfile)
                }

                CandidateHints(
                    targetMime,
                    candidate.name,
                    bitrateMode,
                    qpSupported,
                    roiSupported,
                    lowLatencyFeature,
                    optionalProfile,
                    optionalLevel,
                    hardware,
                    supportsTarget,
                    supportsVbr,
                )
            }

            return candidates.sortedWith(
                compareByDescending<CandidateHints> { it.supportsTarget }
                    .thenByDescending { it.hardware }
                    .thenByDescending { it.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR },
            )
        }

        val ranked = findForMime(effectiveMime).ifEmpty {
            if (pinnedMime == null && preference == CodecPreference.HevcSdr) {
                Log.w("OpenStreamEncoder", "Hardware HEVC SDR encoder unavailable; falling back to hardware AVC")
                findForMime(MediaFormat.MIMETYPE_VIDEO_AVC)
            } else {
                emptyList()
            }
        }
        if (ranked.isEmpty()) {
            Log.e(
                "OpenStreamEncoder",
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
                "OpenStreamEncoder",
                "Using fallback hardware encoder ${primary.name} (hardwareAccelerated=${primary.hardware}, " +
                    "verifiedProfile=${primary.supportsTarget}) for ${width}x${height}@${fps}",
            )
        }
        return ranked
    }

    companion object {
        private const val CALLBACK_THREAD_JOIN_TIMEOUT_MS = 500L

        private val regularCodecInfos: Array<MediaCodecInfo> by lazy {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }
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
