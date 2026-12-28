package dev.openstream.app.deck

import android.hardware.camera2.CaptureRequest
import android.os.SystemClock
import dev.openstream.app.camera.Camera2Controller
import dev.openstream.app.camera.CameraControlCapabilities
import dev.openstream.app.camera.CameraControlState
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.math.abs

/** One entry in the row under the dial. */
internal class DeckParam(
    val name: String,
    val dial: DialScale,
    /** The untouched setting. Anything else is drawn darker so changes stand out. */
    val home: Int,
    val supported: Boolean,
    val read: () -> Int,
    val write: (Int) -> Unit,
)

/**
 * Turns the open camera's abilities into dials. Writes go to [worker] so a slow camera never
 * stalls the dial, and only the newest value of a fast spin is applied.
 */
internal class CameraParams(
    private val camera: Camera2Controller,
    private val fps: Int,
    private val worker: Executor,
) {
    data class Key(val caps: CameraControlCapabilities, val zoom: ClosedFloatingPointRange<Float>)

    val key = Key(camera.controlCapabilitiesNow, camera.zoomRangeNow)
    private val pending = ConcurrentHashMap<String, () -> Unit>()
    @Volatile private var lastWriteMs = 0L

    /** The camera needs a moment to report a value back after the dial sets it. */
    val writtenRecently get() = SystemClock.uptimeMillis() - lastWriteMs < 500

    fun matches(camera: Camera2Controller) =
        this.camera === camera && key == Key(camera.controlCapabilitiesNow, camera.zoomRangeNow)

    private fun apply(name: String, change: () -> Unit) {
        lastWriteMs = SystemClock.uptimeMillis()
        if (pending.put(name, change) == null) {
            // The worker is shut down together with the activity.
            runCatching { worker.execute { pending.remove(name)?.invoke() } }.onFailure { pending.remove(name) }
        }
    }

    private val state: CameraControlState get() = camera.controlStateNow

    val list: List<DeckParam> = buildList {
        val caps = key.caps
        val zoom = DialScales.zoom(key.zoom.start, key.zoom.endInclusive)
        add(DeckParam("Zoom", zoom.dial, zoom.values.closest(1f), zoom.values.size > 1,
            read = { zoom.values.closest(camera.zoomRatioNow) },
            write = { i -> apply("Zoom") { camera.setZoom(zoom.values[i]) } }))

        val ev = DialScales.exposure(caps.exposureMin, caps.exposureMax, caps.exposureStep)
        add(DeckParam("Light", ev.dial, ev.values.indexOf(0), ev.values.size > 1,
            read = { ev.values.indexOf(state.exposureCompensation).coerceAtLeast(0) },
            write = { i -> apply("EV") { camera.setExposureCompensation(ev.values[i]) } }))

        val focus = DialScales.focus(caps.focusMaxDiopters, caps.focusLock)
        add(DeckParam("Focus", focus.dial, 0, focus.values.size > 1,
            read = {
                val now = state
                val distance = now.focusDiopters
                when {
                    distance != null -> focus.values.indices.filter { focus.values[it] is DialScales.Focus.At }
                        .minByOrNull { abs((focus.values[it] as DialScales.Focus.At).diopters - distance) } ?: 0
                    now.focusLocked -> focus.values.indexOf(DialScales.Focus.Lock).coerceAtLeast(0)
                    else -> 0
                }
            },
            write = { i ->
                apply("Focus") {
                    when (val choice = focus.values[i]) {
                        DialScales.Focus.Auto -> { camera.setManualFocus(null); camera.setFocusLock(false) }
                        DialScales.Focus.Lock -> { camera.setManualFocus(null); camera.setFocusLock(true) }
                        is DialScales.Focus.At -> camera.setManualFocus(choice.diopters)
                    }
                }
            }))

        val names = listOf(
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "Day",
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloud",
            CaptureRequest.CONTROL_AWB_MODE_SHADE to "Shade",
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "Bulb",
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "Tube",
        ).filter { it.first in caps.whiteBalanceModes }
        val white = DialScales.named(
            listOf("Auto" to CaptureRequest.CONTROL_AWB_MODE_AUTO) +
                (if (caps.awbLock) listOf("Lock" to WHITE_LOCK) else emptyList()) +
                names.map { it.second to it.first },
            13f,
        )
        add(DeckParam("Color", white.dial, 0, white.values.size > 1,
            read = {
                val now = state
                white.values.indexOf(if (now.awbLocked) WHITE_LOCK else now.whiteBalanceMode).coerceAtLeast(0)
            },
            write = { i ->
                apply("White") {
                    if (white.values[i] == WHITE_LOCK) {
                        // Holds whatever the camera is showing now, so it must not reset the mode.
                        camera.setAwbLock(true)
                    } else {
                        camera.setWhiteBalance(white.values[i])
                    }
                }
            }))

        val manual = caps.isoMax > caps.isoMin && caps.exposureTimeMaxNs > 0L
        val shutterDefault = (1_000_000_000L / (fps * 2))
            .coerceIn(caps.exposureTimeMinNs.coerceAtLeast(1L), caps.exposureTimeMaxNs.coerceAtLeast(caps.exposureTimeMinNs.coerceAtLeast(1L)))
        val iso = DialScales.iso(caps.isoMin, if (manual) caps.isoMax else -1)
        add(DeckParam("ISO", iso.dial, 0, manual && iso.values.size > 1,
            read = { state.sensitivityIso?.let { now -> iso.values.closest(now.toFloat()) { it?.toFloat() } } ?: 0 },
            write = { i ->
                apply("ISO") {
                    val choice = iso.values[i]
                    // Android can only set sensitivity and shutter together.
                    if (choice == null) camera.setManualExposure(null, null)
                    else camera.setManualExposure(camera.controlStateNow.exposureTimeNs ?: shutterDefault, choice)
                }
            }))

        val shutter = DialScales.shutter(caps.exposureTimeMinNs.coerceAtLeast(1L), if (manual) minOf(caps.exposureTimeMaxNs, 1_000_000_000L / fps) else 0L)
        val isoDefault = ((caps.isoMin + caps.isoMax) / 4).coerceIn(caps.isoMin, maxOf(caps.isoMin, caps.isoMax))
        add(DeckParam("Shutter", shutter.dial, 0, manual && shutter.values.size > 1,
            read = { state.exposureTimeNs?.let { now -> shutter.values.closest(1e9f / now) { it?.let { ns -> 1e9f / ns } } } ?: 0 },
            write = { i ->
                apply("Shutter") {
                    val choice = shutter.values[i]
                    if (choice == null) camera.setManualExposure(null, null)
                    else camera.setManualExposure(choice, camera.controlStateNow.sensitivityIso ?: isoDefault)
                }
            }))

        val steadyNames = mapOf("auto" to "Auto", "off" to "Off", "ois" to "Lens", "eis" to "Digital")
        val modes = caps.stabilizationModes.ifEmpty { listOf("auto") }
        val steady = DialScales.named(modes.map { (steadyNames[it] ?: it) to it }, 15f)
        add(DeckParam("Steady", steady.dial, steady.values.indexOf("auto").coerceAtLeast(0), steady.values.size > 1,
            read = { steady.values.indexOf(state.stabilizationMode).coerceAtLeast(0) },
            write = { i -> apply("Steady") { camera.setStabilization(steady.values[i]) } }))
    }

    private companion object {
        const val WHITE_LOCK = -1

        fun List<Float>.closest(value: Float) = closest(value) { it }

        fun <T> List<T>.closest(value: Float, of: (T) -> Float?): Int =
            indices.filter { of(this[it]) != null }.minByOrNull { abs(of(this[it])!! - value) } ?: 0
    }
}
