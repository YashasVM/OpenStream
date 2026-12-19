package dev.openstream.studio

import android.annotation.SuppressLint
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface
import dev.openstream.studio.camera.logicalLensZoomRatios
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

data class StudioLensOption(val label: String, val cameraId: String, val zoomRatio: Float)

/** All callbacks and scene changes are serialized on the compositor handler. */
internal class StudioCameras(
    private val manager: CameraManager,
    private val handler: Handler,
    private val textures: Map<SourceId, ExternalInput>,
    private val cameraSurface: (SourceId, FrameSize, Int) -> Surface,
    private val report: (String) -> Unit,
    private val onConcurrentFailure: (Int) -> Unit,
) {
    private val characteristics = manager.cameraIdList.associateWith(manager::getCameraCharacteristics)
    private fun facing(value: Int) = characteristics.filterValues {
        it.get(CameraCharacteristics.LENS_FACING) == value
    }.keys.toList()

    private val backs = facing(CameraCharacteristics.LENS_FACING_BACK)
    private val fronts = facing(CameraCharacteristics.LENS_FACING_FRONT)
    private val pair = if (Build.VERSION.SDK_INT >= 30) concurrentPair(manager.concurrentCameraIds, backs, fronts) else null
    val supportsDual get() = pair != null
    private var selectedBackCamera: String? = backs.firstOrNull()
    private var zoomRatio = 1f

    private data class Target(val source: SourceId, val camera: String, val height: Int, val fps: Int)
    private class Open(val target: Target, val surface: Surface) {
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var fpsRange: Range<Int>? = null
        var cancelled = false
        var configuring = false
        val openedAtNs = System.nanoTime()
    }
    private val open = mutableMapOf<SourceId, Open>()
    val backLenses: List<StudioLensOption> = runCatching { buildBackLenses() }.getOrDefault(emptyList())
    private val capturedFrameCount = AtomicInteger(0)
    @Volatile private var torchEnabled = false
    @Volatile var activeCaptureSize: FrameSize? = null
        private set

    fun setTorch(enabled: Boolean): Boolean {
        torchEnabled = enabled
        val state = open[SourceId.Back] ?: return false
        val device = state.device ?: return false
        val session = state.session ?: return false
        val fps = state.fpsRange ?: return false
        val info = characteristics[state.target.camera] ?: return false
        if (info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) return false
        if (!state.cancelled) {
            runCatching { applyRepeating(state, device, session, info, fps) }
        }
        return torchEnabled
    }
    private var wanted = emptyList<Target>()
    private var targetRevision = 0
    private var retryCount = 0
    private var waitingToRetry = false
    private var closed = false
    private var onClosed: (() -> Unit)? = null

    fun drainCapturedFrames(): Int = capturedFrameCount.getAndSet(0)

    fun supportsNative1080p60(): Boolean {
        val camId = selectedBackCamera ?: backs.firstOrNull() ?: return false
        val info = characteristics[camId] ?: return false
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
        val sizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        val has1080pAt60 = sizes.any { size ->
            size.width >= 1920 && size.height >= 1080 &&
                supportsSizeAtFps(map, size, 60)
        }
        val ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        return has1080pAt60 && ranges.any { it.upper >= 60 }
    }

    private fun supportsSizeAtFps(
        map: android.hardware.camera2.params.StreamConfigurationMap,
        size: Size,
        fps: Int,
    ): Boolean {
        if (fps <= 30) return true
        val minDurationNs = runCatching {
            map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
        }.getOrDefault(0L)
        if (minDurationNs <= 0L) return true
        val maxFps = 1_000_000_000.0 / minDurationNs.toDouble()
        return maxFps >= fps - 1.0
    }

    fun available(source: SourceId) = when (source) {
        SourceId.Back -> backs.isNotEmpty()
        SourceId.Front -> fronts.isNotEmpty()
        else -> true
    }

    fun use(
        sources: List<Source>,
        policy: ThermalPolicy,
        fps: Int,
        concurrentPrimaryLimit: Int,
        requestedHeight: Int = STUDIO_HEIGHT,
    ) {
        val cameras = sources.map { it.id }.filter { it == SourceId.Back || it == SourceId.Front }
        val dual = cameras.size == 2 && pair != null && policy.secondaryHeight != null
        val primary = cameras.firstOrNull()
        val effectivePrimaryHeight = minOf(policy.primaryHeight, requestedHeight.coerceAtLeast(480))
        val targets = if (dual) cameras.mapIndexed { index, id ->
            Target(id, if (id == SourceId.Back) pair.back else pair.front,
                if (index == 0) minOf(effectivePrimaryHeight, concurrentPrimaryLimit) else checkNotNull(policy.secondaryHeight), minOf(fps, 30))
        } else listOfNotNull(primary?.let { id ->
            (if (id == SourceId.Back) (selectedBackCamera ?: backs.firstOrNull()) else fronts.firstOrNull())?.let {
                Target(id, it, effectivePrimaryHeight, fps)
            }
        })
        if (wanted == targets) return
        val restartConcurrentSet = wanted.size == 2 || targets.size == 2
        targetRevision++
        retryCount = 0
        waitingToRetry = false
        wanted = targets
        if (restartConcurrentSet) open.values.forEach(::retire)
        reconcile()
    }

    fun retrySelection() {
        retryCount = 0
        if (!waitingToRetry) return
        targetRevision++
        waitingToRetry = false
        reconcile()
    }

    fun recoverStalled(nowNs: Long) {
        if (closed || waitingToRetry) return
        if (open.isNotEmpty() && open.values.all {
                nowNs - it.openedAtNs >= 5_000_000_000L &&
                    nowNs - textures.getValue(it.target.source).lastFrameNs < 1_000_000_000L
            }
        ) retryCount = 0
        val stalled = open.values.firstOrNull { state ->
            !state.cancelled && state.device != null &&
                nowNs - maxOf(state.openedAtNs, textures.getValue(state.target.source).lastFrameNs) >= 4_000_000_000L
        } ?: return
        fail(stalled)
    }

    fun zoomRangeFor(source: SourceId): ClosedFloatingPointRange<Float> {
        val camId = open[source]?.target?.camera
            ?: if (source == SourceId.Front) fronts.firstOrNull() else (selectedBackCamera ?: backs.firstOrNull())
        val info = camId?.let { characteristics[it] } ?: return 1f..4f
        if (Build.VERSION.SDK_INT >= 30) {
            val range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null && range.upper > range.lower) {
                return range.lower..minOf(range.upper, 10f)
            }
        }
        val maxZoom = (info.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f).coerceIn(1f, 10f)
        return 1f..maxZoom
    }

    fun setZoom(ratio: Float, source: SourceId = SourceId.Back): Float {
        val range = zoomRangeFor(source)
        val clamped = ratio.coerceIn(range.start, range.endInclusive)
        zoomRatio = clamped
        open[source]?.let { state ->
            val device = state.device
            val session = state.session
            val fps = state.fpsRange
            val info = characteristics[state.target.camera]
            if (device != null && session != null && fps != null && info != null && !state.cancelled) {
                runCatching { applyRepeating(state, device, session, info, fps) }
            }
        }
        return clamped
    }

    fun selectBackLens(option: StudioLensOption): Float {
        selectedBackCamera = option.cameraId
        return setZoom(option.zoomRatio, SourceId.Back)
    }

    private fun buildBackLenses(): List<StudioLensOption> {
        val primaryId = backs.firstOrNull() ?: return emptyList()
        val primaryInfo = characteristics[primaryId] ?: return emptyList()
        val zoomRange = zoomRangeFor(SourceId.Back)
        val mainScale = focalScale(primaryInfo)
        val physicalScales = if (Build.VERSION.SDK_INT >= 28) {
            primaryInfo.physicalCameraIds.mapNotNull { pid ->
                runCatching { manager.getCameraCharacteristics(pid) }.getOrNull()?.let(::focalScale)
            }
        } else emptyList()
        val presets = logicalLensZoomRatios(mainScale, physicalScales, zoomRange)
            .filter { it <= 10f }
            .ifEmpty { listOf(1f) }
        val options = presets.map { ratio ->
            val label = if (ratio < 1f) String.format(java.util.Locale.ROOT, "%.1f×", ratio)
            else if (ratio == ratio.roundToInt().toFloat()) "${ratio.roundToInt()}×"
            else String.format(java.util.Locale.ROOT, "%.1f×", ratio)
            StudioLensOption(label, primaryId, ratio)
        }.toMutableList()
        // If device exposes extra standalone back cameras with distinct focal lengths and no zoom-out preset
        if (options.size == 1 && backs.size > 1) {
            backs.drop(1).forEachIndexed { idx, camId ->
                val info = characteristics[camId] ?: return@forEachIndexed
                val scale = focalScale(info)
                val label = when {
                    scale > 0f && mainScale > 0f && scale < mainScale * 0.8f -> "0.6×"
                    scale > 0f && mainScale > 0f && scale > mainScale * 1.4f -> "${(scale / mainScale).roundToInt().coerceAtLeast(2)}×"
                    else -> "Cam ${idx + 2}"
                }
                if (options.none { it.label == label }) {
                    options.add(StudioLensOption(label, camId, 1f))
                }
            }
        }
        return options.sortedBy { if (it.cameraId == primaryId) it.zoomRatio else if (it.label.startsWith("0.")) 0.5f else 99f }
    }

    private fun focalScale(info: CameraCharacteristics): Float {
        val focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val sensorW = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return 0f
        return if (sensorW > 0f) focal / sensorW else 0f
    }

    fun close(onClosed: () -> Unit) {
        closed = true
        this.onClosed = onClosed
        wanted = emptyList()
        reconcile()
    }

    private fun retire(state: Open) {
        if (state.cancelled) return
        state.cancelled = true
        state.session?.close()
        state.device?.close()
    }

    private fun reconcile() {
        for (state in open.values.toList()) {
            if (state.target !in wanted) retire(state)
        }
        // Wait for a closing CameraDevice before reusing its input or opening a non-concurrent ID.
        if (closed) {
            if (open.isEmpty()) {
                val callback = onClosed
                onClosed = null
                callback?.invoke()
            }
            return
        }
        if (waitingToRetry || open.values.any { it.cancelled }) return
        for (target in wanted) {
            if (target.source !in open) start(target)
            if (waitingToRetry) return
        }
        // Camera2 requires all devices in a concurrent set to be opened before configuring them.
        if (wanted.any { open[it.source]?.device == null }) return
        for (state in open.values.toList()) {
            if (!waitingToRetry && !state.configuring && !state.cancelled) {
                state.configuring = true
                configure(state, checkNotNull(state.device), characteristics.getValue(state.target.camera))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun start(target: Target) {
        val info = characteristics.getValue(target.camera)
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val allSizes = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        val rateMatched = if (map != null && target.fps > 30) {
            allSizes.filter { supportsSizeAtFps(map, it, target.fps) }.ifEmpty { allSizes.toList() }
        } else {
            allSizes.toList()
        }
        val size = chooseCameraSize(rateMatched.map { FrameSize(it.width, it.height) }, target.height)
            ?: chooseCameraSize(allSizes.map { FrameSize(it.width, it.height) }, target.height)
        if (size == null) {
            failed(target)
            return
        }
        if (target.source == wanted.firstOrNull()?.source) {
            activeCaptureSize = size
        }
        val surface = try {
            cameraSurface(target.source, size, info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0)
        } catch (error: RuntimeException) {
            android.util.Log.w("StudioCameras", "Could not create camera output", error)
            failed(target)
            return
        }
        val state = Open(target, surface)
        open[target.source] = state
        try {
            manager.openCamera(target.camera, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    state.device = device
                    if (state.cancelled) device.close() else reconcile()
                }

                override fun onDisconnected(device: CameraDevice) {
                    state.device = device
                    if (state.cancelled) device.close() else fail(state)
                }
                override fun onError(device: CameraDevice, error: Int) = onDisconnected(device)
                override fun onClosed(device: CameraDevice) {
                    state.surface.release()
                    if (open[target.source] === state) open.remove(target.source)
                    reconcile()
                }
            }, handler)
        } catch (_: Exception) {
            open.remove(target.source)
            state.surface.release()
            failed(target)
        }
    }

    @Suppress("DEPRECATION")
    private fun configure(state: Open, device: CameraDevice, info: CameraCharacteristics) {
        try {
            device.createCaptureSession(listOf(state.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (state.cancelled) {
                        session.close()
                        return
                    }
                    state.session = session
                    try {
                        val ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
                        val capped = ranges.filter { it.upper <= state.target.fps }
                        val fps = capped.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
                            ?: ranges.filter { it.upper <= 30 }.minByOrNull { it.upper }
                            ?: error("No supported capture rate")
                        state.fpsRange = fps
                        applyRepeating(state, device, session, info, fps)
                    } catch (_: Exception) {
                        fail(state)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    fail(state)
                }
            }, handler)
        } catch (_: Exception) {
            fail(state)
        }
    }

    private fun applyRepeating(
        state: Open,
        device: CameraDevice,
        session: CameraCaptureSession,
        info: CameraCharacteristics,
        fps: Range<Int>,
    ) {
        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(state.surface)
            if (Build.VERSION.SDK_INT >= 31 &&
                info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES)
                    ?.contains(CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) == true
            ) {
                set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
            }
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            applyStabilization(this, info)
            applyThermalIspTuning(this, info)
            if (state.target.source == SourceId.Back) {
                if (info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                    set(
                        CaptureRequest.FLASH_MODE,
                        if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
                    )
                }
                val range = zoomRangeFor(SourceId.Back)
                val z = zoomRatio.coerceIn(range.start, range.endInclusive)
                if (Build.VERSION.SDK_INT >= 30 && info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
                } else if (z > 1f) {
                    val active = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                    if (active != null) {
                        val cw = (active.width() / z).roundToInt().coerceAtLeast(1)
                        val ch = (active.height() / z).roundToInt().coerceAtLeast(1)
                        val cx = active.left + (active.width() - cw) / 2
                        val cy = active.top + (active.height() - ch) / 2
                        set(CaptureRequest.SCALER_CROP_REGION, Rect(cx, cy, cx + cw, cy + ch))
                    }
                }
            }
        }
        val callback = if (state.target.source == wanted.firstOrNull()?.source) {
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    capturedFrameCount.incrementAndGet()
                }
            }
        } else null
        session.setRepeatingRequest(request.build(), callback, handler)
    }

    private fun applyStabilization(builder: CaptureRequest.Builder, info: CameraCharacteristics) {
        // Prefer OIS when present; otherwise use video/preview stabilization. Never force both together.
        val oisModes = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()
        if (CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes) {
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            return
        }
        val eisModes = info.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()
        val chosenEis = when {
            Build.VERSION.SDK_INT >= 33 &&
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in eisModes ->
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON in eisModes ->
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else -> null
        }
        if (chosenEis != null) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, chosenEis)
        }
    }

    private fun applyThermalIspTuning(builder: CaptureRequest.Builder, info: CameraCharacteristics) {
        // Use FAST (single-pass hardware) edge & noise reduction so the ISP never engages
        // heavy multi-frame HQ denoise that overheats the SoC during continuous 1080p60 IRL.
        val nrModes = info.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        if (CaptureRequest.NOISE_REDUCTION_MODE_FAST in nrModes) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        }
        val edgeModes = info.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        if (CaptureRequest.EDGE_MODE_FAST in edgeModes) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        }
    }

    private fun fail(state: Open) {
        if (!state.cancelled && open[state.target.source] === state) failed(state.target)
    }

    private fun failed(target: Target) {
        if (closed || target !in wanted || waitingToRetry) return
        waitingToRetry = true
        open.values.forEach(::retire)
        val revision = targetRevision
        if (wanted.size == 2) {
            val concurrentHeight = wanted.maxOf { it.height }
            handler.post {
                if (!closed && targetRevision == revision) onConcurrentFailure(concurrentHeight)
            }
        } else if (retryCount < 3) {
            val delayMs = 400L shl retryCount++
            report("Recovering the camera…")
            handler.postDelayed({
                if (!closed && targetRevision == revision) {
                    waitingToRetry = false
                    reconcile()
                }
            }, delayMs)
        } else {
            report("Camera unavailable. Select the scene again to retry.")
        }
    }
}
