package dev.openstream.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import dev.openstream.app.encoder.HeroRoiMapper
import dev.openstream.app.encoder.NormalizedFaceRect
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.CameraCharacteristics
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.atomic.AtomicLong

data class CameraControlCapabilities(
    val exposureMin: Int = 0, val exposureMax: Int = 0, val exposureStep: Float = 0f,
    val aeLock: Boolean = false, val awbLock: Boolean = false,
    val focusLock: Boolean = false, val tapFocus: Boolean = false,
    val exposureTimeMinNs: Long = 0, val exposureTimeMaxNs: Long = 0,
    val isoMin: Int = 0, val isoMax: Int = 0, val focusMaxDiopters: Float = 0f,
    val stabilizationModes: List<String> = emptyList(),
    val whiteBalanceModes: List<Int> = emptyList(),
)

data class CameraControlState(
    val exposureCompensation: Int = 0, val aeLocked: Boolean = false,
    val awbLocked: Boolean = false, val focusLocked: Boolean = false,
    val exposureTimeNs: Long? = null, val sensitivityIso: Int? = null,
    val stabilizationMode: String = "auto",
    val focusDiopters: Float? = null, val whiteBalanceMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO,
)

internal fun previewFocusPoint(x: Float, y: Float, sensorOrientation: Int, displayRotationDegrees: Int, frontFacing: Boolean): Pair<Float, Float>? {
    return FrameSettings(mirror = frontFacing).resolve(sensorOrientation, -displayRotationDegrees, frontFacing)
        .sensorPoint(x, y)
}

internal fun selectPreferredLogicalBackCameraId(
    candidates: List<Pair<String, Int>>,
): String? {
    if (candidates.isEmpty()) return null
    // Camera "0" is the standard Android default back camera. Custom ROMs often
    // expose vendor SAT/bokeh logical IDs (e.g. "20", "21") with more physical IDs
    // that reject third-party capture sessions.
    candidates.firstOrNull { it.first == "0" }?.let { return it.first }
    return candidates.minWithOrNull(
        compareBy<Pair<String, Int>> { it.first.toIntOrNull() ?: Int.MAX_VALUE }
            .thenByDescending { it.second },
    )?.first
}

internal fun selectNormalBackCameraId(
    orderedIds: List<String>,
    sortedByFocal: List<Pair<String, Float>>,
    hasWideFocalSpread: (Float, Float) -> Boolean,
): String? {
    if (sortedByFocal.isEmpty()) return null
    if (sortedByFocal.size == 1) return sortedByFocal.first().first
    // When 3+ back cameras are exposed (common on custom ROMs that unhide macro/depth
    // aux sensors), prefer standard primary camera "0" or the first back camera in
    // cameraIdList order rather than blindly picking sortedByFocal[1].
    if (sortedByFocal.size >= 3) {
        if ("0" in orderedIds) return "0"
        return orderedIds.firstOrNull() ?: sortedByFocal[1].first
    }
    return if (hasWideFocalSpread(sortedByFocal[0].second, sortedByFocal[1].second)) {
        sortedByFocal[0].first
    } else {
        sortedByFocal[1].first
    }
}

internal data class CameraCropRegion(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** Build a centered crop in active-array coordinates (which need not start at 0,0). */
internal fun centeredCropRegion(
    sensorLeft: Int,
    sensorTop: Int,
    sensorRight: Int,
    sensorBottom: Int,
    zoomRatio: Float,
): CameraCropRegion {
    val safeZoom = zoomRatio.coerceAtLeast(1.0f)
    val sensorWidth = sensorRight - sensorLeft
    val sensorHeight = sensorBottom - sensorTop
    val cropWidth = (sensorWidth / safeZoom).toInt().coerceAtLeast(1)
    val cropHeight = (sensorHeight / safeZoom).toInt().coerceAtLeast(1)
    val left = sensorLeft + (sensorWidth - cropWidth) / 2
    val top = sensorTop + (sensorHeight - cropHeight) / 2
    return CameraCropRegion(left, top, left + cropWidth, top + cropHeight)
}

/**
 * Picks an AE target FPS range for [desiredFps] given a stream's [targetFps].
 *
 * Always prefers fixed [desiredFps, desiredFps], then ranges capped at
 * upper == desiredFps (so bright scenes never run above desiredFps, wasting
 * power/heat or flooding downstream decoders), then narrowest span and highest floor.
 */
internal fun selectCameraFpsRange(
    ranges: List<Pair<Int, Int>>,
    desiredFps: Int,
    targetFps: Int,
): Pair<Int, Int>? {
    // When stepping FPS down below targetFps, prefer ranges capped at <= desiredFps
    // so bright daylight scenes cannot still run at 30 fps under a [15, 30] range.
    if (desiredFps < targetFps) {
        val capped = ranges
            .filter { (_, upper) -> upper <= desiredFps }
            .maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
        if (capped != null) return capped
    }
    return ranges
        .filter { (lower, upper) -> desiredFps in lower..upper }
        .minWithOrNull(
            compareBy<Pair<Int, Int>>(
                { if (it.first == desiredFps && it.second == desiredFps) 0 else 1 },
                { if (it.second == desiredFps) 0 else 1 },
                { it.second - it.first },
                { -it.first },
                { it.second },
            ),
        )
        ?: ranges
            .filter { (_, upper) -> upper <= desiredFps }
            .maxWithOrNull(compareBy<Pair<Int, Int>> { it.second }.thenBy { it.first })
}

/**
 * Camera2Controller manages the lifecycle of a Camera2 device and its
 * capture sessions. It handles:
 *
 * - Opening / closing camera devices when the selected lens changes.
 * - Creating preview-only or preview+encode sessions.
 * - Pinch-to-zoom via crop region or CONTROL_ZOOM_RATIO.
 * - Enumerating available physical lenses.
 */
class Camera2Controller(
    context: Context,
    private val previewSurfaceProvider: () -> Surface,
    private val lensProvider: () -> CameraLens = { CameraLens.Back },
    private val targetFps: Int = 30,
    /** Extra reopen attempts after an in-use error (e.g. another screen still releasing the camera). */
    private val inUseRetryDelaysMs: List<Long> = emptyList(),
    private val preparePreviewBuffer: () -> Unit = {},
    private val isScreenCaptureActive: () -> Boolean = { false },
) {
    private val appContext = context.applicationContext
    private val cameraManager: CameraManager? =
        appContext.getSystemService(CameraManager::class.java)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var streamingSurface: Surface? = null
    private var streamingHdr = false
    private var exclusiveStreamingOutput = false
    private var triedExclusiveFallback = false
    @Volatile var onStreamingFailure: ((String) -> Unit)? = null
    @Volatile var onStreamingStarted: (() -> Unit)? = null
    /** Feature #7: Throttled (~6 Hz) hero face bounding box callback for Encoder ROI QP priority. */
    @Volatile var onHeroFaceDetected: ((NormalizedFaceRect?) -> Unit)? = null
    /** Only enable ISP face detection when the active hardware encoder supports ROI (API 35+). */
    @Volatile var faceDetectEnabled: Boolean = false
    @Volatile var streamAspectRatio: Float = 16f / 9f
    @Volatile var sensorUsesRealtimeClock: Boolean = true
        private set
    @Volatile var onPreviewFailure: ((String) -> Unit)? = null

    fun selectedCameraId(): String = synchronized(lifecycleLock) { selectCameraId(lensProvider()) }
    private var activeCameraId: String? = null
    private var activeLens: CameraLens? = null
    private val cameraGeneration = AtomicLong()
    private val sessionGeneration = AtomicLong()
    private val lifecycleLock = Any()
    private var lifecycleGeneration = 0L
    private var desiredRunning = false
    private var recoveryCallback: CameraManager.AvailabilityCallback? = null
    private var inUseRetries = 0
    private var fallbackCameraId: String? = null
    private val failedCameraIds = mutableSetOf<String>()
    private var activeRequestTemplate: Int = CameraDevice.TEMPLATE_PREVIEW

    // Zoom state
    @Volatile private var currentZoomRatio = 1.0f
    @Volatile private var maxZoomRatio = 1.0f
    @Volatile private var minZoomRatio = 1.0f
    private var sensorRect: Rect? = null
    private var supportsZoomRatioKey = false
    private var availableFpsRanges: List<Range<Int>> = emptyList()
    private var captureFpsRange: Range<Int>? = null
    private var dynamicFps: Int = targetFps

    // Torch state
    private var torchEnabled = false
    private var flashAvailable = false

    // Perceptual quality & compression-efficiency ISP capabilities (probed per camera open)
    private val allowPreviewStabilization get() = !streamingHdr && !exclusiveStreamingOutput
    private var stabilization = StabilizationPolicy()
    private var supportsOisOff = false
    private var supportsVideoStabOff = false
    private var supportsNoiseReductionFast = false
    private var supportsEdgeFast = false
    private var supportsHotPixelFast = false
    private var faceDetectMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
    private var lastFaceDispatchNs = 0L
    private var lastDispatchedFace: NormalizedFaceRect? = null

    val isTorchAvailable: Boolean get() = synchronized(lifecycleLock) { flashAvailable }
    val isTorchEnabled: Boolean get() = synchronized(lifecycleLock) { torchEnabled }

    /** Zoom value as a fraction [minZoom, maxZoom]. */
    val zoomRatio: Float get() = synchronized(lifecycleLock) { currentZoomRatio }
    val zoomRange: ClosedFloatingPointRange<Float>
        get() = synchronized(lifecycleLock) { minZoomRatio..maxZoomRatio }

    @Volatile private var proCapabilities = CameraControlCapabilities()
    @Volatile private var proState = CameraControlState()
    private var meteringRegion: MeteringRectangle? = null
    private var afModes = emptyList<Int>()
    private var aeRegionsAvailable = false
    @Volatile var frameSettings = FrameSettings()
        private set
    @Volatile var cameraTransformsAvailable = false
    val supportsFrameTransform: Boolean
        get() = frameTransformsSupported(cameraTransformsAvailable, isScreenCaptureActive())
    @Volatile var frameTransform = FrameTransform()
    var onFrameSettingsChanged: (() -> Unit)? = null

    fun resetFrameTransformSupport() = synchronized(lifecycleLock) {
        cameraTransformsAvailable = false
        frameSettings = FrameSettings()
        frameTransform = FrameTransform()
        onFrameSettingsChanged?.invoke()
    }

    fun setFrameSettings(orientation: OrientationLock? = null, mirror: Boolean? = null): Boolean = synchronized(lifecycleLock) {
        if (!supportsFrameTransform) return@synchronized false
        frameSettings = frameSettings.updated(orientation, mirror)
        onFrameSettingsChanged?.invoke()
        true
    }

    val controlCapabilities: CameraControlCapabilities get() = synchronized(lifecycleLock) { proCapabilities }
    val controlState: CameraControlState get() = synchronized(lifecycleLock) { proState }

    // Snapshots for drawing. The UI thread must not wait while a camera opens or closes.
    val controlCapabilitiesNow: CameraControlCapabilities get() = proCapabilities
    val controlStateNow: CameraControlState get() = proState
    val zoomRatioNow: Float get() = currentZoomRatio
    val zoomRangeNow: ClosedFloatingPointRange<Float>
        get() = minZoomRatio.let { low -> low..maxOf(low, maxZoomRatio) }

    fun setExposureCompensation(value: Int): Boolean = synchronized(lifecycleLock) {
        if (value !in proCapabilities.exposureMin..proCapabilities.exposureMax) return@synchronized false
        proState = proState.copy(exposureCompensation = value)
        rebuildRepeatingRequest()
        true
    }

    fun setAeLock(enabled: Boolean): Boolean = synchronized(lifecycleLock) {
        if (enabled && (!proCapabilities.aeLock || proState.exposureTimeNs != null)) return@synchronized false
        proState = proState.copy(aeLocked = enabled)
        rebuildRepeatingRequest()
        true
    }

    fun setAwbLock(enabled: Boolean): Boolean = synchronized(lifecycleLock) {
        if (enabled && !proCapabilities.awbLock) return@synchronized false
        proState = proState.copy(awbLocked = enabled)
        rebuildRepeatingRequest()
        true
    }

    fun setFocusLock(enabled: Boolean): Boolean = synchronized(lifecycleLock) {
        if (enabled && (!proCapabilities.focusLock || proState.focusDiopters != null)) return@synchronized false
        proState = proState.copy(focusLocked = enabled)
        if (!enabled) meteringRegion = null
        rebuildRepeatingRequest(if (enabled) CaptureRequest.CONTROL_AF_TRIGGER_START else CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
        true
    }

    fun focusAtPreview(x: Float, y: Float, previewAspectRatio: Float = 16f / 9f): Boolean = synchronized(lifecycleLock) {
        if (session == null || exclusiveStreamingOutput) return@synchronized false
        val (sx, sy) = frameTransform.sensorPoint(x, y)
            ?: return@synchronized false
        val sensor = sensorRect ?: return@synchronized false
        if (!previewAspectRatio.isFinite() || previewAspectRatio <= 0f) return@synchronized false
        val sensorAspect = sensor.width().toFloat() / sensor.height()
        // Camera output crops the sensor to its stream aspect before display rotation.
        val visibleWidth = minOf(1f, previewAspectRatio / sensorAspect)
        val visibleHeight = minOf(1f, sensorAspect / previewAspectRatio)
        focusAt(.5f + (sx - .5f) * visibleWidth, .5f + (sy - .5f) * visibleHeight)
    }

    /** Coordinates are normalized to the unrotated, unmirrored visible sensor crop. */
    fun focusAt(x: Float, y: Float): Boolean = synchronized(lifecycleLock) {
        if (!proCapabilities.tapFocus || !x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) return@synchronized false
        val sensor = sensorRect ?: return@synchronized false
        // Zoom-ratio metering coordinates describe the already zoomed active array.
        val crop = centeredCropRegion(sensor.left, sensor.top, sensor.right, sensor.bottom, if (supportsZoomRatioKey) 1f else currentZoomRatio)
        val width = (crop.right - crop.left).coerceAtLeast(1)
        val height = (crop.bottom - crop.top).coerceAtLeast(1)
        val box = (minOf(width, height) / 8).coerceAtLeast(1)
        val left = (crop.left + (x * width).toInt() - box / 2).coerceIn(crop.left, crop.right - box)
        val top = (crop.top + (y * height).toInt() - box / 2).coerceIn(crop.top, crop.bottom - box)
        meteringRegion = MeteringRectangle(left, top, box, box, MeteringRectangle.METERING_WEIGHT_MAX)
        proState = proState.copy(focusLocked = true, focusDiopters = null)
        rebuildRepeatingRequest(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
        rebuildRepeatingRequest(CaptureRequest.CONTROL_AF_TRIGGER_START)
        true
    }

    fun setManualExposure(exposureTimeNs: Long?, sensitivityIso: Int?): Boolean = synchronized(lifecycleLock) {
        val caps = proCapabilities
        if ((exposureTimeNs == null) != (sensitivityIso == null)) return@synchronized false
        if (exposureTimeNs != null && (caps.exposureTimeMinNs == 0L || exposureTimeNs !in caps.exposureTimeMinNs..caps.exposureTimeMaxNs || sensitivityIso == null || sensitivityIso !in caps.isoMin..caps.isoMax)) return@synchronized false
        proState = proState.copy(exposureTimeNs = exposureTimeNs, sensitivityIso = sensitivityIso, aeLocked = false)
        rebuildRepeatingRequest()
        true
    }

    fun setManualFocus(diopters: Float?): Boolean = synchronized(lifecycleLock) {
        if (diopters != null && (!diopters.isFinite() || proCapabilities.focusMaxDiopters <= 0f || diopters !in 0f..proCapabilities.focusMaxDiopters)) return@synchronized false
        proState = proState.copy(focusDiopters = diopters, focusLocked = false)
        meteringRegion = null
        rebuildRepeatingRequest(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
        true
    }

    fun setStabilization(mode: String): Boolean = synchronized(lifecycleLock) {
        if (mode !in proCapabilities.stabilizationModes) return@synchronized false
        proState = proState.copy(stabilizationMode = mode)
        rebuildRepeatingRequest()
        true
    }

    fun setWhiteBalance(mode: Int): Boolean = synchronized(lifecycleLock) {
        if (mode !in proCapabilities.whiteBalanceModes) return@synchronized false
        proState = proState.copy(whiteBalanceMode = mode, awbLocked = false)
        rebuildRepeatingRequest()
        true
    }

    fun resetControls() = synchronized(lifecycleLock) {
        setFrameSettings(OrientationLock.Auto, false)
        proState = CameraControlState()
        meteringRegion = null
        rebuildRepeatingRequest(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
    }

    companion object {
        private const val TAG = "OpenStreamCamera"
        private const val FACE_DISPATCH_INTERVAL_NS = 160_000_000L
        private const val BACK_DUAL_FOCAL_RATIO_THRESHOLD = 1.5f
        private const val CAMERA_THREAD_JOIN_TIMEOUT_MS = 500L
    }

    /** True when two back-camera focal lengths span a wide-to-tele gap. */
    private fun hasWideFocalSpread(shortFocalLength: Float, longFocalLength: Float): Boolean {
        if (shortFocalLength <= 0) return false
        return longFocalLength / shortFocalLength > BACK_DUAL_FOCAL_RATIO_THRESHOLD
    }

    /** Query the logical camera's presets or the directly accessible cameras. */
    fun availableLenses(): List<CameraLens> {
        val result = mutableListOf<CameraLens>()
        val manager = cameraManager ?: run {
            Log.w(TAG, "CameraManager unavailable; falling back to single Back lens")
            return listOf(CameraLens.Back)
        }
        val cameraIds: Array<String> = try {
            manager.cameraIdList
        } catch (error: CameraAccessException) {
            Log.w(TAG, "Could not enumerate cameras", error)
            return listOf(CameraLens.Back)
        } catch (error: SecurityException) {
            Log.w(TAG, "Camera permission missing while enumerating cameras", error)
            return listOf(CameraLens.Back)
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Could not enumerate cameras", error)
            return listOf(CameraLens.Back)
        }
        if (cameraIds.isEmpty()) {
            Log.w(TAG, "Device reports no cameras; falling back to a single Back lens entry")
            return listOf(CameraLens.Back)
        }

        // Collect all back-facing cameras with their focal lengths.
        // Filter out non-backward-compatible aux sensors (depth, IR, monochrome)
        // that custom ROMs often expose in cameraIdList.
        data class CamInfo(val id: String, val characteristics: CameraCharacteristics, val focalLength: Float, val facing: Int, val backwardCompatible: Boolean)
        val allCameras = cameraIds.mapNotNull { id ->
            try {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: return@mapNotNull null
                val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                val focal = focalLengths?.firstOrNull() ?: 0f
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val backwardCompatible = caps == null ||
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in caps
                CamInfo(id, chars, focal, facing, backwardCompatible)
            } catch (error: CameraAccessException) {
                Log.w(TAG, "Skipping camera $id during enumeration", error)
                null
            } catch (error: SecurityException) {
                Log.w(TAG, "Skipping camera $id during enumeration", error)
                null
            } catch (error: IllegalArgumentException) {
                Log.w(TAG, "Skipping camera $id during enumeration", error)
                null
            }
        }
        val cameras = allCameras.filter { it.backwardCompatible }.ifEmpty { allCameras }

        val backCams = cameras.filter { it.facing == CameraCharacteristics.LENS_FACING_BACK }
        val backCamsByFocal = backCams.sortedBy { it.focalLength }
        val frontCams = cameras.filter { it.facing == CameraCharacteristics.LENS_FACING_FRONT }

        val logical = logicalBackCamera(backCams.map { it.id to it.characteristics })
        if (logical != null) {
            val (id, characteristics, range) = logical
            val ratios = logicalLensZoomRatios(
                focalScale(characteristics),
                characteristics.physicalCameraIds.mapNotNull { physicalId ->
                    runCatching { focalScale(manager.getCameraCharacteristics(physicalId)) }
                        .onFailure { Log.w(TAG, "Skipping physical camera $physicalId on $id", it) }
                        .getOrNull()
                },
                range,
            )
            result += ratios.map { ratio ->
                if (ratio == 1f) CameraLens.Back else {
                    val label = "${String.format(java.util.Locale.ROOT, "%.1f", ratio).trimEnd('0').trimEnd('.')}×"
                    CameraLens("$label camera", label, CameraLens.Back.facing, cameraId = id, zoomRatio = ratio)
                }
            }.distinctBy { it.shortLabel }
        } else if (backCamsByFocal.size >= 3) {
            result.add(CameraLens.BackUltrawide)
            result.add(CameraLens.Back)
            result.add(CameraLens.BackTelephoto)
        } else if (backCamsByFocal.size == 2) {
            if (hasWideFocalSpread(backCamsByFocal[0].focalLength, backCamsByFocal[1].focalLength)) {
                result.add(CameraLens.Back)
                result.add(CameraLens.BackTelephoto)
            } else {
                result.add(CameraLens.BackUltrawide)
                result.add(CameraLens.Back)
            }
        } else if (backCamsByFocal.isNotEmpty()) {
            result.add(CameraLens.Back)
        }

        if (frontCams.isNotEmpty()) {
            result.add(CameraLens.Front)
        }

        return result.ifEmpty { listOf(CameraLens.Back) }
    }

    private fun logicalBackCamera(
        cameras: List<Pair<String, CameraCharacteristics>>,
    ): Triple<String, CameraCharacteristics, ClosedFloatingPointRange<Float>>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val eligible = cameras.mapNotNull { (id, chars) ->
            if (chars.physicalCameraIds.size < 2) return@mapNotNull null
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return@mapNotNull null
            if (range.lower > 1f || range.upper < 1f) return@mapNotNull null
            Triple(id, chars, range.lower..range.upper)
        }
        val preferredId = selectPreferredLogicalBackCameraId(
            eligible.map { it.first to it.second.physicalCameraIds.size },
        ) ?: return null
        return eligible.firstOrNull { it.first == preferredId }
    }

    private fun focalScale(chars: CameraCharacteristics): Float {
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
        val width = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: return 0f
        return if (width > 0f) focal / width else 0f
    }

    @SuppressLint("MissingPermission")
    fun startPreview() {
        synchronized(lifecycleLock) {
            if (!desiredRunning) {
                lifecycleGeneration += 1
                inUseRetries = 0
            }
            desiredRunning = true
            startPreviewLocked()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startPreviewLocked() {
        ensureThread()
        cancelCameraRecoveryLocked()
        val desiredLens = lensProvider()
        val desiredId = fallbackCameraId ?: runCatching { selectCameraId(desiredLens) }.getOrElse { error ->
            Log.w(TAG, "No camera available for lens $desiredLens; preview deferred", error)
            onPreviewFailure?.invoke("No camera available")
            return
        }

        if (camera != null && activeCameraId == desiredId) {
            createSession()
            return
        }

        closeCamera()
        val generation = cameraGeneration.get()
        val expectedLifecycleGeneration = lifecycleGeneration
        activeLens = desiredLens
        activeCameraId = desiredId

        val managerForOpen = cameraManager ?: run {
            Log.w(TAG, "CameraManager unavailable; cannot open $desiredId")
            closeCamera()
            return
        }
        try {
            managerForOpen.openCamera(desiredId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    synchronized(lifecycleLock) {
                        if (!desiredRunning ||
                            lifecycleGeneration != expectedLifecycleGeneration ||
                            cameraGeneration.get() != generation ||
                            activeCameraId != desiredId
                        ) {
                            Log.i(TAG, "Ignoring stale camera open for $desiredId")
                            device.close()
                            return
                        }
                        cancelCameraRecoveryLocked()
                        inUseRetries = 0
                        camera = device
                        loadZoomCapabilities(desiredId)
                        createSession()
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    synchronized(lifecycleLock) {
                        if (!desiredRunning ||
                            lifecycleGeneration != expectedLifecycleGeneration ||
                            cameraGeneration.get() != generation ||
                            activeCameraId != desiredId
                        ) {
                            device.close()
                            return
                        }
                        Log.w(TAG, "Camera disconnected")
                        device.close()
                        val failedStreaming = streamingSurface != null
                        closeCamera()
                        if (failedStreaming && onStreamingFailure != null) onStreamingFailure?.invoke("Camera disconnected")
                        else watchForCameraAvailability(desiredId)
                    }
                }

                override fun onError(device: CameraDevice, error: Int) {
                    synchronized(lifecycleLock) {
                        if (!desiredRunning ||
                            lifecycleGeneration != expectedLifecycleGeneration ||
                            cameraGeneration.get() != generation ||
                            activeCameraId != desiredId
                        ) {
                            device.close()
                            return
                        }
                        Log.e(TAG, "Camera error: $error")
                        device.close()
                        val failedStreaming = streamingSurface != null
                        closeCamera()
                        if (tryFallbackToPrimaryCameraLocked(desiredId)) return
                        if (failedStreaming && onStreamingFailure != null) onStreamingFailure?.invoke("Camera error: $error")
                        else {
                            onPreviewFailure?.invoke("Camera error ($error) on camera $desiredId")
                            if (error != CameraDevice.StateCallback.ERROR_CAMERA_DISABLED) {
                                watchForCameraAvailability(desiredId)
                            }
                        }
                        if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ||
                            error == CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE
                        ) {
                            scheduleInUseRetryLocked(desiredId)
                        }
                    }
                }
            }, handler)
        } catch (security: SecurityException) {
            Log.e(TAG, "Camera permission was revoked while opening $desiredId", security)
            closeCamera()
            if (streamingSurface != null) onStreamingFailure?.invoke("Camera permission revoked")
            else onPreviewFailure?.invoke("Camera permission revoked")
        } catch (error: Exception) {
            Log.e(TAG, "Could not open camera $desiredId", error)
            closeCamera()
            if (tryFallbackToPrimaryCameraLocked(desiredId)) return
            if (streamingSurface != null && onStreamingFailure != null) {
                onStreamingFailure?.invoke("Could not open camera")
            } else {
                onPreviewFailure?.invoke("Could not open camera $desiredId: ${error.message ?: error.javaClass.simpleName}")
                watchForCameraAvailability(desiredId)
                if (error is CameraAccessException &&
                    (error.reason == CameraAccessException.CAMERA_IN_USE ||
                        error.reason == CameraAccessException.MAX_CAMERAS_IN_USE)
                ) {
                    scheduleInUseRetryLocked(desiredId)
                }
            }
        }
    }

    fun switchLens(lens: CameraLens) {
        synchronized(lifecycleLock) {
            val newId = runCatching { selectCameraId(lens) }.getOrElse { error ->
                Log.w(TAG, "Cannot switch to lens $lens: no camera available", error)
                return
            }
            if (newId == activeCameraId && camera != null) {
                activeLens = lens
                setZoom(lens.zoomRatio)
                return
            }

            activeLens = lens
            fallbackCameraId = null
            failedCameraIds.clear()
            triedExclusiveFallback = false
            activeCameraId = newId
            currentZoomRatio = lens.zoomRatio
            torchEnabled = false

            closeCamera()
            startPreview()
        }
    }

    fun canSwitchLensInSession(lens: CameraLens): Boolean = synchronized(lifecycleLock) {
        camera != null && runCatching { selectCameraId(lens) == activeCameraId }.getOrDefault(false)
    }

    fun startStreaming(encodedSurface: Surface, hdr: Boolean = false, exclusiveOutput: Boolean = false) {
        synchronized(lifecycleLock) {
            check(!hdr || Build.VERSION.SDK_INT >= 33) { "HLG capture requires Android 13" }
            streamingHdr = hdr
            exclusiveStreamingOutput = hdr || exclusiveOutput
            triedExclusiveFallback = false
            streamingSurface = encodedSurface
            lastDispatchedFace = null
            lastFaceDispatchNs = 0L
            if (camera == null) {
                startPreview()
            } else {
                createSession()
            }
        }
    }

    /** Moves the open camera to the current preview surface without stopping the encoder. */
    fun refreshPreviewOutput() {
        synchronized(lifecycleLock) {
            // Exclusive modes have no preview output to replace.
            if (camera != null && !exclusiveStreamingOutput) createSession()
        }
    }

    fun stopStreaming() {
        synchronized(lifecycleLock) {
            streamingSurface = null
            streamingHdr = false
            exclusiveStreamingOutput = false
            lastDispatchedFace = null
            lastFaceDispatchNs = 0L
            // Always restore targetFps so reconnects never inherit a reduced dynamic FPS.
            dynamicFps = targetFps
            selectFpsRange(availableFpsRanges, targetFps)?.let { captureFpsRange = it }
            triedExclusiveFallback = false
            if (camera != null) {
                createSession()
            }
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            desiredRunning = false
            lifecycleGeneration += 1
            cancelCameraRecoveryLocked()
            closeCamera()
            streamingSurface = null
            streamingHdr = false
            exclusiveStreamingOutput = false
            triedExclusiveFallback = false
            failedCameraIds.clear()
            quitCameraThreadLocked()
        }
    }

    fun setZoom(ratio: Float): Float {
        return synchronized(lifecycleLock) {
            if (!ratio.isFinite()) return@synchronized currentZoomRatio
            currentZoomRatio = ratio.coerceIn(minZoomRatio, maxZoomRatio)
            updateZoomInSession()
            currentZoomRatio
        }
    }

    fun scaleZoom(scaleFactor: Float): Float {
        return synchronized(lifecycleLock) {
            setZoom(currentZoomRatio * scaleFactor)
        }
    }

    fun setTorch(enabled: Boolean) {
        synchronized(lifecycleLock) {
            torchEnabled = enabled
            rebuildRepeatingRequest()
        }
    }

    /** Dynamically adjusts Camera2 AE FPS range without recreating the capture session or surface. */
    fun setDynamicFps(fps: Int) {
        synchronized(lifecycleLock) {
            val clamped = fps.coerceIn(10, targetFps)
            if (clamped == dynamicFps) return
            dynamicFps = clamped
            val chosen = selectFpsRange(availableFpsRanges, clamped)
            val rangeChanged = chosen != null && chosen != captureFpsRange
            if (rangeChanged) {
                captureFpsRange = chosen
                Log.i(TAG, "Dynamic FPS updated to ${chosen!!.lower}-${chosen.upper} for ${clamped}fps target")
            }
            if (rangeChanged || proState.exposureTimeNs != null) {
                rebuildRepeatingRequest()
            }
        }
    }

    private fun selectFpsRange(ranges: List<Range<Int>>, desiredFps: Int): Range<Int>? {
        val chosen = selectCameraFpsRange(ranges.map { it.lower to it.upper }, desiredFps, targetFps)
            ?: return null
        return ranges.firstOrNull { it.lower == chosen.first && it.upper == chosen.second }
            ?: Range(chosen.first, chosen.second)
    }

    private fun ensureThread() {
        if (thread?.isAlive == true && handler != null) return
        // A quit HandlerThread cannot be restarted; drop it and create a fresh one.
        thread?.let { dead -> runCatching { dead.quitSafely() } }
        thread = null
        handler = null
        val fresh = HandlerThread("OpenStreamCamera").apply { start() }
        thread = fresh
        handler = Handler(fresh.looper)
    }

    private fun quitCameraThreadLocked() {
        val old = thread ?: return
        thread = null
        handler = null
        old.quitSafely()
        if (Thread.currentThread() != old) {
            runCatching { old.join(CAMERA_THREAD_JOIN_TIMEOUT_MS) }
            if (old.isAlive) {
                Log.w(TAG, "Camera thread did not exit within timeout")
                old.quit()
            }
        }
    }

    private fun closeCamera() {
        cameraGeneration.incrementAndGet()
        sessionGeneration.incrementAndGet()
        session?.close()
        camera?.close()
        session = null
        camera = null
    }

    private fun watchForCameraAvailability(cameraId: String) {
        synchronized(lifecycleLock) {
            if (!desiredRunning) return
            cancelCameraRecoveryLocked()
            val cameraRecoveryGeneration = cameraGeneration.get()
            val expectedLifecycleGeneration = lifecycleGeneration
            val callback = object : CameraManager.AvailabilityCallback() {
                override fun onCameraAvailable(availableCameraId: String) {
                    synchronized(lifecycleLock) {
                        if (availableCameraId != cameraId ||
                            !desiredRunning ||
                            lifecycleGeneration != expectedLifecycleGeneration ||
                            cameraGeneration.get() != cameraRecoveryGeneration ||
                            activeCameraId != cameraId
                        ) {
                            return
                        }
                        val previewReady = runCatching { previewSurfaceProvider().isValid }.getOrDefault(false)
                        if (!previewReady) return
                        cancelCameraRecoveryLocked()
                        startPreviewLocked()
                    }
                }
            }
            recoveryCallback = callback
            val managerForWatch = cameraManager
            if (managerForWatch == null) {
                if (recoveryCallback === callback) recoveryCallback = null
                Log.w(TAG, "Could not watch camera $cameraId availability: no CameraManager")
                return
            }
            runCatching {
                managerForWatch.registerAvailabilityCallback(callback, handler)
            }.onFailure { error ->
                if (recoveryCallback === callback) recoveryCallback = null
                Log.w(TAG, "Could not watch camera $cameraId availability", error)
            }
        }
    }

    /**
     * Availability callbacks are not guaranteed when the holder is this same
     * process, so in-use errors also retry on a short backoff when configured.
     */
    private fun scheduleInUseRetryLocked(cameraId: String) {
        val delayMs = inUseRetryDelaysMs.getOrNull(inUseRetries) ?: return
        val retryHandler = handler ?: return
        inUseRetries += 1
        val expectedLifecycleGeneration = lifecycleGeneration
        val expectedCameraGeneration = cameraGeneration.get()
        retryHandler.postDelayed({
            synchronized(lifecycleLock) {
                if (!desiredRunning ||
                    lifecycleGeneration != expectedLifecycleGeneration ||
                    cameraGeneration.get() != expectedCameraGeneration ||
                    activeCameraId != cameraId ||
                    camera != null
                ) {
                    return@synchronized
                }
                Log.i(TAG, "Retrying camera $cameraId after in-use error")
                cancelCameraRecoveryLocked()
                startPreviewLocked()
            }
        }, delayMs)
    }

    private fun cancelCameraRecoveryLocked() {
        val callback = recoveryCallback ?: return
        recoveryCallback = null
        val managerForCancel = cameraManager ?: return
        runCatching { managerForCancel.unregisterAvailabilityCallback(callback) }
    }

    private fun loadZoomCapabilities(cameraId: String) {
        val managerForCaps = cameraManager ?: run {
            Log.w(TAG, "Could not read characteristics for camera $cameraId: no CameraManager")
            return
        }
        val chars = try {
            managerForCaps.getCameraCharacteristics(cameraId)
        } catch (error: CameraAccessException) {
            Log.w(TAG, "Could not read characteristics for camera $cameraId", error)
            return
        } catch (error: SecurityException) {
            Log.w(TAG, "Could not read characteristics for camera $cameraId", error)
            return
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Could not read characteristics for camera $cameraId", error)
            return
        }
        afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        val manualSensor = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val time = if (manualSensor) chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) else null
        val iso = if (manualSensor) chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) else null
        val ev = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        aeRegionsAvailable = (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0
        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toSet().orEmpty()
        val videoModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toSet().orEmpty()
        supportsOisOff = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF in oisModes
        supportsVideoStabOff = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF in videoModes
        stabilization = StabilizationPolicy(
            optical = CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON in oisModes,
            electronic = CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON in videoModes,
            preview = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION in videoModes,
        )
        proCapabilities = CameraControlCapabilities(
            stabilizationModes = stabilization.modes(allowPreviewStabilization),
            exposureMin = ev?.lower ?: 0, exposureMax = ev?.upper ?: 0,
            exposureStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f,
            aeLock = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true,
            awbLock = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true,
            focusLock = CaptureRequest.CONTROL_AF_MODE_AUTO in afModes,
            tapFocus = CaptureRequest.CONTROL_AF_MODE_AUTO in afModes && (chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0,
            exposureTimeMinNs = time?.lower ?: 0,
            exposureTimeMaxNs = minOf(time?.upper ?: 0, 1_000_000_000L / targetFps),
            isoMin = iso?.lower ?: 0, isoMax = iso?.upper ?: 0,
            focusMaxDiopters = if (CaptureRequest.CONTROL_AF_MODE_OFF in afModes) chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f else 0f,
            whiteBalanceModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.filter { it != CaptureRequest.CONTROL_AWB_MODE_OFF }.orEmpty(),
        )
        proState = CameraControlState()
        meteringRegion = null
        flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet().orEmpty()
        supportsNoiseReductionFast = CaptureRequest.NOISE_REDUCTION_MODE_FAST in nrModes
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toSet().orEmpty()
        supportsEdgeFast = CaptureRequest.EDGE_MODE_FAST in edgeModes
        val hotPixelModes = chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES)?.toSet().orEmpty()
        supportsHotPixelFast = CaptureRequest.HOT_PIXEL_MODE_FAST in hotPixelModes
        sensorUsesRealtimeClock = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val faceModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)?.toSet().orEmpty()
        faceDetectMode = when {
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE in faceModes ->
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE
            CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL in faceModes ->
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL
            else -> CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        }
        lastDispatchedFace = null
        lastFaceDispatchNs = 0L
        availableFpsRanges = chars
            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            .orEmpty()
            .toList()
        dynamicFps = targetFps
        captureFpsRange = selectFpsRange(availableFpsRanges, targetFps)
        captureFpsRange?.let { range ->
            Log.i(TAG, "Camera $cameraId using AE FPS range ${range.lower}-${range.upper} for ${targetFps}fps target")
        } ?: Log.w(TAG, "Camera $cameraId exposes no AE FPS range suitable for ${targetFps}fps target")
        sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                supportsZoomRatioKey = true
                minZoomRatio = range.lower
                maxZoomRatio = range.upper
                currentZoomRatio = currentZoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
                return
            }
        }

        supportsZoomRatioKey = false
        val maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
        minZoomRatio = 1.0f
        maxZoomRatio = maxDigitalZoom
        currentZoomRatio = currentZoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
    }

    private fun createSession() {
        val device = camera ?: return
        // Exclusive/HDR sessions cannot use preview-only EIS, even on the same lens.
        val modes = stabilization.modes(allowPreviewStabilization)
        proCapabilities = proCapabilities.copy(stabilizationModes = modes)
        if (proState.stabilizationMode !in modes) proState = proState.copy(stabilizationMode = "auto")
        val preview = runCatching { previewSurfaceProvider() }.getOrNull()
        if (!exclusiveStreamingOutput && (preview == null || !preview.isValid)) {
            Log.w(TAG, "Deferring camera session until preview surface is valid")
            return
        }
        val encoded = streamingSurface
        if (encoded != null && !encoded.isValid) {
            Log.w(TAG, "Deferring camera session until encoder surface is valid")
            return
        }
        val generation = sessionGeneration.incrementAndGet()
        // Use one direct encoder output for high modes, avoiding unsupported preview combinations.
        val surfaces = if (exclusiveStreamingOutput) listOf(checkNotNull(encoded)) else listOfNotNull(preview, encoded)
        session?.close()
        session = null
        try {
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(captureSession: CameraCaptureSession) {
                    synchronized(lifecycleLock) {
                        if (!desiredRunning || sessionGeneration.get() != generation || camera !== device) {
                            captureSession.close()
                            return
                        }
                        session = captureSession
                        // Prefer TEMPLATE_RECORD when streaming and TEMPLATE_PREVIEW when preview-only,
                        // falling back to TEMPLATE_PREVIEW on custom ROM HALs that reject TEMPLATE_RECORD.
                        runCatching {
                            val template = if (encoded != null) {
                                CameraDevice.TEMPLATE_RECORD
                            } else {
                                CameraDevice.TEMPLATE_PREVIEW
                            }
                            var resolvedTemplate = template
                            val builder = runCatching {
                                device.createCaptureRequest(template)
                            }.getOrElse { recordError ->
                                Log.w(TAG, "Capture template $template unavailable on ${device.id}; falling back to TEMPLATE_PREVIEW", recordError)
                                resolvedTemplate = CameraDevice.TEMPLATE_PREVIEW
                                device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            }
                            activeRequestTemplate = resolvedTemplate
                            val request = builder.apply {
                                if (!exclusiveStreamingOutput) addTarget(checkNotNull(preview))
                                if (encoded != null) {
                                    addTarget(encoded)
                                }
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                                applyFrameRate(this)
                                applyQualityControls(this)
                                applyFaceDetect(this, encoded != null)
                                applyZoom(this)
                                applyTorch(this)
                                applyProControls(this)
                            }.build()
                            if (encoded != null && faceDetectEnabled && faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                                captureSession.setRepeatingRequest(request, faceCaptureCallback, handler)
                            } else {
                                captureSession.setRepeatingRequest(request, null, handler)
                            }
                            failedCameraIds.clear()
                            if (encoded != null) onStreamingStarted?.invoke()
                        }.onFailure { error ->
                            if (sessionGeneration.get() == generation && camera === device) {
                                recoverFromSessionFailure(
                                    device,
                                    generation,
                                    "Could not start camera repeating request",
                                    error,
                                )
                            } else {
                                captureSession.close()
                            }
                        }
                    }
                }

                override fun onConfigureFailed(captureSession: CameraCaptureSession) {
                    synchronized(lifecycleLock) {
                        if (!desiredRunning || sessionGeneration.get() != generation || camera !== device) {
                            captureSession.close()
                            return
                        }
                        captureSession.close()
                        recoverFromSessionFailure(
                            device,
                            generation,
                            "Capture session configuration failed",
                        )
                    }
                }
            }
            if (!exclusiveStreamingOutput) preparePreviewBuffer()
            if (streamingHdr && Build.VERSION.SDK_INT >= 33) {
                val chars = checkNotNull(cameraManager).getCameraCharacteristics(device.id)
                check(chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                    ?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true) { "Camera does not support HLG10" }
                device.createCaptureSessionByOutputConfigurations(
                    surfaces.map { OutputConfiguration(it).apply { dynamicRangeProfile = DynamicRangeProfiles.HLG10 } },
                    callback, handler,
                )
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, callback, handler)
            }
        } catch (error: IllegalStateException) {
            recoverFromSessionFailure(device, generation, "Could not create camera capture session", error)
        } catch (error: CameraAccessException) {
            recoverFromSessionFailure(device, generation, "Could not create camera capture session", error)
        } catch (error: IllegalArgumentException) {
            recoverFromSessionFailure(device, generation, "Could not create camera capture session", error)
        }
    }

    private fun recoverFromSessionFailure(
        device: CameraDevice,
        generation: Long,
        message: String,
        error: Throwable? = null,
    ) {
        synchronized(lifecycleLock) {
            if (!desiredRunning || sessionGeneration.get() != generation || camera !== device) return
            val cameraId = activeCameraId ?: return
            if (error != null) {
                Log.e(TAG, message, error)
            } else {
                Log.e(TAG, message)
            }
            if (streamingSurface != null && !exclusiveStreamingOutput && !triedExclusiveFallback) {
                Log.w(TAG, "Dual preview+encoder session rejected on camera $cameraId; retrying encoder-only output")
                triedExclusiveFallback = true
                exclusiveStreamingOutput = true
                createSession()
                return
            }
            if (tryFallbackToPrimaryCameraLocked(cameraId)) return
            if (streamingSurface != null && onStreamingFailure != null) {
                closeCamera()
                onStreamingFailure?.invoke(message)
            } else {
                closeCamera()
                onPreviewFailure?.invoke("$message (camera $cameraId)")
                watchForCameraAvailability(cameraId)
            }
        }
    }

    /**
     * On custom ROMs, logical/aux camera IDs (e.g. "20", "21") can fail to open
     * or configure a capture session. Fall back once to a primary camera that
     * matches the requested lens facing (verifying LENS_FACING before selecting "0").
     */
    private fun tryFallbackToPrimaryCameraLocked(failedCameraId: String): Boolean {
        failedCameraIds.add(failedCameraId)
        val manager = cameraManager ?: return false
        val expectedFacing = if (activeLens?.isFrontFacing == true) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        val candidateIds = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        val matchingIds = candidateIds.filter { id ->
            id !in failedCameraIds && runCatching {
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == expectedFacing
            }.getOrDefault(false)
        }
        val fallbackId = matchingIds.firstOrNull { it == "0" } ?: matchingIds.firstOrNull() ?: return false
        Log.w(TAG, "Camera $failedCameraId failed; falling back to matching camera $fallbackId")
        fallbackCameraId = fallbackId
        triedExclusiveFallback = false
        closeCamera()
        startPreviewLocked()
        return true
    }

    private fun applyZoom(builder: CaptureRequest.Builder) {
        if (currentZoomRatio <= 1.0f && !supportsZoomRatioKey) return

        if (supportsZoomRatioKey && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoomRatio)
        } else {
            val sensor = sensorRect ?: return
            val crop = centeredCropRegion(sensor.left, sensor.top, sensor.right, sensor.bottom, currentZoomRatio)
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(crop.left, crop.top, crop.right, crop.bottom))
        }
    }

    private fun applyFrameRate(builder: CaptureRequest.Builder) {
        captureFpsRange?.let { range ->
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        }
    }

    private fun applyFaceDetect(builder: CaptureRequest.Builder, streaming: Boolean) {
        if (streaming && faceDetectEnabled && faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
            builder.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, faceDetectMode)
        }
    }

    private val faceCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            if (!faceDetectEnabled) return
            val listener = onHeroFaceDetected ?: return
            val nowNs = System.nanoTime()
            if (nowNs - lastFaceDispatchNs < FACE_DISPATCH_INTERVAL_NS) return
            lastFaceDispatchNs = nowNs

            val faces = result.get(CaptureResult.STATISTICS_FACES)
            val sensor = sensorRect ?: return
            val crop = result.get(CaptureResult.SCALER_CROP_REGION) ?: sensor
            val best = faces?.maxByOrNull { face ->
                val b = face.bounds
                (b.width().toLong().coerceAtLeast(0L)) * (b.height().toLong().coerceAtLeast(0L))
            }
            val normalized = best?.bounds?.let { b ->
                HeroRoiMapper.fromSensorFace(
                    faceLeft = b.left,
                    faceTop = b.top,
                    faceRight = b.right,
                    faceBottom = b.bottom,
                    cropLeft = crop.left,
                    cropTop = crop.top,
                    cropRight = crop.right,
                    cropBottom = crop.bottom,
                    streamAspectRatio = streamAspectRatio,
                )?.let { face ->
                    val transform = if (supportsFrameTransform) frameTransform else FrameTransform()
                    val (w, h) = transform.fit(streamAspectRatio, streamAspectRatio)
                    val (x1, y1) = transform.outputPoint(face.left, face.top)
                    val (x2, y2) = transform.outputPoint(face.right, face.bottom)
                    NormalizedFaceRect(
                        .5f + (minOf(x1, x2) - .5f) * w, .5f + (minOf(y1, y2) - .5f) * h,
                        .5f + (maxOf(x1, x2) - .5f) * w, .5f + (maxOf(y1, y2) - .5f) * h,
                    )
                }
            }
            if (HeroRoiMapper.hasMovedSignificantly(lastDispatchedFace, normalized)) {
                lastDispatchedFace = normalized
                listener(normalized)
            }
        }
    }

    private fun applyQualityControls(builder: CaptureRequest.Builder) {
        val active = stabilization.resolve(proState.stabilizationMode, allowPreviewStabilization)
        if (active == Stabilizer.OPTICAL || supportsOisOff) {
            builder.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (active == Stabilizer.OPTICAL) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        val videoMode = when (active) {
            Stabilizer.PREVIEW -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            Stabilizer.ELECTRONIC -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else -> CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        }
        if (supportsVideoStabOff || videoMode != CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, videoMode)
        }
        if (supportsNoiseReductionFast) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        }
        if (supportsEdgeFast) {
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        }
        if (supportsHotPixelFast) {
            builder.set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_FAST)
        }
    }

    private fun applyTorch(builder: CaptureRequest.Builder) {
        if (!flashAvailable) return
        builder.set(
            CaptureRequest.FLASH_MODE,
            if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF,
        )
    }

    private fun applyProControls(builder: CaptureRequest.Builder) {
        val state = proState
        val caps = proCapabilities
        val afMode = when {
            state.focusDiopters != null -> CaptureRequest.CONTROL_AF_MODE_OFF
            state.focusLocked -> CaptureRequest.CONTROL_AF_MODE_AUTO
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in afModes -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            else -> afModes.firstOrNull() ?: CaptureRequest.CONTROL_AF_MODE_OFF
        }
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        state.focusDiopters?.let { builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
        meteringRegion?.let {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it))
            if (aeRegionsAvailable) builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(it))
        }
        if (caps.exposureMin < caps.exposureMax) {
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, state.exposureCompensation)
        }
        if (caps.aeLock) builder.set(CaptureRequest.CONTROL_AE_LOCK, state.aeLocked)
        if (caps.awbLock) builder.set(CaptureRequest.CONTROL_AWB_LOCK, state.awbLocked)
        if (state.whiteBalanceMode in caps.whiteBalanceModes) builder.set(CaptureRequest.CONTROL_AWB_MODE, state.whiteBalanceMode)
        state.exposureTimeNs?.let {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, it)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, state.sensitivityIso)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / dynamicFps.coerceAtLeast(10))
        }
    }

    private fun rebuildRepeatingRequest(afTrigger: Int = CaptureRequest.CONTROL_AF_TRIGGER_IDLE) {
        val device = camera ?: return
        val currentSession = session ?: return
        val generation = sessionGeneration.get()
        val preview = runCatching { previewSurfaceProvider() }.getOrNull()
        if (!exclusiveStreamingOutput && (preview == null || !preview.isValid)) {
            Log.w(TAG, "Deferring camera request rebuild until preview surface is valid")
            return
        }
        val encoded = streamingSurface
        if (encoded != null && !encoded.isValid) {
            Log.w(TAG, "Deferring camera request rebuild until encoder surface is valid")
            return
        }
        val template = if (encoded != null) activeRequestTemplate else CameraDevice.TEMPLATE_PREVIEW

        runCatching {
            val request = runCatching {
                device.createCaptureRequest(template)
            }.getOrElse { recordError ->
                Log.w(TAG, "Rebuild template $template unavailable on ${device.id}; falling back to TEMPLATE_PREVIEW", recordError)
                activeRequestTemplate = CameraDevice.TEMPLATE_PREVIEW
                device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            }.apply {
                if (!exclusiveStreamingOutput) addTarget(checkNotNull(preview))
                if (encoded != null) addTarget(encoded)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                applyFrameRate(this)
                applyQualityControls(this)
                applyFaceDetect(this, encoded != null)
                applyZoom(this)
                applyTorch(this)
                applyProControls(this)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }
            if (afTrigger != CaptureRequest.CONTROL_AF_TRIGGER_IDLE && proCapabilities.focusLock) {
                request.set(CaptureRequest.CONTROL_AF_TRIGGER, afTrigger)
                currentSession.capture(request.build(), null, handler)
                request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            }
            currentSession.setRepeatingRequest(
                request.build(),
                if (encoded != null && faceDetectEnabled && faceDetectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF) {
                    faceCaptureCallback
                } else {
                    null
                },
                handler,
            )
        }.onFailure { error ->
            val current = sessionGeneration.get() == generation &&
                camera === device &&
                session === currentSession
            if (current && (error is CameraAccessException || error is IllegalStateException)) {
                recoverFromSessionFailure(
                    device,
                    generation,
                    "Could not rebuild camera repeating request",
                    error,
                )
            } else {
                Log.w(TAG, "Failed to rebuild repeating request", error)
            }
        }
    }

    private fun updateZoomInSession() {
        rebuildRepeatingRequest()
    }

    private fun selectCameraId(lens: CameraLens): String {
        lens.cameraId?.let { return it }
        val manager = cameraManager ?: run {
            return activeCameraId
                ?: throw IllegalStateException("No cameras available on this device")
        }
        val cameraIds: Array<String> = try {
            manager.cameraIdList
        } catch (error: CameraAccessException) {
            Log.w(TAG, "Could not enumerate cameras for lens $lens", error)
            return activeCameraId
                ?: throw IllegalStateException("No cameras available on this device", error)
        } catch (error: SecurityException) {
            Log.w(TAG, "Camera permission missing while selecting lens $lens", error)
            return activeCameraId
                ?: throw IllegalStateException("No cameras available on this device", error)
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "Could not enumerate cameras for lens $lens", error)
            return activeCameraId
                ?: throw IllegalStateException("No cameras available on this device", error)
        }
        if (cameraIds.isEmpty()) {
            return activeCameraId
                ?: throw IllegalStateException("No cameras available on this device")
        }
        val allCandidates = cameraIds.filter { id ->
            try {
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == lens.facing
            } catch (error: CameraAccessException) {
                Log.w(TAG, "Skipping camera $id while selecting lens $lens", error)
                false
            } catch (error: SecurityException) {
                Log.w(TAG, "Skipping camera $id while selecting lens $lens", error)
                false
            } catch (error: IllegalArgumentException) {
                Log.w(TAG, "Skipping camera $id while selecting lens $lens", error)
                false
            }
        }
        val candidates = allCandidates.filter { id ->
            runCatching {
                val caps = manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                caps == null || CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in caps
            }.getOrDefault(true)
        }.ifEmpty { allCandidates }

        if (candidates.isEmpty()) {
            Log.w(TAG, "No camera matches lens $lens; using ${cameraIds.first()}")
            return activeCameraId ?: cameraIds.first()
        }
        if (candidates.size == 1 || lens.isFrontFacing) return candidates.first()

        data class CamCandidate(val id: String, val characteristics: CameraCharacteristics, val focalLength: Float)
        val ordered = candidates.mapNotNull { id ->
            try {
                val chars = manager.getCameraCharacteristics(id)
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                CamCandidate(id, chars, focal)
            } catch (error: CameraAccessException) {
                Log.w(TAG, "Skipping camera $id while selecting lens $lens", error)
                null
            } catch (error: SecurityException) {
                Log.w(TAG, "Skipping camera $id while selecting lens $lens", error)
                null
            } catch (error: IllegalArgumentException) {
                Log.w(TAG, "Skipping camera $id while selecting lens $lens", error)
                null
            }
        }
        val sorted = ordered.sortedBy { it.focalLength }
        if (sorted.isEmpty()) {
            return activeCameraId ?: candidates.first()
        }
        if (lens == CameraLens.Back) {
            logicalBackCamera(ordered.map { it.id to it.characteristics })?.let { return it.first }
        }

        return when (lens.focalHint) {
            CameraLens.FocalHint.Ultrawide -> sorted.first().id
            CameraLens.FocalHint.Telephoto -> sorted.last().id
            CameraLens.FocalHint.Normal -> {
                selectNormalBackCameraId(
                    orderedIds = ordered.map { it.id },
                    sortedByFocal = sorted.map { it.id to it.focalLength },
                    hasWideFocalSpread = ::hasWideFocalSpread,
                ) ?: sorted.first().id
            }
        }
    }
}
