package dev.openstream.app

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.hardware.camera2.CaptureRequest
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.openstream.app.camera.Camera2Controller

/** Uses the active lens capabilities every time the panel opens. */
internal fun showProCameraControls(context: Context, camera: Camera2Controller) {
    val caps = camera.controlCapabilities
    val state = camera.controlState
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()
    val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
    }
    fun result(accepted: Boolean) {
        if (!accepted) Toast.makeText(context, "Control unavailable in this camera mode", Toast.LENGTH_SHORT).show()
    }
    fun section(title: String) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(12), 0, dp(12))
        panel.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (panel.childCount > 0) topMargin = dp(8)
        })
        addView(TextView(context).apply {
            text = title
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
    }
    fun LinearLayout.label(title: String) = addView(TextView(context).apply {
        text = title
        textSize = 13f
        setTextColor(context.getColor(R.color.os_text_secondary))
        setPadding(0, dp(6), 0, 0)
    })
    fun LinearLayout.toggle(title: String, supported: Boolean, checked: Boolean, change: (Boolean) -> Boolean) {
        addView(Switch(context).apply {
            text = if (supported) title else "$title · unavailable on this lens"
            isEnabled = supported
            isChecked = checked
            minHeight = dp(48)
            setOnCheckedChangeListener { _, value -> result(change(value)) }
        })
    }
    fun pill(title: String) = Button(context).apply {
        text = title
        setAllCaps(false)
        minimumHeight = dp(48)
        setPadding(dp(12), 0, dp(12), 0)
        setBackgroundResource(R.drawable.bg_minimal_btn_ghost)
    }

    val exposurePanel = section("Exposure")
    exposurePanel.label("Compensation · ${caps.exposureStep} EV per step")
    exposurePanel.addView(SeekBar(context).apply {
        max = caps.exposureMax - caps.exposureMin
        progress = state.exposureCompensation - caps.exposureMin
        isEnabled = max > 0 && state.exposureTimeNs == null
        contentDescription = "Exposure compensation"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                if (user) result(camera.setExposureCompensation(value + caps.exposureMin))
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    })
    exposurePanel.toggle("Exposure lock", caps.aeLock, state.aeLocked, camera::setAeLock)
    exposurePanel.label("Manual exposure")
    val iso = EditText(context).apply {
        hint = "ISO ${caps.isoMin}–${caps.isoMax}"
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 14f
        minHeight = dp(48)
        setText(state.sensitivityIso?.toString() ?: "")
        isEnabled = caps.isoMax > 0
    }
    val exposure = EditText(context).apply {
        hint = "Exposure µs ${caps.exposureTimeMinNs / 1000}–${caps.exposureTimeMaxNs / 1000}"
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 14f
        minHeight = dp(48)
        setText(state.exposureTimeNs?.div(1000)?.toString() ?: "")
        isEnabled = caps.exposureTimeMaxNs > 0
    }
    exposurePanel.addView(iso)
    exposurePanel.addView(exposure)
    exposurePanel.addView(pill("Apply manual exposure").apply {
        isEnabled = caps.isoMax > 0 && caps.exposureTimeMaxNs > 0
        setOnClickListener {
            val sensitivity = iso.text.toString().toIntOrNull()
            val micros = exposure.text.toString().toLongOrNull()
            result(sensitivity != null && micros != null && micros in 1..Long.MAX_VALUE / 1000 &&
                camera.setManualExposure(micros * 1000, sensitivity))
        }
    })
    val focusPanel = section("Focus")
    focusPanel.toggle("Focus lock", caps.focusLock, state.focusLocked, camera::setFocusLock)
    focusPanel.label("Manual distance · diopters, 0 = infinity")
    focusPanel.addView(SeekBar(context).apply {
        max = 1000
        isEnabled = caps.focusMaxDiopters > 0
        contentDescription = "Manual focus distance"
        progress = if (caps.focusMaxDiopters > 0) ((state.focusDiopters ?: 0f) / caps.focusMaxDiopters * 1000).toInt() else 0
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                if (user) result(camera.setManualFocus(value / 1000f * caps.focusMaxDiopters))
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    })
    focusPanel.label(if (caps.tapFocus) "Tap the preview to focus. Pinch to zoom." else "Tap focus unavailable on this lens.")

    val whiteBalancePanel = section("White balance")
    whiteBalancePanel.toggle("White balance lock", caps.awbLock, state.awbLocked, camera::setAwbLock)
    val names = mapOf(CaptureRequest.CONTROL_AWB_MODE_AUTO to "Auto", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",
        CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "Tungsten",
        CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent", CaptureRequest.CONTROL_AWB_MODE_SHADE to "Shade")
    val modes = caps.whiteBalanceModes.filter { names.containsKey(it) }
    if (modes.isNotEmpty()) {
        val presets = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        modes.forEach { mode ->
            presets.addView(pill(names.getValue(mode)).apply {
                setOnClickListener { result(camera.setWhiteBalance(mode)) }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(48)).apply {
                if (presets.childCount > 0) marginStart = dp(8)
            })
        }
        whiteBalancePanel.addView(HorizontalScrollView(context).apply {
            addView(presets)
        })
    }
    AlertDialog.Builder(context).setTitle("Camera controls")
        .setView(ScrollView(context).apply {
            isFillViewport = true
            isFocusableInTouchMode = true
            addView(panel)
            requestFocus()
        })
        .setNeutralButton("Reset to auto") { _, _ -> camera.resetControls() }
        .setPositiveButton("Done", null).show()
}
