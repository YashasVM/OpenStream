package dev.openstream.studio

import android.annotation.SuppressLint
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface

/** All callbacks and scene changes are serialized on the compositor handler. */
internal class StudioCameras(
    private val manager: CameraManager,
    private val handler: Handler,
    private val textures: Map<SourceId, ExternalInput>,
    private val report: (String) -> Unit,
    private val onConcurrentFailure: () -> Unit,
) {
    private val characteristics = manager.cameraIdList.associateWith(manager::getCameraCharacteristics)
    private fun facing(value: Int) = characteristics.filterValues {
        it.get(CameraCharacteristics.LENS_FACING) == value
    }.keys.toList()

    private val backs = facing(CameraCharacteristics.LENS_FACING_BACK)
    private val fronts = facing(CameraCharacteristics.LENS_FACING_FRONT)
    private val pair = if (Build.VERSION.SDK_INT >= 30) concurrentPair(manager.concurrentCameraIds, backs, fronts) else null
    val supportsDual get() = pair != null

    private data class Target(val source: SourceId, val camera: String, val height: Int, val fps: Int)
    private class Open(val target: Target, val surface: Surface) {
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var cancelled = false
        var configuring = false
    }
    private val open = mutableMapOf<SourceId, Open>()
    private var wanted = emptyList<Target>()
    private var closed = false
    private var onClosed: (() -> Unit)? = null

    fun available(source: SourceId) = when (source) {
        SourceId.Back -> backs.isNotEmpty()
        SourceId.Front -> fronts.isNotEmpty()
        else -> true
    }

    fun use(sources: List<Source>, policy: ThermalPolicy) {
        val cameras = sources.map { it.id }.filter { it == SourceId.Back || it == SourceId.Front }
        val dual = cameras.size == 2 && pair != null && policy.secondaryHeight != null
        val primary = cameras.firstOrNull()
        val targets = if (dual) cameras.mapIndexed { index, id ->
            Target(id, if (id == SourceId.Back) pair.back else pair.front,
                if (index == 0) 720 else checkNotNull(policy.secondaryHeight), 30)
        } else listOfNotNull(primary?.let { id ->
            (if (id == SourceId.Back) backs.firstOrNull() else fronts.firstOrNull())?.let {
                Target(id, it, if (policy.warning) 480 else 720, policy.renderFps)
            }
        })
        if (wanted == targets) return
        wanted = targets
        reconcile()
    }

    fun close(onClosed: () -> Unit) {
        closed = true
        this.onClosed = onClosed
        wanted = emptyList()
        reconcile()
    }

    private fun reconcile() {
        for (state in open.values.toList()) {
            if (state.target !in wanted && !state.cancelled) {
                state.cancelled = true
                state.session?.close()
                state.device?.close()
            }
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
        if (open.values.any { it.cancelled }) return
        for (target in wanted) {
            if (target.source !in open) start(target)
        }
        // Camera2 requires all devices in a concurrent set to be opened before configuring them.
        if (wanted.any { open[it.source]?.device == null }) return
        for (state in open.values.toList()) {
            if (!state.configuring && !state.cancelled) {
                state.configuring = true
                configure(state, checkNotNull(state.device), characteristics.getValue(state.target.camera))
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun start(target: Target) {
        val info = characteristics.getValue(target.camera)
        val input = textures.getValue(target.source)
        val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        val limits = if (target.height == 720) Size(1280, 720) else Size(854, 480)
        val size = sizes.filter { it.width <= limits.width && it.height <= limits.height }
            .maxWithOrNull(compareBy<Size> {
                // Prefer a landscape 16:9 capture within the thermal budget.
                it.width * 9 == it.height * 16
            }.thenBy { it.width * it.height })
        if (size == null) {
            failed(target)
            return
        }
        input.configure(size.width, size.height, info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
            target.source == SourceId.Front)
        val state = Open(target, Surface(input.texture))
        open[target.source] = state
        try {
            manager.openCamera(target.camera, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    state.device = device
                    if (state.cancelled) device.close() else reconcile()
                }

                override fun onDisconnected(device: CameraDevice) = fail(state, device)
                override fun onError(device: CameraDevice, error: Int) = fail(state, device)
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
                        val capped = ranges.filter { it.upper <= 30 }
                        val fps = (capped.filter { it.upper <= state.target.fps }.ifEmpty { capped })
                            .maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
                            ?: error("No capture rate at or below 30 FPS")
                        val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                            addTarget(state.surface)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                        }
                        session.setRepeatingRequest(request.build(), null, handler)
                    } catch (_: Exception) {
                        fail(state, device)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    session.close()
                    fail(state, device)
                }
            }, handler)
        } catch (_: Exception) {
            fail(state, device)
        }
    }

    private fun fail(state: Open, device: CameraDevice) {
        if (!state.cancelled) failed(state.target)
        state.cancelled = true
        device.close()
    }

    private fun failed(target: Target) {
        val concurrent = wanted.size == 2
        wanted = wanted - target
        if (concurrent) handler.post { if (!closed) onConcurrentFailure() }
        report(if (wanted.isEmpty()) "Camera unavailable. Select another scene to retry."
            else "One camera is unavailable. The other camera is still active.")
    }
}
