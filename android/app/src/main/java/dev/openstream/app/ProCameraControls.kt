package dev.openstream.app

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.hardware.camera2.CaptureRequest
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.openstream.app.camera.Camera2Controller
import dev.openstream.app.camera.OrientationLock
import java.util.Locale

internal fun bindFrameControls(row: LinearLayout, camera: Camera2Controller) {
    val context = row.context
    val settings = camera.frameSettings
    row.removeAllViews()
    fun choice(label: String, selected: Boolean, action: () -> Unit) {
        val button = TextView(context).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            isSelected = selected
            setBackgroundResource(R.drawable.bg_lens_item)
            setTextColor(context.getColor(if (selected) R.color.os_accent_on else R.color.os_text_secondary))
            isFocusable = true
            setOnClickListener {
                action()
                bindFrameControls(row, camera)
            }
        }
        row.addView(button, LinearLayout.LayoutParams(0, MATCH_PARENT, if (label == "Mirror") 1.4f else 1f))
    }
    if (!camera.supportsFrameTransform) {
        row.addView(TextView(context).apply {
            text = "Rotation and mirror unavailable in direct camera mode"
            setTextColor(context.getColor(R.color.os_text_secondary))
        })
        return
    }
    for (mode in OrientationLock.entries) {
        choice(mode.degrees?.let { "$it°" } ?: "Auto", settings.orientation == mode) {
            camera.setFrameSettings(orientation = mode)
        }
    }
    choice("Mirror", settings.mirror) { camera.setFrameSettings(mirror = !settings.mirror) }
}

/** Uses the active lens capabilities every time the frosted Pro Controls sheet opens. */
internal fun showProCameraControls(context: Context, camera: Camera2Controller) {
    val caps = camera.controlCapabilities
    val state = camera.controlState
    fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()
    val pixelFont = context.resources.getFont(R.font.geist_pixel)
    val monoFont = context.resources.getFont(R.font.geist_mono)
    val sansFont = context.resources.getFont(R.font.geist_sans)

    val dialog = Dialog(context, R.style.MinimalDialogTheme)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

    val sheet = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.bg_dock_sheet)
        setPadding(dp(18), dp(12), dp(18), dp(16))
    }

    // Drag handle
    sheet.addView(
        View(context).apply {
            setBackgroundColor(context.getColor(R.color.os_glass_border_strong))
        },
        LinearLayout.LayoutParams(dp(36), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            bottomMargin = dp(12)
        },
    )

    // Header row with os.yash0.in square orange tally + Geist Pixel title
    val header = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    header.addView(
        View(context).apply { setBackgroundResource(R.drawable.live_dot) },
        LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(9) },
    )
    header.addView(
        TextView(context).apply {
            text = "Pro Controls"
            textSize = 19f
            letterSpacing = -0.02f
            typeface = pixelFont
            setTextColor(context.getColor(R.color.os_text_primary))
        },
        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
    )
    val resetBtn = TextView(context).apply {
        text = "RESET"
        textSize = 10.5f
        letterSpacing = 0.06f
        typeface = monoFont
        setTextColor(context.getColor(R.color.os_brand_orange_hi))
        setBackgroundResource(R.drawable.bg_minimal_pill)
        gravity = Gravity.CENTER
        setPadding(dp(11), dp(6), dp(11), dp(6))
        isClickable = true
        isFocusable = true
        setOnClickListener {
            camera.resetControls()
            Toast.makeText(context, "Camera controls reset to Auto", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
    }
    header.addView(resetBtn)
    sheet.addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(10) })

    val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    fun result(accepted: Boolean) {
        if (!accepted) Toast.makeText(context, "Control unavailable in this camera mode", Toast.LENGTH_SHORT).show()
    }

    fun section(title: String): LinearLayout {
        panel.addView(
            TextView(context).apply {
                text = title.uppercase(Locale.ROOT)
                textSize = 10.5f
                letterSpacing = 0.1f
                typeface = monoFont
                setTextColor(context.getColor(R.color.os_text_tertiary))
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = if (panel.childCount > 0) dp(14) else dp(2)
                bottomMargin = dp(6)
                marginStart = dp(2)
            },
        )
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_settings_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            panel.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    fun LinearLayout.label(title: String): TextView = TextView(context).apply {
        text = title
        textSize = 11.5f
        typeface = sansFont
        setTextColor(context.getColor(R.color.os_text_secondary))
        setPadding(0, dp(4), 0, dp(4))
        addView(this)
    }

    fun LinearLayout.toggle(title: String, supported: Boolean, checked: Boolean, change: (Boolean) -> Boolean) {
        addView(Switch(context).apply {
            text = if (supported) title else "$title · unavailable"
            textSize = 13.5f
            typeface = sansFont
            setTextColor(context.getColor(if (supported) R.color.os_text_primary else R.color.os_text_tertiary))
            isEnabled = supported
            isChecked = checked
            minHeight = dp(44)
            setOnCheckedChangeListener { _, value -> result(change(value)) }
        })
    }

    fun pill(title: String, active: Boolean = false) = TextView(context).apply {
        text = title
        textSize = 11.5f
        typeface = monoFont
        gravity = Gravity.CENTER
        minHeight = dp(36)
        setPadding(dp(12), dp(7), dp(12), dp(7))
        setBackgroundResource(if (active) R.drawable.bg_control_btn_active else R.drawable.bg_control_btn)
        setTextColor(context.getColor(if (active) R.color.os_accent_on else R.color.os_text_primary))
        isClickable = true
        isFocusable = true
    }

    // ── Exposure ──
    val frameRow = LinearLayout(context)
    section("Orientation").addView(frameRow, LinearLayout.LayoutParams(MATCH_PARENT, dp(44)))
    bindFrameControls(frameRow, camera)

    val exposurePanel = section("01 · Exposure")
    val evReadout = exposurePanel.label(
        String.format(Locale.ROOT, "EV · %+.1f", state.exposureCompensation * caps.exposureStep),
    ).apply {
        typeface = monoFont
        setTextColor(context.getColor(R.color.os_brand_orange_hi))
    }
    exposurePanel.addView(SeekBar(context).apply {
        max = (caps.exposureMax - caps.exposureMin).coerceAtLeast(0)
        progress = (state.exposureCompensation - caps.exposureMin).coerceIn(0, max)
        isEnabled = max > 0 && state.exposureTimeNs == null
        contentDescription = "Exposure compensation"
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                val steps = value + caps.exposureMin
                evReadout.text = String.format(Locale.ROOT, "Compensation · %+.1f EV", steps * caps.exposureStep)
                if (user) result(camera.setExposureCompensation(steps))
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    })
    exposurePanel.toggle("Exposure lock", caps.aeLock, state.aeLocked, camera::setAeLock)

    exposurePanel.label("Manual exposure (ISO + shutter µs)")
    val manualRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    val iso = EditText(context).apply {
        hint = "ISO ${caps.isoMin}–${caps.isoMax}"
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 13f
        typeface = Typeface.MONOSPACE
        setTextColor(context.getColor(R.color.os_text_primary))
        setHintTextColor(context.getColor(R.color.os_text_tertiary))
        setBackgroundResource(R.drawable.bg_minimal_input)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minHeight = dp(44)
        setText(state.sensitivityIso?.toString() ?: "")
        isEnabled = caps.isoMax > 0
    }
    val exposure = EditText(context).apply {
        hint = "µs ${caps.exposureTimeMinNs / 1000}–${caps.exposureTimeMaxNs / 1000}"
        inputType = InputType.TYPE_CLASS_NUMBER
        textSize = 13f
        typeface = Typeface.MONOSPACE
        setTextColor(context.getColor(R.color.os_text_primary))
        setHintTextColor(context.getColor(R.color.os_text_tertiary))
        setBackgroundResource(R.drawable.bg_minimal_input)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minHeight = dp(44)
        setText(state.exposureTimeNs?.div(1000)?.toString() ?: "")
        isEnabled = caps.exposureTimeMaxNs > 0
    }
    manualRow.addView(iso, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
    manualRow.addView(exposure, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    exposurePanel.addView(manualRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
    exposurePanel.addView(
        pill("Apply manual exposure").apply {
            isEnabled = caps.isoMax > 0 && caps.exposureTimeMaxNs > 0
            alpha = if (isEnabled) 1f else 0.45f
            setOnClickListener {
                val sensitivity = iso.text.toString().toIntOrNull()
                val micros = exposure.text.toString().toLongOrNull()
                result(
                    sensitivity != null && micros != null && micros in 1..Long.MAX_VALUE / 1000 &&
                        camera.setManualExposure(micros * 1000, sensitivity),
                )
            }
        },
        LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
    )

    // ── Focus ──
    val focusPanel = section("02 · Focus")
    focusPanel.toggle("Focus lock", caps.focusLock, state.focusLocked, camera::setFocusLock)
    val focusReadout = focusPanel.label(
        if (state.focusDiopters != null) {
            String.format(Locale.ROOT, "FOCUS · %.2f DIOPTERS", state.focusDiopters)
        } else {
            "FOCUS · AUTO (0 = ∞)"
        },
    ).apply {
        typeface = monoFont
        setTextColor(context.getColor(R.color.os_brand_orange_hi))
    }
    focusPanel.addView(SeekBar(context).apply {
        max = 1000
        isEnabled = caps.focusMaxDiopters > 0
        contentDescription = "Manual focus distance"
        progress = if (caps.focusMaxDiopters > 0) ((state.focusDiopters ?: 0f) / caps.focusMaxDiopters * 1000).toInt() else 0
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, user: Boolean) {
                val diopters = value / 1000f * caps.focusMaxDiopters
                focusReadout.text = String.format(Locale.ROOT, "Manual focus · %.2f diopters", diopters)
                if (user) result(camera.setManualFocus(diopters))
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
    })
    focusPanel.label(if (caps.tapFocus) "Tip: Tap anywhere on the preview to focus, or pinch to zoom." else "Tap focus unavailable on this lens.")

    // ── White balance ──
    val whiteBalancePanel = section("03 · White balance")
    whiteBalancePanel.toggle("White balance lock", caps.awbLock, state.awbLocked, camera::setAwbLock)
    val names = mapOf(
        CaptureRequest.CONTROL_AWB_MODE_AUTO to "Auto",
        CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "Daylight",
        CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Cloudy",
        CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "Tungsten",
        CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescent",
        CaptureRequest.CONTROL_AWB_MODE_SHADE to "Shade",
    )
    val modes = caps.whiteBalanceModes.filter { names.containsKey(it) }
    if (modes.isNotEmpty()) {
        val presets = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val wbButtons = mutableListOf<Pair<Int, TextView>>()
        fun renderWbSelection(selectedMode: Int) {
            wbButtons.forEach { (mode, btn) ->
                val active = mode == selectedMode
                btn.setBackgroundResource(if (active) R.drawable.bg_control_btn_active else R.drawable.bg_control_btn)
                btn.setTextColor(context.getColor(if (active) R.color.os_accent_on else R.color.os_text_primary))
            }
        }
        modes.forEach { mode ->
            val btn = pill(names.getValue(mode), active = mode == state.whiteBalanceMode).apply {
                setOnClickListener {
                    if (camera.setWhiteBalance(mode)) renderWbSelection(mode) else result(false)
                }
            }
            wbButtons += mode to btn
            presets.addView(btn, LinearLayout.LayoutParams(WRAP_CONTENT, dp(38)).apply {
                if (presets.childCount > 0) marginStart = dp(6)
            })
        }
        whiteBalancePanel.addView(
            HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(presets)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(6) },
        )
    }

    section("04 · Stabilization").addView(HorizontalScrollView(context).apply {
        addView(LinearLayout(context).apply { bindStabilization(camera) })
    })

    val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        addView(panel)
    }
    sheet.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

    val doneBtn = TextView(context).apply {
        text = "Done"
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setTextColor(context.getColor(R.color.os_accent_on))
        setBackgroundResource(R.drawable.bg_minimal_btn)
        isClickable = true
        isFocusable = true
        setOnClickListener { dialog.dismiss() }
    }
    sheet.addView(doneBtn, LinearLayout.LayoutParams(MATCH_PARENT, dp(46)).apply { topMargin = dp(12) })

    val maxHeight = (context.resources.displayMetrics.heightPixels * 0.78f).toInt()
    val container = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(12), dp(12), dp(12))
        addView(sheet, LinearLayout.LayoutParams(MATCH_PARENT, maxHeight))
    }

    dialog.setContentView(container)
    dialog.window?.apply {
        setLayout(MATCH_PARENT, WRAP_CONTENT)
        setGravity(Gravity.BOTTOM)
    }
    sheet.translationY = dp(48).toFloat()
    sheet.alpha = 0f
    dialog.show()
    sheet.animate()
        .translationY(0f)
        .alpha(1f)
        .setDuration(240L)
        .setInterpolator(DecelerateInterpolator())
        .start()
}

internal fun LinearLayout.bindStabilization(camera: Camera2Controller) {
    removeAllViews()
    val density = resources.displayMetrics.density
    val selected = camera.controlState.stabilizationMode
    for (mode in camera.controlCapabilities.stabilizationModes) {
        val active = mode == selected
        val button = TextView(context).apply {
            text = mode.uppercase(Locale.ROOT)
            textSize = 11f
            typeface = resources.getFont(R.font.geist_mono)
            gravity = Gravity.CENTER
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            setBackgroundResource(if (active) R.drawable.bg_hud_pill_active else R.drawable.bg_hud_pill)
            setTextColor(context.getColor(if (active) R.color.os_accent_on else R.color.os_text_secondary))
            isSelected = active
            isFocusable = true
            setOnClickListener {
                camera.setStabilization(mode)
                bindStabilization(camera)
            }
        }
        addView(button, LinearLayout.LayoutParams(WRAP_CONTENT, (34 * density).toInt()).apply {
            marginEnd = (6 * density).toInt()
        })
    }
}
